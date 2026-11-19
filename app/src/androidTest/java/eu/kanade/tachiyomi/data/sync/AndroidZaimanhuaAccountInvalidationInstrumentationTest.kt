package eu.kanade.tachiyomi.data.sync

import android.content.Intent
import android.content.pm.PackageManager
import android.view.View
import android.widget.FrameLayout
import androidx.core.content.pm.PackageInfoCompat
import androidx.preference.EditTextPreference
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieChanges
import eu.kanade.tachiyomi.network.AndroidCookieObservation
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.sourcePreferences
import eu.kanade.tachiyomi.ui.browse.extension.details.SourcePreferencesFragment
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.system.ChildFirstPathClassLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.URLDecoder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class AndroidZaimanhuaAccountInvalidationInstrumentationTest {

    @Test
    fun pinnedZaimanhuaApkInvalidatesOldCaptureOnAccountChangeAndReauthenticates() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }

        val cacheDir = checkNotNull(context.externalCacheDir) { "External cache dir unavailable" }
        val apkFile = File(cacheDir, APK_NAME)
        val p12File = File(cacheDir, P12_NAME)
        check(apkFile.isFile) { "Missing pinned APK at ${apkFile.absolutePath}" }
        check(p12File.isFile) { "Missing loopback TLS fixture at ${p12File.absolutePath}" }
        assertEquals(APK_SIZE, apkFile.length())
        assertEquals(APK_SHA256, sha256(apkFile.readBytes()))
        assertEquals(P12_SHA256, sha256(p12File.readBytes()))

        val store = KeyStore.getInstance("PKCS12").apply {
            p12File.inputStream().use { load(it, P12_PASSWORD.toCharArray()) }
        }
        val certificate = (store.getCertificate("fixture") as X509Certificate).also { it.checkValidity() }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(store, P12_PASSWORD.toCharArray())
        }.keyManagers
        val trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(
                KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    setCertificateEntry("fixture", certificate)
                },
            )
        }.trustManagers.filterIsInstance<X509TrustManager>().single()
        val serverSsl = SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) }
        val clientSsl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }

        val allowedHosts = setOf("v4api.zaimanhua.com", "account-api.zaimanhua.com")
        val deniedRoutes = CopyOnWriteArrayList<String>()
        val loginCalls = AtomicInteger()
        val requestPaths = CopyOnWriteArrayList<String>()
        val chapterEnvelope = """{"errno":0,"errmsg":"","data":{}}"""
        val beforeCorruptPreferenceResponse = AtomicReference<(() -> Unit)?>(null)

        val sourcePrefs = Injekt.get<SourcePreferences>()
        val trustedPref = sourcePrefs.trustedExtensions()
        val originalTrust = trustedPref.get()
        val trustWasSet = trustedPref.isSet()
        val changedFields = mutableListOf<Pair<java.lang.reflect.Field, Any>>()

        val server = MockWebServer()
        server.useHttps(serverSsl.socketFactory)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.target.substringBefore('?')
                requestPaths.add(path)
                return when (path) {
                    "/v1/login/passwd" -> {
                        loginCalls.incrementAndGet()
                        val body = request.body?.utf8().orEmpty()
                        val fields = body.split('&').associate { field ->
                            val parts = field.split('=', limit = 2)
                            parts[0] to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
                        }
                        val token = when (fields["username"]) {
                            "fixture-account-a" -> "fixture-token-a"
                            "fixture-account-b" -> "fixture-token-b"
                            else -> null
                        }
                        if (request.method == "POST" && token != null &&
                            fields["passwd"] == "5f4dcc3b5aa765d61d8327deb882cf99"
                        ) {
                            MockResponse.Builder()
                                .code(200)
                                .body("""{"errno":0,"errmsg":"","data":{"user":{"token":"$token"}}}""")
                                .build()
                        } else {
                            MockResponse.Builder()
                                .code(200)
                                .body("""{"errno":1,"errmsg":"fixture rejected","data":{"user":null}}""")
                                .build()
                        }
                    }
                    "/app/v1/comic/chapter/fixture-public" -> MockResponse(code = 200, body = chapterEnvelope)
                    "/app/v1/comic/chapter/fixture-rejected" -> MockResponse(code = 401, body = chapterEnvelope)
                    "/app/v1/comic/chapter/fixture-corrupt-preference" -> {
                        checkNotNull(beforeCorruptPreferenceResponse.get()).invoke()
                        MockResponse(code = 200, body = chapterEnvelope)
                    }
                    "/app/v1/comic/chapter/fixture-a" -> MockResponse.Builder()
                        .code(if (request.headers["Authorization"] == "Bearer fixture-token-a") 200 else 401)
                        .body(chapterEnvelope)
                        .build()
                    "/app/v1/comic/chapter/fixture-b" -> MockResponse.Builder()
                        .code(if (request.headers["Authorization"] == "Bearer fixture-token-b") 200 else 401)
                        .body(chapterEnvelope)
                        .build()
                    else -> MockResponse.Builder().code(404).body("undeclared path").build()
                }
            }
        }
        server.start()

        var cookieWatch: eu.kanade.tachiyomi.network.AndroidCookieWatch? = null
        try {
            // Preserve production NetworkHelper interceptors; redirect only the final loopback socket/TLS.
            for (fieldName in listOf("client", "nonCloudflareClient", "cloudflareClient")) {
                val field = NetworkHelper::class.java.getDeclaredField(fieldName).apply { isAccessible = true }
                val original = field.get(network) as OkHttpClient
                val routed = original.newBuilder()
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        Dns { host ->
                            if (host !in allowedHosts) {
                                deniedRoutes.add("dns:$host")
                                error("Refusing undeclared host: $host")
                            }
                            listOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
                        },
                    )
                    .socketFactory(object : SocketFactory() {
                        override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
                            override fun connect(endpoint: SocketAddress, timeout: Int) {
                                val address = endpoint as InetSocketAddress
                                if (!address.address.isLoopbackAddress || address.port != 443) {
                                    deniedRoutes.add("socket:${address.hostString}:${address.port}")
                                    error("Refusing undeclared socket route")
                                }
                                super.connect(InetSocketAddress("127.0.0.1", server.port), timeout)
                            }
                        }
                        override fun createSocket(host: String, port: Int): Socket = error("Unsupported")
                        override fun createSocket(
                            host: String,
                            port: Int,
                            localHost: InetAddress,
                            localPort: Int,
                        ): Socket = error("Unsupported")
                        override fun createSocket(host: InetAddress, port: Int): Socket = error("Unsupported")
                        override fun createSocket(
                            address: InetAddress,
                            port: Int,
                            localAddress: InetAddress,
                            localPort: Int,
                        ): Socket = error("Unsupported")
                    })
                    .sslSocketFactory(clientSsl.socketFactory, trustManager)
                    .hostnameVerifier { host, session ->
                        host in allowedHosts &&
                            session.peerCertificates.firstOrNull()?.encoded?.contentEquals(certificate.encoded) == true
                    }
                    .build()
                changedFields.add(field to original)
                field.set(network, routed)
            }

            // Install pinned official APK through production ExtensionLoader + TrustExtension.
            ExtensionLoader.uninstallPrivateExtension(context, AndroidPluginAccountSessions.ZAIMANHUA_PACKAGE)
            @Suppress("DEPRECATION")
            val archiveInfo = checkNotNull(
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES,
                ),
            ) { "Failed to inspect pinned Zaimanhua APK archive" }
            assertEquals(AndroidPluginAccountSessions.ZAIMANHUA_PACKAGE, archiveInfo.packageName)
            val versionCode = PackageInfoCompat.getLongVersionCode(archiveInfo)
            assertEquals(APK_VERSION_CODE, versionCode)
            Injekt.get<TrustExtension>().trust(
                AndroidPluginAccountSessions.ZAIMANHUA_PACKAGE,
                versionCode,
                AndroidPluginAccountSessions.ZAIMANHUA_SIGNER_SHA256,
            )
            assertTrue(ExtensionLoader.installPrivateExtensionFile(context, apkFile))
            val extensionManager = Injekt.get<ExtensionManager>()
            val sourceManager = Injekt.get<SourceManager>()

            var loadedSource: ConfigurableSource? = null
            withTimeout(15_000) {
                while (loadedSource == null) {
                    val installed = extensionManager.installedExtensionsFlow.value
                        .firstOrNull { it.pkgName == AndroidPluginAccountSessions.ZAIMANHUA_PACKAGE }
                    val candidate = installed?.sources?.firstOrNull() as? ConfigurableSource
                    if (candidate != null && sourceManager.get(candidate.id) === candidate) {
                        loadedSource = candidate
                    } else {
                        delay(50)
                    }
                }
            }
            val source = checkNotNull(loadedSource)
            assertTrue(source.javaClass.classLoader is ChildFirstPathClassLoader)
            val httpSource = source as HttpSource

            val prefs = source.sourcePreferences()
            prefs.edit().clear()
                .putString("USERNAME", "fixture-account-a")
                .putString("PASSWORD", "password")
                .putString("TOKEN", "fixture-token-a")
                .commit()

            val pluginWatch = checkNotNull(AndroidPluginAccountSessions.currentWatch(source)) {
                "The installed and registered plugin did not receive its production account watch"
            }
            val cookieUrl = "https://v4api.zaimanhua.com/".toHttpUrl()
            cookieWatch = checkNotNull(
                AndroidCookieChanges.watch(
                    CookieScope("rs03d-zaimanhua-cookie", setOf(cookieUrl.host)),
                    CookieKey("auth", cookieUrl.host, "/"),
                    cookieUrl,
                ),
            )

            val publicCode = withContext(Dispatchers.IO) {
                httpSource.client.newCall(
                    Request.Builder()
                        .url("https://v4api.zaimanhua.com/app/v1/comic/chapter/fixture-public")
                        .header("Authorization", "Bearer fixture-token-a")
                        .build(),
                ).execute().use { it.code }
            }
            assertEquals(200, publicCode)
            assertEquals(
                AndroidPluginAccountObservation.Unauthenticated,
                AndroidPluginAccountSessions.collect(pluginWatch, AndroidPluginAccountSessions.begin(pluginWatch)),
            )
            assertEquals(0, loginCalls.get())
            assertTrue(prefs.edit().remove("TOKEN").commit())

            // 1. Account A logs in through the pinned client and requests a protected chapter.
            val captureA = AndroidPluginAccountSessions.begin(pluginWatch)
            val codeA = withContext(Dispatchers.IO) {
                httpSource.client.newCall(
                    Request.Builder()
                        .url("https://v4api.zaimanhua.com/app/v1/comic/chapter/fixture-a")
                        .build(),
                ).execute().use { it.code }
            }
            assertEquals(200, codeA)
            assertEquals(1, loginCalls.get())
            val authA = AndroidPluginAccountSessions.collect(pluginWatch, captureA)
                as AndroidPluginAccountObservation.Authenticated
            assertEquals(SourceSessionAccountIdentity.Known("fixture-account-a"), authA.account)
            assertEquals("fixture-token-a", authA.token)

            ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
                val containerId = AtomicInteger()
                val currentFragment = AtomicReference<SourcePreferencesFragment>()

                fun mountSettingsFragment(): SourcePreferencesFragment {
                    val ref = AtomicReference<SourcePreferencesFragment>()
                    scenario.onActivity { activity ->
                        if (containerId.get() == 0) {
                            val container = FrameLayout(activity).apply { id = View.generateViewId() }
                            activity.addContentView(
                                container,
                                FrameLayout.LayoutParams(
                                    FrameLayout.LayoutParams.MATCH_PARENT,
                                    FrameLayout.LayoutParams.MATCH_PARENT,
                                ),
                            )
                            containerId.set(container.id)
                        }
                        val fragment = SourcePreferencesFragment.getInstance(source.id)
                        activity.supportFragmentManager.beginTransaction()
                            .replace(containerId.get(), fragment)
                            .commitNow()
                        ref.set(fragment)
                    }
                    return checkNotNull(ref.get()).also { currentFragment.set(it) }
                }

                // 2. Mount real SourcePreferencesFragment; cancel edit & reopen preserve A.
                val firstFragment = mountSettingsFragment()
                scenario.onActivity {
                    val userPref = firstFragment.preferenceScreen.findPreference<EditTextPreference>("USERNAME")
                    val tokenPref = firstFragment.preferenceScreen.findPreference<EditTextPreference>("TOKEN")
                    assertNotNull(userPref)
                    assertNotNull(tokenPref)
                    assertEquals("fixture-account-a", userPref!!.text)
                    assertTrue(tokenPref!!.summary.toString().contains("已登录"))
                }
                assertTrue(
                    AndroidPluginAccountSessions.collect(pluginWatch, captureA)
                        is AndroidPluginAccountObservation.Authenticated,
                )
                assertEquals(1, loginCalls.get())

                // Re-enter settings reads original SharedPreferences node without invalidating A.
                val reopenedFragment = mountSettingsFragment()
                scenario.onActivity {
                    val userPref = reopenedFragment.preferenceScreen.findPreference<EditTextPreference>("USERNAME")!!
                    assertEquals("fixture-account-a", userPref.text)
                }
                assertTrue(
                    AndroidPluginAccountSessions.collect(pluginWatch, captureA)
                        is AndroidPluginAccountObservation.Authenticated,
                )

                // 3. Start old capture crossing account edit A -> B.
                val oldCapture = AndroidPluginAccountSessions.begin(pluginWatch)
                val oldCookieCapture = AndroidCookieChanges.begin(cookieWatch)
                scenario.onActivity {
                    val userPref = reopenedFragment.preferenceScreen.findPreference<EditTextPreference>("USERNAME")!!
                    assertTrue(userPref.callChangeListener("fixture-account-b"))
                    userPref.text = "fixture-account-b"
                }

                assertEquals("fixture-account-b", prefs.getString("USERNAME", null))
                assertEquals("", prefs.getString("TOKEN", null))
                assertEquals(
                    AndroidPluginAccountObservation.Stale,
                    AndroidPluginAccountSessions.collect(pluginWatch, oldCapture),
                )
                assertEquals(
                    AndroidCookieObservation.Stale,
                    AndroidCookieChanges.collect(cookieWatch, oldCookieCapture, network.cookieJar),
                )
                assertEquals(
                    AndroidPluginAccountObservation.Unauthenticated,
                    AndroidPluginAccountSessions.collect(
                        pluginWatch,
                        AndroidPluginAccountSessions.begin(pluginWatch),
                    ),
                )

                // 4. Failed login after edit keeps Unauthenticated and mints no new epoch.
                scenario.onActivity {
                    val passPref = reopenedFragment.preferenceScreen.findPreference<EditTextPreference>("PASSWORD")!!
                    assertTrue(passPref.callChangeListener("wrong-password"))
                    passPref.text = "wrong-password"
                }
                val failedCapture = AndroidPluginAccountSessions.begin(pluginWatch)
                val failedCode = withContext(Dispatchers.IO) {
                    httpSource.client.newCall(
                        Request.Builder()
                            .url("https://v4api.zaimanhua.com/app/v1/comic/chapter/fixture-b")
                            .build(),
                    ).execute().use { it.code }
                }
                assertEquals(401, failedCode)
                assertEquals(2, loginCalls.get())
                assertEquals("", prefs.getString("TOKEN", null))
                assertEquals(
                    AndroidPluginAccountObservation.Unauthenticated,
                    AndroidPluginAccountSessions.collect(pluginWatch, failedCapture),
                )

                // 5. Valid credentials for B re-login on real protected request and mint new epoch B.
                scenario.onActivity {
                    val userPref = reopenedFragment.preferenceScreen.findPreference<EditTextPreference>("USERNAME")!!
                    val passPref = reopenedFragment.preferenceScreen.findPreference<EditTextPreference>("PASSWORD")!!
                    assertTrue(userPref.callChangeListener("fixture-account-b"))
                    userPref.text = "fixture-account-b"
                    assertTrue(passPref.callChangeListener("password"))
                    passPref.text = "password"
                }
                val captureB = AndroidPluginAccountSessions.begin(pluginWatch)
                val codeB = withContext(Dispatchers.IO) {
                    httpSource.client.newCall(
                        Request.Builder()
                            .url("https://v4api.zaimanhua.com/app/v1/comic/chapter/fixture-b")
                            .build(),
                    ).execute().use { it.code }
                }
                assertEquals(200, codeB)
                assertEquals(3, loginCalls.get())
                assertEquals("fixture-token-b", prefs.getString("TOKEN", null))

                val authB = AndroidPluginAccountSessions.collect(pluginWatch, captureB)
                    as AndroidPluginAccountObservation.Authenticated
                assertNotEquals(authA.loginEpoch, authB.loginEpoch)
                assertEquals(SourceSessionAccountIdentity.Known("fixture-account-b"), authB.account)
                assertEquals("fixture-token-b", authB.token)
                assertEquals(setOf("${AndroidPluginAccountSessions.ZAIMANHUA_PACKAGE}:TOKEN"), authB.portability.ids)

                // 6. Re-enter settings reads updated original node for B.
                val finalFragment = mountSettingsFragment()
                scenario.onActivity {
                    val userPref = finalFragment.preferenceScreen.findPreference<EditTextPreference>("USERNAME")!!
                    val tokenPref = finalFragment.preferenceScreen.findPreference<EditTextPreference>("TOKEN")!!
                    assertEquals("fixture-account-b", userPref.text)
                    assertTrue(tokenPref.summary.toString().contains("已登录"))
                }
                beforeCorruptPreferenceResponse.set { check(prefs.edit().putBoolean("TOKEN", true).commit()) }
                val codeWithBrokenPreference = try {
                    withContext(Dispatchers.IO) {
                        network.client.newCall(
                            Request.Builder()
                                .url("https://v4api.zaimanhua.com/app/v1/comic/chapter/fixture-corrupt-preference")
                                .header("Authorization", "Bearer fixture-token-b")
                                .build(),
                        ).execute().use { it.code }
                    }
                } catch (_: java.io.IOException) {
                    -1
                } finally {
                    assertTrue(prefs.edit().putString("TOKEN", "fixture-token-b").commit())
                }
                val owner = extensionManager.installedExtensionsFlow.value.single {
                    it.sources.any { candidate -> candidate === source }
                }
                val installedApk = File(checkNotNull(owner.sourceSessionArtifactPath))
                val installedTimestamp = installedApk.lastModified()
                assertTrue(installedApk.setLastModified(installedTimestamp - 120_000L))
                val afterArtifactChanged = try {
                    assertTrue(sourceManager.get(source.id) === source)
                    AndroidPluginAccountSessions.collect(pluginWatch, captureB)
                } finally {
                    assertTrue(installedApk.setLastModified(installedTimestamp))
                }
                val rejected = withContext(Dispatchers.IO) {
                    network.client.newCall(
                        Request.Builder()
                            .url("https://v4api.zaimanhua.com/app/v1/comic/chapter/fixture-rejected")
                            .header("Authorization", "Bearer fixture-token-b")
                            .build(),
                    ).execute().use { it.code }
                }
                val afterRejection = AndroidPluginAccountSessions.collect(
                    pluginWatch,
                    AndroidPluginAccountSessions.begin(pluginWatch),
                )
                assertEquals(
                    listOf(
                        200,
                        401,
                        AndroidPluginAccountObservation.Stale,
                        AndroidPluginAccountObservation.Unauthenticated,
                    ),
                    listOf(codeWithBrokenPreference, rejected, afterArtifactChanged, afterRejection),
                )
                assertTrue(
                    "Unexpected socket escape or undeclared Zaimanhua host: $deniedRoutes",
                    deniedRoutes.none { it.startsWith("socket:") || "zaimanhua" in it.lowercase() },
                )
                assertEquals(
                    listOf(
                        "/app/v1/comic/chapter/fixture-public",
                        "/v1/login/passwd",
                        "/app/v1/comic/chapter/fixture-a",
                        "/v1/login/passwd",
                        "/app/v1/comic/chapter/fixture-b",
                        "/v1/login/passwd",
                        "/app/v1/comic/chapter/fixture-b",
                        "/app/v1/comic/chapter/fixture-corrupt-preference",
                        "/app/v1/comic/chapter/fixture-rejected",
                    ),
                    requestPaths.toList(),
                )
            }
            prefs.edit().clear().commit()
            val installedExtension = extensionManager.installedExtensionsFlow.value.single {
                it.sources.any { candidate -> candidate === source }
            }
            extensionManager.uninstallExtension(installedExtension)
            withTimeout(10_000) {
                while (sourceManager.get(source.id) === source) delay(25)
            }
            assertNull(AndroidPluginAccountSessions.currentWatch(source))
        } finally {
            cookieWatch?.let(AndroidCookieChanges::close)
            ExtensionLoader.uninstallPrivateExtension(context, AndroidPluginAccountSessions.ZAIMANHUA_PACKAGE)
            if (trustWasSet) trustedPref.set(originalTrust) else trustedPref.delete()
            changedFields.forEach { (field, original) -> field.set(network, original) }
            server.close()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val APK_NAME = "tachiyomi-zh.zaimanhua-v1.6.2.apk"
        const val APK_SIZE = 63311L
        const val APK_SHA256 = "dacd9547f06cc2f93669c8a3615ab918f422ed5b1329dbbecad480dde4e0a9b3"
        const val APK_VERSION_CODE = 106002L
        const val P12_NAME = "sb07-loopback-fixture.p12"
        const val P12_SHA256 = "740fd25d716dabb72e72082879367f41e20c9541dd6457af16970a6ff36fbff4"
        const val P12_PASSWORD = "sb07-public-test-fixture"
    }
}
