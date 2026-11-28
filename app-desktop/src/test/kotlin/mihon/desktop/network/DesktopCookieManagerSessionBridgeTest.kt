package mihon.desktop.network

import android.webkit.CookieManager
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import kotlinx.coroutines.runBlocking
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.ExtensionClassLoader
import mihon.desktop.platform.DesktopNetworkHelper
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

@Isolated
class DesktopCookieManagerSessionBridgeTest {
    @Test
    fun `closed ABI owners cannot read or write a replacement profile`(@TempDir root: File) = runBlocking {
        val first = initDesktopDIForTest(root.resolve("first"), inMemoryDesktopPreferenceStore())
        val previous = CookieManager.getInstance()
        try {
            previous.removeAllCookie()
            previous.setCookie("https://fixture.invalid/", "sid=first; Path=/")
        } finally {
            first.closeAndJoin()
        }
        assertNull(previous.getCookie("https://fixture.invalid/"), "Closed profile owners must be detached")
        val second = initDesktopDIForTest(root.resolve("second"), inMemoryDesktopPreferenceStore())
        try {
            val replacement = CookieManager.getInstance()
            assertNotSame(previous, replacement)
            assertNull(replacement.getCookie("https://fixture.invalid/"))
            previous.setCookie("https://fixture.invalid/", "sid=late; Path=/")
            assertNull(replacement.getCookie("https://fixture.invalid/"))
        } finally {
            second.closeAndJoin()
        }
    }

    @Test
    fun `ABI writes authenticate the same managed HTTP request`(@TempDir root: File) = runBlocking {
        withServer { url ->
            val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
            try {
                CookieManager.getInstance().removeAllCookie()
                val client = Injekt.get<DesktopNetworkHelper>().client.newBuilder().proxy(Proxy.NO_PROXY).build()
                val request = Request.Builder().url("$url/protected").build()
                assertEquals(401, code(client, request))
                CookieManager.getInstance().setCookie("$url/", "sid=abi; Path=/; HttpOnly; SameSite=Lax")
                assertEquals(200, code(client, request), "ABI cookies must reach the production jar")
            } finally {
                context.closeAndJoin()
            }
        }
    }

    @Test
    fun `extension owned jar reads cookies received by the managed client`(@TempDir root: File) = runBlocking {
        withServer { url ->
            val context = initDesktopDIForTest(root.resolve("profile"), inMemoryDesktopPreferenceStore())
            try {
                CookieManager.getInstance().removeAllCookie()
                val client = Injekt.get<DesktopNetworkHelper>().client.newBuilder().proxy(Proxy.NO_PROXY).build()
                assertEquals(200, code(client, Request.Builder().url("$url/login").build()))
                extensionJar(root).use { loader ->
                    val type = loader.loadClass("sb02.fixture.CookieManagerJar")
                    assertSame(loader, type.classLoader)
                    val ownedJar = type.getDeclaredConstructor().newInstance() as CookieJar
                    val extensionClient = client.newBuilder().cookieJar(ownedJar).build()
                    assertEquals(200, code(extensionClient, Request.Builder().url("$url/protected").build()))
                }
            } finally {
                context.closeAndJoin()
            }
        }
    }

    @Test
    fun `extension owned jar writes response cookies back to the managed client`(@TempDir root: File) = runBlocking {
        withServer { url ->
            val context = initDesktopDIForTest(root.resolve("profile"), inMemoryDesktopPreferenceStore())
            try {
                CookieManager.getInstance().removeAllCookie()
                val client = Injekt.get<DesktopNetworkHelper>().client.newBuilder().proxy(Proxy.NO_PROXY).build()
                extensionJar(root).use { loader ->
                    val type = loader.loadClass("sb02.fixture.CookieManagerJar")
                    assertSame(loader, type.classLoader)
                    val ownedJar = type.getDeclaredConstructor().newInstance() as CookieJar
                    assertEquals(
                        200,
                        code(
                            client.newBuilder().cookieJar(ownedJar).build(),
                            Request.Builder().url("$url/login").build(),
                        ),
                    )
                    assertEquals(200, code(client, Request.Builder().url("$url/protected").build()))
                    val cookie = Injekt.get<DesktopNetworkHelper>().cookieJar.snapshot(
                        CookieScope("extension", setOf(url.toHttpUrl().host)),
                    ).cookies.single()
                    assertEquals(CookiePartitionKnowledge.UNKNOWN, cookie.partitionKnowledge)
                    assertEquals(SessionCookieSameSite.UNKNOWN, cookie.sameSite)
                }
            } finally {
                context.closeAndJoin()
            }
        }
    }

    private fun extensionJar(root: File): ExtensionClassLoader {
        val name = "sb02/fixture/CookieManagerJar.class"
        val file = root.resolve("cookie-manager-extension.jar")
        JarOutputStream(file.outputStream()).use { output ->
            output.putNextEntry(JarEntry(name))
            checkNotNull(javaClass.classLoader.getResourceAsStream(name)).use { it.copyTo(output) }
            output.closeEntry()
        }
        return ExtensionClassLoader(file.toURI().toURL(), javaClass.classLoader)
    }

    private fun code(client: OkHttpClient, request: Request): Int = client.newCall(request).execute().use { it.code }

    private suspend fun withServer(block: suspend (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val login = exchange.requestURI.path == "/login"
            if (login) exchange.responseHeaders.add("Set-Cookie", "sid=abi; Path=/; HttpOnly; SameSite=Lax")
            val authorized = exchange.requestHeaders.getFirst("Cookie").orEmpty().split(';').any {
                it.trim() ==
                    "sid=abi"
            }
            val bytes = "neutral fixture".toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(if (login || authorized) 200 else 401, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            assertTrue(server.address.port > 0)
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }
}
