package mihon.desktop.platform

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.security.MessageDigest

internal data class MacSystemProxySettings(
    val httpEnabled: Boolean,
    val httpHost: String,
    val httpPort: Int,
    val httpsEnabled: Boolean,
    val httpsHost: String,
    val httpsPort: Int,
    val automatic: Boolean,
    val bypass: Boolean,
    val socksEnabled: Boolean,
    val fingerprint: List<Byte>,
    val scoped: Boolean = false,
) {
    override fun toString(): String = "MacSystemProxySettings(<redacted>)"
}

/** Captures an OS fixed route only when the existing managed selector agrees. */
internal class MacSystemProxySelector(
    private val fallback: ProxySelector,
    private val settingsProvider: () -> MacSystemProxySettings? = ::readMacSystemProxySettings,
) : ProxySelector(), SystemBrowserProxySelector {
    private fun properties() = listOf(
        "http.proxyHost",
        "https.proxyHost",
        "socksProxyHost",
        "http.nonProxyHosts",
    ).associateWith(System::getProperty)

    private fun fixedProxy(settings: MacSystemProxySettings): Proxy? {
        if (settings.automatic || settings.bypass || settings.socksEnabled || settings.scoped ||
            !settings.httpEnabled || !settings.httpsEnabled ||
            settings.httpHost != settings.httpsHost || settings.httpPort != settings.httpsPort ||
            settings.httpPort !in 1..65535 || settings.httpHost.isBlank() || settings.httpHost.length > 253 ||
            settings.httpHost.any { it.isWhitespace() || it in "/@?#" }
        ) {
            return null
        }
        return Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(settings.httpHost, settings.httpPort))
    }

    override fun browserSnapshot(target: URI?): SystemBrowserProxySnapshot? = runCatching {
        val properties = properties()
        val useSystemProxies = System.getProperty("java.net.useSystemProxies")
        if (properties.values.any { !it.isNullOrBlank() }) return null
        val settings = settingsProvider() ?: return null
        val selected = fixedProxy(settings) ?: return null
        val targets = listOfNotNull(URI("http://mihon-proxy.invalid/"), URI("https://mihon-proxy.invalid/"), target)
        fun routesMatch(): Boolean = targets.all { uri ->
            val proxies = fallback.select(uri)
            proxies.size == 1 && proxies.single().type() == selected.type() &&
                (proxies.single().address() as? InetSocketAddress)?.let {
                    val endpoint = selected.address() as InetSocketAddress
                    it.hostString.equals(endpoint.hostString, ignoreCase = true) && it.port == endpoint.port
                } == true
        }
        if (!routesMatch()) return null
        object : SystemBrowserProxySnapshot {
            override val proxy = selected
            override fun isCurrent(): Boolean = runCatching {
                settingsProvider() == settings && properties() == properties &&
                    System.getProperty("java.net.useSystemProxies") == useSystemProxies && routesMatch()
            }.getOrDefault(false)
            override fun toString() = "MacSystemBrowserProxySnapshot(<redacted>)"
        }
    }.getOrNull()

    override fun select(uri: URI): List<Proxy> = fallback.select(uri)

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = fallback.connectFailed(uri, sa, ioe)
}

