package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.network.NetworkHelper
import mockwebserver3.Dispatcher
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Keeps the original source URL, interceptors and CookieJar and confines the actual socket to the TLS fixture. */
internal class AndroidSignedSourceLoopback(
    cacheDir: File,
    private val network: NetworkHelper,
    private val allowedHosts: Set<String>,
    dispatcher: Dispatcher,
) : AutoCloseable {
    val deniedRoutes = CopyOnWriteArrayList<String>()
    private val changedFields = mutableListOf<Pair<java.lang.reflect.Field, OkHttpClient>>()
    private val server = MockWebServer()
    private val certificate: X509Certificate
    private val trustManager: X509TrustManager
    private val clientSsl: SSLContext

    init {
        val certificateFile = File(cacheDir, "sb07-loopback-fixture.p12")
        val actualDigest = MessageDigest.getInstance("SHA-256").digest(certificateFile.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(actualDigest == P12_SHA256) { "Unexpected loopback TLS fixture" }
        val store = KeyStore.getInstance("PKCS12").apply {
            certificateFile.inputStream().use { load(it, P12_PASSWORD.toCharArray()) }
        }
        certificate = (store.getCertificate("fixture") as X509Certificate).also { it.checkValidity() }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(store, P12_PASSWORD.toCharArray())
        }.keyManagers
        trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(
                KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    setCertificateEntry("fixture", certificate)
                },
            )
        }.trustManagers.filterIsInstance<X509TrustManager>().single()
        val serverSsl = SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) }
        clientSsl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }

        server.useHttps(serverSsl.socketFactory)
        server.dispatcher = dispatcher
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    fun installRoutes() {
        // Preserve production NetworkHelper interceptors; redirect only the final loopback socket/TLS.
        for (fieldName in listOf("client", "nonCloudflareClient", "cloudflareClient")) {
            val field = NetworkHelper::class.java.getDeclaredField(fieldName).apply { isAccessible = true }
            val original = field.get(network) as OkHttpClient
            val routed = original.newBuilder()
                .proxy(Proxy.NO_PROXY)
                .dns(
                    Dns { host ->
                        if (host !in allowedHosts) {
                            deniedRoutes.add("dns:$host")
                            error("Refusing undeclared host: $host")
                        }
                        listOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
                    },
                )
                .socketFactory(object : SocketFactory() {
                    override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
                        override fun connect(endpoint: SocketAddress, timeout: Int) {
                            val address = endpoint as InetSocketAddress
                            if (!address.address.isLoopbackAddress || address.port != 443) {
                                deniedRoutes.add("socket:${address.hostString}:${address.port}")
                                error("Refusing undeclared socket route")
                            }
                            super.connect(InetSocketAddress("127.0.0.1", server.port), timeout)
                        }
                    }
                    override fun createSocket(host: String, port: Int): Socket = error("Unsupported")
                    override fun createSocket(
                        host: String,
                        port: Int,
                        localHost: InetAddress,
                        localPort: Int,
                    ): Socket = error("Unsupported")
                    override fun createSocket(host: InetAddress, port: Int): Socket = error("Unsupported")
                    override fun createSocket(
                        address: InetAddress,
                        port: Int,
                        localAddress: InetAddress,
                        localPort: Int,
                    ): Socket = error("Unsupported")
                })
                .sslSocketFactory(clientSsl.socketFactory, trustManager)
                .hostnameVerifier { host, session ->
                    host in allowedHosts &&
                        session.peerCertificates.firstOrNull()?.encoded?.contentEquals(certificate.encoded) == true
                }
                .build()
            changedFields.add(field to original)
            field.set(network, routed)
        }
    }

    override fun close() {
        try {
            changedFields.asReversed().forEach { (field, original) -> field.set(network, original) }
        } finally {
            server.close()
        }
    }

    private companion object {
        const val P12_SHA256 = "740fd25d716dabb72e72082879367f41e20c9541dd6457af16970a6ff36fbff4"
        const val P12_PASSWORD = "sb07-public-test-fixture"
    }
}
