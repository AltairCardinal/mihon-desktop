package eu.kanade.tachiyomi.network

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Cookie
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class DesktopCookieApplyStoreTest {
    @Test
    fun `an admitted HTTP response cannot overwrite committed material Cookie before settlement`(
        @TempDir root: Path,
    ) {
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/protected")
            val jar = DesktopCookieJar(root.resolve("cookies.json").toFile())
            jar.receiveSetCookie(url, listOf("sid=before; Max-Age=3600; SameSite=Lax; Path=/"))
            val request = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).cookieJar(jar)
                .callTimeout(10, TimeUnit.SECONDS).build()
                .newCall(Request.Builder().url(url).build())
            val response = CompletableFuture.supplyAsync { runCatching { request.execute().use { it.code } } }
            try {
                val admitted = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("sid=before", admitted.headers["Cookie"])
                val base = jar.snapshot(CookieScope("mixed-site", setOf(url.host)))
                val web = base.copy(cookies = base.cookies.map { it.copy(value = "after") })
                val prepared = assertInstanceOf(
                    CookieApplyPrepareResult.Prepared::class.java,
                    jar.prepareWithMaterial("mixed-op", null, base, web, "mixed-material"),
                )
                assertInstanceOf(CookieApplyCommitResult.Committed::class.java, jar.commit(prepared.record))
                server.enqueue(
                    MockResponse.Builder().addHeader("Set-Cookie", "sid=late-old; Max-Age=3600; Path=/").build(),
                )
                assertInstanceOf(IOException::class.java, response.get(5, TimeUnit.SECONDS).exceptionOrNull())
                val target = assertInstanceOf(CookieApplyInspection.Target::class.java, jar.inspect("mixed-op"))
                assertTrue(target.committed)
                assertEquals("after", target.snapshot.cookies.single().value)
                assertTrue(jar.finish(target.record, target.snapshot))
                assertEquals("after", jar.get(url).single().value)
            } finally {
                request.cancel()
            }
        }
    }

    @Test
    fun `material receipt survives marker loss and settles under the reopened participant`(@TempDir root: Path) =
        runBlocking {
            val file = root.resolve("cookies.json").toFile()
            val url = okhttp3.HttpUrl.Builder().scheme("https").host("example.com").build()
            val jar = DesktopCookieJar(file)
            jar.receiveSetCookie(url, listOf("sid=before; Path=/; Max-Age=3600; SameSite=Strict"))
            val base = jar.snapshot(CookieScope("material-scope", setOf(url.host)))
            val web = base.copy(cookies = base.cookies.map { it.copy(value = "after") })
            val prepared = assertInstanceOf(
                CookieApplyPrepareResult.Prepared::class.java,
                jar.prepareWithMaterial("material-op", null, base, web, "material-owner"),
            )
            assertInstanceOf(CookieApplyCommitResult.Committed::class.java, jar.commit(prepared.record))
            assertEquals(
                "3",
                Json.parseToJsonElement(file.readText()).jsonObject.getValue("formatVersion").jsonPrimitive.content,
            )
            Files.delete(root.resolve("cookies.json.apply-journal/prepared.json"))
            val reopened = DesktopCookieJar(file)
            assertThrows(IOException::class.java) { reopened.get(url) }
            val proof = assertInstanceOf(CookieApplyInspection.Target::class.java, reopened.inspect("material-op"))
            assertEquals("material-owner", proof.record.materialParticipantId)
            assertEquals(true, proof.committed)
            val calls = mutableListOf<Pair<String, Boolean>>()
            val participant = CookieApplyMaterialParticipant { operation, committed ->
                calls += operation to committed
                true
            }
            val transaction = CookieApplyTransaction(reopened, { null }, materialParticipantResolver = { participant })
            assertInstanceOf(CookieApplyResult.Applied::class.java, transaction.recover())
            assertEquals(listOf("material-op" to true), calls)
            assertEquals("after", reopened.get(url).single().value)
            assertEquals(
                "2",
                Json.parseToJsonElement(file.readText()).jsonObject.getValue("formatVersion").jsonPrimitive.content,
            )
        }

    @Test
    fun `material pending receipt with downgraded master format blocks actual HTTP`(@TempDir root: Path) {
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(MockResponse())
            val url = server.url("/protected")
            val file = root.resolve("cookies.json").toFile()
            val jar = DesktopCookieJar(file)
            jar.receiveSetCookie(url, listOf("sid=before; Path=/; Max-Age=3600; SameSite=Strict"))
            val base = jar.snapshot(CookieScope("material-scope", setOf(url.host)))
            val web = base.copy(cookies = base.cookies.map { it.copy(value = "after") })
            val prepared = assertInstanceOf(
                CookieApplyPrepareResult.Prepared::class.java,
                jar.prepareWithMaterial("material-op", null, base, web, "material-owner"),
            )
            assertInstanceOf(CookieApplyCommitResult.Committed::class.java, jar.commit(prepared.record))
            Files.delete(root.resolve("cookies.json.apply-journal/prepared.json"))
            val original = Json.parseToJsonElement(file.readText()).jsonObject
            file.writeText(
                buildJsonObject {
                    original.forEach { (key, value) -> if (key != "formatVersion") put(key, value) }
                    put("formatVersion", 2)
                }.toString(),
                Charsets.UTF_8,
            )
            val reopened = DesktopCookieJar(file)
            assertThrows(IOException::class.java) {
                OkHttpClient.Builder().proxy(Proxy.NO_PROXY).cookieJar(reopened).build()
                    .newCall(Request.Builder().url(url).build()).execute().close()
            }
            assertInstanceOf(CookieApplyStatus.RepairRequired::class.java, reopened.status.value)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun `restarted pending receipt restores current persistent authority without resurrecting session secrets`(
        @TempDir root: Path,
    ) {
        val file = root.resolve("cookies.json").toFile()
        val url = okhttp3.HttpUrl.Builder().scheme("https").host("example.com").build()
        val jar = DesktopCookieJar(file)
        jar.receiveSetCookie(url, listOf("sid=persistent-before; Path=/; Max-Age=3600; SameSite=Strict"))
        val base = jar.snapshot(CookieScope("scope-1", setOf(url.host)))
        val session =
            SessionCookie(
                "session",
                "session-only-never-durable",
                url.host,
                true,
                "/",
                null,
                false,
                true,
                SessionCookieSameSite.STRICT,
                partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
            )
        val web = base.copy(cookies = base.cookies.map { it.copy(value = "persistent-after") } + session)
        val prepared =
            assertInstanceOf(
                CookieApplyPrepareResult.Prepared::class.java,
                jar.prepare("op-1", "projection-1", base, web),
            )
        assertInstanceOf(CookieApplyCommitResult.Committed::class.java, jar.commit(prepared.record))
        assertThrows(IOException::class.java) { jar.get(url) }
        val metadata = root.resolve("cookies.json.apply-journal").toFile().listFiles().orEmpty().filter {
            it.isFile
        }.joinToString { it.readText(Charsets.UTF_8) }
        assertEquals(
            false,
            metadata.contains("persistent-before") || metadata.contains("persistent-after") ||
                metadata.contains(session.value),
        )
        assertEquals(false, file.readText(Charsets.UTF_8).contains(session.value))
        val reopened = DesktopCookieJar(file)
        val target = assertInstanceOf(CookieApplyInspection.Target::class.java, reopened.inspect("op-1"))
        assertEquals(listOf("sid"), target.snapshot.cookies.map { it.name })
        assertEquals("persistent-after", target.snapshot.cookies.single().value)
        assertEquals(true, target.committed)
        assertEquals(true, reopened.finish(target.record, target.snapshot))
        assertEquals("persistent-after", reopened.get(url).single().value)
        assertEquals(CookieApplyStatus.Ready, DesktopCookieJar(file).status.value)
    }

    @Test
    fun `failed commit and failed compensation remain gated until exact durable receipt recovery`(@TempDir root: Path) {
        val file = root.resolve("cookies.json").toFile()
        val url = okhttp3.HttpUrl.Builder().scheme("https").host("example.com").build()
        DesktopCookieJar(file).receiveSetCookie(url, listOf("sid=before; Path=/; Max-Age=3600; SameSite=Strict"))
        val jar = DesktopCookieJar(
            file,
            { source, target ->
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                throw IOException("reported after replacement")
            },
            { _, _ -> throw IOException("controlled compensation failure") },
        )
        val base = jar.snapshot(CookieScope("scope-1", setOf(url.host)))
        val session =
            SessionCookie(
                "session",
                "memory-only-secret",
                url.host,
                true,
                "/",
                null,
                false,
                true,
                SessionCookieSameSite.STRICT,
                partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
            )
        val web = base.copy(cookies = base.cookies.map { it.copy(value = "durable-after") } + session)
        val prepared =
            assertInstanceOf(
                CookieApplyPrepareResult.Prepared::class.java,
                jar.prepare("op-1", "projection-1", base, web),
            )
        assertEquals(CookieApplyCommitResult.RepairRequired, jar.commit(prepared.record))
        assertThrows(IOException::class.java) { jar.get(url) }
        val live = assertInstanceOf(CookieApplyInspection.Target::class.java, jar.inspect("op-1"))
        assertEquals(session.value, live.snapshot.cookies.single { it.name == "session" }.value)
        assertEquals(false, file.readText(Charsets.UTF_8).contains(session.value))
        val restarted = DesktopCookieJar(file)
        val target = assertInstanceOf(CookieApplyInspection.Target::class.java, restarted.inspect("op-1"))
        assertEquals(listOf("durable-after"), target.snapshot.cookies.map { it.value })
        assertEquals(true, target.committed)
        assertEquals(true, restarted.finish(target.record, target.snapshot))
        assertEquals("durable-after", restarted.get(url).single().value)
        assertEquals(false, root.toFile().listFiles().orEmpty().any { it.extension == "tmp" })
    }

    @Test
    fun `pending marker with missing or corrupt master blocks even unrelated actual HTTP`(@TempDir root: Path) {
        assertAll(
            listOf(false, true).map { corrupt ->
                org.junit.jupiter.api.function.Executable {
                    MockWebServer().also { it.start() }.use { server ->
                        server.enqueue(MockResponse())
                        val directory = root.resolve(if (corrupt) "corrupt" else "missing").toFile().also {
                            it.mkdirs()
                        }
                        val file = directory.resolve("cookies.json")
                        val url = server.url("/")
                        val jar = DesktopCookieJar(file)
                        jar.receiveSetCookie(url, listOf("sid=before; Path=/; Max-Age=3600; SameSite=Strict"))
                        val base = jar.snapshot(CookieScope("scope-1", setOf(url.host)))
                        val prepared =
                            assertInstanceOf(
                                CookieApplyPrepareResult.Prepared::class.java,
                                jar.prepare(
                                    "op-1",
                                    "projection-1",
                                    base,
                                    base.copy(
                                        cookies = base.cookies.map {
                                            it.copy(value = "after")
                                        },
                                    ),
                                ),
                            )
                        assertInstanceOf(CookieApplyCommitResult.Committed::class.java, jar.commit(prepared.record))
                        if (corrupt) file.writeText("damaged", Charsets.UTF_8) else check(file.delete())
                        val reopened = DesktopCookieJar(file)
                        val other = url.newBuilder().host("other.test").build()
                        val client = OkHttpClient.Builder().cookieJar(reopened).proxy(Proxy.NO_PROXY).dns {
                            listOf(InetAddress.getLoopbackAddress())
                        }.build()
                        assertThrows(IOException::class.java) {
                            client.newCall(Request.Builder().url(other).build()).execute().close()
                        }
                        assertEquals(0, server.requestCount)
                        assertInstanceOf(CookieApplyInspection.RepairRequired::class.java, reopened.inspect())
                        assertEquals(false, file.exists() && file.readText(Charsets.UTF_8).contains("after"))
                    }
                }
            },
        )
    }

    @Test
    fun `foreign pending profile permits unrelated real HTTP Cookie refresh without changing the owner scope`(
        @TempDir root: Path,
    ) {
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(
                MockResponse.Builder().addHeader(
                    "Set-Cookie",
                    "refresh=latest; Path=/; Max-Age=3600; SameSite=Strict",
                ).build(),
            )
            val reader = server.url("/").newBuilder().host("reader.example.com").build()
            val other = reader.newBuilder().host("other.test").build()
            val file = root.resolve("cookies.json").toFile()
            val owner = DesktopCookieJar(file)
            owner.receiveSetCookie(reader, listOf("sid=before; Path=/; Max-Age=3600"))
            owner.receiveSetCookie(other, listOf("refresh=before; Path=/; Max-Age=3600"))
            val base = owner.snapshot(CookieScope("scope-1", setOf(reader.host)))
            val session =
                SessionCookie(
                    "live",
                    "original-session",
                    reader.host,
                    true,
                    "/",
                    null,
                    false,
                    true,
                    SessionCookieSameSite.STRICT,
                    partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
                )
            val web = base.copy(cookies = base.cookies.map { it.copy(value = "after") } + session)
            val prepared =
                assertInstanceOf(
                    CookieApplyPrepareResult.Prepared::class.java,
                    owner.prepare("op-1", "projection-1", base, web),
                )
            assertInstanceOf(CookieApplyCommitResult.Committed::class.java, owner.commit(prepared.record))
            owner.saveFromResponse(
                reader,
                listOf(
                    Cookie.Builder().name(
                        "live",
                    ).value("current-session").hostOnlyDomain(reader.host).path("/").sameSite("Strict").build(),
                ),
            )
            val foreign = DesktopCookieJar(file)
            val client = OkHttpClient.Builder().cookieJar(foreign).proxy(Proxy.NO_PROXY).dns {
                listOf(InetAddress.getLoopbackAddress())
            }.build()
            val code = runCatching {
                client.newCall(Request.Builder().url(other).build()).execute().use { it.code }
            }.getOrDefault(-1)
            val target = assertInstanceOf(CookieApplyInspection.Target::class.java, owner.inspect("op-1"))
            assertAll(
                { assertEquals(200, code) },
                {
                    assertEquals(
                        "latest",
                        DesktopCookieJar(file).snapshot(CookieScope("other", setOf(other.host))).cookies.single().value,
                    )
                },
                { assertEquals("after", target.snapshot.cookies.single { it.name == "sid" }.value) },
                { assertEquals("current-session", target.snapshot.cookies.single { it.name == "live" }.value) },
                { assertEquals(true, owner.status.value.blocks(reader)) },
                { assertEquals("projection-1", target.record.projectionId) },
            )
        }
    }

    @Test
    fun `normal pending scope rejection leaves unrelated actual HTTP refresh available`(@TempDir root: Path) {
        assertAll(
            listOf(false, true).map { rejectWrite ->
                org.junit.jupiter.api.function.Executable {
                    MockWebServer().also { it.start() }.use { server ->
                        server.enqueue(
                            MockResponse.Builder().addHeader(
                                "Set-Cookie",
                                "refresh=latest; Path=/; Max-Age=3600",
                            ).build(),
                        )
                        val reader = server.url("/").newBuilder().host("reader.example.com").build()
                        val other = reader.newBuilder().host("other.test").build()
                        val directory = root.resolve(if (rejectWrite) "write" else "read").toFile().also { it.mkdirs() }
                        val file = directory.resolve("cookies.json")
                        val owner = DesktopCookieJar(file)
                        owner.receiveSetCookie(reader, listOf("sid=before; Path=/; Max-Age=3600; SameSite=Strict"))
                        val base = owner.snapshot(CookieScope("scope-1", setOf(reader.host)))
                        val prepared = assertInstanceOf(
                            CookieApplyPrepareResult.Prepared::class.java,
                            owner.prepare(
                                "op-1",
                                "projection-1",
                                base,
                                base.copy(
                                    cookies = base.cookies.map {
                                        it.copy(value = "after")
                                    },
                                ),
                            ),
                        )
                        assertInstanceOf(CookieApplyCommitResult.Committed::class.java, owner.commit(prepared.record))
                        val jar = if (rejectWrite) DesktopCookieJar(file) else owner
                        val client = OkHttpClient.Builder().cookieJar(jar).proxy(Proxy.NO_PROXY)
                            .dns { listOf(InetAddress.getLoopbackAddress()) }.build()
                        if (rejectWrite) {
                            assertThrows(IOException::class.java) {
                                jar.saveFromResponse(
                                    reader,
                                    listOf(
                                        Cookie.Builder().name("sid").value("rejected")
                                            .hostOnlyDomain(reader.host).path("/").build(),
                                    ),
                                )
                            }
                        } else {
                            assertThrows(IOException::class.java) {
                                client.newCall(Request.Builder().url(reader).build()).execute().close()
                            }
                        }
                        assertEquals(0, server.requestCount)
                        assertInstanceOf(CookieApplyStatus.Blocked::class.java, jar.status.value)
                        client.newCall(Request.Builder().url(other).build()).execute().use {
                            assertEquals(200, it.code)
                        }
                        assertEquals(1, server.requestCount)
                        assertEquals("latest", jar.get(other).single().value)
                        assertInstanceOf(CookieApplyStatus.Blocked::class.java, jar.status.value)
                        assertTrue(jar.status.value.blocks(reader))
                        assertEquals("after", jar.snapshot(base.scope).cookies.single().value)
                    }
                }
            },
        )
    }

    @Test
    fun `pending HTTP session persistence failure cannot resurrect the original browser proposal`(@TempDir root: Path) {
        assertAll(
            { readyDrift(root.resolve("ready")) },
            { pendingSessionFailure(root.resolve("pending")) },
        )
    }

    private fun readyDrift(root: Path) {
        Files.createDirectories(root)
        var fail = false
        val file = root.resolve("cookies.json").toFile()
        val jar = DesktopCookieJar(file) { source, target ->
            if (fail) throw IOException("controlled write failure")
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        val url = okhttp3.HttpUrl.Builder().scheme("https").host("example.com").build()
        jar.receiveSetCookie(url, listOf("sid=on-disk; Max-Age=3600; Path=/"))
        fail = true
        jar.saveFromResponse(
            url,
            listOf(
                Cookie.Builder().name(
                    "sid",
                ).value(
                    "only-in-ram",
                ).hostOnlyDomain(url.host).path("/").expiresAt(System.currentTimeMillis() + 3600000).build(),
            ),
        )
        val base = jar.snapshot(CookieScope("scope-1", setOf(url.host)))
        val web = base.copy(
            cookies = base.cookies.map {
                it.copy(
                    value = "browser",
                    sameSite = SessionCookieSameSite.STRICT,
                    partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
                )
            },
        )
        val result = jar.prepare("op-drift", "projection-1", base, web)
        assertAll(
            { assertEquals(CookieApplyPrepareResult.StorageFailure, result) },
            { assertEquals(CookieApplyStatus.Ready, jar.status.value) },
            { assertEquals(base.cookies, jar.snapshot(base.scope).cookies) },
            {
                assertEquals(
                    null,
                    DesktopCookieApplyJournal(root.resolve("cookies.json.apply-journal").toFile()).read(),
                )
            },
        )
    }

    private fun pendingSessionFailure(root: Path) {
        Files.createDirectories(root)
        val file = root.resolve("cookies.json").toFile()
        var fail = false
        val jar = DesktopCookieJar(file) { source, target ->
            if (fail) throw IOException("controlled write failure")
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        val url = okhttp3.HttpUrl.Builder().scheme("https").host("example.com").build()
        jar.receiveSetCookie(url, listOf("persistent=old; Max-Age=3600; Path=/"))
        val base = jar.snapshot(CookieScope("scope-1", setOf(url.host)))
        val session =
            SessionCookie(
                "sid",
                "original-proposal",
                url.host,
                true,
                "/",
                null,
                false,
                true,
                SessionCookieSameSite.UNSPECIFIED,
                partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
            )
        val prepared =
            assertInstanceOf(
                CookieApplyPrepareResult.Prepared::class.java,
                jar.prepare(
                    "op-1",
                    "projection-1",
                    base,
                    base.copy(
                        cookies =
                        base.cookies + session,
                    ),
                ),
            )
        assertInstanceOf(CookieApplyCommitResult.Committed::class.java, jar.commit(prepared.record))
        jar.saveFromResponse(
            url,
            listOf(
                Cookie.Builder().name("sid").value("latest-http-session").hostOnlyDomain(url.host).path("/").build(),
            ),
        )
        val before = file.readBytes()
        fail = true
        val error = runCatching {
            jar.saveFromResponse(
                url,
                listOf(Cookie.Builder().name("sid").value("").hostOnlyDomain(url.host).path("/").expiresAt(0).build()),
            )
        }.exceptionOrNull()
        val target = assertInstanceOf(CookieApplyInspection.Target::class.java, jar.inspect("op-1"))
        assertAll(
            { assertInstanceOf(IOException::class.java, error) },
            { assertEquals("latest-http-session", target.snapshot.cookies.single { it.name == "sid" }.value) },
            { assertTrue(before.contentEquals(file.readBytes())) },
        )
    }

    @Test
    fun `inflight HTTP parent Cookie broadens the pending sibling gate before another real request`(
        @TempDir root: Path,
    ) {
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(MockResponse())
            server.enqueue(MockResponse())
            val reader = server.url("/").newBuilder().host("reader.example.com").build()
            val sibling = reader.newBuilder().host("auth.example.com").build()
            val other = reader.newBuilder().host("other.test").build()
            val jar = DesktopCookieJar(root.resolve("cookies.json").toFile())
            jar.receiveSetCookie(reader, listOf("sid=before; Path=/; Max-Age=3600"))
            val base = jar.snapshot(CookieScope("scope-1", setOf(reader.host)))
            val web = base.copy(cookies = base.cookies.map { it.copy(value = "after") })
            val prepared =
                assertInstanceOf(
                    CookieApplyPrepareResult.Prepared::class.java,
                    jar.prepare("op-1", "projection-1", base, web),
                )
            assertInstanceOf(CookieApplyCommitResult.Committed::class.java, jar.commit(prepared.record))
            // The response callback belongs to a request admitted before the gate was claimed.
            jar.saveFromResponse(
                reader,
                listOf(Cookie.Builder().name("shared").value("parent-secret").domain("example.com").path("/").build()),
            )
            val client = OkHttpClient.Builder().cookieJar(jar).proxy(Proxy.NO_PROXY).dns {
                listOf(InetAddress.getLoopbackAddress())
            }.build()
            val denied = runCatching {
                client.newCall(Request.Builder().url(sibling).build()).execute().close()
            }.exceptionOrNull()
            val allowed = client.newCall(Request.Builder().url(other).build()).execute().use { it.code }
            assertAll(
                { assertInstanceOf(IOException::class.java, denied) },
                { assertEquals(200, allowed) },
                { assertEquals(1, server.requestCount) },
            )
        }
    }

    @Test
    fun `invalid opaque recovery reference has no side effects and actual HTTP stays available`(@TempDir root: Path) {
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(MockResponse())
            val url = server.url("/")
            val jar = DesktopCookieJar(root.resolve("cookies.json").toFile())
            jar.receiveSetCookie(url, listOf("sid=before; Max-Age=3600; Path=/"))
            val baseline = jar.snapshot(CookieScope("valid public id", setOf(url.host)))
            val web = baseline.copy(cookies = baseline.cookies.map { it.copy(value = "after") })
            val result = jar.prepare("op-1", "projection-1", baseline, web)
            val code = runCatching {
                OkHttpClient.Builder().cookieJar(
                    jar,
                ).build().newCall(Request.Builder().url(url).build()).execute().use {
                    it.code
                }
            }.getOrDefault(-1)
            assertAll(
                { assertEquals(CookieApplyPrepareResult.Rejected(CookieRejection.InvalidSnapshot), result) },
                { assertEquals(CookieApplyStatus.Ready, jar.status.value) },
                { assertEquals(200, code) },
            )
        }
    }

    @Test
    fun `reopened foreign marker blocks actual HTTP before any Cookie header reaches a server`(@TempDir root: Path) {
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(MockResponse())
            val file = root.resolve("cookies.json").toFile()
            val url = server.url("/protected")
            DesktopCookieJar(file).receiveSetCookie(url, listOf("sid=old-secret; Max-Age=3600; Path=/"))
            val record =
                CookieApplyRecord(
                    "op-1",
                    CookieScope("scope-1", setOf(url.host)),
                    setOf(CookieApplyDomain(url.host, false)),
                    CookieApplyPhase.Prepared,
                    "projection-1",
                )
            DesktopCookieApplyJournal(root.resolve("cookies.json.apply-journal").toFile()).compareAndSet(null, record)
            val jar = DesktopCookieJar(file)
            val client = OkHttpClient.Builder().cookieJar(jar).build()
            assertThrows(IOException::class.java) {
                client.newCall(Request.Builder().url(url).build()).execute().close()
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun `prepare and commit persist a pending operation receipt with the complete authority`(@TempDir root: Path) {
        val jar = DesktopCookieJar(root.resolve("cookies.json").toFile())
        val url = okhttp3.HttpUrl.Builder().scheme("https").host("example.com").build()
        jar.receiveSetCookie(url, listOf("sid=before; Max-Age=3600; Path=/"))
        val baseline = jar.snapshot(CookieScope("scope-1", setOf(url.host)))
        val web = baseline.copy(cookies = baseline.cookies.map { it.copy(value = "after") })
        val prepared =
            assertInstanceOf(
                CookieApplyPrepareResult.Prepared::class.java,
                jar.prepare("op-1", "projection-1", baseline, web),
            )
        assertInstanceOf(CookieApplyCommitResult.Committed::class.java, jar.commit(prepared.record))
        val reopened = DesktopCookieJar(root.resolve("cookies.json").toFile())
        val pending = assertInstanceOf(CookieApplyInspection.Target::class.java, reopened.inspect("op-1"))
        assertEquals(true, pending.committed)
        assertEquals("after", pending.snapshot.cookies.single().value)
    }
}
