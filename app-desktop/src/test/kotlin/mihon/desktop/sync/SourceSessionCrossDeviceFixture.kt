package mihon.desktop.sync

import mihon.data.sync.SyncGitHttpFixture
import mihon.data.sync.auth.GitHubSyncSpaceClient
import mihon.domain.sync.transport.SyncRepository
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import java.io.File
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Shared by the two real runtime peers through loopback forwarding on an isolated emulator. */
internal class SourceSessionCrossDeviceFixture(signedExtension: File) : AutoCloseable {
    val repository = SyncRepository(
        "fixture-owner",
        GitHubSyncSpaceClient.REPOSITORY_NAME,
        GitHubSyncSpaceClient.BRANCH,
    )
    val git = SyncGitHttpFixture(empty = true, repositoryOverride = repository)
    val site = MockWebServer()
    val gitRequests = ConcurrentLinkedQueue<String>()
    val androidReadyForWarmRevoke = AtomicBoolean()
    val windowsRevokePublished = AtomicBoolean()
    val verifiedBrowserAccounts = ConcurrentLinkedQueue<String>()
    val protectedUnauthorizedResponses = AtomicInteger()
    val protectedAuthorizedResponses = AtomicInteger()
    val browserConfirmedRequests = AtomicInteger()

    init {
        val gitDispatch = git.server.dispatcher
        git.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                gitRequests += "${request.method} ${request.url.encodedPath}"
                return respond(request)
            }

            private fun respond(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/user" -> json("""{"id":1,"login":"fixture-owner","type":"User"}""")
                "/user/installations" -> json(
                    """
                    {"installations":[{"id":1,"app_slug":"mihon-desktop","account":{"id":1,"type":"User"},
                    "suspended_at":null,"permissions":{"administration":"write","contents":"write","metadata":"read"},
                    "repository_selection":"selected"}]}
                    """.trimIndent(),
                )
                "/user/installations/1/repositories" -> json(
                    """{"repositories":[${repositoryJson()}]}""",
                )
                "/repos/${repository.fullName}" ->
                    if (request.method == "GET") json(repositoryJson()) else gitDispatch.dispatch(request)
                else -> gitDispatch.dispatch(request)
            }
        }

        site.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/source-fixture.jar" -> MockResponse.Builder()
                    .body(Buffer().write(signedExtension.readBytes()))
                    .build()
                "/login/alice" -> session("alice")
                "/login/alice-refresh" -> session("alice-refresh")
                "/login/bob" -> session("bob")
                "/browser/login/alice" -> browserSession("alice")
                "/browser/login/bob" -> browserSession("bob")
                "/browser/form" -> MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "text/html; charset=utf-8")
                    .body(
                        "<!doctype html><title>Fixture sign-in</title>" +
                            "<form action='/browser/login/alice' method='get'>" +
                            "<button type='submit'>Sign in as Alice</button></form>",
                    )
                    .build()
                "/browser/confirmed" -> {
                    browserConfirmedRequests.incrementAndGet()
                    cookieValues(request, "sid").singleOrNull()?.removePrefix("session-")
                        ?.takeIf { it in setOf("alice", "bob") }?.let(verifiedBrowserAccounts::add)
                    MockResponse(code = 204)
                }
                "/local/preferences" -> MockResponse.Builder()
                    .code(204)
                    .addHeader("Set-Cookie", "theme=dark; Path=/; SameSite=Lax; Max-Age=3600")
                    .addHeader("Set-Cookie", "sid=unmanaged; Path=/local; SameSite=Lax; Max-Age=3600")
                    .build()
                "/protected" -> {
                    val auth = cookieValues(request, "sid").singleOrNull()
                    val theme = cookieValues(request, "theme").singleOrNull().orEmpty()
                    when (auth) {
                        "session-alice", "session-alice-refresh" -> {
                            protectedAuthorizedResponses.incrementAndGet()
                            MockResponse(code = 200, body = "alice|$theme")
                        }
                        "session-bob" -> {
                            protectedAuthorizedResponses.incrementAndGet()
                            MockResponse(code = 200, body = "bob|$theme")
                        }
                        else -> {
                            protectedUnauthorizedResponses.incrementAndGet()
                            MockResponse(code = 401, body = "signed-out|$theme")
                        }
                    }
                }
                "/local/check" -> MockResponse(
                    code = 200,
                    body = cookieValues(request, "sid").sorted().joinToString(","),
                )
                "/hot/revoke-ready" -> {
                    androidReadyForWarmRevoke.set(true)
                    MockResponse(code = 204)
                }
                "/hot/revoke-published" -> MockResponse(code = if (windowsRevokePublished.get()) 204 else 409)
                else -> MockResponse(code = 404)
            }
        }
        site.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    private fun repositoryJson(): String {
        val size = if (runCatching { git.head(repository.branch) }.isSuccess) 1 else 0
        return """
            {"id":99,"name":"${repository.name}","full_name":"${repository.fullName}",
            "owner":{"id":1,"login":"fixture-owner","type":"User"},"private":true,"disabled":false,
            "archived":false,"default_branch":"main","size":$size,
            "description":"","permissions":{"push":true,"admin":true}}
        """.trimIndent()
    }

    private fun session(account: String): MockResponse = MockResponse.Builder()
        .code(204)
        .addHeader("Set-Cookie", "sid=session-$account; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
        .build()

    private fun browserSession(account: String): MockResponse = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "text/html; charset=utf-8")
        .addHeader("Set-Cookie", "sid=session-$account; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
        .body("<!doctype html><title>Fixture sign-in</title><script>fetch('/browser/confirmed')</script>")
        .build()

    private fun cookieValues(request: RecordedRequest, key: String): List<String> =
        request.headers.values("Cookie").flatMap { it.split(';') }
            .map { it.trim() }
            .filter { it.substringBefore('=') == key }
            .map { it.substringAfter('=') }

    private fun json(body: String): MockResponse = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    override fun close() {
        try {
            site.close()
        } finally {
            git.close()
        }
    }
}
