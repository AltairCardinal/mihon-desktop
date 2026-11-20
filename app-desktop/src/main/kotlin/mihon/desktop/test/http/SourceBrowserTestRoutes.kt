package mihon.desktop.test.http

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import mihon.desktop.ui.browse.SourceBrowseTestModeBridge

internal fun Route.sourceBrowserTestRoutes(fixture: () -> SourceBrowserTestFixture?) {
    post("/test/source-browser/prepare") {
        val owner = fixture()?.takeUnless { it.isClosed() }
        if (owner == null) {
            call.respondText("{}", ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
        } else {
            try {
                owner.prepare()
                call.respondText(owner.snapshot().toString(), ContentType.Application.Json)
            } catch (_: IllegalStateException) {
                call.respondText("{}", ContentType.Application.Json, HttpStatusCode.Forbidden)
            }
        }
    }
    post("/test/source-browser/reload") {
        val owner = fixture()?.takeIf { it.active() }
        val generation = call.request.queryParameters["generation"]?.toLongOrNull()
        val port = SourceBrowseTestModeBridge.port
        val status = when {
            owner == null -> HttpStatusCode.ServiceUnavailable
            generation == null || generation <= 0 -> HttpStatusCode.BadRequest
            port?.reloadFixture(owner.source, generation, owner::active) == true -> HttpStatusCode.OK
            else -> HttpStatusCode.Conflict
        }
        call.respondText("{}", ContentType.Application.Json, status)
    }
    get("/test/source-browser/state") {
        val owner = fixture()
        if (owner == null) {
            call.respondText("{}", ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
        } else {
            call.respondText(owner.snapshot().toString(), ContentType.Application.Json)
        }
    }
    get("/test/source-browser/site/{path...}") {
        val owner = fixture()?.takeIf { it.active() }
        if (owner == null) {
            call.respondText("", status = HttpStatusCode.ServiceUnavailable)
            return@get
        }
        val path = call.parameters.getAll("path").orEmpty().joinToString("/")
        if (path == "catalog" || path == "manga/fixture") {
            val authenticated = owner.catalog(call.request.headers["Cookie"], call.request.headers["User-Agent"])
            call.respondText(
                if (authenticated) CATALOG else """{"error":"login required"}""",
                ContentType.Application.Json,
                if (authenticated) HttpStatusCode.OK else HttpStatusCode.Unauthorized,
            )
        } else if (path.isEmpty()) {
            owner.page(call.request.headers["User-Agent"])
            call.respondText(LOGIN_PAGE, ContentType.Text.Html)
        } else {
            call.respondText("", status = HttpStatusCode.NotFound)
        }
    }
    post("/test/source-browser/site/login") {
        val owner = fixture()?.takeIf { it.active() }
        if (owner == null) {
            call.respondText("", status = HttpStatusCode.ServiceUnavailable)
        } else {
            call.response.headers.append("Set-Cookie", owner.login())
            call.response.headers.append("Location", "/test/source-browser/site/")
            call.respondText("", status = HttpStatusCode.SeeOther)
        }
    }
}

private const val CATALOG = """{"items":[{"url":"/manga/fixture","title":"RS02 Local Session restored"}]}"""
private const val LOGIN_PAGE = """<!doctype html><html lang="en"><meta charset="utf-8">
<title>RS02 local login</title><body><h1>RS02 local login</h1>
<p>This page uses a fixed fictional session in the isolated test profile.</p>
<form method="post" action="/test/source-browser/site/login">
<button type="submit">Establish test session</button></form>
<p>After submitting, use Return to app in the browser toolbar.</p></body></html>"""
