package eu.kanade.tachiyomi.network

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

class DesktopCookieJarSessionTest {
    @Test
    fun `real HTTP mutation invalidates a stale browser compare and set`() {
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(MockResponse.Builder().addHeader("Set-Cookie", "sid=before; Max-Age=3600; Path=/").build())
            server.enqueue(
                MockResponse.Builder().addHeader("Set-Cookie", "sid=latest-http; Max-Age=3600; Path=/").build(),
            )
            val jar = DesktopCookieJar()
            val client = OkHttpClient.Builder().cookieJar(jar).build()
            val url = server.url("/login")
            val scope = CookieScope("fixture", setOf(url.host))
            client.newCall(Request.Builder().url(url).build()).execute().close()
            val baseline = jar.snapshot(scope)
            client.newCall(Request.Builder().url(url).build()).execute().close()
            val browser = baseline.cookies.single().copy(
                value = "stale-browser",
                sameSite = SessionCookieSameSite.UNSPECIFIED,
            )
            val proposal = CookieMergeResult.Merged(
                listOf(browser),
                CookieDelta(listOf(CookieChange.Upsert(browser))),
                baseline.revision,
                baseline.epoch,
            )

            assertEquals(CookieCommitResult.Stale, jar.compareAndSet(scope, proposal))
            assertEquals("latest-http", jar.get(url).single().value)
        }
    }

    @Test
    fun `shared reconcile preserves HTTP refresh on another key and conflicts on the same key`() {
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/account")
            val scope = CookieScope("http", setOf(url.host))
            val jar = DesktopCookieJar()
            assertEquals(
                RawCookieResult.Applied(2),
                jar.receiveSetCookie(url, listOf("login=before; Path=/", "refresh=before; Path=/")),
            )
            val baseline = jar.snapshot(scope)
            val web = baseline.copy(
                cookies = baseline.cookies.map {
                    if (it.name ==
                        "login"
                    ) {
                        it.copy(value = "browser")
                    } else {
                        it
                    }
                },
            )
            server.enqueue(MockResponse.Builder().addHeader("Set-Cookie", "refresh=http-latest; Path=/").build())
            val client = OkHttpClient.Builder().cookieJar(jar).build()
            client.newCall(Request.Builder().url(url).build()).execute().close()
            assertInstanceOf(CookieCommitResult.Committed::class.java, jar.reconcile(baseline, web))
            assertEquals(
                mapOf("login" to "browser", "refresh" to "http-latest"),
                jar.get(url).associate {
                    it.name to
                        it.value
                },
            )
            val nextBase = jar.snapshot(scope)
            val nextWeb = nextBase.copy(
                cookies = nextBase.cookies.map {
                    if (it.name ==
                        "login"
                    ) {
                        it.copy(value = "other-browser")
                    } else {
                        it
                    }
                },
            )
            server.enqueue(MockResponse.Builder().addHeader("Set-Cookie", "login=other-http; Path=/").build())
            client.newCall(Request.Builder().url(url).build()).execute().close()
            assertInstanceOf(CookieCommitResult.Conflict::class.java, jar.reconcile(nextBase, nextWeb))
            assertEquals("other-http", jar.get(url).single { it.name == "login" }.value)
        }
    }

    @Test
    fun `scope clear epochs reject old imports while unrelated clear keeps the epoch`() {
        val jar = DesktopCookieJar()
        val url = "https://reader.example.com/account".toHttpUrl()
        val scope = CookieScope("site", setOf(url.host))
        jar.receiveSetCookie(url, listOf("sid=before; Path=/"))
        val baseline = jar.snapshot(scope)
        jar.clearDomains(setOf("other.test"))
        val current = jar.snapshot(scope)
        assertEquals(baseline.epoch, current.epoch)
        assertTrue(current.revision > baseline.revision)
        assertInstanceOf(
            CookieCommitResult.Committed::class.java,
            jar.compareAndSet(scope, proposal(current, baseline.cookies)),
        )
        jar.clearDomains(setOf("example.com"))
        val cleared = jar.snapshot(scope)
        assertTrue(cleared.epoch != baseline.epoch)
        assertEquals(
            CookieCommitResult.Stale,
            jar.compareAndSet(scope, proposal(cleared, baseline.cookies).copy(epoch = baseline.epoch)),
        )
        assertTrue(jar.get(url).isEmpty())
        val beforeGlobal = jar.snapshot(scope)
        jar.clear()
        assertTrue(beforeGlobal.epoch != jar.snapshot(scope).epoch)
    }

    @Test
    fun `raw attributes and persistent revision survive restart without persisting session secrets`(
        @TempDir root: Path,
    ) {
        val file = root.resolve("cookies.json").toFile()
        val url = "https://reader.example.com/account".toHttpUrl()
        val scope = CookieScope("site", setOf(url.host))
        val jar = DesktopCookieJar(file)
        assertEquals(
            RawCookieResult.Applied(2),
            jar.receiveSetCookie(
                url,
                listOf(
                    "sid=persistent-secret; Path=/account; Max-Age=3600; Secure; HttpOnly; SameSite = Strict",
                    "session=session-only-secret; Path=/; SameSite=Lax",
                ),
            ),
        )
        val before = jar.snapshot(scope)
        assertTrue(before.cookies.single { it.name == "sid" }.hostOnly)
        assertEquals(SessionCookieSameSite.STRICT, before.cookies.single { it.name == "sid" }.sameSite)
        assertEquals(
            RawCookieResult.NeedsAdapter,
            jar.receiveSetCookie(url, listOf("partition=blocked; Secure; Partitioned = yes")),
        )
        assertFalse(jar.get(url).any { it.name == "partition" })
        assertFalse(file.readText(Charsets.UTF_8).contains("session-only-secret"))
        val restored = DesktopCookieJar(file).snapshot(scope)
        assertEquals(before.revision, restored.revision)
        assertTrue(before.epoch != restored.epoch)
        assertEquals(listOf("sid"), restored.cookies.map { it.name })
        assertEquals(SessionCookieSameSite.STRICT, restored.cookies.single().sameSite)
        assertTrue(restored.cookies.single().secure && restored.cookies.single().httpOnly)
        assertEquals(
            CookieCommitResult.Stale,
            DesktopCookieJar(file).compareAndSet(scope, proposal(before, before.cookies)),
        )
        assertFalse(before.toString().contains("secret"))
    }

    @Test
    fun `legacy JSON and direct OkHttp cookies retain unknown attribute knowledge`(@TempDir root: Path) {
        val file = root.resolve("legacy.json").toFile()
        file.writeText(
            """{"example.com":[{"name":"legacy","value":"old","domain":"example.com","path":"/","expiresAt":253402300799000,"secure":false,"httpOnly":false}]}""",
            Charsets.UTF_8,
        )
        val jar = DesktopCookieJar(file)
        val url = "https://example.com/".toHttpUrl()
        val scope = CookieScope("legacy", setOf(url.host))
        assertEquals(SessionCookieSameSite.UNKNOWN, jar.snapshot(scope).cookies.single().sameSite)
        jar.saveFromResponse(
            url,
            listOf(Cookie.Builder().name("direct").value("value").hostOnlyDomain(url.host).build()),
        )
        assertEquals(SessionCookieSameSite.UNKNOWN, jar.snapshot(scope).cookies.single { it.name == "direct" }.sameSite)
        val snapshot = jar.snapshot(scope)
        val changed = snapshot.cookies.map { if (it.name == "direct") it.copy(value = "changed-unknown") else it }
        assertEquals(
            CookieCommitResult.Rejected(CookieRejection.NeedsAdapter),
            jar.compareAndSet(scope, proposal(snapshot, changed)),
        )
    }

    @Test
    fun `late CAS persistence failure restores old cookies metadata revision and exact file`(@TempDir root: Path) {
        val file = root.resolve("cookies.json").toFile()
        val url = "https://example.com/".toHttpUrl()
        val scope = CookieScope("site", setOf(url.host))
        DesktopCookieJar(file).receiveSetCookie(url, listOf("sid=old-secret; Max-Age=3600; SameSite=Strict; Secure"))
        val beforeBytes = file.readBytes()
        val jar = DesktopCookieJar(file) { source, target ->
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            throw IOException("controlled failure after replacement")
        }
        val before = jar.snapshot(scope)
        val next = before.cookies.map { it.copy(value = "uncommitted-secret", sameSite = SessionCookieSameSite.LAX) }
        assertEquals(CookieCommitResult.PersistenceFailure, jar.compareAndSet(scope, proposal(before, next)))
        val after = jar.snapshot(scope)
        assertEquals(before.revision, after.revision)
        assertEquals(before.cookies, after.cookies)
        assertTrue(beforeBytes.contentEquals(file.readBytes()))
        assertEquals(before.cookies, DesktopCookieJar(file).snapshot(scope).cookies)
        assertTrue(root.toFile().listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    private fun proposal(snapshot: CookieSnapshot, cookies: List<SessionCookie>) = CookieMergeResult.Merged(
        cookies,
        CookieDelta(emptyList()),
        snapshot.revision,
        snapshot.epoch,
    )

    @Test
    fun `invalid versioned store cannot publish a partial restored group`(@TempDir root: Path) {
        val file = root.resolve("cookies.json").toFile()
        file.writeText(
            """{"formatVersion":2,"revision":8,"clearSequence":2,"globalClearGeneration":2,"domainClearGenerations":{},"lastOrigin":"Browser","cookies":{"example.com":[{"name":"first","value":"secret","domain":"example.com","path":"/","expiresAt":253402300799000,"secure":false,"httpOnly":false},{"name":"second","value":"secret","domain":"invalid host","path":"/","expiresAt":253402300799000,"secure":false,"httpOnly":false}]}}""",
            Charsets.UTF_8,
        )
        val snapshot = DesktopCookieJar(file).snapshot(CookieScope("site", setOf("example.com")))
        assertTrue(snapshot.cookies.isEmpty(), "a failed restore must not expose the first cookie of a broken group")
        assertEquals(0L, snapshot.revision)
    }

    @Test
    fun `raw response duplicate identities use the final header`() {
        val url = "https://example.com/".toHttpUrl()
        val jar = DesktopCookieJar()
        assertEquals(
            RawCookieResult.Applied(1),
            jar.receiveSetCookie(
                url,
                listOf(
                    "sid=earlier; Path=/; SameSite=Lax",
                    "sid=latest; Path=/; SameSite=Strict",
                ),
            ),
        )
        assertEquals("latest", jar.get(url).single().value)
        assertEquals(
            SessionCookieSameSite.STRICT,
            jar.snapshot(CookieScope("site", setOf(url.host))).cookies.single().sameSite,
        )
    }

    @Test
    fun `imported semicolon values cannot inject another Cookie pair into real HTTP`() {
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(MockResponse())
            val url = server.url("/protected")
            val jar = DesktopCookieJar()
            jar.receiveSetCookie(url, listOf("sid=old; Path=/"))
            val scope = CookieScope("http", setOf(url.host))
            val current = jar.snapshot(scope)
            val imported = current.cookies.map { it.copy(value = "legit; injected=evil") }
            val result = jar.compareAndSet(scope, proposal(current, imported))
            OkHttpClient.Builder().cookieJar(jar).build().newCall(Request.Builder().url(url).build()).execute().close()
            val header = checkNotNull(server.takeRequest(3, TimeUnit.SECONDS)).headers["Cookie"]
            assertEquals(CookieCommitResult.Rejected(CookieRejection.InvalidCookie), result)
            assertEquals("sid=old", header)
        }
    }

    @Test
    fun `known SameSite survives real HTTP snapshot CAS persistence and Cookie reconstruction`(@TempDir root: Path) {
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(
                MockResponse.Builder().addHeader(
                    "Set-Cookie",
                    "sid=value; Max-Age=3600; Path=/; SameSite=Strict",
                ).build(),
            )
            val url = server.url("/")
            val file = root.resolve("cookies.json").toFile()
            val jar = DesktopCookieJar(file)
            val scope = CookieScope("http", setOf(url.host))
            val observation = DesktopCookieHttpObservation(jar)
            OkHttpClient.Builder().cookieJar(observation.cookieJar)
                .addInterceptor(observation.bindingInterceptor)
                .addNetworkInterceptor(observation.networkInterceptor)
                .build().newCall(Request.Builder().url(url).build()).execute().close()
            val before = jar.snapshot(scope)
            assertEquals(SessionCookieSameSite.STRICT, before.cookies.single().sameSite)
            assertEquals(CookiePartitionKnowledge.UNPARTITIONED, before.cookies.single().partitionKnowledge)
            val lax = before.cookies.map { it.copy(sameSite = SessionCookieSameSite.LAX) }
            assertInstanceOf(CookieCommitResult.Committed::class.java, jar.compareAndSet(scope, proposal(before, lax)))
            assertEquals("Lax", jar.get(url).single().sameSite)
            assertTrue(jar.get(url).single().toString().lowercase().contains("samesite=lax"))
            val restored = DesktopCookieJar(file)
            assertEquals(SessionCookieSameSite.LAX, restored.snapshot(scope).cookies.single().sameSite)
            assertEquals("Lax", restored.get(url).single().sameSite)
            assertTrue(restored.get(url).single().toString().lowercase().contains("samesite=lax"))
        }
    }

    @Test
    fun `existing and new parent cookies imported by CAS remain clearable from the child site`() {
        assertAll(
            listOf(true, false).map { existing ->
                Executable {
                    val jar = DesktopCookieJar()
                    val child = "https://reader.example.com/account".toHttpUrl()
                    val sibling = "https://auth.example.com/".toHttpUrl()
                    val scope = CookieScope("reader", setOf(child.host))
                    if (existing) jar.receiveSetCookie(child, listOf("sid=before; Domain=example.com; Path=/"))
                    jar.receiveSetCookie(sibling, listOf("auth-only=keep; Path=/"))
                    val unrelated = "https://other.test/".toHttpUrl()
                    jar.receiveSetCookie(unrelated, listOf("other-only=keep-other; Path=/"))
                    val current = jar.snapshot(scope)
                    val parent =
                        SessionCookie(
                            "sid", "browser", "example.com", false, "/account", null, false, true,
                            SessionCookieSameSite.UNSPECIFIED,
                            partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
                        )
                    assertInstanceOf(
                        CookieCommitResult.Committed::class.java,
                        jar.compareAndSet(scope, proposal(current, listOf(parent))),
                    )
                    val siblingScope = CookieScope("auth", setOf(sibling.host))
                    val beforeClear = jar.snapshot(siblingScope)
                    assertEquals(1, jar.clearDomains(setOf(child.host)), "count affected buckets, never cookie count")
                    assertTrue(jar.get(child).isEmpty(), "existing=$existing parent session must be removed")
                    assertEquals("keep", jar.get(sibling).single().value)
                    assertEquals("keep-other", jar.get(unrelated).single().value)
                    assertTrue(
                        beforeClear.epoch != jar.snapshot(siblingScope).epoch,
                        "shared parent deletion fences overlapping sibling scopes",
                    )
                }
            },
        )
    }
}