/** Reads the current effective OS dictionary without spawning a process or resolving an endpoint. */
internal fun readMacSystemProxySettings(): MacSystemProxySettings? = runCatching {
    val cf = MacProxyNative.coreFoundation
    val dictionary = MacProxyNative.systemConfiguration.SCDynamicStoreCopyProxies(null) ?: return null
    try {
        fun value(name: String): Pointer? {
            val key = cf.CFStringCreateWithCString(null, name, 0x08000100) ?: return null
            return try {
                cf.CFDictionaryGetValue(dictionary, key)
            } finally {
                cf.CFRelease(key)
            }
        }
        fun number(name: String): Int {
            val pointer = value(name) ?: return 0
            require(cf.CFGetTypeID(pointer) == cf.CFNumberGetTypeID())
            val result = IntByReference()
            require(cf.CFNumberGetValue(pointer, 9, result) != 0.toByte())
            return result.value
        }
        fun string(name: String): String {
            val pointer = value(name) ?: return ""
            require(cf.CFGetTypeID(pointer) == cf.CFStringGetTypeID())
            val bytes = ByteArray(4096)
            require(cf.CFStringGetCString(pointer, bytes, bytes.size.toLong(), 0x08000100) != 0.toByte())
            return bytes.takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8)
        }
        val exceptions = value("ExceptionsList")
        val bypass = if (exceptions == null) {
            false
        } else {
            require(cf.CFGetTypeID(exceptions) == cf.CFArrayGetTypeID())
            cf.CFArrayGetCount(exceptions) != 0L
        }
        fun hasDictionary(name: String): Boolean {
            val pointer = value(name) ?: return false
            require(cf.CFGetTypeID(pointer) == cf.CFDictionaryGetTypeID())
            return cf.CFDictionaryGetCount(pointer) != 0L
        }
        val data = cf.CFPropertyListCreateData(null, dictionary, 100, 0, null) ?: return null
        val fingerprint = try {
            val count = cf.CFDataGetLength(data)
            require(count in 1..262144)
            val bytes = cf.CFDataGetBytePtr(data)?.getByteArray(0, count.toInt()) ?: return null
            MessageDigest.getInstance("SHA-256").digest(bytes).toList()
        } finally {
            cf.CFRelease(data)
        }
        MacSystemProxySettings(
            httpEnabled = number("HTTPEnable") != 0,
            httpHost = string("HTTPProxy"),
            httpPort = number("HTTPPort"),
            httpsEnabled = number("HTTPSEnable") != 0,
            httpsHost = string("HTTPSProxy"),
            httpsPort = number("HTTPSPort"),
            automatic = number("ProxyAutoConfigEnable") != 0 || number("ProxyAutoDiscoveryEnable") != 0,
            bypass = bypass || number("ExcludeSimpleHostnames") != 0,
            socksEnabled = number("SOCKSEnable") != 0,
            fingerprint = fingerprint,
            scoped = hasDictionary("__SCOPED__") || hasDictionary("__SUPPLEMENTAL__") ||
                value("SupplementalMatchDomains") != null,
        )
    } finally {
        cf.CFRelease(dictionary)
    }
}.getOrNull()

@Suppress("FunctionName")
private interface MacProxySystemConfiguration : Library {
    fun SCDynamicStoreCopyProxies(store: Pointer?): Pointer?
}

@Suppress("FunctionName")
private interface MacProxyCoreFoundation : Library {
    fun CFRelease(value: Pointer)
    fun CFStringCreateWithCString(allocator: Pointer?, value: String, encoding: Int): Pointer?
    fun CFDictionaryGetValue(dictionary: Pointer, key: Pointer): Pointer?
    fun CFGetTypeID(value: Pointer): Long
    fun CFDictionaryGetTypeID(): Long
    fun CFDictionaryGetCount(dictionary: Pointer): Long
    fun CFNumberGetTypeID(): Long
    fun CFStringGetTypeID(): Long
    fun CFArrayGetTypeID(): Long
    fun CFNumberGetValue(number: Pointer, type: Int, value: IntByReference): Byte
    fun CFStringGetCString(string: Pointer, buffer: ByteArray, size: Long, encoding: Int): Byte
    fun CFArrayGetCount(array: Pointer): Long
    fun CFPropertyListCreateData(
        allocator: Pointer?,
        value: Pointer,
        format: Long,
        options: Long,
        error: Pointer?,
    ): Pointer?
    fun CFDataGetLength(data: Pointer): Long
    fun CFDataGetBytePtr(data: Pointer): Pointer?
}

private object MacProxyNative {
    val coreFoundation: MacProxyCoreFoundation by lazy {
        Native.load("CoreFoundation", MacProxyCoreFoundation::class.java)
    }
    val systemConfiguration: MacProxySystemConfiguration by lazy {
        Native.load("SystemConfiguration", MacProxySystemConfiguration::class.java)
    }
}
