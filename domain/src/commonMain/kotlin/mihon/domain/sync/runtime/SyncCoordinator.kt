package mihon.domain.sync.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tachiyomi.core.common.feedback.DiagnosticCategory
import tachiyomi.core.common.feedback.DiagnosticEvent
import tachiyomi.core.common.feedback.DiagnosticEvents
import tachiyomi.core.common.feedback.DiagnosticOperation
import tachiyomi.core.common.feedback.DiagnosticStage

@kotlinx.serialization.Serializable
enum class SyncTrigger { MANUAL, STARTUP, PERIODIC, RECOVERY }

@kotlinx.serialization.Serializable
enum class SyncRunStatus { SUCCESS, PARTIAL, FAILED, SKIPPED }

@kotlinx.serialization.Serializable
enum class SyncNetworkFailurePhase { DNS, CONNECT, PROXY_HANDSHAKE, TLS, TIMEOUT, HTTP_RESPONSE, HTTP_BODY, UNKNOWN }

@kotlinx.serialization.Serializable
enum class SyncRunProblem {
    AUTHORIZATION,
    SPACE_UNAVAILABLE,
    NETWORK,
    STORAGE,
    REMOTE_CHANGED,
    INVALID_DATA,
    REPOSITORY_NOT_PRIVATE,
    UNKNOWN,
}

@kotlinx.serialization.Serializable
data class SyncRunResult(
    val status: SyncRunStatus,
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val pending: Int = 0,
    val problem: SyncRunProblem? = null,
    /** Server-advised delay for the next automatic attempt, when available. */
    val retryAfterMillis: Long? = null,
    val networkPhase: SyncNetworkFailurePhase? = null,
    val httpStatus: Int? = null,
)

fun interface SyncRunPort {
    suspend fun exchange(trigger: SyncTrigger): SyncRunResult
}

data class SyncActivity(
    val running: Boolean = false,
    val trigger: SyncTrigger? = null,
    val completion: Long = 0,
    val result: SyncRunResult? = null,
    val operation: SyncOperationProgress? = null,
    val completedTrigger: SyncTrigger? = null,
)

/** One coordinator per application, shared by foreground and scheduled callers. */
class SyncCoordinator(private val port: SyncRunPort) {
    private class Flight(val owner: Job, val trigger: SyncTrigger) {
        val completion = CompletableDeferred<SyncRunResult>()
        var pending: SyncTrigger? = null
    }

    private val mutex = Mutex()
    private var flight: Flight? = null
    private val mutableActivity = MutableStateFlow(SyncActivity())
    val activity: StateFlow<SyncActivity> = mutableActivity

    fun reportProgress(
        token: SyncOperationToken?,
        stage: SyncOperationStage,
        completed: Double = 1.0,
        runId: String? = null,
        durableSuccess: Boolean = false,
    ) {
        if (token == null) return
        mutableActivity.update { current ->
            val operation = current.operation ?: return@update current
            if (!current.running || operation.token != token) return@update current
            current.copy(
                operation = operation.advance(stage, completed, runId).let {
                    if (durableSuccess) it.copy(durableSuccess = true) else it
                },
            )
        }
    }

    suspend fun synchronize(trigger: SyncTrigger): SyncRunResult = coroutineScope {
        val owner = currentCoroutineContext().job
        val current = mutex.withLock {
            flight?.also { existing ->
                val duplicateAutomatic = trigger in AUTOMATIC_TRIGGERS &&
                    existing.trigger in AUTOMATIC_TRIGGERS &&
                    existing.pending == null
                if (!duplicateAutomatic && existing.pending != SyncTrigger.MANUAL && existing.pending != trigger) {
                    existing.pending = trigger
                }
            } ?: Flight(owner, trigger).also {
                flight = it
                mutableActivity.value = mutableActivity.value.copy(
                    running = true,
                    trigger = trigger,
                    operation = SyncOperationProgress(java.util.UUID.randomUUID().toString()),
                )
            }
        }
        if (current.owner != owner) return@coroutineScope current.completion.await()
        try {
            var next = trigger
            while (true) {
                val started = System.nanoTime()
                DiagnosticEvents.record(
                    DiagnosticEvent(DiagnosticCategory.BACKUP_SYNC, DiagnosticOperation.SYNC, DiagnosticStage.START),
                )
                val result = try {
                    port.exchange(next)
                } catch (cancelled: CancellationException) {
                    DiagnosticEvents.record(
                        DiagnosticEvent(
                            DiagnosticCategory.BACKUP_SYNC,
                            DiagnosticOperation.SYNC,
                            DiagnosticStage.CANCELLED,
                        ),
                    )
                    throw cancelled
                } catch (_: Exception) {
                    SyncRunResult(SyncRunStatus.FAILED, problem = SyncRunProblem.UNKNOWN)
                }
                DiagnosticEvents.record(
                    DiagnosticEvent(
                        DiagnosticCategory.BACKUP_SYNC,
                        DiagnosticOperation.SYNC,
                        if (result.status == SyncRunStatus.FAILED ||
                            result.status == SyncRunStatus.PARTIAL
                        ) {
                            DiagnosticStage.FAILURE
                        } else {
                            DiagnosticStage.SUCCESS
                        },
                        statusCode = result.httpStatus?.takeIf { it in 100..599 },
                        durationMs = ((System.nanoTime() - started) / 1_000_000).coerceIn(0, 86_400_000),
                    ),
                )
                val pending = mutex.withLock {
                    val pending = current.pending.takeIf { result.status == SyncRunStatus.SUCCESS }
                    current.pending = null
                    if (pending == null) {
                        flight = null
                        mutableActivity.value = SyncActivity(
                            completion = mutableActivity.value.completion + 1,
                            result = result,
                            operation = mutableActivity.value.operation?.finish(result),
                            completedTrigger = next,
                        )
                        current.completion.complete(result)
                    } else {
                        mutableActivity.value = mutableActivity.value.copy(
                            trigger = pending,
                            operation = mutableActivity.value.operation?.nextSegment(),
                        )
                    }
                    pending
                }
                if (pending == null) return@coroutineScope result
                next = pending
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (flight === current) {
                        flight = null
                        mutableActivity.value = mutableActivity.value.copy(
                            running = false,
                            trigger = null,
                            operation = mutableActivity.value.operation?.finish(SyncRunResult(SyncRunStatus.FAILED)),
                        )
                        current.completion.cancel()
                    }
                }
            }
        }
    }

    suspend fun cancelAndJoin() {
        mutex.withLock { flight?.owner }?.cancelAndJoin()
    }

    suspend fun cancelAndJoin(operationId: String) {
        mutex.withLock {
            flight?.owner?.takeIf { mutableActivity.value.operation?.id == operationId }
        }?.cancelAndJoin()
    }

    companion object {
        private val AUTOMATIC_TRIGGERS = setOf(SyncTrigger.PERIODIC, SyncTrigger.RECOVERY)
    }
}
