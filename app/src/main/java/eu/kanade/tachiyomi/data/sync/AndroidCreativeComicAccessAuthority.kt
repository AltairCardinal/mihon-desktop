package eu.kanade.tachiyomi.data.sync

import android.content.Context
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.network.LocalCookieChanges
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mihon.data.sync.session.CreativeComicAccessAuthority
import mihon.data.sync.session.CreativeComicAccessContract
import mihon.data.sync.session.CreativeComicAccessSnapshot
import mihon.data.sync.session.CreativeComicVerifiedAccess
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.PlatformSessionApplyPermit
import mihon.domain.sync.security.SyncSecureStore
import java.security.MessageDigest

/** The existing return slot is the only durable authority; a managed blank never falls back to WebStorage. */
internal class AndroidCreativeComicAccessAuthority private constructor(
    private val context: Context,
    private val source: HttpSource,
    private val extensions: ExtensionManager,
    private val store: SyncSecureStore,
    private val publication: () -> Boolean,
) : CreativeComicAccessAuthority {
    override val trust = extensions.sourceSessionTrust(source)

    override suspend fun snapshot(): CreativeComicAccessSnapshot? = withContext(Dispatchers.IO) {
        AndroidCreativeComicSessionOperations.mutex.withLock {
            if (!publication()) return@withLock null
            try {
                val raw = store.read(AndroidCreativeComicReturnStorage.KEY)
                if (raw != null) return@withLock snapshot(raw, AndroidCreativeComicReturnStorage.decode(raw))
                val exclusion = AndroidCookieSessions.reserveDefaultBrowserStorage(CreativeComicAccessContract.HOST)
                    ?: return@withLock null
                exclusion.use { fallbackSnapshot() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }

    private suspend fun fallbackSnapshot(): CreativeComicAccessSnapshot? {
        val read = AndroidCreativeComicSiteStorage.readAccessToken(context, publication)
        val token = when (read) {
            AndroidCreativeComicSiteStorage.ReadResult.Absent -> null
            is AndroidCreativeComicSiteStorage.ReadResult.Value -> read.value.takeIf { read.isCurrent() } ?: return null
            AndroidCreativeComicSiteStorage.ReadResult.Unavailable -> return null
        }
        // An already initialized original plugin may still own a different native account.
        val initialized = source.javaClass.getDeclaredField("g").getBoolean(source)
        if (initialized && source.javaClass.getDeclaredField("f").get(source) != token) return null
        return if (publication() &&
            store.read(AndroidCreativeComicReturnStorage.KEY) == null
        ) {
            snapshot(null, token)
        } else {
            null
        }
    }

    private fun snapshot(raw: String?, token: String?): CreativeComicAccessSnapshot {
        val digest = MessageDigest.getInstance("SHA-256").digest(
            (if (raw != null) "managed\u0000$raw" else "native\u0000${token ?: ""}").toByteArray(Charsets.UTF_8),
        )
        var generation = 0L
        for (byte in digest.take(8)) generation = (generation shl 8) or (byte.toLong() and 255)
        return CreativeComicAccessSnapshot(token, generation and Long.MAX_VALUE)
    }

    override suspend fun replace(
        expected: CreativeComicAccessSnapshot,
        target: CreativeComicVerifiedAccess?,
        permit: PlatformSessionApplyPermit?,
        current: () -> Boolean,
    ): PlatformSessionApplyOutcome = withContext(Dispatchers.IO) {
        if (target != null && permit == null) return@withContext PlatformSessionApplyOutcome.NeedsAdapter
        AndroidCreativeComicSessionOperations.mutex.withLock {
            if (!publication() || !current()) return@withLock PlatformSessionApplyOutcome.LocalNewerOrConflict
            val gate = CreativeComicAndroidClient.requestGate
            var raw: String? = null
            var readAttempted = false
            var readBefore = false
            var changed = false
            var exclusion: AutoCloseable? = null
            try {
                if (!gate.closeAndAwait()) return@withLock PlatformSessionApplyOutcome.Busy
                readAttempted = true
                raw = store.read(AndroidCreativeComicReturnStorage.KEY)
                readBefore = true
                val before = if (raw != null) {
                    snapshot(raw, AndroidCreativeComicReturnStorage.decode(raw))
                } else {
                    exclusion = AndroidCookieSessions.reserveDefaultBrowserStorage(CreativeComicAccessContract.HOST)
                        ?: return@withLock PlatformSessionApplyOutcome.Busy
                    fallbackSnapshot() ?: return@withLock PlatformSessionApplyOutcome.NeedsAdapter
                }
                if (before.generation != expected.generation || before.token != expected.token ||
                    !publication() || !current()
                ) {
                    return@withLock PlatformSessionApplyOutcome.LocalNewerOrConflict
                }
                val after = AndroidCreativeComicReturnStorage.encodeManaged(target)
                val committed = withContext(NonCancellable) {
                    extensions.replaceCreativeComicAfterReturn(
                        source,
                        target?.token,
                        canCommit = { publication() && current() },
                        persist = {
                            try {
                                store.compareAndSet(AndroidCreativeComicReturnStorage.KEY, raw, after).also {
                                    changed =
                                        it
                                }
                            } catch (error: Exception) {
                                when (store.read(AndroidCreativeComicReturnStorage.KEY)) {
                                    after -> true.also { changed = true }
                                    raw -> false
                                    else -> throw error
                                }
                            }
                        },
                        authorizeCommit = { submit ->
                            if (permit != null) {
                                permit.authorizeNativeWrite(submit)
                            } else {
                                if (!publication() || !current()) false else true.also { submit() }
                            }
                        },
                    )
                }
                if (committed) {
                    gate.reopen()
                    PlatformSessionApplyOutcome.Applied(
                        "ccc-local-replacement",
                        snapshot(after, target?.token).generation,
                    )
                } else {
                    PlatformSessionApplyOutcome.LocalNewerOrConflict
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                PlatformSessionApplyOutcome.RepairRequired
            } finally {
                exclusion?.close()
                runCatching {
                    // A timeout/cancellation before the first authority read cannot have changed material.
                    // Reopen only the same ready publication; an attempted uncertain read stays closed.
                    if (!readAttempted && publication() &&
                        AndroidCookieSessions.status == AndroidCookieSessionStatus.Ready &&
                        CreativeComicAndroidClient.clearAdmissionStatus ==
                        CreativeComicAndroidClient.ClearAdmissionStatus.Ready
                    ) {
                        gate.resumeUnchanged()
                    } else if (readBefore && !changed && publication()) {
                        if (store.read(AndroidCreativeComicReturnStorage.KEY) == raw) gate.resumeUnchanged()
                    }
                }
            }
        }
    }

    companion object {
        val localChanges = LocalCookieChanges()

        fun registration(
            context: Context,
            source: HttpSource,
            extensions: ExtensionManager,
            store: SyncSecureStore,
        ): AndroidCreativeComicAccessAuthority? {
            if (source.id != CreativeComicAccessContract.SOURCE_ID ||
                AndroidCookieSessions.status != AndroidCookieSessionStatus.Ready ||
                CreativeComicAndroidClient.clearAdmissionStatus != CreativeComicAndroidClient.ClearAdmissionStatus.Ready
            ) {
                return null
            }
            val publication = extensions.pinCreativeComicPublication(source) ?: return null
            return AndroidCreativeComicAccessAuthority(
                context.applicationContext,
                source,
                extensions,
                store,
                publication,
            )
        }
    }
}
