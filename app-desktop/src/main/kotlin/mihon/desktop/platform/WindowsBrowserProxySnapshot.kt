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
    override val bypassHosts: List<String>,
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
    socks5Capability: (InetSocketAddress) -> Boolean,
    cachedSocks5Capability: (InetSocketAddress) -> Boolean?,
): WindowsBrowserProxySnapshot? = runCatching {
    val manual = manualProvider() ?: return null
    val browser = browserProvider() ?: return null
    val properties = proxyProperties()
    if (browser.autoDetect || browser.autoConfigUrl.isNotBlank()) return null
    val bypassHosts = if (manual.enabled) {
        val browserBypass = browser.proxyOverride.windowsProxyBypassPatterns() ?: return null
        if (manual.proxyOverride.windowsProxyBypassPatterns() != browserBypass) return null
        browserBypass
    } else {
        emptyList()
    }
    var isProxyCurrent: () -> Boolean = { true }
    val proxy = if (!manual.enabled) {
        if (browser.proxyServer.isNotBlank() || fallback.javaClass.name != "sun.net.spi.DefaultProxySelector" ||
            properties.filterKeys { it != "java.net.useSystemProxies" }.values.any { !it.isNullOrBlank() }
        ) {
            return null
        }
        Proxy.NO_PROXY
    } else {
        val specification = manual.proxyServer.trim()
        if (specification != browser.proxyServer.trim() || specification.length > 4096) return null
        val explicit = "://" in specification
        val endpoint = URI(if (explicit) specification else "http://$specification")
        if (!endpoint.scheme.equals("http", ignoreCase = true) || endpoint.host.isNullOrBlank() || ':' in endpoint.host ||
            endpoint.port !in 1..65535 ||
            endpoint.rawUserInfo != null || !endpoint.rawPath.isNullOrEmpty() ||
            endpoint.rawQuery != null || endpoint.rawFragment != null
        ) {
            return null
        }
        val host = endpoint.host
        var type = Proxy.Type.HTTP
        if (!explicit) {
            if (!host.equals("localhost", ignoreCase = true) && !WindowsLoopbackIpv4.matches(host)) return null
            val loopback = InetSocketAddress(host, endpoint.port)
            if (loopback.address?.isLoopbackAddress != true) return null
            val socks5 = socks5Capability(loopback)
            if (socks5) type = Proxy.Type.SOCKS
            isProxyCurrent = { cachedSocks5Capability(loopback) == socks5 }
        }
        Proxy(type, InetSocketAddress.createUnresolved(host, endpoint.port))
    }
    WindowsBrowserProxySnapshot(proxy, bypassHosts) {
        manualProvider() == manual && browserProvider() == browser && proxyProperties() == properties && isProxyCurrent()
    }
}.getOrNull()

private fun String.windowsProxyBypassPatterns(): List<String>? {
    if (length > 4096) return null
    return split(';').map { it.trim().lowercase() }.filter(String::isNotEmpty)
        .takeIf { rules -> rules.all { it == "<local>" || WindowsProxyHostPattern.matches(it) } }
}

internal val WindowsProxyHostPattern = Regex("""[a-z0-9_*\-][a-z0-9._*\-]*""")
private val WindowsLoopbackIpv4 = Regex("""127(?:\.\d{1,3}){3}""")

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
