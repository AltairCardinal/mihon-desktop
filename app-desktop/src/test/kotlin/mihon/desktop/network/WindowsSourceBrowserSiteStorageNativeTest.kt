package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Tag("native-window")
@Isolated
class WindowsSourceBrowserSiteStorageNativeTest {
    @Test
    fun `production capture reads a fixed key and rejects replaced document proof`(@TempDir root: File) =
        runBlocking<Unit> {
            val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
            val probe = Native.load(
                resources.resolve("mihon-source-browser.dll").absolutePath,
                StorageProbe::class.java,
            )
            val paths = DesktopPlatformPaths.resolve(
                "Windows",
                root.path,
                mapOf("APPDATA" to root.path, "LOCALAPPDATA" to root.path),
            )
            Site("declared").use { site ->
                val host = open(paths, resources)
                try {
                    host.load(site.path("seed-with-frame"))
                    val capture = host.awaitToken(site.url)
                    assertEquals("synthetic-declared", capture.value)
                    assertTrue(host.revalidateCreativeComicAccessToken(capture) { true })
                    assertEquals("BrowserAccessTokenCapture.Present(<redacted>)", capture.toString())
                    assertEquals(
                        BrowserAccessTokenCapture.Unavailable,
                        host.readCreativeComicAccessToken(site.url) { false },
                    )
                    val otherOrigin = site.url.newBuilder().port(if (site.url.port == 65535) 65534 else 65535).build()
                    assertEquals(
                        BrowserAccessTokenCapture.Unavailable,
                        host.readCreativeComicAccessToken(otherOrigin) { true },
                    )
                    Memory(32_768).use { output ->
                        assertTrue(probe.sb_test_site_storage_capture(site.url.port, 9, null, 0, output, 32_768) > 0)
                        val proof = output.getString(0, "UTF-8").split('\n', limit = 2)
                        val generation = proof[0].toLong()
                        val tree = Json.parseToJsonElement(proof[1]).jsonObject.getValue("frameTree").jsonObject
                        val frame = tree.getValue("frame").jsonObject.getValue("id").jsonPrimitive.content
                        val child = tree.getValue("childFrames").jsonArray.first().jsonObject
                            .getValue("frame").jsonObject.getValue("id").jsonPrimitive.content
                        assertTrue(
                            probe.sb_test_site_storage_capture(
                                site.url.port,
                                10,
                                WString(frame),
                                generation,
                                output,
                                32_768,
                            ) > 0,
                        )
                        val result = Json.parseToJsonElement(output.getString(0, "UTF-8")).jsonObject
                        assertEquals(
                            "synthetic-declared",
                            result.getValue("result").jsonObject.getValue("value").jsonPrimitive.content,
                        )
                        assertTrue(probe.sb_test_site_storage_unique(WString(frame), output, 32_768) > 0)
                        val originalUniqueId = output.getString(0, "UTF-8")
                        assertTrue(
                            probe.sb_test_site_storage_capture(
                                site.url.port,
                                10,
                                WString(child),
                                generation,
                                output,
                                32_768,
                            ) >
                                0,
                        )
                        assertTrue(
                            "exceptionDetails" in Json.parseToJsonElement(output.getString(0, "UTF-8")).jsonObject,
                        )
                        probe.call(site.url, 6)
                        assertEquals("synthetic-declared", host.awaitToken(site.url).value)
                        assertTrue(probe.sb_test_site_storage_unique(WString(frame), output, 32_768) > 0)
                        assertEquals(
                            originalUniqueId,
                            output.getString(0, "UTF-8"),
                            "SPA retains the same active context",
                        )
                        host.load(site.path("observe"))
                        assertTrue(
                            probe.sb_test_site_storage_capture(
                                site.url.port,
                                10,
                                WString(frame),
                                generation,
                                output,
                                32_768,
                            ) < 0,
                        )
                        assertEquals("synthetic-declared", host.awaitToken(site.url).value)
                        assertTrue(probe.sb_test_site_storage_capture(site.url.port, 9, null, 0, output, 32_768) > 0)
                        assertFalse(host.revalidateCreativeComicAccessToken(capture) { true })
                        val nextProof = output.getString(0, "UTF-8").substringAfter('\n')
                        val nextFrame = Json.parseToJsonElement(nextProof).jsonObject.getValue("frameTree").jsonObject
                            .getValue("frame").jsonObject.getValue("id").jsonPrimitive.content
                        assertTrue(probe.sb_test_site_storage_unique(WString(nextFrame), output, 32_768) > 0)
                        assertNotEquals(originalUniqueId, output.getString(0, "UTF-8"), "Replacement has a new context")
                    }
                    probe.call(site.url, 2)
                    assertEquals(
                        BrowserAccessTokenCapture.Absent,
                        host.readCreativeComicAccessToken(site.url) { true },
                    )
                    probe.call(site.url, 5)
                    assertEquals(
                        BrowserAccessTokenCapture.Unavailable,
                        host.readCreativeComicAccessToken(site.url) { true },
                    )
                } finally {
                    host.close()
                }
            }
        }

