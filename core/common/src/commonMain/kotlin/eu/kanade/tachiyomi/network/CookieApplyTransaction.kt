package eu.kanade.tachiyomi.network

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Coordinates the actual store and projection ports; durable ownership and HTTP gates stay in the store. */
class CookieApplyTransaction(
    private val store: CookieApplyStore,
    private val projectionResolver: (String) -> CookieProjectionPort?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val isOwnerActive: () -> Boolean = { true },
) {
    // One coordinator belongs to each profile. This serializes workflows, never a store mutation/file lock.
    private val workflow = Mutex()

    suspend fun apply(
        operationId: String,
        projectionId: String?,
        base: CookieSnapshot,
        web: CookieSnapshot,
        tryClaim: () -> Boolean = { true },
    ): CookieApplyResult = owned {
        if (!tryClaim()) return@owned CookieApplyResult.Cancelled
        var record: CookieApplyRecord? = null
        try {
            when (val prepared = store.prepare(operationId, projectionId, base, web)) {
                is CookieApplyPrepareResult.Prepared -> {
                    record = prepared.record
                    when (val committed = store.commit(prepared.record)) {
                        is CookieApplyCommitResult.Committed -> settle(committed.record.operationId)
                        is CookieApplyCommitResult.Rejected -> settle(
                            operationId,
                            CookieApplyResult.Rejected(committed.reason),
                        )
                        CookieApplyCommitResult.Stale -> settle(operationId, CookieApplyResult.Stale)
                        CookieApplyCommitResult.StorageFailure -> settle(operationId, CookieApplyResult.StorageFailure)
                        CookieApplyCommitResult.RepairRequired -> repair(prepared.record)
                    }
                }
                is CookieApplyPrepareResult.Rejected -> CookieApplyResult.Rejected(prepared.reason)
                is CookieApplyPrepareResult.Conflict -> CookieApplyResult.Conflict(prepared.keys)
                CookieApplyPrepareResult.Busy -> CookieApplyResult.Busy
                CookieApplyPrepareResult.StorageFailure -> CookieApplyResult.StorageFailure
                CookieApplyPrepareResult.RepairRequired -> repair(
                    (store.status.value as? CookieApplyStatus.RepairRequired)?.record,
                )
            }
        } catch (_: Exception) {
            repair(record)
        }
    }

    suspend fun retry(operationId: String? = null): CookieApplyResult = owned { settle(operationId) }

    suspend fun clear(
        operationId: String,
        projectionId: String,
        scope: CookieScope,
        expectedRevision: Long,
        expectedEpoch: String,
        nativeDomains: Set<CookieApplyDomain> = emptySet(),
        tryClaim: () -> Boolean = { true },
    ): CookieApplyResult = owned {
        if (!tryClaim()) return@owned CookieApplyResult.Cancelled
        var record: CookieApplyRecord? = null
        try {
            when (
                val prepared = store.prepareClear(
                    operationId,
                    projectionId,
                    scope,
                    expectedRevision,
                    expectedEpoch,
                    nativeDomains,
                )
            ) {
                is CookieApplyPrepareResult.Prepared -> {
                    record = prepared.record
                    when (val committed = store.commit(prepared.record)) {
                        is CookieApplyCommitResult.Committed -> settle(committed.record.operationId)
                        is CookieApplyCommitResult.Rejected -> settle(
                            operationId,
                            CookieApplyResult.Rejected(committed.reason),
                        )
                        CookieApplyCommitResult.Stale -> settle(operationId, CookieApplyResult.Stale)
                        CookieApplyCommitResult.StorageFailure -> settle(operationId, CookieApplyResult.StorageFailure)
                        CookieApplyCommitResult.RepairRequired -> repair(prepared.record)
                    }
                }
                is CookieApplyPrepareResult.Rejected -> CookieApplyResult.Rejected(prepared.reason)
                is CookieApplyPrepareResult.Conflict -> CookieApplyResult.Conflict(prepared.keys)
                CookieApplyPrepareResult.Busy -> CookieApplyResult.Busy
                CookieApplyPrepareResult.StorageFailure -> CookieApplyResult.StorageFailure
                CookieApplyPrepareResult.RepairRequired -> repair(
                    (store.status.value as? CookieApplyStatus.RepairRequired)?.record,
                )
            }
        } catch (_: Exception) {
            repair(record)
        }
    }

    suspend fun recover(): CookieApplyResult = owned { settle(null) }

    private suspend fun owned(action: suspend () -> CookieApplyResult): CookieApplyResult = workflow.withLock {
        val callerContext = currentCoroutineContext()
        if (!isOwnerActive()) return@withLock CookieApplyResult.OwnerClosed
        // Keep the outer dispatcher unchanged so prompt cancellation cannot hide the claimed result on return.
        withContext(NonCancellable) {
            withContext(ioDispatcher) {
                // Mutex and dispatcher queues are not a claim. Check the original caller at actual local admission.
                callerContext.ensureActive()
                if (!isOwnerActive()) CookieApplyResult.OwnerClosed else action()
            }
        }
    }

    private suspend fun settle(
        operationId: String?,
        completedResult: CookieApplyResult? = null,
    ): CookieApplyResult {
        val inspected = try {
            store.inspect(operationId)
        } catch (_: Exception) {
            return repair(null)
        }
        when (inspected) {
            CookieApplyInspection.Empty -> return completedResult ?: CookieApplyResult.NothingPending
            is CookieApplyInspection.RepairRequired -> return repair(inspected.record)
            is CookieApplyInspection.Target -> {
                val record = inspected.record
                if (operationId != null && operationId != record.operationId) return CookieApplyResult.Busy
                if (record.projectionId != null) {
                    val port = resolve(record.projectionId)
                        ?: return CookieApplyResult.Pending(record, CookieApplyPendingReason.AdapterUnavailable)
                    val projected = try {
                        port.replaceScope(record.operationId, inspected.snapshot)
                    } catch (_: Exception) {
                        CookieProjectionResult.RetryableFailure
                    }
                    if (resolve(record.projectionId) !== port) {
                        return CookieApplyResult.Pending(record, CookieApplyPendingReason.AdapterUnavailable)
                    }
                    when (projected) {
                        CookieProjectionResult.RetryableFailure ->
                            return CookieApplyResult.Pending(record, CookieApplyPendingReason.ProjectionFailed)
                        CookieProjectionResult.Unrepresentable ->
                            return CookieApplyResult.Pending(record, CookieApplyPendingReason.Unrepresentable)
                        CookieProjectionResult.Applied -> Unit
                    }
                }
                val finished = try {
                    store.finish(record, inspected.snapshot)
                } catch (_: Exception) {
                    return repair(record)
                }
                return if (finished) {
                    completedResult ?: CookieApplyResult.Applied(inspected.snapshot, inspected.committed)
                } else {
                    CookieApplyResult.Pending(record, CookieApplyPendingReason.AuthorityChanged)
                }
            }
        }
    }

    private fun resolve(id: String): CookieProjectionPort? = try {
        projectionResolver(id)?.takeIf { it.id == id }
    } catch (_: Exception) {
        null
    }

    private fun repair(record: CookieApplyRecord?): CookieApplyResult {
        try {
            store.repair(record)
        } catch (_: Exception) {
            // A store must publish fail-closed state before attempting any repair-marker persistence.
        }
        return CookieApplyResult.RepairRequired(record)
    }
}
