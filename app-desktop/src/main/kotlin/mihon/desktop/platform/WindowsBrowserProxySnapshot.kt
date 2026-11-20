package mihon.desktop.platform

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.win32.StdCallLibrary
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI

internal data class WindowsBrowserProxySettings(
    val autoDetect: Boolean,
    val autoConfigUrl: String,
    val proxyServer: String,
    val proxyOverride: String,
) {
    override fun toString(): String = "WindowsBrowserProxySettings(<redacted>)"
}

internal class WindowsBrowserProxySnapshot(
    override val proxy: Proxy,
    private val current: () -> Boolean,
) : SystemBrowserProxySnapshot {
    override fun isCurrent(): Boolean = runCatching(current).getOrDefault(false)
    override fun toString(): String = "WindowsBrowserProxySnapshot(<redacted>)"
}

/** A route shared by the managed selector and fixed Chromium arguments, never arbitrary OS/PAC evaluation. */
internal fun captureWindowsBrowserProxySnapshot(
    fallback: ProxySelector,
    manualProvider: () -> WindowsUserProxySettings?,
    browserProvider: () -> WindowsBrowserProxySettings?,
): WindowsBrowserProxySnapshot? = runCatching {
    val manual = manualProvider() ?: return null
    val browser = browserProvider() ?: return null
    val properties = proxyProperties()
    if (browser.autoDetect || browser.autoConfigUrl.isNotBlank()) return null
    val proxy = if (!manual.enabled) {
        if (browser.proxyServer.isNotBlank() || fallback.javaClass.name != "sun.net.spi.DefaultProxySelector" ||
            properties.filterKeys { it != "java.net.useSystemProxies" }.values.any { !it.isNullOrBlank() }
        ) {
            return null
        }
        Proxy.NO_PROXY
    } else {
        if (browser.proxyOverride.isNotBlank() || manual.proxyOverride.isNotBlank()) return null
        val specification = manual.proxyServer.trim()
        if (specification != browser.proxyServer.trim() || specification.length > 4096) return null
        val endpoint = URI(specification)
        if (endpoint.scheme != "http" || endpoint.host.isNullOrBlank() || ':' in endpoint.host ||
            endpoint.port !in 1..65535 ||
            endpoint.rawUserInfo != null || !endpoint.rawPath.isNullOrEmpty() ||
            endpoint.rawQuery != null || endpoint.rawFragment != null
        ) {
            return null
        }
        // Configuration capture must not resolve a proxy hostname or probe an ambiguous SOCKS endpoint.
        Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(endpoint.host, endpoint.port))
    }
    WindowsBrowserProxySnapshot(proxy) {
        manualProvider() == manual && browserProvider() == browser && proxyProperties() == properties
    }
}.getOrNull()

/** Per-connection IE configuration is distinct from the selector's HKCU manual-proxy input. */
internal fun readWindowsBrowserProxySettings(): WindowsBrowserProxySettings? = runCatching {
    val configuration = WindowsIeProxyConfig()
    try {
        if (!WindowsProxyNative.api.WinHttpGetIEProxyConfigForCurrentUser(configuration)) return null
        configuration.read()
        WindowsBrowserProxySettings(
            configuration.autoDetect != 0,
            configuration.autoConfigUrl?.getWideString(0).orEmpty(),
            configuration.proxy?.getWideString(0).orEmpty(),
            configuration.proxyBypass?.getWideString(0).orEmpty(),
        ).takeIf { it.autoConfigUrl.length <= 4096 && it.proxyServer.length <= 4096 && it.proxyOverride.length <= 4096 }
    } finally {
        listOf(configuration.autoConfigUrl, configuration.proxy, configuration.proxyBypass).forEach { pointer ->
            if (pointer != null) WindowsProxyNative.heap.GlobalFree(pointer)
        }
    }
}.getOrNull()

private fun proxyProperties(): Map<String, String?> = listOf(
    "http.proxyHost",
    "https.proxyHost",
    "ftp.proxyHost",
    "socksProxyHost",
    "java.net.useSystemProxies",
).associateWith(System::getProperty)

@Structure.FieldOrder("autoDetect", "autoConfigUrl", "proxy", "proxyBypass")
internal class WindowsIeProxyConfig : Structure() {
    @JvmField var autoDetect: Int = 0

    @JvmField var autoConfigUrl: Pointer? = null

    @JvmField var proxy: Pointer? = null

    @JvmField var proxyBypass: Pointer? = null
}

@Suppress("FunctionName")
private interface WindowsProxyApi : StdCallLibrary {
    fun WinHttpGetIEProxyConfigForCurrentUser(configuration: WindowsIeProxyConfig): Boolean
}

@Suppress("FunctionName")
private interface WindowsProxyHeap : StdCallLibrary {
    fun GlobalFree(pointer: Pointer): Pointer?
}

private object WindowsProxyNative {
    val api: WindowsProxyApi by lazy { Native.load("winhttp", WindowsProxyApi::class.java) }
    val heap: WindowsProxyHeap by lazy { Native.load("kernel32", WindowsProxyHeap::class.java) }
}
