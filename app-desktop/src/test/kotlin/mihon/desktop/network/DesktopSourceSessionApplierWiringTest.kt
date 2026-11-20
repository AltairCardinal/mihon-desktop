package mihon.desktop.network

import com.sun.jna.Platform
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieApplyStatus
import eu.kanade.tachiyomi.network.CookieProjectionPort
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import kotlinx.coroutines.runBlocking
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger

@Isolated
class DesktopSourceSessionApplierWiringTest {
    @Test
    fun `pending material settlement keeps real HTTP gated after reopening the profile`(@TempDir root: File) =
        runBlocking<Unit> {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val requests = AtomicInteger()
            server.createContext("/") { exchange ->
                requests.incrementAndGet()
                val body = exchange.requestHeaders.getFirst("Cookie").orEmpty().encodeToByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            server.start()
            val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
            val scope = CookieScope("mixed-site-session", setOf(url.host))
            val operationId = "site-session-operation"
            val participantId = "site-material.v1"
            val attempts = mutableListOf<Pair<String, Boolean>>()
            try {
                val initial = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
                try {
                    val helper = Injekt.get<DesktopNetworkHelper>()
                    val applier = helper.sourceSessionApplier
                    helper.cookieJar.receiveSetCookie(url, listOf("sid=before; Max-Age=3600; SameSite=Lax; Path=/"))
                    val base = helper.cookieJar.snapshot(scope)
                    val web = base.copy(cookies = base.cookies.map { it.copy(value = "after") })
                    applier.bindProjection(testProjection(root)).use {
                        applier.bindMaterialParticipant(participantId) { id, committed ->
                            attempts += id to committed
                            false
                        }.use {
                            val result = assertInstanceOf(
                                CookieApplyResult.Pending::class.java,
                                applier.applyWithMaterial(operationId, base, web, participantId),
                            )
                            assertEquals(participantId, result.record.materialParticipantId)
                        }
                    }
                    assertEquals(listOf(operationId to true), attempts)
                    assertCookieRequestBlocked(helper, url, requests)
                } finally {
                    initial.closeAndJoin()
                }

                val reopened = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
                try {
                    val helper = Injekt.get<DesktopNetworkHelper>()
                    val applier = helper.sourceSessionApplier
                    assertInstanceOf(CookieApplyStatus.Blocked::class.java, helper.cookieJar.status.value)
                    applier.bindProjection(testProjection(root)).use {
                        assertInstanceOf(CookieApplyResult.Pending::class.java, applier.recover())
                        assertCookieRequestBlocked(helper, url, requests)
                        applier.bindMaterialParticipant(participantId) { id, committed ->
                            attempts += id to committed
                            true
                        }.use {
                            assertInstanceOf(CookieApplyResult.Applied::class.java, applier.retry(operationId))
                        }
                    }
                    assertEquals(listOf(operationId to true, operationId to true), attempts)
                    helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
                        .newCall(Request.Builder().url(url).build()).execute().use {
                            assertEquals("sid=after", it.body.string())
                        }
                    assertEquals(1, requests.get())
                } finally {
                    reopened.closeAndJoin()
                }
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun `closed actual DI owner rejects a cached apply without changing its former jar`(
        @TempDir root: File,
    ) = runBlocking {
        val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
        val helper = Injekt.get<DesktopNetworkHelper>()
        val applier = Injekt.get<DesktopSourceSessionApplier>()
        val url = "https://fixture.invalid/".toHttpUrl()
        val scope = CookieScope("closed-owner", setOf(url.host))
        lateinit var base: CookieSnapshot
        try {
            assertSame(helper.sourceSessionApplier, applier)
            helper.cookieJar.receiveSetCookie(url, listOf("sid=before; SameSite=Lax; Path=/"))
            base = helper.cookieJar.snapshot(scope)
        } finally {
            context.closeAndJoin()
        }
        val web = base.copy(cookies = base.cookies.map { it.copy(value = "late") })
        assertEquals(CookieApplyResult.OwnerClosed, applier.apply(base, web))
        assertEquals(base.cookies, helper.cookieJar.snapshot(scope).cookies)
    }

    @Test
    fun `profile binding rejects foreign ports and old lease close cannot detach a reused port`(
        @TempDir root: File,
    ) = runBlocking {
        val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
        try {
            val helper = Injekt.get<DesktopNetworkHelper>()
            val applier = Injekt.get<DesktopSourceSessionApplier>()
            val calls = AtomicInteger()
            fun port(profile: File) = object : DesktopCookieProjectionPort {
                override val id = if (Platform.isMac()) {
                    webkitCookieProjectionId(profile)
                } else {
                    windowsCookieProjectionId(profile.resolve("source-browser/webview2"))
                }
                override suspend fun replaceScope(operationId: String, target: CookieSnapshot): CookieProjectionResult {
                    calls.incrementAndGet()
                    return CookieProjectionResult.Applied
                }
                override fun withLease(isCurrent: () -> Boolean): CookieProjectionPort {
                    val original = this
                    return object : CookieProjectionPort {
                        override val id = original.id
                        override suspend fun replaceScope(
                            operationId: String,
                            target: CookieSnapshot,
                        ): CookieProjectionResult =
                            if (isCurrent()) {
                                original.replaceScope(
                                    operationId,
                                    target,
                                )
                            } else {
                                CookieProjectionResult.RetryableFailure
                            }
                    }
                }
            }
            assertThrows(IllegalArgumentException::class.java) { applier.bindProjection(port(root.resolve("foreign"))) }
            val reused = port(root)
            val first = applier.bindProjection(reused)
            assertThrows(IllegalStateException::class.java) { applier.bindProjection(reused) }
            first.close()
            applier.bindProjection(reused).use {
                first.close()
                val url = "https://fixture.invalid/".toHttpUrl()
                helper.cookieJar.receiveSetCookie(url, listOf("sid=before; SameSite=Lax; Path=/"))
                val base = helper.cookieJar.snapshot(CookieScope("lease-owner", setOf(url.host)))
                val web = base.copy(cookies = base.cookies.map { it.copy(value = "after") })
                assertInstanceOf(CookieApplyResult.Applied::class.java, applier.apply(base, web))
                assertEquals("after", helper.cookieJar.get(url).single().value)
                assertEquals(1, calls.get())
            }
        } finally {
            context.closeAndJoin()
        }
    }

    private fun testProjection(profile: File): DesktopCookieProjectionPort = object : DesktopCookieProjectionPort {
        override val id = if (Platform.isMac()) {
            webkitCookieProjectionId(profile)
        } else {
            windowsCookieProjectionId(profile.resolve("source-browser/webview2"))
        }

        override suspend fun replaceScope(operationId: String, target: CookieSnapshot) = CookieProjectionResult.Applied

        override fun withLease(isCurrent: () -> Boolean): CookieProjectionPort {
            val projectionId = id
            return object : CookieProjectionPort {
                override val id = projectionId

                override suspend fun replaceScope(operationId: String, target: CookieSnapshot): CookieProjectionResult =
                    if (isCurrent()) CookieProjectionResult.Applied else CookieProjectionResult.RetryableFailure
            }
        }
    }

    private fun assertCookieRequestBlocked(helper: DesktopNetworkHelper, url: HttpUrl, requests: AtomicInteger) {
        assertThrows(IOException::class.java) {
            helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
                .newCall(Request.Builder().url(url).build()).execute().close()
        }
        assertEquals(0, requests.get())
    }
}
