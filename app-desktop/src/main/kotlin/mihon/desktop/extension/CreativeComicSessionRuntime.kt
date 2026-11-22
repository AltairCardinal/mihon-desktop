package mihon.desktop.extension

import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.LocalCookieChanges
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mihon.data.sync.session.CreativeComicAccessAuthority
import mihon.data.sync.session.CreativeComicAccessContract
import mihon.data.sync.session.CreativeComicAccessSnapshot
import mihon.data.sync.session.CreativeComicVerifiedAccess
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.PlatformSessionApplyPermit
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.session.SourceSessionSourceTrust
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Shares credential ownership and request draining between return and confirmed local clear. */
class CreativeComicSessionRuntime internal constructor(
    private val store: SyncSecureStore,
    private val gate: CreativeComicRequestGate,
    private val extensions: DesktopExtensionManager,
    private val cookiesReady: () -> Boolean = { true },
) {
    private val settlement = CreativeComicMaterialSettlement(store)
    private val operationMutex = Mutex()
    val localChanges = LocalCookieChanges()
    @Volatile
    var publicationPending: Boolean = runBlocking(Dispatchers.IO) {
        try {
            store.read(ACCESS_PUBLICATION_KEY) != null
        } catch (_: Exception) {
            true
        }
    }
        private set

    private class OperationOwner(val runtime: CreativeComicSessionRuntime) :
        AbstractCoroutineContextElement(Key) {
        var publication: Pair<String, String>? = null
        companion object Key : CoroutineContext.Key<OperationOwner>
    }

    internal suspend fun <T> withOperation(action: suspend () -> T): T {
        if (currentCoroutineContext()[OperationOwner]?.runtime === this) return action()
        return operationMutex.withLock { withContext(OperationOwner(this)) { action() } }
    }

    internal fun canBeginLocalOperation(): Boolean = !publicationPending

    internal suspend fun recordLocalReturn(authorization: LocalCookieChanges.Authorization) {
        val owner = currentCoroutineContext()[OperationOwner]?.takeIf { it.runtime === this } ?: return
        val publication = owner.publication ?: return
        owner.publication = null
        localChanges.recordScopesAfterCatalogReplacement(
            setOf(CreativeComicAccessContract.SCOPE_KEY), authorization, publication.first, publication.second,
        )
    }

    /** Catalog lookup captures registration metadata without reading access material. */
    internal fun accessAuthority(source: Source): CreativeComicAccessAuthority? {
        val revision = extensions.creativeComicSessionRevision(source) ?: return null
        val capturedTrust = extensions.sourceSessionTrust(source)
        if (capturedTrust.versionCode != 106004L) return null
        return object : CreativeComicAccessAuthority {
            override val trust = capturedTrust

            override suspend fun snapshot(): CreativeComicAccessSnapshot? = withOperation {
                if (publicationPending || !cookiesReady() ||
                    extensions.creativeComicSessionRevision(source) != revision
                ) {
                    return@withOperation null
                }
                val generation = revision.toLongOrNull()?.takeIf { it >= 0 } ?: return@withOperation null
                val token = try {
                    store.read(CreativeComicBrowserStorage.RECORD_KEY)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@withOperation null
                }
                if (extensions.creativeComicSessionRevision(source) != revision || !cookiesReady()) {
                    return@withOperation null
                }
                CreativeComicAccessSnapshot(token, generation)
            }

            override suspend fun replace(
                expected: CreativeComicAccessSnapshot,
                target: CreativeComicVerifiedAccess?,
                permit: PlatformSessionApplyPermit?,
                current: () -> Boolean,
            ): PlatformSessionApplyOutcome = replaceAccess(source, trust, expected, target, permit, current)
        }
    }

    private suspend fun replaceAccess(
        source: Source,
        trust: SourceSessionSourceTrust,
        expected: CreativeComicAccessSnapshot,
        target: CreativeComicVerifiedAccess?,
        permit: PlatformSessionApplyPermit?,
        current: () -> Boolean,
    ): PlatformSessionApplyOutcome = withOperation {
        if (target != null && permit == null) return@withOperation PlatformSessionApplyOutcome.NeedsAdapter
        fun valid() = !publicationPending && cookiesReady() &&
            extensions.sourceSessionTrust(source) == trust &&
            trust.registrationId.toLongOrNull() == expected.generation &&
            expected.generation in 0L..<Long.MAX_VALUE &&
            (target == null || System.currentTimeMillis() in 0L..<target.expiresAtMillis) && current()
        if (!valid() || store.read(CreativeComicBrowserStorage.RECORD_KEY) != expected.token) {
            return@withOperation PlatformSessionApplyOutcome.LocalNewerOrConflict
        }
        val operation = "ccc-access-${UUID.randomUUID()}"
        var written = false
        try {
            if (!gate.closeAndAwait()) {
                return@withOperation PlatformSessionApplyOutcome.Busy
            }
            if (!valid()) {
                return@withOperation PlatformSessionApplyOutcome.LocalNewerOrConflict
            }
            if (!store.compareAndSet(ACCESS_PUBLICATION_KEY, null, operation)) {
                refreshPublicationState()
                return@withOperation if (publicationPending) {
                    PlatformSessionApplyOutcome.RepairRequired
                } else {
                    PlatformSessionApplyOutcome.LocalNewerOrConflict
                }
            }
            publicationPending = true
            val published = extensions.replaceCreativeComicSession {
                fun write() {
                    // The policy permit encloses the finite authority CAS; no native write follows its release.
                    if (cookiesReady() && extensions.sourceSessionTrust(source) == trust && current() &&
                        (target == null || System.currentTimeMillis() in 0L..<target.expiresAtMillis)
                    ) {
                        written = runBlocking(Dispatchers.IO) {
                            store.compareAndSet(CreativeComicBrowserStorage.RECORD_KEY, expected.token, target?.token)
                        }
                    }
                }
                val admitted = if (permit == null) {
                    write()
                    true
                } else {
                    permit.authorizeNativeWrite(::write)
                }
                admitted && written
            }
            if (!written) {
                if (!store.compareAndSet(ACCESS_PUBLICATION_KEY, operation, null)) {
                    return@withOperation PlatformSessionApplyOutcome.RepairRequired
                }
                publicationPending = false
                return@withOperation PlatformSessionApplyOutcome.LocalNewerOrConflict
            }
            if (!published) return@withOperation PlatformSessionApplyOutcome.RepairRequired
            val replacement = extensions.getSource(CreativeComicBrowserStorage.SOURCE_ID)
                ?: return@withOperation PlatformSessionApplyOutcome.RepairRequired
            val generation = extensions.sourceSessionTrust(replacement).registrationId.toLongOrNull()
                ?: return@withOperation PlatformSessionApplyOutcome.RepairRequired
            if (!store.compareAndSet(ACCESS_PUBLICATION_KEY, operation, null)) {
                return@withOperation PlatformSessionApplyOutcome.RepairRequired
            }
            publicationPending = false
            PlatformSessionApplyOutcome.Applied(operation, generation)
        } catch (cancelled: CancellationException) {
            refreshPublicationState()
            throw cancelled
        } catch (_: Exception) {
            refreshPublicationState()
            PlatformSessionApplyOutcome.RepairRequired
        } finally {
            if (!publicationPending) {
                if (written) gate.reopen() else gate.resumeUnchanged()
            }
        }
    }

    private suspend fun refreshPublicationState() = withContext(NonCancellable + Dispatchers.IO) {
        publicationPending = try {
            store.read(ACCESS_PUBLICATION_KEY) != null
        } catch (_: Exception) {
            true
        }
    }

    /** An interrupted CAS leaves either the old or new authoritative slot. Rebuild its consumer without rewriting it. */
    internal suspend fun recoverAccessPublication(): Boolean = withOperation {
        try {
            val pending = store.read(ACCESS_PUBLICATION_KEY)
            if (pending == null) {
                if (publicationPending) {
                    publicationPending = false
                    gate.reopen()
                }
                return@withOperation true
            }
            publicationPending = true
            val source = extensions.getSource(CreativeComicBrowserStorage.SOURCE_ID)
            if (!pending.matches(Regex("ccc-access-[0-9a-f-]{36}")) ||
                source == null || accessAuthority(source) == null ||
                !cookiesReady() || !gate.closeAndAwait() ||
                !extensions.replaceCreativeComicSession { cookiesReady() }
            ) {
                return@withOperation false
            }
            if (!store.compareAndSet(ACCESS_PUBLICATION_KEY, pending, null)) return@withOperation false
            publicationPending = false
            gate.reopen()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            publicationPending = true
            false
        }
    }

    internal suspend fun stageClear(operationId: String): Boolean =
        settlement.stage(operationId, store.read(CreativeComicBrowserStorage.RECORD_KEY), null)

    internal suspend fun finishReturn(operationId: String, committed: Boolean): Boolean {
        val owner = currentCoroutineContext()[OperationOwner]?.takeIf { it.runtime === this }
        return finish(operationId, committed, onPublished = if (owner == null) null else { before, after ->
            owner.publication = before to after
        })
    }

    internal suspend fun finishClear(
        operationId: String,
        committed: Boolean,
        clearNative: suspend () -> Boolean,
    ): Boolean = finish(operationId, committed) {
        settlement.canContinueClear(operationId) && clearNative()
    }

    private suspend fun finish(
        operationId: String,
        committed: Boolean,
        onPublished: ((String, String) -> Unit)? = null,
        beforeApplying: suspend () -> Boolean = { true },
    ): Boolean = settleOperation {
        if (!gate.closeAndAwait()) return@settleOperation false
        try {
            if (committed) {
                extensions.replaceCreativeComicSession(onPublished = onPublished) {
                    beforeApplying() && settlement.settle(operationId, committed = true)
                }
            } else {
                settlement.settle(operationId, committed = false)
            }
        } finally {
            // The durable Cookie status protects the profile until transaction finish.
            gate.reopen()
        }
    }

    private suspend fun settleOperation(action: suspend () -> Boolean): Boolean {
        if (currentCoroutineContext()[OperationOwner]?.runtime === this) return action()
        // A Cookie recovery owns its workflow first. Never wait here for an owner waiting on that workflow.
        if (!operationMutex.tryLock()) return false
        return try {
            withContext(OperationOwner(this)) { action() }
        } finally {
            operationMutex.unlock()
        }
    }

    internal companion object {
        const val ACCESS_PUBLICATION_KEY = "source-session.creativecomic.access-publication.v1"
        const val CLEAR_PARTICIPANT_ID = "creativecomic.clear.v1"
        val CLEAR_SCOPE = CookieScope(
            "source-browser-${CreativeComicBrowserStorage.SOURCE_ID}",
            setOf(CreativeComicBrowserStorage.BROWSER_ORIGIN.host),
        )
    }
}
