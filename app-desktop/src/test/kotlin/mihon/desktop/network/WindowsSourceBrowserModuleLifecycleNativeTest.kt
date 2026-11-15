package mihon.desktop.network

import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.ptr.IntByReference
import kotlinx.coroutines.runBlocking
import mihon.desktop.platform.DesktopPlatformPaths
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

@Tag("native-window")
class WindowsSourceBrowserModuleLifecycleNativeTest {
    @Test
    fun `mixed bridge modules own their window classes and remain safe after explicit library release`(
        @TempDir root: File,
    ) {
        val production = File(checkNotNull(System.getProperty("mihon.sourceBrowser.resources.dir")))
        val fixture = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
        val classpath = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testRuntimeClasspathFile")))
            .readText(Charsets.UTF_8)
        check(classpath.isNotEmpty()) { "The test runtime classpath is unavailable" }
        fun quote(value: String) = "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
        val arguments = File(root, "probe.args")
        arguments.writeText(
            listOf(
                "-Xmx256m",
                "-Djava.awt.headless=false",
                "-cp",
                classpath,
                WindowsSourceBrowserModuleLifecycleProbe::class.java.name,
                production.absolutePath,
                fixture.absolutePath,
                File(root, "profiles").absolutePath,
            ).joinToString("\n", transform = ::quote),
            Charsets.UTF_8,
        )
        // javaw is the current JDK's GUI-subsystem launcher: it allocates no console window.
        val java = File(System.getProperty("java.home"), "bin/javaw.exe")
        check(java.isFile)
        val log = File(root, "probe.log")
        val child = ProcessBuilder(java.absolutePath, "@${arguments.absolutePath}")
            .redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(child.waitFor(45, TimeUnit.SECONDS), "The isolated module lifecycle probe timed out")
            val output = log.readText(Charsets.UTF_8)
            println("SB01_MODULE_CHILD pid=${child.pid()} exit=${child.exitValue()} output=$output")
            assertEquals(0, child.exitValue(), output)
        } finally {
            if (child.isAlive) {
                child.descendants().forEach { it.destroyForcibly() }
                child.destroyForcibly()
                child.waitFor(5, TimeUnit.SECONDS)
            }
        }
    }
}

/** Separate process so an old WNDPROC pointing at an unloaded DLL cannot crash the parent test worker. */
object WindowsSourceBrowserModuleLifecycleProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            runBlocking {
                val kernel = NativeLibrary.getInstance("kernel32")
                kernel.getFunction("SetErrorMode", Function.ALT_CONVENTION).invokeInt(arrayOf(0x0001 or 0x0002))
                val production = File(args[0])
                val fixture = File(args[1])
                val profiles = File(args[2])
                val mappedProduction = NativeLibrary.getInstance(
                    production.resolve("mihon-source-browser.dll").absolutePath,
                )
                suspend fun open(resources: File, id: String) {
                    val root = profiles.resolve(id)
                    val paths = DesktopPlatformPaths.resolve(
                        "Windows",
                        root.path,
                        mapOf(
                            "APPDATA" to root.path,
                            "LOCALAPPDATA" to root.path,
                        ),
                    )
                    val host = (
                        WindowsSourceBrowserHost.open(
                            paths,
                            visible = false,
                            resourceDirectory = resources,
                        ) as WindowsSourceBrowserHost.OpenResult.Opened
                        ).host
                    try {
                        val expected = kernel.getFunction("GetModuleHandleW", Function.ALT_CONVENTION)
                            .invokePointer(arrayOf(WString(resources.resolve("mihon-source-browser.dll").absolutePath)))
                        check(expected != null)
                        var window: WinDef.HWND? = null
                        User32.INSTANCE.EnumWindows({ hwnd, _ ->
                            val pid = IntByReference()
                            User32.INSTANCE.GetWindowThreadProcessId(hwnd, pid)
                            val title = CharArray(256)
                            User32.INSTANCE.GetWindowText(hwnd, title, title.size)
                            if (pid.value.toLong() == ProcessHandle.current().pid() &&
                                Native.toString(title) == "Mihon — 图源网页"
                            ) {
                                window = hwnd
                            }
                            true
                        }, null)
                        val actual = NativeLibrary.getInstance(
                            "user32",
                        ).getFunction("GetClassLongPtrW", Function.ALT_CONVENTION)
                            // GCLP_HMODULE is the class owner; the instance WNDPROC may be legitimately subclassed.
                            .invokePointer(arrayOf(checkNotNull(window), -16))
                        val modulePath = CharArray(32768)
                        check(
                            kernel.getFunction(
                                "GetModuleFileNameW",
                                Function.ALT_CONVENTION,
                            ).invokeInt(arrayOf(actual, modulePath, modulePath.size)) >
                                0,
                        )
                        println(
                            "SB01_MODULE_OWNER id=$id expected=${Pointer.nativeValue(
                                expected,
                            )} actual=${Pointer.nativeValue(actual)}",
                        )
                        check(Pointer.nativeValue(expected) == Pointer.nativeValue(actual)) {
                            "The production window class belongs to a different module"
                        }
                        check(
                            File(Native.toString(modulePath)).canonicalFile ==
                                resources.resolve("mihon-source-browser.dll").canonicalFile,
                        )
                    } finally {
                        host.close()
                    }
                }
                open(fixture, "fixture-first")
                val releaseProxy = Native.load(
                    fixture.resolve("mihon-source-browser.dll").absolutePath,
                    ModuleReleaseApi::class.java,
                )
                val releaseHandler = Proxy.getInvocationHandler(releaseProxy) as Library.Handler
                releaseHandler.nativeLibrary.close()
                NativeLibrary.getInstance(fixture.resolve("mihon-source-browser.dll").absolutePath).close()
                val retained = kernel.getFunction("GetModuleHandleW", Function.ALT_CONVENTION)
                    .invokePointer(arrayOf(WString(fixture.resolve("mihon-source-browser.dll").absolutePath)))
                check(retained != null) {
                    "The bridge was unloaded while its process-owned window class remains registered"
                }
                open(production, "production-after-release")
                open(fixture, "fixture-reopened")
                mappedProduction.close()
                println("SB01_MODULE_LIFECYCLE PASS")
            }
        } catch (failure: Throwable) {
            failure.printStackTrace()
            kotlin.system.exitProcess(1)
        }
    }
}

@Suppress("ktlint:standard:function-naming")
private interface ModuleReleaseApi : Library {
    fun sb_abi(): Int
}
