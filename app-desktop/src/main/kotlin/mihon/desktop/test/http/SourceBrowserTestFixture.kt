package mihon.desktop.test.http

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.DesktopTestProfile
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import tachiyomi.domain.source.service.SourceRegistration
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

/** Fixed local first-party login, sharing the production managed client and browser entry. */
internal class SourceBrowserTestFixture(
    profile: File,
    private val helper: DesktopNetworkHelper,
    baseUrl: String,
    verifyProfile: (() -> Unit)? = null,
) : AutoCloseable {
    private val verifyProfile = verifyProfile ?: {
        val directory = profile.canonicalFile
        check(DesktopTestProfile.root == directory)
        val marker = directory.resolve(".mihon-test-profile")
        check(
            !Files.isSymbolicLink(marker.toPath()) &&
                marker.readText(Charsets.UTF_8) == "mihon-desktop-test-profile-v1\n",
        )
        check(DesktopPlatformPaths.current().databaseFile.canonicalFile.toPath().startsWith(directory.toPath()))
    }
    private var prepared = false
    private var closed = false
    private var unauthorized = 0
    private var authorized = 0
    private var logins = 0
    private var pages = 0
    private var browserUaMatches = false
    private var httpUaMatches = false
    val source = SourceBrowserTestSource(helper, baseUrl)

    init {
        val url = baseUrl.toHttpUrl()
        require(url.scheme == "http" && url.host == "127.0.0.1" && url.encodedPath == "/")
    }

    @Synchronized
    fun prepare() {
        check(!closed) { "Fixture closed" }
        verifyProfile()
        check(SourceBrowserTestFixtureBridge.install(this)) { "Another fixture owns the registration" }
        prepared = true
    }

    @Synchronized
    fun isClosed(): Boolean = closed

    @Synchronized
    fun active(): Boolean = prepared && !closed && runCatching { verifyProfile() }.isSuccess

    @Synchronized
    fun snapshot() = buildJsonObject {
        put("prepared", active())
        put("sourceId", SourceBrowserTestSource.SOURCE_ID)
        put("unauthorized", unauthorized)
        put("authorized", authorized)
        put("logins", logins)
        put("pages", pages)
        put("browserUaMatches", browserUaMatches)
        put("httpUaMatches", httpUaMatches)
    }

    @Synchronized
    fun catalog(cookie: String?, agent: String?): Boolean {
        check(active())
        httpUaMatches = agent == SourceBrowserTestSource.USER_AGENT
        val accepted = cookie.orEmpty().split(';').any { it.trim() == COOKIE_PAIR }
        if (accepted) authorized++ else unauthorized++
        return accepted
    }

    @Synchronized
    fun page(agent: String?) {
        check(active())
        pages++
        browserUaMatches = agent == SourceBrowserTestSource.USER_AGENT
    }

    @Synchronized
    fun login(): String {
        check(active())
        logins++
        return "$COOKIE_PAIR; Path=/test/source-browser/site/; Max-Age=3600; HttpOnly; SameSite=Lax"
    }

    @Synchronized
    override fun close() {
        closed = true
        prepared = false
        SourceBrowserTestFixtureBridge.clear(this)
    }

    private companion object {
        const val COOKIE_PAIR = "rs02_fixture=local-session-only"
    }
}

internal class SourceBrowserTestSource(
    private val helper: DesktopNetworkHelper,
    serverBaseUrl: String,
) : HttpSource() {
    override val id = SOURCE_ID
    override val name = "RS02 Local Session"
    override val lang = "en"
    override val supportsLatest = false
    override val baseUrl = "$serverBaseUrl/test/source-browser/site"
    override val client get() = helper.clientForSource(id)
    override fun headersBuilder(): Headers.Builder = Headers.Builder().add("User-Agent", USER_AGENT)
    override fun popularMangaRequest(
        page: Int,
    ): Request = Request.Builder().url("$baseUrl/catalog").headers(headers).build()
    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request = popularMangaRequest(page)
    override fun popularMangaParse(response: Response): MangasPage = MangasPage(
        Json.parseToJsonElement(response.body.string()).jsonObject.getValue("items").jsonArray.map { value ->
            val item = value.jsonObject
            SManga.create().apply {
                url = item.getValue("url").jsonPrimitive.content
                title = item.getValue("title").jsonPrimitive.content
            }
        },
        false,
    )
    override fun searchMangaParse(response: Response): MangasPage = popularMangaParse(response)
    override fun mangaDetailsParse(response: Response): SManga = popularMangaParse(response).mangas.single()
    override fun chapterListParse(response: Response): List<SChapter> = emptyList()
    override fun pageListParse(response: Response): List<Page> = emptyList()
    override fun chapterPageParse(response: Response): SChapter = SChapter.create()

    companion object {
        const val SOURCE_ID = 9_876_543_211L
        const val USER_AGENT = "Mihon RS02 fixture/1"
    }
}

internal object SourceBrowserTestFixtureBridge {
    private val fixture = AtomicReference<SourceBrowserTestFixture?>()
    fun install(value: SourceBrowserTestFixture): Boolean =
        fixture.compareAndSet(null, value) || fixture.get() === value
    fun registrations(): List<SourceRegistration> = fixture.get()?.takeIf { it.active() }?.let {
        listOf(SourceRegistration(it.source, SourceBrowserTestSource.SOURCE_ID))
    }.orEmpty()
    fun clear(value: SourceBrowserTestFixture) = fixture.compareAndSet(value, null)
}
