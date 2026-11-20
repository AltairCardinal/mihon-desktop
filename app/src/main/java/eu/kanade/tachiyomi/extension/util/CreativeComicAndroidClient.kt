package eu.kanade.tachiyomi.extension.util

import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.network.SourceSessionRequestGate
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.DataInputStream
import java.io.File
import java.lang.reflect.Modifier
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** The pinned Android CCC APK bypasses HttpSource's default client by constructing its own lazy client. */
internal object CreativeComicAndroidClient {
    internal enum class ClearAdmissionStatus { AwaitingRead, Reading, Ready, Recording, Pending, Unavailable }

    private const val WEB_HOST = "www.creative-comic.tw"
    private const val CLEAR_PENDING_KEY = "source-session.android.ccc-clear.v1"
    private const val SITE_STORAGE_WORK = "site-storage:"
    private const val SITE_STORAGE_DONE = "site-storage-cleared:"
    private const val CONFIRMED = "confirmed:"
    private const val MAX_PATH_LENGTH = 512
    private val ROOT_URL = "https://$WEB_HOST/".toHttpUrl()
    private val clearStartup = AtomicReference(ClearAdmissionStatus.AwaitingRead)

    internal val clearAdmissionStatus: ClearAdmissionStatus get() = clearStartup.get()

    internal val requestGate = SourceSessionRequestGate { clearAdmissionStatus != ClearAdmissionStatus.Ready }

    internal fun allowsBrowserUrl(url: HttpUrl?): Boolean =
        clearAdmissionStatus == ClearAdmissionStatus.Ready || !isSiteUrl(url)

    internal fun isSiteUrl(url: HttpUrl?): Boolean =
        url != null && url.scheme == "https" && url.host == WEB_HOST && url.port == 443

    internal suspend fun recordConfirmedClear(store: SyncSecureStore, page: HttpUrl): Boolean {
        if (!isSiteUrl(page) || page.encodedPath.length > MAX_PATH_LENGTH ||
            page.username.isNotEmpty() || page.password.isNotEmpty() ||
            !clearStartup.compareAndSet(ClearAdmissionStatus.Ready, ClearAdmissionStatus.Recording)
        ) {
            return false
        }
        // A screen leaving after confirmation must not abandon the in-memory result of the durable write.
        return withContext(NonCancellable) {
            try {
                val recorded = store.compareAndSet(
                    CLEAR_PENDING_KEY,
                    null,
                    "$CONFIRMED${UUID.randomUUID()}:${page.encodedPath}",
                )
                clearStartup.set(ClearAdmissionStatus.Pending)
                recorded
            } catch (_: Exception) {
                clearStartup.set(ClearAdmissionStatus.Unavailable)
                false
            }
        }
    }

    /** Called under native startup exclusion after generic Cookie recovery and before the first public access. */
    internal suspend fun initializeClearAdmission(
        store: SyncSecureStore,
        completeConfirmedClear: suspend (ConfirmedClear) -> Unit,
        clearSiteStorage: suspend () -> Boolean,
    ) {
        if (!clearStartup.compareAndSet(ClearAdmissionStatus.AwaitingRead, ClearAdmissionStatus.Reading)) return
        val next = try {
            val pending = store.read(CLEAR_PENDING_KEY)
            currentCoroutineContext().ensureActive()
            if (pending == null) {
                ClearAdmissionStatus.Ready
            } else {
                finishPendingClear(store, pending, completeConfirmedClear, clearSiteStorage)
            }
        } catch (cancelled: CancellationException) {
            clearStartup.compareAndSet(ClearAdmissionStatus.Reading, ClearAdmissionStatus.Unavailable)
            throw cancelled
        } catch (_: Exception) {
            ClearAdmissionStatus.Unavailable
        }
        clearStartup.compareAndSet(ClearAdmissionStatus.Reading, next)
    }

    private suspend fun finishPendingClear(
        store: SyncSecureStore,
        pending: String,
        completeConfirmedClear: suspend (ConfirmedClear) -> Unit,
        clearSiteStorage: suspend () -> Boolean,
    ): ClearAdmissionStatus {
        val page = confirmedPage(pending)
        if (page != null) {
            completeConfirmedClear(ConfirmedClear(page, store, pending))
            return ClearAdmissionStatus.Pending
        }
        val operation = siteStorageOperation(pending)
        if (operation != null && clearSiteStorage()) {
            val verified = "$SITE_STORAGE_DONE$operation"
            if (pending != verified) store.compareAndSet(CLEAR_PENDING_KEY, pending, verified)
        }
        return ClearAdmissionStatus.Pending
    }

    internal class ConfirmedClear internal constructor(
        val page: HttpUrl,
        private val store: SyncSecureStore,
        private val record: String,
    ) {
        suspend fun finish(authorizeRelease: (() -> Unit) -> Boolean): Unit = withContext(NonCancellable) {
            if (!authorizeRelease {} || !store.compareAndSet(CLEAR_PENDING_KEY, record, null)) return@withContext
            if (!authorizeRelease {
                    clearStartup.compareAndSet(ClearAdmissionStatus.Reading, ClearAdmissionStatus.Ready)
                }
            ) {
                // Both native stores are already verified. An installation change during the disk write
                // keeps this process closed and restores the intent for its next cold start.
                store.compareAndSet(CLEAR_PENDING_KEY, null, record)
            }
        }
    }

