package mihon.data.sync.session

import eu.kanade.tachiyomi.network.LocalCookieChanges
import eu.kanade.tachiyomi.network.SourceSessionRequestGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionMaterialKind
import mihon.domain.sync.session.SourceSessionMaterialMetadata
import mihon.domain.sync.session.SourceSessionPortabilityDeclaration
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceTrust
import java.util.UUID
import mihon.domain.sync.session.ZaimanhuaAccessTokenContract as Contract

/** A snapshot of the original plugin node. Never reads or writes PASSWORD. */
@Serializable
data class ZaimanhuaPreferenceState(
    val token: String?,
    val username: String?,
    val generation: Long,
    val pending: Boolean = false,
) {
    override fun toString() = "ZaimanhuaPreferenceState(<redacted>)"
}

/** Platform registration binds exactly one authenticated original source instance and preference object. */
interface ZaimanhuaTokenRegistration {
    val gate: SourceSessionRequestGate
    val operationMutex: Mutex
    fun trust(): SourceSessionSourceTrust?

    /** Non-secret projection updated by source-local writes; enumeration never opens TOKEN. */
    fun account(): SourceSessionAccountIdentity = SourceSessionAccountIdentity.Unknown
    fun read(): ZaimanhuaPreferenceState

    /** Called with the original request/settings gate drained; compares all fields under the platform lock. */
    fun replace(expected: ZaimanhuaPreferenceState, target: ZaimanhuaPreferenceState): Boolean
}

