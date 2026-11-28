package mihon.desktop.extension

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Test-only physical transport: original URLs and source interceptors remain intact. */
internal class Sb07LoopbackTransport(
    private val allowedHosts: Set<String>,
    private val respond: (Request) -> Response,
) : AutoCloseable {
    data class Request(val method: String, val host: String, val path: String, val headers: Headers, val body: String)
    data class Response(
        val code: Int = 200,
        val body: String = "{}",
        val headers: Headers = Headers.headersOf(),
        val chunked: Boolean = false,
    )

    data class Arrival(val method: String, val host: String, val path: String)

    val requests = CopyOnWriteArrayList<Request>()
    val arrivals = CopyOnWriteArrayList<Arrival>()
    val deniedHosts = CopyOnWriteArrayList<String>()
    val deniedSocketRoutes = CopyOnWriteArrayList<String>()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val executor = Executors.newCachedThreadPool { action ->
        Thread(action, "SB07-loopback").apply { isDaemon = true }
    }

    // Public fake key, committed solely for loopback tests; never a production trust anchor.
    private val store = KeyStore.getInstance("PKCS12").apply {
        checkNotNull(
            Sb07LoopbackTransport::class.java.getResourceAsStream("/extensions/real/sb07-loopback-fixture.p12"),
        )
            .use { load(it, "sb07-public-test-fixture".toCharArray()) }
    }
    private val certificate = (store.getCertificate("fixture") as X509Certificate).also { it.checkValidity() }
    val leafSans: List<String> = certificate.subjectAlternativeNames.mapNotNull { it[1] as? String }
    private val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(
            KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("fixture", certificate)
            },
        )
    }.trustManagers.filterIsInstance<X509TrustManager>().single()
    private val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
        init(store, "sb07-public-test-fixture".toCharArray())
    }.keyManagers
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val https = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        httpsConfigurator = HttpsConfigurator(SSLContext.getInstance("TLS").apply { init(keys, null, null) })
    }

    init {
        require(allowedHosts.isNotEmpty())
        listOf(http, https).forEach { server ->
            server.executor = executor
            server.createContext("/") { exchange -> handle(exchange) }
            server.start()
        }
    }

    fun client(base: OkHttpClient): OkHttpClient = base.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .dns(
            Dns { host ->
                if (host !in allowedHosts) {
                    deniedHosts += host
                    error("Fixture refuses an undeclared host")
                }
                listOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
            },
        )
        .socketFactory(object : SocketFactory() {
            override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    val address = endpoint as InetSocketAddress
                    if (!address.address.isLoopbackAddress) {
                        deniedSocketRoutes += "${address.hostString}:${address.port}"
                        error("Fixture refuses an external socket")
                    }
                    val port = when (address.port) {
                        80 -> http.address.port
                        443 -> https.address.port
                        else -> {
                            deniedSocketRoutes += "${address.hostString}:${address.port}"
                            error("Fixture refuses an undeclared port")
                        }
                    }
                    super.connect(InetSocketAddress("127.0.0.1", port), timeout)
                }
            }.also { sockets += it }
            override fun createSocket(host: String, port: Int): Socket = error("Use the checked route connector")
            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
                error("Use the checked route connector")
            override fun createSocket(host: InetAddress, port: Int): Socket = error("Use the checked route connector")
            override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
                error("Use the checked route connector")
        })
        .sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory, trust)
        .hostnameVerifier { host, session ->
            host in allowedHosts &&
                session.peerCertificates.firstOrNull()?.encoded?.contentEquals(certificate.encoded) == true
        }
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    private fun handle(exchange: HttpExchange) {
        exchange.use {
            val host = exchange.requestHeaders.getFirst("Host").substringBefore(':')
            arrivals += Arrival(exchange.requestMethod, host, exchange.requestURI.path)
            if (host !in allowedHosts) deniedHosts += host
            check(host in allowedHosts) { "Fixture refuses an undeclared HTTP host" }
            val bytes = exchange.requestBody.readNBytes(1024 * 1024 + 1)
            check(bytes.size <= 1024 * 1024) { "Fixture request exceeds its budget" }
            val headers = Headers.Builder().apply {
                exchange.requestHeaders.forEach { (name, values) -> values.forEach { add(name, it) } }
            }.build()
            val request =
                Request(
                    exchange.requestMethod,
                    host,
                    exchange.requestURI.toString(),
                    headers,
                    bytes.toString(Charsets.UTF_8),
                )
            requests += request
            val response = respond(request)
            response.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            val body = response.body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(response.code, if (response.chunked) 0 else body.size.toLong())
            exchange.responseBody.write(body)
        }
    }

    override fun close() {
        http.stop(0)
        https.stop(0)
        sockets.forEach { it.close() }
        executor.shutdownNow()
        check(executor.awaitTermination(5, TimeUnit.SECONDS)) { "Fixture transport workers did not exit" }
    }
}
