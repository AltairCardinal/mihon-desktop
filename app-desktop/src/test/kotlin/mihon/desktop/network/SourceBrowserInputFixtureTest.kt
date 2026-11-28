package mihon.desktop.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class SourceBrowserInputFixtureTest {
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
    private fun post(url: String, body: String) = client.newCall(
        Request.Builder().url(url).post(body.toRequestBody("application/json; charset=utf-8".toMediaType())).build(),
    ).execute().use { it.code }

    @Test
    fun `observations preserve real received UTF8 data without inventing inputs`() {
        SourceBrowserInputFixture().use { fixture ->
            assertEquals(
                0,
                Json.parseToJsonElement(fixture.observations()).jsonObject.getValue("accepted").jsonPrimitive.int,
            )
            assertEquals(
                204,
                post(
                    fixture.eventsUrl,
                    """{"kind":"focusin","activeId":"words","activeTag":"INPUT","documentFocused":true,"label":"中文"}""",
                ),
            )
            val snapshot = client.newCall(Request.Builder().url(fixture.eventsUrl).build()).execute().use {
                assertEquals(200, it.code)
                Json.parseToJsonElement(it.body.string()).jsonObject
            }
            assertEquals(1, snapshot.getValue("accepted").jsonPrimitive.int)
            assertEquals("中文", snapshot.getValue("last").jsonObject.getValue("label").jsonPrimitive.content)
            assertEquals(1, snapshot.getValue("kinds").jsonObject.getValue("focusin").jsonPrimitive.int)
            assertFalse(snapshot.getValue("kinds").jsonObject.containsKey("input"))

            val compositionKinds = listOf("compositionstart", "compositionupdate", "compositionend")
            compositionKinds.forEach { kind ->
                assertEquals(204, post(fixture.eventsUrl, """{"kind":"$kind","activeId":"words"}"""))
            }
            val observed = Json.parseToJsonElement(fixture.observations()).jsonObject
            val counts = observed.getValue("kinds").jsonObject
            compositionKinds.forEach { kind -> assertEquals(1, counts.getValue(kind).jsonPrimitive.int) }
            assertFalse(counts.containsKey("input"))
        }
    }

    @Test
    fun `timeline keeps the first trusted focused input separate from page readiness`() {
        SourceBrowserInputFixture().use { fixture ->
            fun timeline() = Json.parseToJsonElement(fixture.observations()).jsonObject
                .getValue("firstObservedMicros").jsonObject
            assertTrue(timeline().isEmpty())
            assertEquals(204, post(fixture.eventsUrl, """{"kind":"ready"}"""))
            val ready = timeline().getValue("ready").jsonPrimitive.content.toLong()
            assertEquals(204, post(fixture.eventsUrl, """{"kind":"input","activeId":"words"}"""))
            assertFalse(timeline().containsKey("input"))
            fun focused(kind: String) = post(
                fixture.eventsUrl,
                """{"kind":"$kind","activeId":"words","activeTag":"INPUT","documentFocused":true,"trusted":true}""",
            )
            assertEquals(204, focused("focusin"))
            assertEquals(204, focused("input"))
            val first = timeline()
            assertTrue(first.getValue("focusin").jsonPrimitive.content.toLong() >= ready)
            assertTrue(first.getValue("input").jsonPrimitive.content.toLong() >=
                first.getValue("focusin").jsonPrimitive.content.toLong())
            assertEquals(204, focused("input"))
            assertEquals(first, timeline())
        }
    }

    @Test
    fun `invalid or over budget event bodies never count as input`() {
        SourceBrowserInputFixture().use { fixture ->
            assertEquals(400, post(fixture.eventsUrl, "not-json"))
            assertEquals(400, post(fixture.eventsUrl, """{"kind":"unknown"}"""))
            assertEquals(413, post(fixture.eventsUrl, "x".repeat(4097)))
            assertEquals(
                0,
                Json.parseToJsonElement(fixture.observations()).jsonObject.getValue("accepted").jsonPrimitive.int,
            )
        }
    }

    @Test
    fun `metadata is opt in and close requires the real POST action`() {
        SourceBrowserInputFixture().use { fixture ->
            assertEquals(
                503,
                client.newCall(Request.Builder().url(fixture.metadataUrl).build()).execute().use {
                    it.code
                },
            )
            fixture.metadataProvider = { """{"ready":true}""" }
            assertEquals(
                """{"ready":true}""",
                client.newCall(Request.Builder().url(fixture.metadataUrl).build()).execute().use {
                    it.body.string()
                },
            )
            assertEquals(405, client.newCall(Request.Builder().url(fixture.closeUrl).build()).execute().use { it.code })
            assertFalse(fixture.closeRequested.isCompleted)
            assertEquals(200, post(fixture.closeUrl, ""))
            assertTrue(fixture.closeRequested.isCompleted)
        }
    }

    @Test
    fun `opt in waits for the first navigation then releases the real HTML once`() {
        SourceBrowserInputFixture(holdPageResponse = true).use { fixture ->
            assertEquals(409, post(fixture.releaseUrl, ""))
            val request = Request.Builder().url(fixture.url).build()
            val response = CompletableFuture.supplyAsync {
                client.newCall(request).execute().use { it.code to it.body.string() }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!fixture.pageWaitingForRelease && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(fixture.pageWaitingForRelease)
            assertFalse(response.isDone)
            val getRelease = Request.Builder().url(fixture.releaseUrl).build()
            assertEquals(405, client.newCall(getRelease).execute().use { it.code })
            assertEquals(204, post(fixture.releaseUrl, ""))
            val (code, body) = response.get(3, TimeUnit.SECONDS)
            assertEquals(200, code)
            assertTrue(body.contains("SB-01 原生输入夹具"))
            assertFalse(fixture.pageWaitingForRelease)
            assertEquals(409, post(fixture.releaseUrl, ""))
        }
    }
}
