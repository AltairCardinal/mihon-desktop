package eu.kanade.tachiyomi.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path

class DesktopCookieJarClearGenerationTest {
    @Test
    fun `domain clear fence bounds persisted generations without reviving an older browser snapshot`(
        @TempDir root: Path,
    ) {
        val file = root.resolve("cookies.json").toFile()
        val jar = DesktopCookieJar(file)
        val target = "https://target.test/".toHttpUrl()
        val other = "https://unrelated.test/".toHttpUrl()
        jar.receiveSetCookie(target, listOf("sid=before; Path=/; Max-Age=3600; SameSite=Strict"))
        jar.receiveSetCookie(other, listOf("keep=unchanged; Path=/; Max-Age=3600; SameSite=Strict"))
        val scope = CookieScope("target", setOf(target.host))
        val base = jar.snapshot(scope)
        val unrelatedEpoch = jar.snapshot(CookieScope("unrelated", setOf(other.host))).epoch
        assertEquals(1, jar.clearDomains((0 until 4095).mapTo(linkedSetOf(target.host)) { "clear-$it.test" }))
        assertEquals(0, jar.clearDomains(setOf("crosses-limit.test")))
        val state = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
        val candidate = base.cookies.single().copy(value = "must-not-return")
        val stale = CookieMergeResult.Merged(
            listOf(candidate),
            CookieDelta(listOf(CookieChange.Upsert(candidate))),
            jar.snapshot(scope).revision,
            base.epoch,
        )
        assertAll(
            { assertTrue(state.getValue("domainClearGenerations").jsonObject.size <= 4096) },
            { assertTrue(state.getValue("globalClearGeneration").jsonPrimitive.long > 0) },
            { assertNotEquals(unrelatedEpoch, jar.snapshot(CookieScope("unrelated", setOf(other.host))).epoch) },
            { assertEquals(CookieCommitResult.Stale, jar.compareAndSet(scope, stale)) },
            { assertTrue(jar.get(target).isEmpty()) },
            { assertEquals("unchanged", DesktopCookieJar(file).get(other).single().value) },
        )
    }

    @Test
    fun `one oversized clear cannot refill the generation map beyond its hard limit`(@TempDir root: Path) {
        val file = root.resolve("cookies.json").toFile()
        val jar = DesktopCookieJar(file)
        val other = "https://unrelated.test/".toHttpUrl()
        jar.receiveSetCookie(other, listOf("keep=unchanged; Path=/; Max-Age=3600; SameSite=Strict"))
        jar.clearDomains((0 until 8193).mapTo(linkedSetOf()) { "clear-$it.test" })
        val state = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
        assertAll(
            { assertTrue(state.getValue("domainClearGenerations").jsonObject.size <= 4096) },
            { assertTrue(state.getValue("globalClearGeneration").jsonPrimitive.long > 0) },
            { assertEquals("unchanged", DesktopCookieJar(file).get(other).single().value) },
            { legacyOverfullAuthority(root.resolve("legacy")) },
        )
    }

    private fun legacyOverfullAuthority(root: Path) {
        root.toFile().mkdirs()
        val file = root.resolve("cookies.json").toFile()
        val jar = DesktopCookieJar(file)
        val other = "https://unrelated.test/".toHttpUrl()
        val scope = CookieScope("target", setOf("target.test"))
        jar.receiveSetCookie(other, listOf("keep=unchanged; Path=/; Max-Age=3600; SameSite=Strict"))
        val beforeClear = jar.snapshot(scope)
        jar.clearDomains(scope.allowedHosts)
        val cleared = jar.snapshot(scope)
        val prepared = assertInstanceOf(
            CookieApplyPrepareResult.Prepared::class.java,
            jar.prepare("legacy-load", null, cleared, cleared),
        )
        val state = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
        val legacy =
            (0 until 8192).associate { "legacy-$it.test" to JsonPrimitive(1) } + ("target.test" to JsonPrimitive(1))
        file.writeText(JsonObject(state + ("domainClearGenerations" to JsonObject(legacy))).toString(), Charsets.UTF_8)
        val restarted = DesktopCookieJar(file)
        assertTrue(restarted.snapshot(CookieScope("other", setOf(other.host))).epoch.endsWith(":1"))
        assertEquals("unchanged", restarted.get(other).single().value)
        val target =
            assertInstanceOf(CookieApplyInspection.Target::class.java, jar.inspect(prepared.record.operationId))
        assertEquals(cleared.epoch, target.snapshot.epoch)
        val stale = CookieMergeResult.Merged(
            emptyList(),
            CookieDelta(emptyList()),
            target.snapshot.revision,
            beforeClear.epoch,
        )
        assertEquals(CookieCommitResult.Stale, jar.compareAndSet(scope, stale))
        assertTrue(jar.finish(target.record, target.snapshot))
        jar.clearDomains(setOf("next.test"))
        val compact = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
        assertTrue(compact.getValue("domainClearGenerations").jsonObject.size <= 4096)
        assertEquals("unchanged", DesktopCookieJar(file).get(other).single().value)
    }

    @Test
    fun `exhausted clear sequence rejects both clear paths before changing cookies or durable state`(
        @TempDir root: Path,
    ) {
        val file = root.resolve("cookies.json").toFile()
        val url = "https://example.com/".toHttpUrl()
        DesktopCookieJar(file).receiveSetCookie(url, listOf("keep=unchanged; Path=/; Max-Age=3600; SameSite=Strict"))
        val state = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
        file.writeText(
            JsonObject(
                state +
                    mapOf(
                        "clearSequence" to JsonPrimitive(Long.MAX_VALUE),
                        "globalClearGeneration" to JsonPrimitive(Long.MAX_VALUE),
                    ),
            ).toString(),
            Charsets.UTF_8,
        )
        val before = file.readText(Charsets.UTF_8)
        val jar = DesktopCookieJar(file)
        val base = jar.snapshot(CookieScope("scope", setOf(url.host)))
        assertThrows(IOException::class.java) { jar.clearDomains(setOf(url.host)) }
        assertThrows(IOException::class.java) { jar.clear() }
        assertAll(
            { assertEquals(base, jar.snapshot(base.scope).copy(capturedAtMillis = base.capturedAtMillis)) },
            { assertEquals("unchanged", jar.get(url).single().value) },
            { assertEquals(before, file.readText(Charsets.UTF_8)) },
            { assertEquals("unchanged", DesktopCookieJar(file).get(url).single().value) },
        )
    }
}
