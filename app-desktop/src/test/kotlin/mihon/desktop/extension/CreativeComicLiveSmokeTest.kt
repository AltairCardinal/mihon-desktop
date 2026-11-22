package mihon.desktop.extension

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import mihon.data.sync.session.CreativeComicAccountProof
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.reader.SourcePageFetcher
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.settings.PluginNetworkMode
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.sync.security.SyncSecureStore
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Isolated
@Tag("real-source-account")
@EnabledOnOs(OS.WINDOWS)
class CreativeComicLiveSmokeTest {
    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    fun `fixed signed CCC reads chapter 591 with an encrypted local return token`(@TempDir root: File) =
        runBlocking<Unit> {
            val token = System.getenv("MIHON_CCC_LIVE_ACCESS_TOKEN")
            val account = System.getenv("MIHON_CCC_LIVE_ACCOUNT")
            assumeTrue(token != null || account != null)
            check(!token.isNullOrBlank() && !account.isNullOrBlank()) { "Both dedicated CCC test inputs are required" }
            Sb07RealExtensionFixture.isolatePreferences()
            var phase = "anonymous-fixed-install"
            var anonymousPages = 0
            var anonymousImage: ImageObservation? = null
            try {
                withSignedProfile(root.resolve("anonymous"), null) { source, _ ->
                    phase = "anonymous-public-details"
                    checkPublicDetails(source)
                    phase = "anonymous-protected-chapter"
                    try {
                        val pages = source.getPageList(chapter())
                        anonymousPages = pages.size
                        anonymousImage = pages.firstOrNull()?.let { observeImage(source, it, "anonymous") }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        println("CCC_LIVE anonymousPluginFailureType=${error.javaClass.simpleName}")
                    }
                    source.client.newCall(
                        Request.Builder().url("https://api.creative-comic.tw/member")
                            .header("device", "web_desktop").header("Accept", "application/json").build(),
                    ).execute().use { response ->
                        check(response.code == 401) { "The blank profile did not reject the member request" }
                    }
                }
                phase = "authenticated-fixed-install"
                withSignedProfile(root.resolve("authenticated"), token) { source, helper ->
                    phase = "account-proof"
                    val verified = CreativeComicAccountProof().verify(helper.clientForSource(SOURCE_ID), token)
                        as? CreativeComicAccountProof.Result.Verified
                        ?: error("The dedicated CCC access token did not prove an account")
                    check(verified.accountId == account)
                    check(verified.expiresAtMillis > System.currentTimeMillis())
                    phase = "authenticated-public-details"
                    checkPublicDetails(source)
                    phase = "original-protected-pages"
                    val pages = source.getPageList(chapter())
                    check(pages.isNotEmpty())
                    phase = "original-image-bytes"
                    val authenticatedImage = observeImage(source, pages.first(), "authenticated")
                    check(authenticatedImage.digest != null)
                    val sameType = anonymousImage?.contentType == authenticatedImage.contentType
                    val sameBytes = anonymousImage?.digest?.let {
                        MessageDigest.isEqual(it, authenticatedImage.digest)
                    } == true
                    println(
                        "CCC_LIVE signedOriginal=true accountMatched=true " +
                            "anonymousPages=$anonymousPages authenticatedPages=${pages.size} " +
                            "anonymousImageReceived=${anonymousImage?.digest != null} " +
                            "sameImageType=$sameType sameImageBytes=$sameBytes " +
                            "imageReceived=true noCookies=true encryptedReturnSlot=true",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                println("CCC_LIVE failedPhase=$phase exceptionType=${error.javaClass.simpleName}")
                error.stackTrace.take(5).forEach {
                    println("CCC_LIVE failureFrame=${it.className}.${it.methodName}:${it.lineNumber}")
                }
                error("CCC original plugin online smoke failed during $phase; sensitive values suppressed")
            }
        }

    private suspend fun checkPublicDetails(source: HttpSource) {
        val update = source.getMangaUpdate(
            SManga.create().apply { url = "137" },
            emptyList(),
            fetchDetails = true,
            fetchChapters = true,
        )
        check(update.manga.title.isNotBlank())
        check(update.chapters.any { it.url == "591" })
    }

    private fun chapter() = SChapter.create().apply {
        url = "591"
        name = "Dedicated authorized fixture chapter"
    }

    private suspend fun observeImage(source: HttpSource, page: Page, label: String): ImageObservation {
        page.imageUrl = SourcePageFetcher(source, source.client).resolveImageUrl(page)
        return checkNotNull(resolveSourceImageResponse(source, page)).use { response ->
            val type = response.body.contentType()
            println("CCC_LIVE imagePhase=$label status=${response.code} imageType=${type?.type == "image"}")
            if (!response.isSuccessful || type?.type != "image") return@use ImageObservation(null, null)
            val bytes = response.peekBody(8_388_609L).bytes()
            check(bytes.isNotEmpty() && bytes.size <= 8_388_608) { "Original image exceeds the smoke bound" }
            ImageObservation(type.toString(), MessageDigest.getInstance("SHA-256").digest(bytes))
        }
    }

    private class ImageObservation(val contentType: String?, val digest: ByteArray?) {
        override fun toString() = "ImageObservation(<redacted>)"
    }

    private suspend fun withSignedProfile(
        directory: File,
        token: String?,
        action: suspend (HttpSource, DesktopNetworkHelper) -> Unit,
    ) {
        val originalInjekt = Injekt
        IsolatedDesktopPreferenceStore.create().use { preferences ->
            val routing = DesktopAppPreferences(preferences.store)
            routing.globalNetworkMode.set(GlobalNetworkMode.DIRECT)
            routing.pluginNetworkMode(PACKAGE).set(PluginNetworkMode.MANUAL)
            routing.pluginProxyUrl(PACKAGE).set("socks5://127.0.0.1:10808")
            val credentials = MemoryCredentials()
            val profile = initDesktopDIForTest(
                directory,
                preferences.store,
                credentialBackendFactory = { credentials },
                builtInSources = emptyList(),
            )
            try {
                val store = Injekt.get<SyncSecureStore>()
                check(store.read(CreativeComicBrowserStorage.RECORD_KEY) == null)
                if (token != null) check(store.compareAndSet(CreativeComicBrowserStorage.RECORD_KEY, null, token))
                val helper = Injekt.get<DesktopNetworkHelper>()
                val observation = observeOriginalApi(helper, token)
                val manager = Injekt.get<DesktopExtensionManager>()
                manager.awaitInitialized()
                MockWebServer().use { fixture ->
                    val archive = Sb07RealExtensionFixture.artifact("creativecomic")
                    fixture.enqueue(MockResponse.Builder().body(Buffer().write(archive.readBytes())).build())
                    fixture.start()
                    check(
                        manager.installExtension(artifact(fixture.url("/fixed-ccc.jar").toString())) is
                            ExtensionInstallState.Installed,
                    )
                    val source = manager.getSource(SOURCE_ID) as HttpSource
                    check(manager.sourceSessionTrust(source).trusted)
                    check(source.javaClass.name == CreativeComicBrowserStorage.PROVIDER_CLASS)
                    val client = helper.clientForSource(SOURCE_ID)
                    val proxy = client.proxy ?: client.proxySelector.select(URI(API_ORIGIN)).single()
                    check(proxy.type() == Proxy.Type.SOCKS && (proxy.address() as? InetSocketAddress)?.port == 10808)
                    check(source.client.cookieJar === client.cookieJar)
                    check(observation in source.client.networkInterceptors)
                    check(source.client.cookieJar.loadForRequest(API_ORIGIN.toHttpUrl()).isEmpty())
                    action(source, helper)
                    check(observation.seen.get() && observation.matches.get() && !observation.mismatch.get())
                    println(
                        "CCC_LIVE originalApiObserved=true authenticatedProfile=${token != null} " +
                            "tokenHeaderMatched=${token != null && observation.matches.get()} " +
                            "guestDeviceHeader=${token == null && observation.matches.get()}",
                    )
                    check(source.client.cookieJar.loadForRequest(API_ORIGIN.toHttpUrl()).isEmpty())
                }
            } finally {
                try {
                    val store = Injekt.get<SyncSecureStore>()
                    val current = store.read(CreativeComicBrowserStorage.RECORD_KEY)
                    if (current != null) {
                        check(store.compareAndSet(CreativeComicBrowserStorage.RECORD_KEY, current, null))
                    }
                } finally {
                    profile.closeAndJoin()
                    Injekt = originalInjekt
                    credentials.clear()
                }
            }
        }
    }

    /** Installs a read-only test observer before the original source constructs its managed client. */
    private fun observeOriginalApi(helper: DesktopNetworkHelper, token: String?): ApiObservation {
        val original = DesktopNetworkHelper::class.java.getDeclaredMethod("clientForPlugin", String::class.java)
            .apply { isAccessible = true }.invoke(helper, PACKAGE) as OkHttpClient
        val observation = ApiObservation(token)
        val observed = original.newBuilder().addNetworkInterceptor(observation).build()
        val field = DesktopNetworkHelper::class.java.getDeclaredField("pluginClients").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val clients = field.get(helper) as MutableMap<String, OkHttpClient>
        check(clients[PACKAGE] === original)
        clients[PACKAGE] = observed
        return observation
    }

    private class ApiObservation(private val token: String?) : Interceptor {
        val seen = AtomicBoolean()
        val matches = AtomicBoolean()
        val mismatch = AtomicBoolean()

        override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
            val request = chain.request()
            val path = request.url.encodedPath
            if (request.url.host == "api.creative-comic.tw" &&
                (
                    path in setOf("/book/137/info", "/book/137/chapter", "/book/chapter/591") ||
                        path.startsWith("/book/chapter/image/")
                    )
            ) {
                seen.set(true)
                val exact = if (token == null) {
                    request.header("Authorization") == null &&
                        request.header("device") == "web_desktop" && request.header("uuid") == "null"
                } else {
                    request.headers.values("Authorization") == listOf("Bearer $token") &&
                        request.header("device") == "web_desktop"
                }
                if (exact) matches.set(true) else mismatch.set(true)
            }
            return chain.proceed(request)
        }
    }

    private fun artifact(download: String) = ExtensionArtifact(
        name = "CCC",
        packageName = PACKAGE,
        versionCode = 106004L,
        versionName = "1.6.4",
        language = "zh",
        isNsfw = false,
        sources = listOf(ExtensionSourceDescriptor(SOURCE_ID, "zh", "CCC", "https://www.creative-comic.tw")),
        repository = RepositoryIdentity("https://fixture.invalid/repo", "CCC", CreativeComicBrowserStorage.SIGNER),
        downloadUrl = download,
        iconUrl = "",
        declaredSha256 = "076e6e8ad393ca675baa7b8a797e3dfcedb15e11db21fa3f20f87b889f2f1976",
    )

    private class MemoryCredentials : CredentialBackend {
        private val values = mutableMapOf<String, CharArray>()

        @Synchronized
        override fun save(account: String, secret: CharArray) {
            values.put(account, secret.copyOf())?.fill(' ')
        }

        @Synchronized
        override fun load(account: String) = values[account]?.copyOf()

        @Synchronized
        override fun delete(account: String) {
            values.remove(account)?.fill(' ')
        }

        @Synchronized
        fun clear() {
            values.values.forEach { it.fill(' ') }
            values.clear()
        }
    }

    private companion object {
        const val PACKAGE = CreativeComicBrowserStorage.PACKAGE
        const val SOURCE_ID = CreativeComicBrowserStorage.SOURCE_ID
        const val API_ORIGIN = "https://api.creative-comic.tw/"
    }
}
