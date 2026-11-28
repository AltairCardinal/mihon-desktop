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
import mihon.desktop.extension.CreativeComicBrowserStorage
import mihon.desktop.extension.CreativeComicMaterialSettlement
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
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
    fun `clear material lease coexists with the profile import participant`(@TempDir root: File) =
        runBlocking<Unit> {
            val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
            try {
                val helper = Injekt.get<DesktopNetworkHelper>()
                val applier = helper.sourceSessionApplier
                val url = "https://fixture.invalid/".toHttpUrl()
                val scope = CookieScope("material-clear", setOf(url.host))
                val participantId = "clear-material.v1"
                helper.cookieJar.receiveSetCookie(url, listOf("sid=old; Max-Age=3600; SameSite=Lax; Path=/"))
                val base = helper.cookieJar.snapshot(scope)
                val phases = mutableListOf<String>()
                applier.bindProjection(testProjection(root)).use {
                    val previous = applier.bindMaterialParticipant(participantId) { _, _ -> error("Retired clear") }
                    previous.close()
                    applier.bindMaterialParticipant(participantId) { id, committed ->
                        assertEquals("clear-op", id)
                        assertTrue(committed)
                        phases += "settle"
                        true
                    }.use {
                        previous.close()
                        assertInstanceOf(
                            CookieApplyResult.Applied::class.java,
                            applier.clearWithMaterial(
                                "clear-op",
                                scope,
                                base.revision,
                                base.epoch,
                                emptySet(),
                                participantId,
                                stage = {
                                    assertTrue(applier.isMaterialRecoveryPending(participantId))
                                    phases += "stage"
                                    true
                                },
                                tryClaim = { true },
                            ),
                        )
                    }
                }
                assertEquals(listOf("stage", "settle"), phases)
                assertEquals(CookieApplyStatus.Ready, helper.cookieJar.status.value)
                assertTrue(helper.cookieJar.get(url).isEmpty())
            } finally {
                context.closeAndJoin()
            }
        }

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
            val participantId = CreativeComicMaterialSettlement.PARTICIPANT_ID
            val tokenKey = CreativeComicBrowserStorage.RECORD_KEY
            val backend = object : CredentialBackend {
                private val records = mutableMapOf<String, CharArray>()
                override fun load(account: String): CharArray? = records[account]?.copyOf()
                override fun save(account: String, secret: CharArray) {
                    records[account] = secret.copyOf()
                }
                override fun delete(account: String) {
                    records.remove(account)?.fill('\u0000')
                }
            }
            val attempts = mutableListOf<Pair<String, Boolean>>()
            try {
                val initial = initDesktopDIForTest(
                    root,
                    inMemoryDesktopPreferenceStore(),
                    credentialBackendFactory = { backend },
                )
                val initialHelper = Injekt.get<DesktopNetworkHelper>()
                val initialApplier = DesktopSourceSessionApplier(initialHelper.cookieJar, root)
                try {
                    val helper = initialHelper
                    val applier = initialApplier
                    val secure = Injekt.get<SyncSecureStore>()
                    val participant = CreativeComicMaterialSettlement(secure)
                    assertTrue(secure.compareAndSet(tokenKey, null, "before-material"))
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
                                applier.applyWithMaterial(operationId, base, web, participantId, stage = {
                                    participant.stage(operationId, "before-material", "after-material")
                                }),
                            )
                            assertEquals(participantId, result.record.materialParticipantId)
                        }
                    }
                    assertEquals(listOf(operationId to true), attempts)
                    assertEquals("before-material", secure.read(tokenKey))
                    assertCookieRequestBlocked(helper, url, requests)
                } finally {
                    initialApplier.close()
                    initial.closeAndJoin()
                }

                val reopened = initDesktopDIForTest(
                    root,
                    inMemoryDesktopPreferenceStore(),
                    credentialBackendFactory = { backend },
                )
                val reopenedHelper = Injekt.get<DesktopNetworkHelper>()
                val reopenedApplier = DesktopSourceSessionApplier(reopenedHelper.cookieJar, root)
                try {
                    val helper = reopenedHelper
                    val applier = reopenedApplier
                    val secure = Injekt.get<SyncSecureStore>()
                    val participant = CreativeComicMaterialSettlement(secure)
                    assertInstanceOf(CookieApplyStatus.Blocked::class.java, helper.cookieJar.status.value)
                    applier.bindProjection(testProjection(root)).use {
                        assertInstanceOf(CookieApplyResult.Pending::class.java, applier.recover())
                        assertCookieRequestBlocked(helper, url, requests)
                        applier.bindMaterialParticipant(participantId) { id, committed ->
                            attempts += id to committed
                            participant.settle(id, committed)
                        }.use {
                            assertInstanceOf(CookieApplyResult.Applied::class.java, applier.retry(operationId))
                        }
                    }
                    assertEquals(listOf(operationId to true, operationId to true), attempts)
                    assertEquals("after-material", secure.read(tokenKey))
                    helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
                        .newCall(Request.Builder().url(url).build()).execute().use {
                            assertEquals("sid=after", it.body.string())
                        }
                    assertEquals(1, requests.get())
                } finally {
                    reopenedApplier.close()
                    reopened.closeAndJoin()
                }
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun `staging runs only after claim and a failed stage restores the old Cookie`(@TempDir root: File) =
        runBlocking<Unit> {
            val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
            val helper = Injekt.get<DesktopNetworkHelper>()
            val applier = DesktopSourceSessionApplier(helper.cookieJar, root)
            try {
                val url = "https://fixture.invalid/".toHttpUrl()
                helper.cookieJar.receiveSetCookie(url, listOf("sid=before; Max-Age=3600; SameSite=Lax; Path=/"))
                val base = helper.cookieJar.snapshot(CookieScope("material-stage", setOf(url.host)))
                val web = base.copy(cookies = base.cookies.map { it.copy(value = "after") })
                val stages = mutableListOf<CookieApplyStatus>()
                val settlements = mutableListOf<Pair<String, Boolean>>()
                val stage: suspend () -> Boolean = {
                    stages += helper.cookieJar.status.value
                    false
                }
                applier.bindProjection(testProjection(root)).use {
                    applier.bindMaterialParticipant("site-material.v1") { id, committed ->
                        settlements += id to committed
                        true
                    }.use {
                        assertEquals(
                            CookieApplyResult.Cancelled,
                            applier.applyWithMaterial("cancelled", base, web, "site-material.v1", stage) { false },
                        )
                        assertEquals(emptyList<CookieApplyStatus>(), stages)
                        assertEquals(CookieApplyStatus.Ready, helper.cookieJar.status.value)
                        assertEquals(
                            CookieApplyResult.StorageFailure,
                            applier.applyWithMaterial("failed-stage", base, web, "site-material.v1", stage),
                        )
                    }
                }
                val blocked = assertInstanceOf(CookieApplyStatus.Blocked::class.java, stages.single())
                assertEquals("failed-stage", blocked.record.operationId)
                assertEquals(listOf("failed-stage" to false), settlements)
                assertEquals(CookieApplyStatus.Ready, helper.cookieJar.status.value)
                assertEquals("before", helper.cookieJar.get(url).single().value)
            } finally {
                applier.close()
                context.closeAndJoin()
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
