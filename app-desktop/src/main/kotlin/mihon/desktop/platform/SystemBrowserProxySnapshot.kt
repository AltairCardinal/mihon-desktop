package mihon.desktop.platform

import java.net.Proxy
import java.net.URI

internal interface SystemBrowserProxySelector {
    fun browserSnapshot(target: URI? = null): SystemBrowserProxySnapshot?
}

internal interface SystemBrowserProxySnapshot {
    val proxy: Proxy
    val bypassHosts: List<String>
        get() = emptyList()
    fun isCurrent(): Boolean
}