/** One group, one original preference authority, and an encrypted crash journal shared by both adapters. */
class ZaimanhuaTokenSessionPort(
    private val registrations: () -> List<ZaimanhuaTokenRegistration>,
    private val catalogRevision: () -> String,
    private val secureStore: SyncSecureStore,
    private val proveAccount: suspend (String, Contract.Claims) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    private val processEpoch: String = UUID.randomUUID().toString(),
    private val changes: LocalCookieChanges? = null,
) : SourceSessionPlatformAdapter {
    override val supportsHotApply = true

    override fun localCookieChanges(authorizationVersion: () -> String) =
        changes?.revisionsForScopes(setOf(Contract.canonicalScopeKey()), authorizationVersion) ?: flowOf(emptyMap())

    @Serializable
    private data class Journal(
        val before: ZaimanhuaPreferenceState,
        val after: ZaimanhuaPreferenceState,
        val committed: Boolean = false,
    ) {
        override fun toString() = "ZaimanhuaTokenJournal(<redacted>)"
    }

    override fun candidates(spaceId: String, generation: Long): List<SourceSessionExchangeCandidate> =
        registrations().mapNotNull { registration ->
            val trust =
                registration.trust()?.takeIf { it.trusted && Contract.owns(it.identity) } ?: return@mapNotNull null
            SourceSessionExchangeCandidate(
                scope = SourceSessionScope(
                    source = trust.identity,
                    adapter = Contract.ADAPTER,
                    origins = Contract.ORIGINS,
                    sharingComplete = true,
                    account = registration.account(),
                    localEpoch = processEpoch,
                ),
                trustedSources = setOf(trust.identity),
                adapterSupported = true,
                catalogRevision = "$processEpoch:${catalogRevision()}:${trust.registrationId}",
                materials = listOf(
                    SourceSessionMaterialMetadata(
                        id = "zaimanhua:TOKEN",
                        kind = SourceSessionMaterialKind.ACCESS_TOKEN,
                        origin = Contract.TOKEN_ORIGIN,
                        key = Contract.TOKEN_KEY,
                        attributesComplete = true,
                        declared = true,
                        accountValidated = true,
                        expiryValidated = true,
                    ),
                ),
                declaration = SourceSessionPortabilityDeclaration(
                    declaredStorage = mapOf(Contract.TOKEN_ORIGIN to setOf(Contract.TOKEN_KEY)),
                ),
            )
        }.takeIf { it.size <= 1 }.orEmpty()

    private fun registration(candidate: SourceSessionExchangeCandidate): ZaimanhuaTokenRegistration? {
        val current = candidates("", 0).singleOrNull() ?: return null
        if (candidate.scope.source != current.scope.source || candidate.scope.adapter != current.scope.adapter ||
            candidate.scope.origins != current.scope.origins ||
            candidate.scope.localEpoch != current.scope.localEpoch ||
            candidate.catalogRevision != current.catalogRevision ||
            candidate.scope.sharingSources != current.scope.sharingSources
        ) {
            return null
        }
        return registrations().singleOrNull {
            val trust = it.trust() ?: return@singleOrNull false
            trust.trusted && trust.identity == current.scope.source &&
                "$processEpoch:${catalogRevision()}:${trust.registrationId}" == candidate.catalogRevision
        }
    }

    override fun isCandidateCurrent(candidate: SourceSessionExchangeCandidate) = registration(candidate) != null
    override fun canonicalScopeKey(candidate: SourceSessionExchangeCandidate) = Contract.canonicalScopeKey()

    override suspend fun capture(candidate: SourceSessionExchangeCandidate): PlatformSessionCapture? {
        val authority = registration(candidate) ?: return null
        return authority.operationMutex.withLock {
            if (!drainUnchanged(authority)) {
                authority.gate.resumeUnchanged()
                return@withLock null
            }
            try {
                if (!recover(authority) || registration(candidate) !== authority) return@withLock null
                val state = authority.read()
                val raw = state.token?.takeIf { it.isNotEmpty() }?.let(Contract::rawMaterial)
                val claims = raw?.let { Contract.accepts(it, clock()) }
                if (raw != null && (claims == null || !proveAccount(raw.value, claims))) return@withLock null
                if (registration(candidate) !== authority || claims?.activeAt(clock()) == false) return@withLock null
                PlatformSessionCapture(
                    Contract.canonicalScopeKey(),
                    Contract.HOST,
                    claims?.account ?: candidate.scope.account,
                    state.generation,
                    false,
                    emptyList(),
                    extraMaterials = listOfNotNull(raw),
                    rawPreimageExtraMaterials = listOfNotNull(raw),
                )
            } finally {
                reopenIfSettled(authority)
            }
        }
    }

    override suspend fun isLocalGenerationCurrent(
        candidate: SourceSessionExchangeCandidate,
        expectedGen: Long,
    ): Boolean =
        registration(candidate)?.let { !it.read().pending && it.read().generation == expectedGen } == true

    override suspend fun apply(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<eu.kanade.tachiyomi.network.SessionCookie>,
        expectedPreimage: List<eu.kanade.tachiyomi.network.SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem>,
    ): PlatformSessionApplyOutcome = PlatformSessionApplyOutcome.NeedsAdapter

    override suspend fun applyGroup(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<eu.kanade.tachiyomi.network.SessionCookie>,
        extraMaterials: List<AuthMaterialItem>,
        expectedPreimage: PlatformSessionApplyPreimage,
        clearScope: Boolean,
        permit: PlatformSessionApplyPermit?,
    ): PlatformSessionApplyOutcome = applyTokenGroup(
        candidate,
        cookies,
        extraMaterials,
        expectedPreimage,
        clearScope,
        permit,
        locallyRevoked = false,
    )

    override suspend fun clearLocallyRevokedGroup(
        candidate: SourceSessionExchangeCandidate,
        expectedPreimage: PlatformSessionApplyPreimage,
    ): PlatformSessionApplyOutcome = applyTokenGroup(
        candidate,
        emptyList(),
        emptyList(),
        expectedPreimage,
        true,
        null,
        locallyRevoked = true,
    )

    private suspend fun applyTokenGroup(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<eu.kanade.tachiyomi.network.SessionCookie>,
        extraMaterials: List<AuthMaterialItem>,
        expectedPreimage: PlatformSessionApplyPreimage,
        clearScope: Boolean,
        permit: PlatformSessionApplyPermit?,
        locallyRevoked: Boolean,
    ): PlatformSessionApplyOutcome {
        val authority = registration(candidate) ?: return PlatformSessionApplyOutcome.NeedsAdapter
        if (cookies.isNotEmpty() || expectedPreimage.cookies.isNotEmpty() ||
            extraMaterials.size > 1 || (!clearScope && extraMaterials.size != 1) ||
            expectedPreimage.extraMaterials.size > 1 || (clearScope && extraMaterials.isNotEmpty()) ||
            (!locallyRevoked && permit == null) ||
            (permit != null && permit.expectedLocalGeneration != expectedPreimage.localOperationGeneration)
        ) {
            return PlatformSessionApplyOutcome.NeedsAdapter
        }
        val targetMaterial = if (clearScope) null else extraMaterials.single()
        val claims = targetMaterial?.let {
            Contract.accepts(it, clock())
                ?: return PlatformSessionApplyOutcome.NeedsAdapter
        }
        if (claims != null &&
            !proveAccount(checkNotNull(targetMaterial).value, claims)
        ) {
            return PlatformSessionApplyOutcome.NeedsAdapter
        }
        return authority.operationMutex.withLock {
            if (!drainUnchanged(authority)) {
                authority.gate.resumeUnchanged()
                return@withLock PlatformSessionApplyOutcome.Busy
            }
            try {
                if (!recover(authority)) return@withLock PlatformSessionApplyOutcome.RepairRequired
                if (registration(candidate) !== authority) return@withLock PlatformSessionApplyOutcome.NeedsAdapter
                val before = authority.read()
                val raw = before.token?.takeIf(String::isNotEmpty)?.let(Contract::rawMaterial)
                if (before.generation != expectedPreimage.localOperationGeneration ||
                    listOfNotNull(raw) != expectedPreimage.extraMaterials || before.generation >= Long.MAX_VALUE - 1 ||
                    (raw == null && !before.username.isNullOrEmpty())
                ) {
                    return@withLock PlatformSessionApplyOutcome.LocalNewerOrConflict
                }
                val sameAccount = raw?.let { Contract.decode(it.value)?.account } == claims?.account
                val after = ZaimanhuaPreferenceState(
                    targetMaterial?.value,
                    if (sameAccount && !clearScope) before.username else null,
                    before.generation + 1,
                    pending = true,
                )
                val journal = Journal(before, after)
                val encoded = Json.encodeToString(journal)
                if (!secureStore.compareAndSet(
                        JOURNAL_KEY,
                        null,
                        encoded,
                    )
                ) {
                    return@withLock PlatformSessionApplyOutcome.RepairRequired
                }
                // No suspend point between the final policy check and the finite native write.
                var written = false
                val commit = {
                    if (claims?.activeAt(clock()) != false && registration(candidate) === authority &&
                        authority.replace(before, before.copy(pending = true))
                    ) {
                        written = authority.replace(before.copy(pending = true), after)
                    }
                }
                val allowed = if (permit == null) {
                    commit()
                    true
                } else {
                    permit.authorizeNativeWrite(commit)
                }
                if (!allowed || !written) {
                    withContext(NonCancellable) { recover(authority) }
                    return@withLock PlatformSessionApplyOutcome.LocalNewerOrConflict
                }
                val committed = Json.encodeToString(journal.copy(committed = true))
                if (!secureStore.compareAndSet(
                        JOURNAL_KEY,
                        encoded,
                        committed,
                    )
                ) {
                    return@withLock PlatformSessionApplyOutcome.RepairRequired
                }
                if (!authority.replace(
                        after,
                        after.copy(pending = false),
                    )
                ) {
                    return@withLock PlatformSessionApplyOutcome.RepairRequired
                }
                if (!secureStore.compareAndSet(
                        JOURNAL_KEY,
                        committed,
                        null,
                    )
                ) {
                    return@withLock PlatformSessionApplyOutcome.RepairRequired
                }
                PlatformSessionApplyOutcome.Applied("zmh-${UUID.randomUUID()}", after.generation)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { recover(authority) }
                throw cancelled
            } catch (_: Exception) {
                PlatformSessionApplyOutcome.RepairRequired
            } finally {
                reopenIfSettled(authority)
            }
        }
    }

    private suspend fun recover(authority: ZaimanhuaTokenRegistration): Boolean = recoverJournal(authority, secureStore)

    /** Finite device-local recovery; callers use their existing source-registration lifecycle, never sync policy. */
    suspend fun recoverLocally() {
        registrations().forEach { restoreLocal(it, secureStore) }
    }

    companion object {
        const val JOURNAL_KEY = "source-session-zaimanhua-journal-v1"

        suspend fun restoreLocal(authority: ZaimanhuaTokenRegistration, store: SyncSecureStore): Boolean =
            authority.operationMutex.withLock {
                val trust = authority.trust()
                if (trust?.trusted != true || !Contract.owns(trust.identity)) return@withLock false
                if (!drainUnchanged(authority)) {
                    authority.gate.resumeUnchanged()
                    return@withLock false
                }
                try {
                    withContext(NonCancellable) { recoverJournal(authority, store) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                } finally {
                    reopenIfSettled(authority)
                }
            }

        private suspend fun drainUnchanged(authority: ZaimanhuaTokenRegistration): Boolean = try {
            authority.gate.closeAndAwait()
        } catch (cancelled: CancellationException) {
            authority.gate.resumeUnchanged()
            throw cancelled
        }

        /** Prepared writes roll back; a committed write rolls forward only while its pending marker remains. */
        private suspend fun recoverJournal(authority: ZaimanhuaTokenRegistration, store: SyncSecureStore): Boolean {
            val raw = store.read(JOURNAL_KEY)
            val current = authority.read()
            if (raw == null) return !current.pending
            val journal = try {
                Json.decodeFromString<Journal>(raw)
            } catch (_: Exception) {
                return false
            }
            if (journal.before.pending || !journal.after.pending || journal.before.generation < 0 ||
                journal.before.generation >= Long.MAX_VALUE - 1 ||
                journal.after.generation != journal.before.generation + 1
            ) {
                return false
            }
            if (!current.pending) {
                // No native write began, or the committed marker was already cleared before process death.
                return store.compareAndSet(JOURNAL_KEY, raw, null)
            }
            if (current.token !in setOf(journal.before.token, journal.after.token) ||
                current.username !in setOf(journal.before.username, journal.after.username)
            ) {
                return false
            }
            val settled = if (journal.committed) {
                journal.after.copy(pending = false)
            } else {
                journal.before.copy(generation = journal.after.generation + 1, pending = false)
            }
            val restoredWhilePending = settled.copy(pending = true)
            if (!authority.replace(current, restoredWhilePending) ||
                !authority.replace(restoredWhilePending, settled)
            ) {
                return false
            }
            return store.compareAndSet(JOURNAL_KEY, raw, null)
        }

        private fun reopenIfSettled(authority: ZaimanhuaTokenRegistration) {
            try {
                if (!authority.read().pending) authority.gate.reopen()
            } catch (_: Exception) {
                // An unreadable marker keeps admission closed without masking the original result or cancellation.
            }
        }
    }
}