    private fun confirmedPage(record: String): HttpUrl? {
        if (!record.startsWith(CONFIRMED) || record.length > CONFIRMED.length + 37 + MAX_PATH_LENGTH) return null
        val body = record.removePrefix(CONFIRMED)
        if (canonicalUuid(body.substringBefore(':')) == null) return null
        val path = body.substringAfter(':', "")
        if (!path.startsWith('/')) return null
        return ROOT_URL.newBuilder().encodedPath(path).build().takeIf { it.encodedPath == path }
    }

    private fun siteStorageOperation(record: String): UUID? {
        // WebView has no localStorage fsync. A cold restart must recheck even a previously verified deletion.
        val prefix = when {
            record.startsWith(SITE_STORAGE_WORK) -> SITE_STORAGE_WORK
            record.startsWith(SITE_STORAGE_DONE) -> SITE_STORAGE_DONE
            else -> return null
        }
        if (record.length != prefix.length + 36) return null
        return canonicalUuid(record.removePrefix(prefix))
    }

    private fun canonicalUuid(raw: String): UUID? =
        try {
            UUID.fromString(raw).takeIf { it.toString() == raw }
        } catch (_: IllegalArgumentException) {
            null
        }

    internal const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.creativecomic"
    private const val VERSION = 106004L
    private const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
    private const val APK_SIZE = 65_455
    private const val APK_SHA256 = "5e37b7e20b846e561de47dc9e0aaefd49949b3a4aefb9e84d4d589e88ced636e"
    internal const val SOURCE_ID = 8_346_821_279_138_091_413L

    internal fun matchesPinnedExtension(extension: Extension.Installed): Boolean =
        extension.pkgName == PACKAGE && extension.versionCode == VERSION &&
            extension.authenticatedSignerSha256 == SIGNER && extension.sources.singleOrNull()?.id == SOURCE_ID &&
            extension.sourceSessionArtifactPath?.let { exactArchive(File(it)) } == true

    private fun exactArchive(archive: File): Boolean {
        if (archive.length() != APK_SIZE.toLong()) return false
        val bytes = ByteArray(APK_SIZE)
        DataInputStream(archive.inputStream()).use { input ->
            input.readFully(bytes)
            check(input.read() == -1) { "CCC archive changed during loading" }
        }
        return Hash.sha256(bytes) == APK_SHA256
    }

    fun bindIfPinned(
        packageName: String,
        version: Long,
        signer: String?,
        archive: File,
        loader: ClassLoader,
        sources: List<Source>,
    ) {
        if (packageName != PACKAGE || version != VERSION || signer != SIGNER || !exactArchive(archive)) return

        val source = sources.singleOrNull() as? HttpSource ?: error("Pinned CCC source is missing")
        val type = source.javaClass
        check(type.name == "keiyoushi.source.Generated" && type.classLoader === loader && source.id == SOURCE_ID)
        // This field belongs to this exact DEX. Bind before publishing the instance or evaluating its client.
        val field = type.getDeclaredField("a")
        check(
            field.type == Lazy::class.java && Modifier.isPublic(field.modifiers) &&
                Modifier.isFinal(field.modifiers) && !Modifier.isStatic(field.modifiers),
        )
        field.isAccessible = true
        val original = field.get(source) as Lazy<*>
        check(!original.isInitialized())
        val admission = requestGate.interceptor {
            try {
                val trust = Injekt.get<ExtensionManager>().sourceSessionTrust(source)
                trust.trusted && trust.identity.ownerPackage == PACKAGE && trust.identity.signerSha256 == SIGNER
            } catch (_: Exception) {
                false
            }
        }
        val guarded = lazy {
            (original.value as OkHttpClient).newBuilder()
                .apply { interceptors().add(0, admission) }
                .build()
        }
        field.set(source, guarded)
        check(field.get(source) === guarded) { "Pinned CCC client binding failed" }
        val (managed, token) = eu.kanade.tachiyomi.data.sync.AndroidCreativeComicReturnStorage.read()
        if (managed) bindReturnedToken(source, token)
    }

    /** The fixed DEX caches the native token in f/g before its existing expiry and image-key algorithms. */
    internal fun bindReturnedToken(source: Source, token: String?) {
        check(source.javaClass.name == "keiyoushi.source.Generated" && source.id == SOURCE_ID)
        val value = source.javaClass.getDeclaredField("f")
        val initialized = source.javaClass.getDeclaredField("g")
        check(value.type == String::class.java && initialized.type == Boolean::class.javaPrimitiveType)
        check(
            Modifier.isPublic(value.modifiers) && !Modifier.isFinal(value.modifiers) &&
                Modifier.isPublic(initialized.modifiers) && !Modifier.isFinal(initialized.modifiers),
        )
        value.set(source, token)
        initialized.setBoolean(source, true)
        check(value.get(source) == token && initialized.getBoolean(source))
    }
}
