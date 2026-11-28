package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.WString
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import eu.kanade.tachiyomi.network.DesktopCookieJar
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.AuthenticatedCookie
import tachiyomi.domain.source.service.AuthenticatedSession
import tachiyomi.domain.source.service.SourceLoginRequest
import tachiyomi.domain.source.service.SourceLoginSession
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

@Tag("native-window")
@Isolated
class WindowsSourceBrowserHttpsNativeTest {
    @Test
    fun `HTTPS form and cross host redirect restore a Secure parent domain session`(@TempDir root: File) = runBlocking {
        HttpsFixture().use { fixture ->
            val jar = DesktopCookieJar(File(root, "cookies.json"))
            val client = fixture.client(jar)
            val request = Request.Builder().url(fixture.apiUrl).build()
            fun status() = client.newCall(request).execute().use { it.code }
            assertEquals(401, status())
            val host = open(root)
            val api = testApi()
            try {
                assertEquals(
                    0,
                    api.sb_test_tls_policy(WString(fixture.origin), WString(fixture.apiOrigin), WString(fixture.pem)),
                )
                host.navigate("${fixture.origin}/login".toHttpUrl())
                withTimeout(20_000) {
                    while (fixture.authenticatedRequests.get() == 0) delay(25)
                }
                assertEquals(1, fixture.submissions.get())
                assertTrue(api.sb_test_tls_allowed() >= 1, "The fixture certificate must be explicitly authenticated")
                assertTrue(
                    fixture.hosts.containsAll(
                        setOf("sb01.localhost:${fixture.port}", "api.sb01.localhost:${fixture.port}"),
                    ),
                )
                val cookies = host.cookies()
                val session = cookies.single { it.name == "session" }
                assertEquals(".sb01.localhost", session.domain)
                assertTrue(session.secure && session.httpOnly && !session.hostOnly)
                assertEquals("/api", session.path)
                assertTrue(requireNotNull(session.expiresAt) > System.currentTimeMillis())
                val complete = AuthenticatedSession(
                    cookies.map {
                        AuthenticatedCookie(
                            it.name,
                            it.value,
                            it.domain,
                            it.hostOnly,
                            it.path,
                            it.expiresAt,
                            it.secure,
                            it.httpOnly,
                        )
                    },
                )
                // The local fixture owns this complete profile; this is not SB-02 reconciliation.
                val adapter = DesktopBrowserLoginAdapter(
                    DesktopBrowserOpener { _, ticket -> ticket.complete(complete) },
                    DesktopBrowserLoginCompletion(),
                )
                SourceLoginSession(adapter, DesktopAuthenticatedSessionCommitter(jar)).login(
                    SourceLoginRequest(fixture.apiUrl.toHttpUrl(), setOf("session"), 20_000),
                )
                assertEquals(200, status(), "The original HTTPS request must consume the actual native session")
                assertEquals(
                    401,
                    client.newCall(Request.Builder().url(fixture.plainUrl).build()).execute().use {
                        it.code
                    },
                )
            } finally {
                try {
                    assertEquals(0, api.sb_test_tls_remove())
                } finally {
                    host.close()
                }
            }
        }
    }

    @Test
    fun `cached certificate approval cannot send requests to another port`(@TempDir root: File) = runBlocking {
        HttpsFixture().use { fixture ->
            HttpsFixture().use { excluded ->
                val host = open(root)
                val api = testApi()
                try {
                    assertEquals(
                        0,
                        api.sb_test_tls_policy(
                            WString(fixture.origin),
                            WString(fixture.apiOrigin),
                            WString(fixture.pem),
                        ),
                    )
                    host.navigate("${fixture.origin}/login".toHttpUrl())
                    withTimeout(20_000) { while (fixture.authenticatedRequests.get() == 0) delay(25) }
                    host.navigate("${excluded.origin}/login".toHttpUrl())
                    withTimeout(10_000) { while (api.sb_test_tls_denied_requests() == 0) delay(25) }
                    host.state() // An STA barrier after the actual blocked request.
                    assertEquals(0, excluded.requests.get(), "A second port is not part of the test trust scope")
                } finally {
                    try {
                        assertEquals(0, api.sb_test_tls_remove())
                    } finally {
                        host.close()
                    }
                }
            }
        }
    }

    @Test
    fun `test trust rejects a different certificate and never sends an HTTP request`(
        @TempDir root: File,
    ) = runBlocking {
        HttpsFixture().use { fixture ->
            val host = open(root)
            val api = testApi()
            try {
                assertEquals(
                    0,
                    api.sb_test_tls_policy(
                        WString(fixture.origin),
                        WString(fixture.apiOrigin),
                        WString("different-certificate"),
                    ),
                )
                host.navigate("${fixture.origin}/login".toHttpUrl())
                withTimeout(15_000) { while (api.sb_test_tls_errors() == 0) delay(25) }
                assertEquals(0, host.state().navigations)
                assertEquals(0, api.sb_test_tls_allowed())
                assertEquals(0, fixture.requests.get())
                assertTrue(host.cookies().isEmpty())
            } finally {
                try {
                    assertEquals(0, api.sb_test_tls_remove())
                } finally {
                    host.close()
                }
            }
        }
    }

