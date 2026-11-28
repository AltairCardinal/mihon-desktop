package eu.kanade.tachiyomi.network

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl

@Serializable
enum class CookieApplyPhase { Prepared, NativeApplyPending, RepairRequired }

@Serializable
data class CookieApplyDomain(val canonicalDomain: String, val includeSubdomains: Boolean) {
    override fun toString(): String = "CookieApplyDomain(<redacted>)"
}

/** Non-secret recovery metadata. Cookie values and session-only material never belong in this record. */
@Serializable
data class CookieApplyRecord(
    val operationId: String,
    val scope: CookieScope,
    val domains: Set<CookieApplyDomain>,
    val phase: CookieApplyPhase,
    val projectionId: String?,
    val committedRevision: Long? = null,
    val materialParticipantId: String? = null,
) {
    override fun toString(): String = "CookieApplyRecord(phase=$phase, domainCount=${domains.size})"
}

sealed interface CookieApplyStatus {
    data object Ready : CookieApplyStatus
    data class Blocked(val record: CookieApplyRecord) : CookieApplyStatus

    /** Null means a damaged marker cannot identify the affected scope: the profile must fail closed. */
    data class RepairRequired(val record: CookieApplyRecord?) : CookieApplyStatus

    fun blocks(url: HttpUrl): Boolean = when (this) {
        Ready -> false
        is Blocked -> record.blocks(url.host)
        is RepairRequired -> record?.blocks(url.host) ?: true
    }
}

private fun CookieApplyRecord.blocks(host: String): Boolean = host in scope.allowedHosts || domains.any {
    host == it.canonicalDomain || (it.includeSubdomains && host.endsWith(".${it.canonicalDomain}"))
}

sealed interface CookieApplyPrepareResult {
    data class Prepared(val record: CookieApplyRecord) : CookieApplyPrepareResult
    data class Rejected(val reason: CookieRejection) : CookieApplyPrepareResult
    data class Conflict(val keys: Set<CookieKey>) : CookieApplyPrepareResult
    data object Busy : CookieApplyPrepareResult
    data object StorageFailure : CookieApplyPrepareResult
    data object RepairRequired : CookieApplyPrepareResult
}

sealed interface CookieApplyCommitResult {
    data class Committed(val record: CookieApplyRecord) : CookieApplyCommitResult
    data class Rejected(val reason: CookieRejection) : CookieApplyCommitResult
    data object Stale : CookieApplyCommitResult

    /** The old authority is known intact; its native projection still needs cleanup before releasing the marker. */
    data object StorageFailure : CookieApplyCommitResult
    data object RepairRequired : CookieApplyCommitResult
}

sealed interface CookieApplyInspection {
    data object Empty : CookieApplyInspection

    /** Strictly inspected current authority; committed is established by the master's operation receipt, not revision. */
    data class Target(
        val record: CookieApplyRecord,
        val snapshot: CookieSnapshot,
        val committed: Boolean,
    ) : CookieApplyInspection
    data class RepairRequired(val record: CookieApplyRecord?) : CookieApplyInspection
}

/**
 * Every operation is finite local work. Implementations may take their local mutation lock, but must
 * never perform COM, engine callbacks, or network calls while holding it. The store owns the gate.
 */
interface CookieApplyStore {
    val status: StateFlow<CookieApplyStatus>
    fun prepareClear(
        operationId: String,
        projectionId: String,
        scope: CookieScope,
        expectedRevision: Long,
        expectedEpoch: String,
        nativeDomains: Set<CookieApplyDomain> = emptySet(),
    ): CookieApplyPrepareResult = CookieApplyPrepareResult.Rejected(CookieRejection.NeedsAdapter)

    fun prepareClearWithMaterial(
        operationId: String,
        projectionId: String,
        scope: CookieScope,
        expectedRevision: Long,
        expectedEpoch: String,
        nativeDomains: Set<CookieApplyDomain> = emptySet(),
        materialParticipantId: String,
    ): CookieApplyPrepareResult = CookieApplyPrepareResult.Rejected(CookieRejection.NeedsAdapter)

    fun prepare(
        operationId: String,
        projectionId: String?,
        base: CookieSnapshot,
        web: CookieSnapshot,
    ): CookieApplyPrepareResult
    fun prepareWithMaterial(
        operationId: String,
        projectionId: String?,
        base: CookieSnapshot,
        web: CookieSnapshot,
        materialParticipantId: String,
    ): CookieApplyPrepareResult = CookieApplyPrepareResult.Rejected(CookieRejection.NeedsAdapter)
    fun commit(record: CookieApplyRecord): CookieApplyCommitResult
    fun inspect(operationId: String? = null): CookieApplyInspection
    fun finish(record: CookieApplyRecord, target: CookieSnapshot): Boolean
    fun repair(record: CookieApplyRecord?)
}

fun interface CookieApplyMaterialParticipant {
    suspend fun settle(operationId: String, committed: Boolean): Boolean
}

enum class CookieProjectionResult { Applied, RetryableFailure, Unrepresentable }

interface CookieProjectionPort {
    /** Opaque adapter/profile binding. Reading this property must not start an engine. */
    val id: String

    /** Platform work outside store locks; retries of the same target preserve exactly the same complete group. */
    suspend fun replaceScope(operationId: String, target: CookieSnapshot): CookieProjectionResult
}

enum class CookieApplyPendingReason { ProjectionFailed, Unrepresentable, AdapterUnavailable, AuthorityChanged }

sealed interface CookieApplyResult {
    data class Applied(val snapshot: CookieSnapshot, val committed: Boolean) : CookieApplyResult
    data class Pending(val record: CookieApplyRecord, val reason: CookieApplyPendingReason) : CookieApplyResult
    data class Rejected(val reason: CookieRejection) : CookieApplyResult
    data class Conflict(val keys: Set<CookieKey>) : CookieApplyResult
    data object Busy : CookieApplyResult
    data object Stale : CookieApplyResult
    data object StorageFailure : CookieApplyResult
    data class RepairRequired(val record: CookieApplyRecord?) : CookieApplyResult
    data object NothingPending : CookieApplyResult
    data object OwnerClosed : CookieApplyResult
    data object Cancelled : CookieApplyResult
}