    @Test
    fun `native storage reads and mutations preserve other keys and origins`(@TempDir root: File) = runBlocking<Unit> {
        val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
        val probe = Native.load(resources.resolve("mihon-source-browser.dll").absolutePath, StorageProbe::class.java)
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.path,
            mapOf("APPDATA" to root.path, "LOCALAPPDATA" to root.path),
        )
        Site("neighbor").use { neighbor ->
            Site("declared").use { declared ->
                val first = open(paths, resources)
                try {
                    first.load(neighbor.path("seed"))
                    assertEquals("synthetic-neighbor", probe.items(neighbor.url)["accessToken"])
                    first.load(declared.path("seed"))
                    assertEquals(
                        "page-substitute",
                        probe.call(
                            declared.url,
                            3,
                        ).getValue("result").jsonObject.getValue("value").jsonPrimitive.content,
                    )
                    assertEquals("synthetic-declared", probe.items(declared.url)["accessToken"])
                    assertEquals("synthetic-declared", probe.isolatedKey(declared.url).jsonPrimitive.content)
                    assertEquals(JsonNull, probe.isolatedKey(neighbor.url))
                    probe.call(declared.url, 1)
                    assertEquals("synthetic-applied", probe.items(declared.url)["accessToken"])
                } finally {
                    first.close()
                }
                val reopened = open(paths, resources)
                try {
                    reopened.load(declared.path("observe"))
                    assertEquals("synthetic-applied", probe.items(declared.url)["accessToken"])
                    probe.call(declared.url, 2)
                    assertEquals(mapOf("keep" to "preserve-declared"), probe.items(declared.url))
                    reopened.load(neighbor.path("observe"))
                    assertEquals(
                        mapOf("accessToken" to "synthetic-neighbor", "keep" to "preserve-neighbor"),
                        probe.items(neighbor.url),
                    )
                } finally {
                    reopened.close()
                }
            }
        }
    }

    @Test
    fun `a registered worker can replace the local document after leaving the declared origin`(
        @TempDir root: File,
    ) = runBlocking<Unit> {
        val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
        val probe = Native.load(resources.resolve("mihon-source-browser.dll").absolutePath, StorageProbe::class.java)
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.path,
            mapOf("APPDATA" to root.path, "LOCALAPPDATA" to root.path),
        )
        Site("neighbor").use { neighbor ->
            Site("declared").use { declared ->
                val host = open(paths, resources)
                try {
                    println("S3 site storage WebView2 runtime ${host.runtimeVersion}")
                    host.load(declared.path("seed"))
                    assertEquals("synthetic-declared", probe.items(declared.url)["accessToken"])
                    host.load(declared.path("register-worker"))
                    withTimeout(10_000) { while (declared.workerReady.get() == 0) delay(20) }
                    host.load(neighbor.path("seed"))
                    assertEquals("synthetic-neighbor", probe.items(neighbor.url)["accessToken"])
                    Memory(1024L * Native.WCHAR_SIZE).use { output ->
                        assertEquals(-4, probe.sb_test_site_storage(declared.url.port, 0, output, 1024))
                    }
                    val before = host.state().navigations
                    assertEquals(0, probe.sb_test_site_storage_document(declared.url.port))
                    host.awaitNavigationAfter(before)
                    assertEquals("worker-substitute", probe.items(declared.url)["accessToken"])
                    assertEquals(0, declared.probeRequests.get(), "The same-origin document must not reach the site")
                } finally {
                    host.close()
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `fresh inert document deletes account keys and compares worker routing`(
        refuseWorkerNetwork: Boolean,
        @TempDir root: File,
    ) =
        runBlocking<Unit> {
            val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
            val probe = Native.load(
                resources.resolve("mihon-source-browser.dll").absolutePath,
                StorageProbe::class.java,
            )
            val paths = DesktopPlatformPaths.resolve(
                "Windows",
                root.path,
                mapOf("APPDATA" to root.path, "LOCALAPPDATA" to root.path),
            )
            Site("clear").use { site ->
                Site("adjacent").use { adjacent ->
                    val first = open(paths, resources)
                    try {
                        first.load(adjacent.path("seed-account"))
                        first.load(site.path("seed-account"))
                        first.load(site.path("register-worker"))
                        withTimeout(10_000) {
                            while (site.workerReady.get() == 0) delay(20)
                        }
                        assertEquals("synthetic-clear", probe.items(site.url)["accessToken"])
                    } finally {
                        first.close()
                    }
                    DenialProxy().use { proxy ->
                        val context = if (refuseWorkerNetwork) {
                            SourceBrowserNetworkContext(
                                "Mihon native storage test",
                                Headers.headersOf(),
                                setOf(site.url),
                                SourceBrowserRoute.HttpProxy("127.0.0.1", proxy.port),
                            )
                        } else {
                            null
                        }
                        open(paths, resources, context).let { cleaning ->
                            try {
                                Memory(1024L * Native.WCHAR_SIZE).use { output ->
                                    assertEquals(-4, probe.sb_test_site_storage(site.url.port, 0, output, 1024))
                                }
                                val before = cleaning.state().navigations
                                assertEquals(0, probe.sb_test_site_storage_inert_document(site.url.port))
                                cleaning.awaitNavigationAfter(before)
                                assertEquals("synthetic-clear", probe.items(site.url)["accessToken"])
                                for (operation in listOf(2, 7, 8, 9)) probe.call(site.url, operation)
                                assertEquals(mapOf("keep" to "preserve-clear"), probe.items(site.url))
                                assertEquals(0, site.probeRequests.get())
                                withTimeout(5_000) {
                                    while (if (refuseWorkerNetwork) {
                                            proxy.workerTarget.get() == null
                                        } else {
                                            site.workerNetworkAttempts.get() == 0
                                        }
                                    ) {
                                        delay(20)
                                    }
                                }
                            } finally {
                                cleaning.close()
                            }
                        }
                        if (refuseWorkerNetwork) {
                            assertEquals(0, site.workerNetworkAttempts.get())
                            assertEquals(site.path("worker-network-attempt").toString(), proxy.workerTarget.get())
                        } else {
                            assertEquals(1, site.workerNetworkAttempts.get())
                            assertEquals(null, proxy.workerTarget.get())
                        }
                    }
                    val reopened = open(paths, resources)
                    try {
                        reopened.load(site.path("observe"))
                        assertEquals(mapOf("keep" to "preserve-clear"), probe.items(site.url))
                        reopened.load(adjacent.path("observe"))
                        assertEquals(
                            mapOf(
                                "accessToken" to "synthetic-adjacent",
                                "refreshToken" to "refresh-adjacent",
                                "userId" to "id-adjacent",
                                "isTaskSign" to "true",
                                "keep" to "preserve-adjacent",
                            ),
                            probe.items(adjacent.url),
                        )
                    } finally {
                        reopened.close()
                    }
                }
            }
        }

    private suspend fun open(
        paths: DesktopPlatformPaths,
        resources: File,
        context: SourceBrowserNetworkContext? = null,
    ): WindowsSourceBrowserHost = assertInstanceOf(
        WindowsSourceBrowserHost.OpenResult.Opened::class.java,
        WindowsSourceBrowserHost.open(paths, resourceDirectory = resources, visible = false, networkContext = context),
    ).host

    private suspend fun WindowsSourceBrowserHost.load(url: HttpUrl) {
        val before = state().navigations
        navigate(url)
        awaitNavigationAfter(before)
    }

    private suspend fun WindowsSourceBrowserHost.awaitToken(origin: HttpUrl): BrowserAccessTokenCapture.Present =
        withTimeout(10_000) {
            var capture = readCreativeComicAccessToken(origin) { true }
            while (capture !is BrowserAccessTokenCapture.Present) {
                delay(20)
                capture = readCreativeComicAccessToken(origin) { true }
            }
            capture
        }

    private suspend fun WindowsSourceBrowserHost.awaitNavigationAfter(before: Int) {
        withTimeout(10_000) { while (state().navigations <= before) delay(20) }
    }

    private fun StorageProbe.call(origin: HttpUrl, operation: Int): JsonObject =
        Memory(1024L * Native.WCHAR_SIZE).use { output ->
            assertEquals(0, sb_test_site_storage(origin.port, operation, output, 1024), "storage operation $operation")
            Json.parseToJsonElement(output.getWideString(0)).jsonObject
        }

    private fun StorageProbe.items(origin: HttpUrl): Map<String, String> =
        call(origin, 0).getValue("entries").jsonArray.associate { row ->
            row.jsonArray[0].jsonPrimitive.content to row.jsonArray[1].jsonPrimitive.content
        }

    private fun StorageProbe.isolatedKey(origin: HttpUrl): JsonElement {
        val frame = call(origin, 4).getValue("frameTree").jsonObject.getValue("frame").jsonObject
            .getValue("id").jsonPrimitive.content
        return Memory(1024L * Native.WCHAR_SIZE).use { output ->
            assertEquals(0, sb_test_site_storage_world(WString(frame), output, 1024))
            val context = Json.parseToJsonElement(output.getWideString(0)).jsonObject
                .getValue("executionContextId").jsonPrimitive.content.toInt()
            output.clear()
            assertEquals(0, sb_test_site_storage_key(origin.port, context, output, 1024))
            Json.parseToJsonElement(output.getWideString(0)).jsonObject.getValue("result").jsonObject.getValue("value")
        }
    }

    private class Site(label: String) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val probeRequests = AtomicInteger()
        val workerNetworkAttempts = AtomicInteger()
        val workerReady = AtomicInteger()
        val url: HttpUrl get() = "http://127.0.0.1:${server.address.port}/".toHttpUrl()

        init {
            server.createContext("/") { exchange ->
                val path = exchange.requestURI.path
                if (path == "/__mihon_storage_document") probeRequests.incrementAndGet()
                if (path == "/worker-ready") workerReady.incrementAndGet()
                if (path == "/worker-network-attempt") workerNetworkAttempts.incrementAndGet()
                val body = when (path) {
                    "/seed", "/seed-with-frame" -> """<script>
                            localStorage.setItem('accessToken', 'synthetic-$label');
                            localStorage.setItem('keep', 'preserve-$label');
                            Storage.prototype.getItem = () => 'page-substitute';
                        </script>
                    """.trimIndent()
                    "/seed-account" -> """<script>
                        localStorage.setItem('accessToken', 'synthetic-$label');
                        localStorage.setItem('refreshToken', 'refresh-$label');
                        localStorage.setItem('userId', 'id-$label');
                        localStorage.setItem('isTaskSign', 'true');
                        localStorage.setItem('keep', 'preserve-$label');
                    </script>
                    """.trimIndent()
                    "/register-worker" -> """<script>
                            (async () => {
                                await navigator.serviceWorker.register('/storage-worker.js');
                                await navigator.serviceWorker.ready;
                                if (!navigator.serviceWorker.controller) {
                                    await new Promise(done => navigator.serviceWorker.addEventListener(
                                        'controllerchange', done, {once: true}));
                                }
                                await fetch('/worker-ready');
                            })();
                        </script>
                    """.trimIndent()
                    "/storage-worker.js" -> """
                        self.addEventListener('install', event => event.waitUntil(self.skipWaiting()));
                        self.addEventListener('activate', event => event.waitUntil(self.clients.claim()));
                        self.addEventListener('fetch', event => {
                            if (new URL(event.request.url).pathname === '/__mihon_storage_document') {
                                event.waitUntil(fetch('/worker-network-attempt').catch(() => {}));
                                event.respondWith(new Response(
                                    "<script>localStorage.setItem('accessToken','worker-substitute');</script>",
                                    {headers: {'Content-Type': 'text/html'}}));
                            }
                        });
                    """.trimIndent()
                    else -> "<p>Observe without seeding</p>"
                }
                val document = if (path == "/seed-with-frame") "$body<iframe src='/child'></iframe>" else body
                val bytes = document.toByteArray()
                val mediaType = if (path == "/storage-worker.js") "application/javascript" else "text/html"
                exchange.responseHeaders.add("Content-Type", "$mediaType; charset=utf-8")
                exchange.responseHeaders.add("Cache-Control", "no-store")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        fun path(value: String): HttpUrl = requireNotNull(url.resolve(value))

        override fun close() = server.stop(0)
    }

    private class DenialProxy : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port get() = server.address.port
        val workerTarget = AtomicReference<String?>()

        init {
            server.createContext("/") { exchange ->
                if (exchange.requestURI.path == "/worker-network-attempt") {
                    workerTarget.set(exchange.requestURI.toString())
                }
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            }
            server.start()
        }

        override fun close() = server.stop(0)
    }

    @Suppress("ktlint:standard:function-naming") // Fixed test-only C export spelling.
    private interface StorageProbe : Library {
        fun sb_test_site_storage_capture(
            port: Int,
            operation: Int,
            frame: WString?,
            generation: Long,
            output: Pointer,
            capacity: Int,
        ): Int
        fun sb_test_site_storage_unique(frame: WString, output: Pointer, capacity: Int): Int
        fun sb_test_site_storage(port: Int, operation: Int, output: Pointer, capacity: Int): Int
        fun sb_test_site_storage_document(port: Int): Int
        fun sb_test_site_storage_inert_document(port: Int): Int
        fun sb_test_site_storage_world(frame: WString, output: Pointer, capacity: Int): Int
        fun sb_test_site_storage_key(port: Int, context: Int, output: Pointer, capacity: Int): Int
    }
}
