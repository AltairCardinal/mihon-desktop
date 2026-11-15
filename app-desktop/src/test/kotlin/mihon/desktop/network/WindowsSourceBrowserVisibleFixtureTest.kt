package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

/** Explicit manual fixture in the existing native runner. Never selected by the normal native tag alone. */
@Tag("native-window")
@Tag("source-browser-visible-fixture")
class WindowsSourceBrowserVisibleFixtureTest {
    @Test
    fun `visible neutral input fixture closes through its own production host`() = runBlocking {
        val id = checkNotNull(System.getProperty("mihon.sourceBrowser.fixture.id"))
        require(id.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        val root = File(checkNotNull(System.getProperty("mihon.sourceBrowser.fixture.root")), id).canonicalFile
        check(!root.exists()) { "Visible fixture requires a fresh dedicated profile" }
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.path,
            mapOf(
                "APPDATA" to root.path,
                "LOCALAPPDATA" to root.path,
            ),
        )
        val close = CompletableDeferred<Unit>()
        val metadataApi = AtomicReference<VisiblePresentationMetadataApi?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/metadata") { exchange ->
            val api = metadataApi.get()
            if (exchange.requestMethod != "GET" || api == null) {
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            } else {
                val buffer = ByteArray(16 * 1024)
                val length = api.sb_test_presentation_metadata(buffer, buffer.size)
                if (length <= 0) {
                    exchange.sendResponseHeaders(503, -1)
                    exchange.close()
                } else {
                    exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                    exchange.sendResponseHeaders(200, length.toLong())
                    exchange.responseBody.use { it.write(buffer, 0, length) }
                }
            }
        }
        server.createContext("/close") { exchange ->
            if (exchange.requestMethod == "POST") {
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
                close.complete(Unit)
            } else {
                exchange.sendResponseHeaders(405, -1)
                exchange.close()
            }
        }
        server.createContext("/") { exchange ->
            val page = """
                <!doctype html><html lang="zh-CN"><meta charset="utf-8"><title>SB-01 中性输入夹具</title>
                <style>body{font:18px sans-serif;max-width:760px;margin:40px;color:#203040;background:#f8fafc}input,button{font:inherit;padding:12px;margin:8px 0}input{width:90%}button{display:block}output{display:block;min-height:40px;background:white;padding:12px}:focus-visible{outline:3px solid #126acf}</style>
                <h1>SB-01 可见原生夹具</h1><p>仅本地中性输入，不涉及账号或登录。</p>
                <label for="words">中文输入</label><input id="words" placeholder="请键入：你好，世界" autocomplete="off">
                <button id="record">记录当前文字</button><output id="result">尚未记录</output>
                <button id="popup">打开本地测试弹窗</button>
                <p id="scale"></p><button id="close">返回应用并关闭夹具</button>
                <p>可观察 Tab 焦点、中文输入和 Ctrl+加号/减号缩放。Escape 或窗口关闭也会触发宿主收尾。</p>
                <script>document.querySelector('#record').onclick=()=>{document.querySelector('#result').textContent=document.querySelector('#words').value};document.querySelector('#popup').onclick=()=>alert('SB01 本地测试弹窗');document.querySelector('#close').onclick=()=>fetch('/close',{method:'POST'});function scale(){document.querySelector('#scale').textContent='devicePixelRatio='+devicePixelRatio+' / width='+innerWidth}window.onresize=scale;scale()</script>
                </html>
            """.trimIndent().toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, page.size.toLong())
            exchange.responseBody.use { it.write(page) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/"
            val profile = paths.configDir.resolve("source-browser/webview2").canonicalPath
            val pid = ProcessHandle.current().pid()
            val javaExecutable = ProcessHandle.current().info().command().orElse("unknown")
            println(
                "SB01_VISIBLE_READY pid=$pid java=$javaExecutable profile=$profile " +
                    "url=$url title=Mihon — 图源网页 close=${url}close timeoutSeconds=180",
            )
            System.out.flush()
            val diagnostics = System.getProperty("mihon.sourceBrowser.visibleDiagnostics").toBoolean()
            val diagnosticResources = if (diagnostics) {
                File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
            } else {
                null
            }
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                if (diagnosticResources == null) {
                    WindowsSourceBrowserHost.open(paths, visible = true)
                } else {
                    WindowsSourceBrowserHost.open(paths, visible = true, resourceDirectory = diagnosticResources)
                },
            ).host
            try {
                println("SB01_VISIBLE_BROWSER pid=${host.state().browserPid} runtime=${host.runtimeVersion}")
                System.out.flush()
                host.navigate(url.toHttpUrl())
                if (diagnosticResources != null) {
                    withTimeout(10_000) { while (host.state().navigations < 1) delay(10) }
                    val api = Native.load(
                        diagnosticResources.resolve("mihon-source-browser.dll").absolutePath,
                        VisiblePresentationMetadataApi::class.java,
                    )
                    val buffer = ByteArray(16 * 1024)
                    val length = api.sb_test_presentation_metadata(buffer, buffer.size)
                    check(length > 0) { "Visible metadata failed: $length" }
                    println(
                        "SB01_VISIBLE_PRESENTATION_METADATA ${buffer.decodeToString(
                            0,
                            length,
                            throwOnInvalidSequence = true,
                        )}",
                    )
                    System.out.flush()
                    metadataApi.set(api)
                }
                withTimeoutOrNull(180_000) {
                    while (!close.isCompleted && !host.state().returnRequested) delay(100)
                }
            } finally {
                metadataApi.set(null)
                host.close()
            }
            println("SB01_VISIBLE_CLOSED pid=${ProcessHandle.current().pid()} profile=$profile")
        } finally {
            server.stop(0)
        }
    }
}

@Suppress("ktlint:standard:function-naming")
private interface VisiblePresentationMetadataApi : Library {
    fun sb_test_presentation_metadata(output: ByteArray, capacity: Int): Int
}
