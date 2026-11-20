package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mihon.data.sync.session.CreativeComicAccountProof
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

class AndroidCreativeComicStorageContractInstrumentationTest {
    @Test
    fun pinnedCccReadsNativeWebStorageAndCachesTokenPerSourceInstance() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        val cacheDir = checkNotNull(context.externalCacheDir)
        val apk = File(cacheDir, "tachiyomi-zh.creativecomic-v1.6.4.apk")
        assertEquals(65_455L, apk.length())
        assertEquals(APK_SHA256, sha256(apk.readBytes()))
        @Suppress("DEPRECATION")
        val identity = checkNotNull(
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES),
        )
        assertEquals(PACKAGE, identity.packageName)
        assertEquals(VERSION, PackageInfoCompat.getLongVersionCode(identity))
        assertEquals(SIGNER, sha256(checkNotNull(identity.signingInfo).apkContentsSigners.single().toByteArray()))
        check(ExtensionLoader.getExtensionPackageInfoFromPkgName(context, PACKAGE) == null)

        val api = "https://api.creative-comic.tw/".toHttpUrl()
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val accountRequests = CopyOnWriteArrayList<RecordedRequest>()
        val tokenA = token("alpha", 7200)
        val tokenB = token("beta", 7200)
        val encodedKeys = mapOf(
            tokenA to encryptedPageKey(tokenA, "alpha-key"),
            tokenB to encryptedPageKey(tokenB, "beta-key"),
        )
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.target == "/member") {
                    accountRequests.add(request)
                    return when (request.headers["Authorization"]) {
                        "Bearer $tokenA" -> MockResponse(code = 200, body = """{"data":{"id":"account-a"}}""")
                        "Bearer $tokenB" -> MockResponse(code = 200, body = """{"data":{"id":"account-b"}}""")
                        else -> MockResponse(code = 401)
                    }
                }
                requests.add(request)
                return when (request.target.substringBefore('?')) {
                    "/book" -> MockResponse(code = 200, body = """{"data":{"total":0,"data":[]}}""")
                    "/book/chapter/image/fixture-page" -> {
                        val key = encodedKeys[request.headers["Authorization"]?.removePrefix("Bearer ")]
                        if (key == null) {
                            MockResponse(code = 401)
                        } else {
                            MockResponse(code = 200, body = """{"data":{"key":"$key"}}""")
                        }
                    }
                    else -> MockResponse(code = 404)
                }
            }
        }
        val prefs = Injekt.get<SourcePreferences>().trustedExtensions()
        val oldTrust = prefs.get()
        val trustWasSet = prefs.isSet()
        val sources = Injekt.get<SourceManager>()
        val extensions = Injekt.get<ExtensionManager>()
        fun installedExtension() = extensions.installedExtensionsFlow.value.singleOrNull { it.pkgName == PACKAGE }
        var installedByTest = false
        suspend fun install(): HttpSource {
            Injekt.get<TrustExtension>().trust(PACKAGE, VERSION, SIGNER)
            installedByTest = ExtensionLoader.installPrivateExtensionFile(context, apk)
            assertTrue(installedByTest)
            return withTimeoutOrNull(15_000) {
                var source = sources.get(SOURCE_ID) as? HttpSource
                while (source == null) {
                    delay(20)
                    source = sources.get(SOURCE_ID) as? HttpSource
                }
                assertEquals("keiyoushi.source.Generated", source.javaClass.name)
                assertEquals(ORIGIN, source.baseUrl.trimEnd('/') + "/")
                source
            } ?: error("CCC did not register its pinned source")
        }
        suspend fun uninstall(source: HttpSource) {
            val extension = checkNotNull(installedExtension())
            check(extension.sources.any { it === source })
            extensions.uninstallExtension(extension)
            check(
                withTimeoutOrNull(15_000) {
                    while (sources.get(SOURCE_ID) === source || installedExtension() != null) delay(20)
                    true
                } == true,
            ) { "CCC source remained registered after uninstall" }
            installedByTest = false
        }

        AndroidSignedSourceLoopback(cacheDir, network, setOf(api.host), dispatcher).use { loopback ->
            MockWebServer().use { webProxy ->
                webProxy.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val host = if (request.method == "CONNECT") {
                            request.target.substringBeforeLast(':')
                        } else {
                            request.url.host
                        }
                        Log.i("CccStorageContract", "WebView proxy rejected ${request.method} request for $host")
                        return MockResponse(code = 403)
                    }
                }
                webProxy.start(InetAddress.getByName("127.0.0.1"), 0)
                try {
                    setWebProxy(context, webProxy.port)
                    loopback.installRoutes()
                    val cookie = checkNotNull(Cookie.parse(api, "sid=fixture; Max-Age=3600; Secure; HttpOnly; Path=/"))
                    network.cookieJar.saveFromResponse(api, listOf(cookie))
                    seedToken(context, tokenA)
                    val original = install()
                    assertTrue(original.getPopularManga(1).mangas.isEmpty())
                    assertEquals("alpha-key", original.getImageUrl(Page(0, "fixture-page")).substringAfter('#'))
                    seedToken(context, tokenB)
                    original.getPopularManga(1)
                    assertEquals("alpha-key", original.getImageUrl(Page(0, "fixture-page")).substringAfter('#'))
                    assertEquals(List(4) { "Bearer $tokenA" }, requests.map { it.headers["Authorization"] })
                    uninstall(original)

                    val changed = install()
                    assertNotSame(original, changed)
                    changed.getPopularManga(1)
                    assertEquals("beta-key", changed.getImageUrl(Page(0, "fixture-page")).substringAfter('#'))
                    assertEquals(List(2) { "Bearer $tokenB" }, requests.takeLast(2).map { it.headers["Authorization"] })
                    assertEquals(List(6) { "sid=fixture" }, requests.map { it.headers["Cookie"] })
                    val proof = CreativeComicAccountProof()
                    val accounts = listOf(tokenA, tokenB).map { token ->
                        proof.verify(network.nonCloudflareClient, token) as CreativeComicAccountProof.Result.Verified
                    }
                    assertEquals(listOf("account-a", "account-b"), accounts.map { it.accountId })
                    assertEquals(
                        listOf(tokenA, tokenB).map {
                            "Bearer $it"
                        },
                        accountRequests.map { it.headers["Authorization"] },
                    )
                    assertEquals(listOf(null, null), accountRequests.map { it.headers["Cookie"] })
                    uninstall(changed)

                    val expiredToken = token("expired", -60)
                    seedToken(context, expiredToken)
                    assertEquals(
                        CreativeComicAccountProof.Result.Rejected,
                        proof.verify(network.nonCloudflareClient, expiredToken),
                    )
                    assertEquals(2, accountRequests.size)
                    val expired = install()
                    val failure = runCatching { expired.getPopularManga(1) }.exceptionOrNull()
                    assertEquals("token过期，请到WebView重新登录", failure?.message)
                    assertEquals(6, requests.size)
                    assertTrue(loopback.deniedRoutes.none { it.startsWith("socket:") || it == "dns:${api.host}" })
                } finally {
                    if (installedByTest) {
                        val extension = installedExtension()
                        if (extension != null) {
                            extensions.uninstallExtension(extension)
                        } else {
                            ExtensionLoader.uninstallPrivateExtension(context, PACKAGE)
                        }
                    }
                    if (trustWasSet) prefs.set(oldTrust) else prefs.delete()
                    setWebProxy(context, null)
                }
            }
        }
    }

    private suspend fun seedToken(context: Context, value: String) = withContext(Dispatchers.Main) {
        val view = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.blockNetworkLoads = true
        }
        try {
            withTimeout(10_000) {
                suspendCancellableCoroutine { done ->
                    view.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            if (url == ORIGIN && done.isActive) done.resume(Unit)
                        }
                    }
                    view.loadDataWithBaseURL(ORIGIN, "<p>Offline fixture</p>", "text/html", "UTF-8", null)
                }
                val result = suspendCancellableCoroutine { done ->
                    val token = JSONObject.quote(value)
                    view.evaluateJavascript(
                        "(()=>{localStorage.setItem('accessToken',$token);" +
                            "return localStorage.getItem('accessToken')===$token})()",
                    ) { if (done.isActive) done.resume(it) }
                }
                assertEquals("true", result)
            }
        } finally {
            view.destroy()
        }
    }

    private suspend fun setWebProxy(context: Context, port: Int?) = withTimeout(10_000) {
        check(WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE))
        suspendCancellableCoroutine { done ->
            val executor = ContextCompat.getMainExecutor(context)
            val complete = Runnable { if (done.isActive) done.resume(Unit) }
            val controller = ProxyController.getInstance()
            if (port == null) {
                controller.clearProxyOverride(executor, complete)
            } else {
                controller.setProxyOverride(
                    ProxyConfig.Builder().addProxyRule("http://127.0.0.1:$port").build(),
                    executor,
                    complete,
                )
            }
        }
    }

    private fun token(account: String, secondsFromNow: Long): String {
        val expiry = System.currentTimeMillis() / 1000 + secondsFromNow
        val claims = """{"sub":"$account","exp":$expiry}"""
        return "fixture.${Base64.getUrlEncoder().withoutPadding().encodeToString(claims.encodeToByteArray())}.synthetic"
    }

    private fun encryptedPageKey(token: String, value: String): String {
        val key = MessageDigest.getInstance("SHA-512").digest(token.encodeToByteArray()).copyOfRange(0, 32)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key.copyOfRange(15, 31)))
        return Base64.getEncoder().encodeToString(cipher.doFinal(value.encodeToByteArray()))
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.creativecomic"
        const val VERSION = 106004L
        const val SOURCE_ID = 8_346_821_279_138_091_413L
        const val APK_SHA256 = "5e37b7e20b846e561de47dc9e0aaefd49949b3a4aefb9e84d4d589e88ced636e"
        const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
        const val ORIGIN = "https://www.creative-comic.tw/"
    }
}
