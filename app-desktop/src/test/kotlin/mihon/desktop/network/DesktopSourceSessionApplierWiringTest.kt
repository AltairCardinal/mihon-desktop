package mihon.desktop.network

import com.sun.jna.Platform
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieProjectionPort
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import kotlinx.coroutines.runBlocking
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import java.util.concurrent.atomic.AtomicInteger

@Isolated
class DesktopSourceSessionApplierWiringTest {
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
}
