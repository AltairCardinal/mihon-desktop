package mihon.desktop.network

import com.sun.jna.Function
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.ptr.IntByReference
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

@Tag("native-window")
class WindowsSourceBrowserResourceNativeTest {
    @Test
    fun `ten native open close cycles release their owners and bounded handles`(@TempDir root: Path) = runBlocking {
        // Frozen before the first run: 2 warmups; 10 measured cycles; no forced GC or adaptive limits.
        // 250 ms stabilization; median of 3 handle samples 50 ms apart. Peak +16, final +8.
        // Reject a wholly nondecreasing series with >=8 strictly growing steps.
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.toString(),
            mapOf(
                "APPDATA" to root.toString(),
                "LOCALAPPDATA" to root.toString(),
            ),
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = "<!doctype html><meta charset='utf-8'><p>SB-01 本地资源夹具</p>".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            suspend fun cycle(index: Int): Int {
                val host = assertInstanceOf(
                    WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                    WindowsSourceBrowserHost.open(paths, visible = false),
                ).host
                val owned = mutableListOf<ProcessHandle>()
                try {
                    host.navigate("http://127.0.0.1:${server.address.port}/cycle/$index".toHttpUrl())
                    withTimeout(10_000) { while (host.state().navigations < 1) delay(10) }
                    val browser = ProcessHandle.of(host.state().browserPid).orElseThrow()
                    owned += browser
                    browser.descendants().use { owned += it.toList() }
                } finally {
                    host.close()
                }
                withTimeout(5_000) { while (owned.any { it.isAlive }) delay(25) }
                assertEquals(0, browserWindows(), "This JVM must own no browser HWND after close")
                FileChannel.open(
                    host.profileDirectory.resolve(".mihon-browser.lock").toPath(),
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                ).use { channel ->
                    requireNotNull(channel.tryLock()) { "The profile lock remains held after close" }.use { }
                }
                delay(250)
                val handles = handleMedian()
                println(
                    "SB01_RESOURCE cycle=$index handles=$handles ownedProcesses=${owned.size} remainingProcesses=0 browserWindows=0 profileLock=released",
                )
                return handles
            }
            repeat(2) { cycle(-2 + it) }
            val baseline = handleMedian()
            val samples = (1..10).map { cycle(it) }
            assertTrue(
                samples.all {
                    it <= baseline + 16
                },
                "Handle peak exceeds frozen +16 allowance: baseline=$baseline samples=$samples",
            )
            assertTrue(
                samples.last() <= baseline + 8,
                "Final handles exceed frozen +8 allowance: baseline=$baseline samples=$samples",
            )
            val transitions = samples.zipWithNext()
            assertTrue(
                !(
                    transitions.all { (before, after) -> after >= before } &&
                        transitions.count { (before, after) ->
                            after > before
                        } >= 8
                    ),
                "Handles accumulate monotonically: $samples",
            )
            println(
                "SB01_RESOURCE_RESULT warmups=2 cycles=10 baseline=$baseline samples=$samples peakAllowance=16 finalAllowance=8 PASS",
            )
        } finally {
            server.stop(0)
        }
    }

    private suspend fun handleMedian(): Int {
        val samples = mutableListOf<Int>()
        repeat(3) {
            val count = IntByReference()
            val result = NativeLibrary.getInstance(
                "kernel32",
            ).getFunction("GetProcessHandleCount", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(Kernel32.INSTANCE.GetCurrentProcess(), count))
            check(result != 0) { "Cannot read current JVM handle count" }
            samples += count.value
            delay(50)
        }
        return samples.sorted()[1]
    }

    private fun browserWindows(): Int {
        var count = 0
        User32.INSTANCE.EnumWindows({ hwnd, _ ->
            val pid = IntByReference()
            User32.INSTANCE.GetWindowThreadProcessId(hwnd, pid)
            if (pid.value.toLong() == ProcessHandle.current().pid()) {
                val title = CharArray(512)
                User32.INSTANCE.GetWindowText(hwnd, title, title.size)
                if (Native.toString(title) == "Mihon — 图源网页") count++
            }
            true
        }, null)
        return count
    }
}
