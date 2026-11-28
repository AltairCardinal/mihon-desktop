package mihon.desktop.sync

import fixtures.sourcesession.signedCookieFixture
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.domain.sync.transport.SyncInitializationResult
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import java.io.File
import java.net.Proxy
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.Properties

/** Opt-in loopback services shared by an isolated packaged desktop peer and the Android B3 runner. */
@Isolated
class PackagedSourceSessionFixtureHostTest {
    @Test
    fun hostProtectedB3RepositoryForPackagedPeers() = runBlocking {
        val path = System.getProperty("mihon.b3.packagedHostDir")
        assumeTrue(!path.isNullOrBlank(), "Requires an isolated packaged B3 host directory")
        val root = File(requireNotNull(path)).canonicalFile
        check(root.isDirectory && root.listFiles()?.isEmpty() == true) { "Host directory must exist and be empty" }
        val timeoutSeconds = System.getProperty("mihon.b3.packagedHostTimeoutSeconds")?.toLong() ?: 900L
        require(timeoutSeconds in 1..3_600)
        val artifacts = File(root, "artifact").also { check(it.mkdir()) }
        val (signedJar, signer) = signedCookieFixture(artifacts)
        val exportedJar = File(root, "source-fixture.jar")
        signedJar.copyTo(exportedJar)
        val jarSha256 = MessageDigest.getInstance("SHA-256").digest(exportedJar.readBytes())
            .joinToString("") { "%02x".format(it) }
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
        var finalObservation: Map<String, String>? = null
        try {
            SourceSessionCrossDeviceFixture(exportedJar).use { fixture ->
                check(fixture.site.socketAddress.address.isLoopbackAddress)
                check(fixture.git.server.socketAddress.address.isLoopbackAddress)
                val api = "http://127.0.0.1:${fixture.git.server.port}"
                val material = SyncSpaceCrypto.create(SPACE_ID, 1, SPACE_PASSWORD)
                val initialized = GitHubSyncTransport(
                    client,
                    { SYNTHETIC_TOKEN },
                    api,
                    spaceMaterial = material,
                ).initialize(fixture.repository, SPACE_ID, 1)
                assertTrue(initialized is SyncInitializationResult.Initialized, "Fixture bootstrap failed")
                fun observation(): Map<String, String> = synchronized(fixture.git) {
                    mapOf(
                        "protocolVersion" to "1",
                        "authScopeBlobCount" to fixture.git.files(fixture.repository.branch).keys
                            .count { it.startsWith(".mihon-sync/auth-v1/scopes/") }.toString(),
                        "authPathWriteCount" to fixture.git.pathWrites.entries
                            .filter { it.key.startsWith(".mihon-sync/auth-v1/") }.sumOf { it.value.size }.toString(),
                        "protected401Count" to fixture.protectedUnauthorizedResponses.get().toString(),
                        "protected200Count" to fixture.protectedAuthorizedResponses.get().toString(),
                        "browserConfirmedCount" to fixture.browserConfirmedRequests.get().toString(),
                    )
                }
                writeAtomic(root, "host-observed.properties", observation())
                writeAtomic(
                    root,
                    "host-ready.properties",
                    mapOf(
                        "protocolVersion" to "1",
                        "gitPort" to fixture.git.server.port.toString(),
                        "sitePort" to fixture.site.port.toString(),
                        "sourceSigner" to signer,
                        "space" to SPACE_ID,
                        "sourceId" to SOURCE_ID.toString(),
                        "sourcePackage" to SOURCE_PACKAGE,
                        "sourceOrigin" to SOURCE_ORIGIN,
                        "sourceJarFile" to exportedJar.name,
                        "sourceJarSha256" to jarSha256,
                        "repositoryOwner" to fixture.repository.owner,
                        "repositoryName" to fixture.repository.name,
                        "repositoryBranch" to fixture.repository.branch,
                        "siteBaseUrl" to "http://127.0.0.1:${fixture.site.port}",
                        "apiBaseUrl" to api,
                    ),
                )
                withTimeout(timeoutSeconds * 1_000) {
                    while (!File(root, "host-stop").isFile) {
                        check(!File(root, "host-failure").isFile) { "Packaged peer reported a failure" }
                        delay(250)
                        writeAtomic(root, "host-observed.properties", observation())
                    }
                }
                check(!File(root, "host-failure").isFile) { "Packaged peer reported a failure" }
                finalObservation = observation()
                writeAtomic(root, "host-observed.properties", requireNotNull(finalObservation))
            }
            writeAtomic(root, "host-stopped.properties", requireNotNull(finalObservation) + ("status" to "PASSED"))
        } catch (failure: Throwable) {
            writeAtomic(root, "host-stopped.properties", (finalObservation ?: emptyMap()) + ("status" to "FAILED"))
            throw failure
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private fun writeAtomic(root: File, name: String, values: Map<String, String>) {
        val temporary = File(root, "$name.tmp")
        temporary.outputStream().use { output ->
            Properties().apply { values.forEach { (key, value) -> setProperty(key, value) } }
                .store(output, "Synthetic packaged source-session fixture")
        }
        Files.move(temporary.toPath(), File(root, name).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private companion object {
        const val SOURCE_ID = 7771L
        const val SOURCE_PACKAGE = "fixtures.sourcesession"
        const val SOURCE_ORIGIN = "http://127.0.0.1:80"
        const val SPACE_ID = "b3-loopback-space"
        const val SPACE_PASSWORD = "b3-fixture-only-password"
        const val SYNTHETIC_TOKEN = "synthetic-token"
    }
}
