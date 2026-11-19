package mihon.desktop.network

import com.sun.jna.Function
import com.sun.jna.Memory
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
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import kotlin.time.TimeSource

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
            val jvm = ProcessHandle.current()
            var profile: Path? = null
            println("SB01_RESOURCE_BEFORE_OPEN ${memorySample(listOf(jvm))}")
            suspend fun cycle(index: Int): Int {
                val started = TimeSource.Monotonic.markNow()
                val host = assertInstanceOf(
                    WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                    WindowsSourceBrowserHost.open(paths, visible = false),
                ).host
                profile = host.profileDirectory.toPath()
                if (index == -2) println("SB01_RESOURCE_RUNTIME version=${host.runtimeVersion}")
                val openedMs = started.elapsedNow().inWholeMilliseconds
                val owned: List<ProcessHandle>
                val navigatedMs: Long
                val openMemory: ProcessMemory
                try {
                    host.navigate("http://127.0.0.1:${server.address.port}/cycle/$index".toHttpUrl())
                    withTimeout(10_000) { while (host.state().navigations < 1) delay(10) }
                    navigatedMs = started.elapsedNow().inWholeMilliseconds
                    delay(250)
                    val browser = ProcessHandle.of(host.state().browserPid).orElseThrow()
                    owned = browser.descendants().use { listOf(browser) + it.toList() }
                    openMemory = memorySample(listOf(jvm) + owned)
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
                val closedMemory = memorySample(listOf(jvm))
                println(
                    "SB01_RESOURCE cycle=$index openedMs=$openedMs navigatedMs=$navigatedMs " +
                        "open=[$openMemory] closed=[$closedMemory] closedMedianHandles=$handles " +
                        "ownedProcesses=${owned.size} remainingProcesses=0 browserWindows=0 profileLock=released",
                )
                return handles
            }
            repeat(2) { cycle(-2 + it) }
            val baseline = handleMedian()
            val samples = (1..10).map { cycle(it) }
            val browserProfile = checkNotNull(profile)
            val webViewData = browserProfile.resolve("EBWebView")
            val defaultProfile = webViewData.resolve("Default")
            val httpCacheBytes = directoryBytes(defaultProfile.resolve("Cache"))
            val codeCacheBytes = directoryBytes(defaultProfile.resolve("Code Cache"))
            val graphicsCacheBytes = listOf(
                defaultProfile.resolve("GPUCache"),
                defaultProfile.resolve("DawnGraphiteCache"),
                defaultProfile.resolve("DawnWebGPUCache"),
                webViewData.resolve("GPUPersistentCache"),
                webViewData.resolve("GrShaderCache"),
                webViewData.resolve("ShaderCache"),
            ).sumOf(::directoryBytes)
            println(
                "SB01_RESOURCE_PROFILE bytes=${directoryBytes(browserProfile)} " +
                    "httpCache=$httpCacheBytes codeCache=$codeCacheBytes graphicsCache=$graphicsCacheBytes",
            )
            val withinPeak = samples.all { it <= baseline + 16 }
            val withinFinal = samples.last() <= baseline + 8
            if (!withinPeak || !withinFinal) {
                delay(1_000)
                println("SB01_RESOURCE_HANDLE_FOLLOWUP baseline=$baseline handles=${handleMedian()}")
            }
            assertTrue(
                withinPeak,
                "Handle peak exceeds frozen +16 allowance: baseline=$baseline samples=$samples",
            )
            assertTrue(
                withinFinal,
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

    private fun directoryBytes(directory: Path): Long {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return 0
        return Files.walk(directory).use { files ->
            files.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.mapToLong { Files.size(it) }.sum()
        }
    }

    private fun memorySample(processes: List<ProcessHandle>): ProcessMemory {
        val kernel32 = Kernel32.INSTANCE
        val queryMemory = NativeLibrary.getInstance("psapi")
            .getFunction("GetProcessMemoryInfo", Function.ALT_CONVENTION)
        val queryHandles = NativeLibrary.getInstance("kernel32")
            .getFunction("GetProcessHandleCount", Function.ALT_CONVENTION)
        val sizeT = Native.SIZE_T_SIZE.toLong()
        val dwordFieldsSize = 8L
        val countersSize = dwordFieldsSize + 9 * sizeT
        fun Memory.readSizeT(offset: Long): Long = if (sizeT == 8L) {
            getLong(offset)
        } else {
            Integer.toUnsignedLong(getInt(offset))
        }

        var privateBytes = 0L
        var workingSetBytes = 0L
        var cpuMillis = 0L
        var handles = 0
        var sampled = 0
        for (process in processes) {
            // PROCESS_QUERY_LIMITED_INFORMATION is sufficient for both Windows queries.
            val handle = kernel32.OpenProcess(0x1000, false, process.pid().toInt()) ?: continue
            try {
                Memory(countersSize).use { counters ->
                    counters.setInt(0, countersSize.toInt())
                    val result = queryMemory.invokeInt(arrayOf(handle, counters, countersSize.toInt()))
                    val count = IntByReference()
                    if (result != 0 && queryHandles.invokeInt(arrayOf(handle, count)) != 0) {
                        // PROCESS_MEMORY_COUNTERS_EX: working set follows peak working set, PrivateUsage is last.
                        workingSetBytes += counters.readSizeT(dwordFieldsSize + sizeT)
                        privateBytes += counters.readSizeT(countersSize - sizeT)
                        cpuMillis += process.info().totalCpuDuration().orElse(Duration.ZERO).toMillis()
                        handles += count.value
                        sampled++
                    }
                }
            } finally {
                kernel32.CloseHandle(handle)
            }
        }
        return ProcessMemory(privateBytes, workingSetBytes, cpuMillis, handles, "$sampled/${processes.size}")
    }

    private data class ProcessMemory(
        val privateBytes: Long,
        val workingSetBytes: Long,
        val cpuMillis: Long,
        val handles: Int,
        val coverage: String,
    )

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