    @Test
    fun `production bridge contains no test trust or presentation exports`() {
        val production = NativeLibrary.getInstance(
            File(
                checkNotNull(System.getProperty("mihon.sourceBrowser.resources.dir")),
                "mihon-source-browser.dll",
            ).absolutePath,
        )
        assertThrows(UnsatisfiedLinkError::class.java) { production.getFunction("sb_test_tls_policy") }
        assertThrows(UnsatisfiedLinkError::class.java) { production.getFunction("sb_test_presentation_preview") }
    }

    private fun fixtures() = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")))

    private fun testApi(): TlsTestApi = Native.load(
        File(fixtures(), "browser/mihon-source-browser.dll").absolutePath,
        TlsTestApi::class.java,
    )

    private suspend fun open(root: File): WindowsSourceBrowserHost {
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.path,
            mapOf(
                "APPDATA" to root.path,
                "LOCALAPPDATA" to root.path,
            ),
        )
        return assertInstanceOf(
            WindowsSourceBrowserHost.OpenResult.Opened::class.java,
            WindowsSourceBrowserHost.open(paths, visible = false, resourceDirectory = File(fixtures(), "browser")),
        ).host
    }

    private inner class HttpsFixture : AutoCloseable {
        private val store = KeyStore.getInstance("PKCS12").apply {
            File(fixtures(), "tls-fixture.p12").inputStream().use { load(it, "local-test-fixture".toCharArray()) }
        }
        private val certificate = (store.getCertificate("fixture") as X509Certificate).also { it.checkValidity() }
        private val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(
                KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    setCertificateEntry("fixture", certificate)
                },
            )
        }.trustManagers.filterIsInstance<X509TrustManager>().single()
        private val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(store, "local-test-fixture".toCharArray())
        }.keyManagers
        private val https = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) })
        }
        private val plain = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = https.address.port
        val origin = "https://sb01.localhost:${https.address.port}"
        val apiOrigin = "https://api.sb01.localhost:${https.address.port}"
        val apiUrl = "$apiOrigin/api/protected"
        val plainUrl = "http://api.sb01.localhost:${plain.address.port}/api/protected"
        val requests = AtomicInteger()
        val hosts: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val submissions = AtomicInteger()
        val authenticatedRequests = AtomicInteger()
        val pem = "-----BEGIN CERTIFICATE-----\n" +
            Base64.getMimeEncoder(64, byteArrayOf(10)).encodeToString(certificate.encoded) +
            "\n-----END CERTIFICATE-----\n"

        init {
            https.createContext("/") { exchange ->
                requests.incrementAndGet()
                exchange.requestHeaders.getFirst("Host")?.let(hosts::add)
                when (exchange.requestURI.path) {
                    "/login" -> {
                        val body = "<form method='post' action='/session'><input name='fixture' value='local'></form>" +
                            "<script>document.forms[0].requestSubmit()</script>"
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    }
                    "/session" -> {
                        check(exchange.requestMethod == "POST")
                        check(exchange.requestBody.use { it.readAllBytes().decodeToString() } == "fixture=local")
                        submissions.incrementAndGet()
                        exchange.responseHeaders.add(
                            "Set-Cookie",
                            "session=local-tls-fixture; Domain=sb01.localhost; Path=/api; Secure; HttpOnly; Max-Age=3600; SameSite=Lax",
                        )
                        exchange.responseHeaders.add("Location", apiUrl)
                        exchange.sendResponseHeaders(302, -1)
                        exchange.close()
                    }
                    else -> {
                        val authenticated =
                            exchange.requestHeaders.getFirst("Cookie")?.contains("session=local-tls-fixture") == true
                        if (authenticated) authenticatedRequests.incrementAndGet()
                        exchange.sendResponseHeaders(if (authenticated) 200 else 401, -1)
                        exchange.close()
                    }
                }
            }
            plain.createContext("/") { exchange ->
                val leaked = exchange.requestHeaders.getFirst("Cookie")?.contains("session=local-tls-fixture") == true
                exchange.sendResponseHeaders(if (leaked) 200 else 401, -1)
                exchange.close()
            }
            https.start()
            plain.start()
        }

        fun client(jar: DesktopCookieJar): OkHttpClient = OkHttpClient.Builder()
            .sslSocketFactory(
                SSLContext.getInstance("TLS").apply {
                    init(null, arrayOf(trust), null)
                }.socketFactory,
                trust,
            )
            .dns(
                Dns { hostname ->
                    check(hostname == "sb01.localhost" || hostname == "api.sb01.localhost")
                    listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                },
            )
            .proxy(java.net.Proxy.NO_PROXY)
            .cookieJar(jar)
            .build()

        override fun close() {
            https.stop(0)
            plain.stop(0)
        }
    }
}

@Suppress("ktlint:standard:function-naming")
private interface TlsTestApi : Library {
    fun sb_test_tls_policy(origin1: WString, origin2: WString, pem: WString): Int
    fun sb_test_tls_errors(): Int
    fun sb_test_tls_allowed(): Int
    fun sb_test_tls_denied_requests(): Int
    fun sb_test_tls_remove(): Int
}
