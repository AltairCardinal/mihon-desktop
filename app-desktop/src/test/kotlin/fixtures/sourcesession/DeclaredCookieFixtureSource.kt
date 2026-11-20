package fixtures.sourcesession

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response

/** Packaged and signed as a real extension by the session wiring test. */
class DeclaredCookieFixtureSource : HttpSource() {
    override val id: Long = 7771L
    override val name = "Declared Cookie fixture"
    override val lang = "en"
    override val baseUrl = System.getProperty("mihon.fixture.source-session.base-url", "http://127.0.0.1:80")
    override val supportsLatest = false
    override fun popularMangaRequest(page: Int): Request {
        val base = baseUrl.toHttpUrl()
        check(base.scheme == "http" && base.host == "127.0.0.1" && base.username.isEmpty() && base.password.isEmpty())
        return Request.Builder().url(checkNotNull(base.resolve("/protected"))).headers(headers).build()
    }

    override fun popularMangaParse(response: Response): MangasPage {
        check(response.isSuccessful) { "Synthetic account request failed" }
        val account = response.body.string().substringBefore('|')
        check(account == "alice" || account == "bob") { "Unexpected synthetic account" }
        val manga = SManga.create()
        manga.url = "/fixture-$account"
        manga.title = "Fixture account $account"
        return MangasPage(listOf(manga), false)
    }
    override fun latestUpdatesRequest(page: Int): Request = error("unused")
    override fun latestUpdatesParse(response: Response): MangasPage = error("unused")
    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request = error("unused")
    override fun searchMangaParse(response: Response): MangasPage = error("unused")
    override fun mangaDetailsParse(response: Response): SManga = error("unused")
    override fun chapterListParse(response: Response): List<SChapter> = error("unused")
    override fun chapterPageParse(response: Response): SChapter = error("unused")
    override fun pageListParse(response: Response): List<Page> = error("unused")
    override fun imageUrlParse(response: Response): String = error("unused")
}
