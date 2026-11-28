package mihon.desktop.platform

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

@Isolated
class WindowsBrowserProxySnapshotTest {
    @Test
    fun `static HTTP snapshot matches production selection and tracks OS changes`() {
        var manual = WindowsUserProxySettings(true, "http://127.0.0.1:19876", "")
        var browser = WindowsBrowserProxySettings(false, "", manual.proxyServer, "")
        val selector = WindowsSystemProxySelector(
            fallback = DirectSelector,
            settingsProvider = { manual },
            socks5CapabilityProbe = { error("Explicit HTTP must not probe SOCKS") },
            browserSettingsProvider = { browser },
        )
        val snapshot = selector.browserSnapshot()
        assertNotNull(snapshot, "A proven static HTTP route must be supported")
        snapshot!!
        assertEquals(Proxy.Type.HTTP, snapshot.proxy.type())
        assertEquals("127.0.0.1", (snapshot.proxy.address() as InetSocketAddress).hostString)
        assertEquals(19876, (snapshot.proxy.address() as InetSocketAddress).port)
        for (url in listOf("http://sb01.localhost/", "https://sb01.localhost/")) {
            val selected = selector.select(URI(url)).single()
            assertEquals(selected.type(), snapshot.proxy.type())
            assertEquals(
                (selected.address() as InetSocketAddress).hostString,
                (snapshot.proxy.address() as InetSocketAddress).hostString,
            )
            assertEquals(
                (selected.address() as InetSocketAddress).port,
                (snapshot.proxy.address() as InetSocketAddress).port,
            )
        }
        assertTrue(snapshot.isCurrent())
        browser = browser.copy(autoDetect = true)
        assertFalse(snapshot.isCurrent())
        browser = browser.copy(autoDetect = false)
        assertTrue(snapshot.isCurrent())
        manual = manual.copy(proxyOverride = "<local>")
        assertFalse(snapshot.isCurrent())
        assertEquals("WindowsBrowserProxySnapshot(<redacted>)", snapshot.toString())
    }

    @Test
    fun `bare loopback system endpoint with bypass uses the managed protocol decision`() {
        var manual = WindowsUserProxySettings(true, "127.0.0.1:19876", "<local>;localhost;127.*;10.*")
        for (socks5 in listOf(false, true)) {
            val selector = WindowsSystemProxySelector(
                DirectSelector,
                { manual },
                socks5CapabilityProbe = { socks5 },
                browserSettingsProvider = {
                    WindowsBrowserProxySettings(false, "", manual.proxyServer, manual.proxyOverride)
                },
            )
            val target = URI("https://source.example/")
            val snapshot = selector.browserSnapshot(target)
            assertNotNull(snapshot, "A manual Windows loopback proxy with matching bypass rules must be supported")
            assertEquals(selector.select(target).single().type(), snapshot!!.proxy.type())
            assertEquals(Proxy.NO_PROXY, selector.select(URI("https://127.0.0.1/")).single())
            assertEquals(listOf("<local>", "localhost", "127.*", "10.*"), snapshot.bypassHosts)
            assertTrue(snapshot.isCurrent())
            val old = manual
            manual = manual.copy(proxyOverride = "<local>;localhost")
            assertFalse(snapshot.isCurrent())
            manual = old
            selector.connectFailed(target, selector.select(target).single().address(), IOException())
            assertFalse(snapshot.isCurrent())
        }
    }

    @Test
    fun `unproven automatic bypass protocol and credential configurations are rejected`() {
        val cases = listOf(
            WindowsBrowserProxySettings(true, "", "http://127.0.0.1:19876", ""),
            WindowsBrowserProxySettings(false, "https://pac.invalid/proxy.pac", "", ""),
            WindowsBrowserProxySettings(false, "", "http://127.0.0.1:19876", "https://*.fixture.invalid"),
            WindowsBrowserProxySettings(false, "", "http=proxy.invalid:80;https=proxy.invalid:81", ""),
            WindowsBrowserProxySettings(false, "", "socks5://127.0.0.1:19876", ""),
            WindowsBrowserProxySettings(false, "", "http://user:secret@proxy.invalid:80", ""),
            WindowsBrowserProxySettings(false, "", "http://[::1]:19876", ""),
        )
        for (browser in cases) {
            val selector = WindowsSystemProxySelector(
                DirectSelector,
                { WindowsUserProxySettings(true, browser.proxyServer, browser.proxyOverride) },
                browserSettingsProvider = { browser },
            )
            assertNull(selector.browserSnapshot(), "Unproven routes must remain unsupported")
        }
        val mismatch = WindowsSystemProxySelector(
            DirectSelector,
            { WindowsUserProxySettings(true, "http://127.0.0.1:19876", "") },
            browserSettingsProvider = { WindowsBrowserProxySettings(false, "", "http://127.0.0.1:19877", "") },
        )
        assertNull(mismatch.browserSnapshot())
    }

    @Test
    fun `direct requires the actual JDK selector and both OS sources to agree`() {
        val selector = WindowsSystemProxySelector(
            ProxySelector.getDefault(),
            { WindowsUserProxySettings(false, "", "") },
            browserSettingsProvider = { WindowsBrowserProxySettings(false, "", "", "") },
        )
        val snapshot = selector.browserSnapshot()
        assertNotNull(snapshot)
        assertEquals(Proxy.NO_PROXY, snapshot!!.proxy)
        assertTrue(snapshot.isCurrent())
        val previous = System.getProperty("http.proxyHost")
        try {
            System.setProperty("http.proxyHost", "fixture.invalid")
            assertFalse(snapshot.isCurrent())
            assertNull(selector.browserSnapshot())
        } finally {
            if (previous ==
                null
            ) {
                System.clearProperty("http.proxyHost")
            } else {
                System.setProperty("http.proxyHost", previous)
            }
        }
        val previousSystem = System.getProperty("java.net.useSystemProxies")
        try {
            System.setProperty("java.net.useSystemProxies", (!(previousSystem?.toBoolean() ?: false)).toString())
            assertFalse(snapshot.isCurrent(), "The JVM system-proxy policy belongs to the frozen route identity")
        } finally {
            if (previousSystem == null) {
                System.clearProperty("java.net.useSystemProxies")
            } else {
                System.setProperty("java.net.useSystemProxies", previousSystem)
            }
        }
        assertNull(
            WindowsSystemProxySelector(
                DirectSelector,
                { WindowsUserProxySettings(false, "", "") },
                browserSettingsProvider = { WindowsBrowserProxySettings(false, "", "", "") },
            ).browserSnapshot(),
        )
    }

    @Test
    fun `disabled manual proxy ignores inactive residual endpoints and bypass rules`() {
        val snapshot = WindowsSystemProxySelector(
            ProxySelector.getDefault(),
            { WindowsUserProxySettings(false, "http://proxy.invalid:19876", "<local>") },
            browserSettingsProvider = { WindowsBrowserProxySettings(false, "", "", "<local>") },
        ).browserSnapshot()
        assertNotNull(snapshot, "Inactive manual fields must not block a proven direct connection")
        assertEquals(Proxy.NO_PROXY, snapshot!!.proxy)
    }

    private object DirectSelector : ProxySelector() {
        override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }
}
