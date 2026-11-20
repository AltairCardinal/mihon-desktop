package eu.kanade.tachiyomi.extension.util

import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.network.SourceSessionRequestGate
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.HttpUrl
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
    internal enum class ClearAdmissionStatus { AwaitingRead, Reading, Ready, Pending, Unavailable }

    private const val WEB_HOST = "www.creative-comic.tw"
    private const val CLEAR_PENDING_KEY = "source-session.android.ccc-clear.v1"
    private const val SITE_STORAGE_WORK = "site-storage:"
    private const val SITE_STORAGE_DONE = "site-storage-cleared:"
    private val clearStartup = AtomicReference(ClearAdmissionStatus.AwaitingRead)

    internal val clearAdmissionStatus: ClearAdmissionStatus get() = clearStartup.get()

    internal val requestGate = SourceSessionRequestGate { clearAdmissionStatus != ClearAdmissionStatus.Ready }

    internal fun allowsBrowserUrl(url: HttpUrl?): Boolean =
        clearAdmissionStatus == ClearAdmissionStatus.Ready || url == null ||
            url.scheme != "https" || url.host != WEB_HOST || url.port != 443

    /** Called under native startup exclusion after generic Cookie recovery and before the first public access. */
    internal suspend fun initializeClearAdmission(store: SyncSecureStore, clearSiteStorage: suspend () -> Boolean) {
        if (!clearStartup.compareAndSet(ClearAdmissionStatus.AwaitingRead, ClearAdmissionStatus.Reading)) return
        val next = try {
            val pending = store.read(CLEAR_PENDING_KEY)
            currentCoroutineContext().ensureActive()
            if (pending == null) {
                ClearAdmissionStatus.Ready
            } else {
                val operation = siteStorageOperation(pending)
                if (operation != null && clearSiteStorage()) {
                    val verified = "$SITE_STORAGE_DONE$operation"
                    if (pending != verified) store.compareAndSet(CLEAR_PENDING_KEY, pending, verified)
                }
                ClearAdmissionStatus.Pending
            }
        } catch (cancelled: CancellationException) {
            clearStartup.compareAndSet(ClearAdmissionStatus.Reading, ClearAdmissionStatus.Unavailable)
            throw cancelled
        } catch (_: Exception) {
            ClearAdmissionStatus.Unavailable
        }
        clearStartup.compareAndSet(ClearAdmissionStatus.Reading, next)
    }

    private fun siteStorageOperation(record: String): UUID? {
        // WebView has no localStorage fsync. A cold restart must recheck even a previously verified deletion.
        val prefix = when {
            record.startsWith(SITE_STORAGE_WORK) -> SITE_STORAGE_WORK
            record.startsWith(SITE_STORAGE_DONE) -> SITE_STORAGE_DONE
            else -> return null
        }
        if (record.length != prefix.length + 36) return null
        val raw = record.removePrefix(prefix)
        return try {
            UUID.fromString(raw).takeIf { it.toString() == raw }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.creativecomic"
    private const val VERSION = 106004L
    private const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
    private const val APK_SIZE = 65_455
    private const val APK_SHA256 = "5e37b7e20b846e561de47dc9e0aaefd49949b3a4aefb9e84d4d589e88ced636e"
    private const val SOURCE_ID = 8_346_821_279_138_091_413L

    fun bindIfPinned(
        packageName: String,
        version: Long,
        signer: String?,
        archive: File,
        loader: ClassLoader,
        sources: List<Source>,
    ) {
        if (packageName != PACKAGE || version != VERSION || signer != SIGNER || archive.length() != APK_SIZE.toLong()) {
            return
        }
        val bytes = ByteArray(APK_SIZE)
        DataInputStream(archive.inputStream()).use { input ->
            input.readFully(bytes)
            check(input.read() == -1) { "CCC archive changed during loading" }
        }
        if (Hash.sha256(bytes) != APK_SHA256) return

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
    }
}
