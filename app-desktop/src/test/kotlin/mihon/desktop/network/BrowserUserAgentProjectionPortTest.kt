package mihon.desktop.network

import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieApplyStatus
import eu.kanade.tachiyomi.network.CookieApplyTransaction
import eu.kanade.tachiyomi.network.CookieProjectionPort
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.DesktopCookieJar
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path

class BrowserUserAgentProjectionPortTest {
    @Test
    fun `credential identity is updated only after projection and while the real apply gate is still held`(
        @TempDir root: Path,
    ) = runBlocking<Unit> {
        val jar = DesktopCookieJar(root.resolve("cookies.json").toFile())
        val url = "https://example.com/".toHttpUrl()
        jar.receiveSetCookie(url, listOf("cf_clearance=before; Path=/; SameSite=Strict"))
        val base = jar.snapshot(CookieScope("browser-ua", setOf(url.host)))
        var projected = false
        var bound = false
        val delegate = object : DesktopCookieProjectionPort {
            override val id = "native-fixture"
            override fun withLease(isCurrent: () -> Boolean): CookieProjectionPort = this
            override suspend fun replaceScope(operationId: String, target: CookieSnapshot): CookieProjectionResult {
                projected = true
                return CookieProjectionResult.Applied
            }
        }
        val decorator = BrowserUserAgentProjectionPort(delegate, onApplied = { _, _ ->
            assertTrue(projected)
            assertInstanceOf(CookieApplyStatus.Blocked::class.java, jar.status.value)
            bound = true
            true
        })
        val leased = decorator.withLease { true }
        assertInstanceOf(
            CookieApplyResult.Applied::class.java,
            CookieApplyTransaction(jar, { leased }).apply(
                "browser-bind",
                leased.id,
                base,
                base.copy(cookies = base.cookies.map { it.copy(value = "after") }),
            ),
        )
        assertTrue(bound, "The production decorator must bind before transaction.finish opens HTTP")
        assertEquals(CookieApplyStatus.Ready, jar.status.value)
        val next = jar.snapshot(base.scope)
        val refused = BrowserUserAgentProjectionPort(delegate, onApplied = { _, _ -> false }).withLease { true }
        assertInstanceOf(
            CookieApplyResult.Pending::class.java,
            CookieApplyTransaction(jar, { refused }).apply(
                "binding-refused",
                refused.id,
                next,
                next.copy(cookies = next.cookies.map { it.copy(value = "unbound") }),
            ),
        )
        assertThrows(IOException::class.java) { jar.loadForRequest(url) }
    }
}
