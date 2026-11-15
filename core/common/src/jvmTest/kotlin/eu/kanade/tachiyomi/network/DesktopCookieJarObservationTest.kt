package eu.kanade.tachiyomi.network

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

class DesktopCookieJarObservationTest {
    private val known = CookieAttributes(SessionCookieSameSite.STRICT, CookiePartitionKnowledge.UNPARTITIONED)

    @Test
    fun `observed metadata confirms once and survives restart without rewriting Cookie values`(@TempDir root: Path) {
        val file = root.resolve("cookies.json").toFile()
        val jar = DesktopCookieJar(file)
        val url = "https://example.com/".toHttpUrl()
        val cookie = Cookie.Builder().name("sid").value("observed").hostOnlyDomain(url.host).path("/")
            .sameSite("Strict").expiresAt(System.currentTimeMillis() + 3_600_000).build()
        val receipt = jar.saveForObservation(url, listOf(cookie))
        val scope = CookieScope("scope", setOf(url.host))
        val before = jar.snapshot(scope)
        assertEquals(CookiePartitionKnowledge.UNKNOWN, before.cookies.single().partitionKnowledge)
        assertEquals(1, jar.confirmObserved(receipt, mapOf(before.cookies.single().key to known)))
        val after = jar.snapshot(scope)
        assertEquals(before.revision + 1, after.revision)
        assertEquals("observed", after.cookies.single().value)
        assertEquals(CookiePartitionKnowledge.UNPARTITIONED, after.cookies.single().partitionKnowledge)
        assertEquals(0, jar.confirmObserved(receipt, mapOf(after.cookies.single().key to known)))
        assertEquals(after.cookies, DesktopCookieJar(file).snapshot(scope).cookies)
    }

    @Test
    fun `stale receipt cannot confirm a later identical Cookie put or overwrite its value`(@TempDir root: Path) {
        val jar = DesktopCookieJar(root.resolve("cookies.json").toFile())
        val url = "https://example.com/".toHttpUrl()
        val cookie = Cookie.Builder().name(
            "sid",
        ).value("same").hostOnlyDomain(url.host).path("/").sameSite("Strict").build()
        val stale = jar.saveForObservation(url, listOf(cookie))
        jar.saveFromResponse(url, listOf(cookie))
        val scope = CookieScope("scope", setOf(url.host))
        val current = jar.snapshot(scope)
        assertEquals(0, jar.confirmObserved(stale, mapOf(current.cookies.single().key to known)))
        assertEquals(current, jar.snapshot(scope).copy(capturedAtMillis = current.capturedAtMillis))
        val fresh = jar.saveForObservation(
            url,
            listOf(
                Cookie.Builder().name("sid").value("latest")
                    .hostOnlyDomain(url.host).path("/").sameSite("Strict").build(),
            ),
        )
        val latest = jar.snapshot(scope).cookies.single()
        assertEquals(1, jar.confirmObserved(fresh, mapOf(latest.key to known)))
        assertEquals("latest", jar.get(url).single().value)
    }

    @Test
    fun `unchanged scope tokens survive another scope commit and strict authority inspection`(@TempDir root: Path) {
        val jar = DesktopCookieJar(root.resolve("cookies.json").toFile())
        val a = "https://a.test/".toHttpUrl()
        val b = "https://b.test/".toHttpUrl()
        val cookie = Cookie.Builder().name("a").value("observed-a").hostOnlyDomain(a.host).path("/").sameSite("Strict")
            .expiresAt(System.currentTimeMillis() + 3_600_000).build()
        val receipt = jar.saveForObservation(a, listOf(cookie))
        jar.receiveSetCookie(b, listOf("b=before; Path=/; Max-Age=3600; SameSite=Strict"))
        val base = jar.snapshot(CookieScope("b", setOf(b.host)))
        val web = base.copy(
            cookies = base.cookies.map {
                it.copy(value = "after", partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED)
            },
        )
        val prepared =
            assertInstanceOf(CookieApplyPrepareResult.Prepared::class.java, jar.prepare("other", null, base, web))
        assertInstanceOf(CookieApplyCommitResult.Committed::class.java, jar.commit(prepared.record))
        val target = assertInstanceOf(CookieApplyInspection.Target::class.java, jar.inspect("other"))
        assertEquals(true, jar.finish(target.record, target.snapshot))
        val key = jar.snapshot(CookieScope("a", setOf(a.host))).cookies.single().key
        assertEquals(1, jar.confirmObserved(receipt, mapOf(key to known)))
        assertEquals("observed-a", jar.get(a).single().value)
        assertEquals("after", jar.get(b).single().value)
    }

