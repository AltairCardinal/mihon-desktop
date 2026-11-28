package eu.kanade.tachiyomi.network

import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Real system WebView and the application's actual managed HTTP client; no mirrored CookieJar. */
class AndroidSessionCookieInstrumentationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun nativeAttributesAndUrlCoverageArePreserved() {
        val jar = Injekt.get<NetworkHelper>().cookieJar
        val url = "https://sub.rs03.example/account/".toHttpUrl()
        val expiresAt = (System.currentTimeMillis() / 1000 + 86_400) * 1000
        val expiry = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }.format(Date(expiresAt))
        setCookie(url.toString(), "rs03_host=fixed; Path=/account/; HttpOnly; Secure; SameSite=Lax; Expires=$expiry")
        setCookie(url.toString(), "rs03_domain=fixed; Domain=.rs03.example; Path=/; SameSite=Strict")
        try {
            val result = jar.exportSession(CookieScope("rs03", setOf(url.host)), setOf(url))
            assertTrue("System attribute export must be available", result is AndroidCookieExportResult.Exported)
            val snapshot = (result as AndroidCookieExportResult.Exported).snapshot
            assertEquals(CookieCoverage.Urls(setOf(url)), snapshot.coverage)
            val host = snapshot.cookies.single { it.name == "rs03_host" }
            assertTrue(host.hostOnly)
            assertEquals(url.host, host.canonicalDomain)
            assertEquals("/account/", host.path)
            assertTrue(host.httpOnly && host.secure)
            assertEquals(SessionCookieSameSite.LAX, host.sameSite)
            assertEquals(expiresAt, host.expiresAt)
            assertEquals(CookiePartitionKnowledge.UNPARTITIONED, host.partitionKnowledge)
            val domain = snapshot.cookies.single { it.name == "rs03_domain" }
            assertFalse(domain.hostOnly)
            assertEquals("rs03.example", domain.canonicalDomain)
            assertEquals(null, domain.expiresAt)
        } finally {
            setCookie(url.toString(), "rs03_host=; Path=/account/; Max-Age=0; Secure")
            setCookie(url.toString(), "rs03_domain=; Domain=.rs03.example; Path=/; Max-Age=0")
        }
    }

    @Test
    fun partitionedGroupAndUnsafeOrOversizedUrlDeclarationsAreRejected() {
        val jar = Injekt.get<NetworkHelper>().cookieJar
        val url = "https://partition.rs03.example/".toHttpUrl()
        val scope = CookieScope("partition", setOf(url.host))
        setCookie(url.toString(), "rs03_plain=fixed; Secure; Path=/")
        try {
            assertTrue(jar.exportSession(scope, setOf(url)) is AndroidCookieExportResult.Exported)
            assertEquals(
                AndroidCookieExportResult.NeedsAdapter,
                jar.exportSession(scope, setOf("$url?secret=fixed".toHttpUrl())),
            )
            val oversized = (0..64).mapTo(linkedSetOf()) { url.newBuilder().encodedPath("/$it").build() }
            assertEquals(AndroidCookieExportResult.NeedsAdapter, jar.exportSession(scope, oversized))
            setCookie(url.toString(), "rs03_partition=fixed; Secure; HttpOnly; SameSite=None; Partitioned; Path=/")
            assertTrue(CookieManager.getInstance().getCookie(url.toString()).contains("rs03_partition="))
            assertEquals(AndroidCookieExportResult.NeedsAdapter, jar.exportSession(scope, setOf(url)))
        } finally {
            setCookie(url.toString(), "rs03_plain=; Secure; Path=/; Max-Age=0")
            setCookie(url.toString(), "rs03_partition=; Secure; SameSite=None; Partitioned; Path=/; Max-Age=0")
        }
    }

    @Test
    fun realFormLoginImmediatelyAuthorizesManagedHttpAndObservedUrlExport() {
        val network = Injekt.get<NetworkHelper>()
        ServerSocket(0).use { server ->
            val base = "http://127.0.0.1:${server.localPort}"
            setCookie(base, "rs03_form=; Path=/; Max-Age=0")
            setCookie(base, "rs03_http=; Path=/private/; Max-Age=0")
            server.soTimeout = 1000
            val completed = CountDownLatch(1)
            val worker = thread(name = "rs03-loopback", isDaemon = true) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
                while (!server.isClosed && System.nanoTime() < deadline) {
                    val connection = try {
                        server.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: SocketException) {
                        break
                    }
                    connection.use { socket ->
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader()
                        val request = reader.readLine()
                        val headers = generateSequence { reader.readLine().takeUnless { it.isEmpty() } }.toList()
                        val login = request.startsWith("POST /login")
                        val authorized = headers.any {
                            it.startsWith("Cookie:", true) && it.contains("rs03_form=fixed")
                        }
                        val body = if (request.startsWith("GET /form")) {
                            "<form method='post' action='/login'><button>Establish test session</button></form>"
                        } else if (login) {
                            "signed in"
                        } else if (authorized) {
                            "authorized"
                        } else {
                            "unauthorized"
                        }
                        val status = if (request.startsWith("GET /protected") &&
                            !authorized
                        ) {
                            "401 Unauthorized"
                        } else {
                            "200 OK"
                        }
                        val cookie = when {
                            login -> "Set-Cookie: rs03_form=fixed; Path=/; HttpOnly; SameSite=Lax\r\n"
                            request.startsWith("GET /protected") ->
                                "Set-Cookie: rs03_http=fixed; Path=/private/; " + "HttpOnly; SameSite=Strict\r\n"
                            else -> ""
                        }
                        val responseHeaders = "HTTP/1.1 $status\r\n$cookie" +
                            "Content-Length: ${body.toByteArray().size}\r\n" +
                            "Content-Type: text/html\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().write((responseHeaders + body).toByteArray())
                    }
                }
            }
            val url = "$base/protected".toHttpUrl()
            network.client.newCall(Request.Builder().url(url).build()).execute().use {
                assertEquals(401, it.code)
            }
            lateinit var view: WebView
            instrumentation.runOnMainSync {
                view = WebView(instrumentation.targetContext).apply {
                    settings.javaScriptEnabled = true
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            if (url.endsWith("/form")) view.evaluateJavascript("document.forms[0].submit()", null)
                            if (url.endsWith("/login")) completed.countDown()
                        }
                    }
                    loadUrl("$base/form")
                }
            }
            try {
                assertTrue("Real form must finish", completed.await(20, TimeUnit.SECONDS))
                network.client.newCall(Request.Builder().url(url).build()).execute().use {
                    assertEquals(200, it.code)
                }
                val result = network.cookieJar.exportSession(CookieScope("form", setOf(url.host)), emptySet())
                assertTrue(
                    "Managed HTTP must contribute bounded URL coverage",
                    result is AndroidCookieExportResult.Exported,
                )
                val snapshot = (result as AndroidCookieExportResult.Exported).snapshot
                assertTrue((snapshot.coverage as CookieCoverage.Urls).urls.contains("$base/".toHttpUrl()))
                assertTrue(snapshot.cookies.single { it.name == "rs03_form" }.httpOnly)
                assertEquals(SessionCookieSameSite.STRICT, snapshot.cookies.single { it.name == "rs03_http" }.sameSite)
                assertTrue((snapshot.coverage as CookieCoverage.Urls).urls.contains("$base/private/".toHttpUrl()))
            } finally {
                instrumentation.runOnMainSync { view.destroy() }
                setCookie(base, "rs03_form=; Path=/; Max-Age=0")
                setCookie(base, "rs03_http=; Path=/private/; Max-Age=0")
                server.close()
                worker.join(2000)
                assertFalse("Loopback worker must stop", worker.isAlive)
            }
        }
    }

    private fun setCookie(url: String, cookie: String) {
        val done = CountDownLatch(1)
        var accepted = false
        instrumentation.runOnMainSync {
            CookieManager.getInstance().setCookie(url, cookie) {
                accepted = it
                done.countDown()
            }
        }
        assertTrue("System Cookie callback must complete", done.await(10, TimeUnit.SECONDS))
        assertTrue("System Cookie must be accepted", accepted)
    }
}
