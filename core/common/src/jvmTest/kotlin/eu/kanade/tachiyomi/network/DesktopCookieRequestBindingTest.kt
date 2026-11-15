package eu.kanade.tachiyomi.network

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path

class DesktopCookieRequestBindingTest {
    @Test
    fun `binding snapshot follows the actual Cookie path secure and ordering rules`(@TempDir root: Path) {
        val jar = DesktopCookieJar(root.resolve("cookies.json").toFile())
        val url = "https://example.com/reader/item".toHttpUrl()
        jar.receiveSetCookie(
            url,
            listOf(
                "root=root-value; Path=/; SameSite=Strict",
                "reader=reader-value; Path=/reader; SameSite=Strict",
                "secure=secure-value; Path=/; Secure; SameSite=Strict",
            ),
        )
        for (target in listOf(url, "http://example.com/reader/item".toHttpUrl(), url.resolve("/catalog")!!)) {
            val snapshot = jar.requestBindingSnapshot(target)
            assertEquals(jar.loadForRequest(target), snapshot.cookies)
            assertEquals(jar.snapshot(CookieScope("request-binding", setOf(url.host))).epoch, snapshot.epoch)
            assertFalse(snapshot.toString().contains("reader-value"))
        }
    }

    @Test
    fun `pending binding snapshot is local evidence and never releases HTTP gate`(@TempDir root: Path) {
        val jar = DesktopCookieJar(root.resolve("cookies.json").toFile())
        val url = "https://example.com/reader".toHttpUrl()
        jar.receiveSetCookie(url, listOf("sid=before; Path=/; SameSite=Strict"))
        val base = jar.snapshot(CookieScope("pending", setOf(url.host)))
        val prepared = assertInstanceOf(
            CookieApplyPrepareResult.Prepared::class.java,
            jar.prepare(
                "binding-pending",
                "native-port",
                base,
                base.copy(
                    cookies = base.cookies.map {
                        it.copy(value = "after")
                    },
                ),
            ),
        )
        assertInstanceOf(CookieApplyCommitResult.Committed::class.java, jar.commit(prepared.record))
        assertThrows(IOException::class.java) { jar.loadForRequest(url) }
        val status = jar.status.value
        val snapshot = assertDoesNotThrow<CookieRequestBindingSnapshot> { jar.requestBindingSnapshot(url) }
        assertEquals("after", snapshot.cookies.single().value)
        assertEquals(status, jar.status.value)
        assertThrows(IOException::class.java) { jar.loadForRequest(url) }
    }
}