    @Test
    fun `raw headers preserve explicit unpartitioned knowledge and legacy Cookie callback does not`(
        @TempDir root: Path,
    ) {
        val jar = DesktopCookieJar(root.resolve("cookies.json").toFile())
        val url = "https://example.com/".toHttpUrl()
        jar.receiveSetCookie(url, listOf("sid=raw; Path=/; Max-Age=3600; SameSite=Strict"))
        val scope = CookieScope("scope", setOf(url.host))
        assertEquals(CookiePartitionKnowledge.UNPARTITIONED, jar.snapshot(scope).cookies.single().partitionKnowledge)
        jar.saveFromResponse(
            url,
            listOf(Cookie.Builder().name("sid").value("naked").hostOnlyDomain(url.host).path("/").build()),
        )
        assertEquals(CookiePartitionKnowledge.UNKNOWN, jar.snapshot(scope).cookies.single().partitionKnowledge)
        jar.receiveSetCookie(url, listOf("sid=untrusted; Path=/; SameSite=Strict"), attributesKnown = false)
        assertEquals(SessionCookieSameSite.UNKNOWN, jar.snapshot(scope).cookies.single().sameSite)
        assertEquals(CookiePartitionKnowledge.UNKNOWN, jar.snapshot(scope).cookies.single().partitionKnowledge)
    }

    @Test
    fun `pending metadata write failure rolls back attributes and tokens while retaining the HTTP value`(
        @TempDir root: Path,
    ) {
        val file = root.resolve("cookies.json").toFile()
        var fail = false
        val jar = DesktopCookieJar(file) { source, target ->
            if (fail) throw IOException("controlled replacement failure")
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        val url = "https://example.com/".toHttpUrl()
        jar.receiveSetCookie(url, listOf("sid=before; Path=/; Max-Age=3600; SameSite=Strict"))
        val scope = CookieScope("scope", setOf(url.host))
        val base = jar.snapshot(scope)
        val prepared = assertInstanceOf(
            CookieApplyPrepareResult.Prepared::class.java,
            jar.prepare(
                "pending",
                "projection",
                base,
                base.copy(
                    cookies = base.cookies.map {
                        it.copy(value = "browser")
                    },
                ),
            ),
        )
        assertInstanceOf(CookieApplyCommitResult.Committed::class.java, jar.commit(prepared.record))
        val cookie = Cookie.Builder().name("sid").value("http").hostOnlyDomain(url.host).path("/").sameSite("Strict")
            .expiresAt(System.currentTimeMillis() + 3_600_000).build()
        val receipt = jar.saveForObservation(url, listOf(cookie))
        val current = jar.snapshot(scope)
        val durable = file.readText(Charsets.UTF_8)
        fail = true
        assertThrows(IOException::class.java) {
            jar.confirmObserved(receipt, mapOf(current.cookies.single().key to known))
        }
        assertEquals(current, jar.snapshot(scope).copy(capturedAtMillis = current.capturedAtMillis))
        assertEquals(durable, file.readText(Charsets.UTF_8))
        fail = false
        assertEquals(1, jar.confirmObserved(receipt, mapOf(current.cookies.single().key to known)))
        assertEquals("http", jar.snapshot(scope).cookies.single().value)
    }

    @Test
    fun `external same value authority mutation invalidates an older observation receipt`(@TempDir root: Path) {
        val file = root.resolve("cookies.json").toFile()
        val jar = DesktopCookieJar(file)
        val a = "https://a.test/".toHttpUrl()
        val b = "https://b.test/".toHttpUrl()
        val c = "https://c.test/".toHttpUrl()
        val cookie = Cookie.Builder().name("a").value("same").hostOnlyDomain(a.host).path("/").sameSite("Strict")
            .expiresAt(System.currentTimeMillis() + 3_600_000).build()
        val receipt = jar.saveForObservation(a, listOf(cookie))
        val external = DesktopCookieJar(file)
        external.saveFromResponse(a, listOf(cookie))
        external.receiveSetCookie(b, listOf("b=before; Path=/; Max-Age=3600; SameSite=Strict"))
        val base = external.snapshot(CookieScope("b", setOf(b.host)))
        val prepared = assertInstanceOf(
            CookieApplyPrepareResult.Prepared::class.java,
            external.prepare(
                "external",
                "projection",
                base,
                base.copy(
                    cookies = base.cookies.map {
                        it.copy(value = "after")
                    },
                ),
            ),
        )
        assertInstanceOf(CookieApplyCommitResult.Committed::class.java, external.commit(prepared.record))
        jar.saveFromResponse(
            c,
            listOf(Cookie.Builder().name("c").value("refresh").hostOnlyDomain(c.host).path("/").build()),
        )
        val current = jar.snapshot(CookieScope("a", setOf(a.host))).cookies.single()
        assertEquals(0, jar.confirmObserved(receipt, mapOf(current.key to known)))
        assertEquals(
            CookiePartitionKnowledge.UNKNOWN,
            jar.snapshot(CookieScope("a", setOf(a.host))).cookies.single().partitionKnowledge,
        )
        assertEquals("same", jar.get(a).single().value)
    }
}
