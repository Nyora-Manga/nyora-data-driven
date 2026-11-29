package app.nyora.data.engine

import app.nyora.core.model.Manga
import app.nyora.core.model.MangaChapter
import app.nyora.core.model.MangaListFilter
import app.nyora.core.model.MangaState
import app.nyora.core.model.SortOrder
import kotlinx.coroutines.runBlocking
import java.net.URLDecoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The data-driven MangaFire engine must sign and shape requests exactly like the helper's native
 * adapter, because every Nyora client hashes MangaFire identities from the same urls. The expected
 * `vrf` values below were produced by the helper's verified signer for the same inputs.
 */
class MangaFireEngineTest {

    private val titlesBody = """
        {"items":[
          {"id":1,"hid":"dkw","slug":"one-piece","title":"One Piece","type":"manga","status":"releasing",
           "poster":{"small":"https://s.mfcdn.nl/p@100.webp","medium":"https://s.mfcdn.nl/p@300.webp","large":"https://s.mfcdn.nl/p.webp"},
           "latestChapter":1200,"url":"/title/dkw-one-piece"},
          {"id":2,"hid":"kw9j9","slug":"blue-lockk","title":"Blue Lock","type":"manga","status":"finished","poster":{"medium":"https://s.mfcdn.nl/b@300.webp"}}
        ],"meta":{"lastPage":40,"hasNext":true}}
    """.trimIndent()

    private val detailsBody = """
        {"data":{"hid":"wQpoj","slug":"example","title":"Example","type":"manhwa","status":"on_hiatus",
          "poster":{"large":"https://s.mfcdn.nl/e.webp"},
          "synopsisHtml":"<p>First line.<br>Second <b>line</b>.</p>",
          "authors":[{"title":"Author A"}],"artists":[{"title":"Artist B"},{"title":"Author A"}],
          "genres":[{"title":"Action"},{"title":"Drama"}],"themes":[{"title":"School Life"}]}}
    """.trimIndent()

    private val chaptersPage1 = """
        {"items":[{"id":300,"number":11.5,"name":"","createdAt":1700000300,"type":"Official"},
                  {"id":200,"number":11,"name":"Reunion","createdAt":1700000200,"type":"Official"}],
         "meta":{"lastPage":2,"hasNext":true}}
    """.trimIndent()

    private val chaptersPage2 = """
        {"items":[{"id":100,"number":10,"name":null,"createdAt":1700000100,"type":"Official"}],
         "meta":{"lastPage":2,"hasNext":false}}
    """.trimIndent()

    private val singleChapterPage = """
        {"items":[{"id":100,"number":10,"name":null,"createdAt":1700000100,"type":"Official"}],
         "meta":{"lastPage":1,"hasNext":false}}
    """.trimIndent()

    private val pagesBody = """{"data":{"pages":[{"url":"https://cdn.example/1.webp"},{"url":"https://cdn.example/2.webp"}]}}"""

    private fun engine(
        id: String = "MANGAFIRE_EN",
        rawConfig: Map<String, Any?> = mapOf("language" to "en", "pageSize" to 50),
        responder: (HttpRequest) -> HttpResponse,
    ): Pair<MangaFireEngine, RecordingEngineContext> {
        val ctx = RecordingEngineContext(responder)
        val source = testSource(id, rawConfig = rawConfig, domain = "mangafire.to")
        return MangaFireEngine(source, ctx) to ctx
    }

    private fun ok(body: String) = { request: HttpRequest -> HttpResponse(request.url, 200, body, emptyMap()) }

    private fun query(url: String): Map<String, String> = url.substringAfter('?').split('&')
        .associate { pair ->
            URLDecoder.decode(pair.substringBefore('='), "UTF-8") to URLDecoder.decode(pair.substringAfter('='), "UTF-8")
        }

    @Test
    fun popularSignsTheTitlesRequestLikeTheSiteDoes() = runBlocking {
        val (engine, ctx) = engine(responder = ok(titlesBody))

        val popular = engine.getPopular(0)

        val request = ctx.requests.single()
        assertEquals("https://mangafire.to/api/titles", request.url.substringBefore('?'))
        assertEquals(
            mapOf("order[views_30d]" to "desc", "page" to "1", "limit" to "50", "vrf" to "8sK3xtqdFZdD1d-yEmkP1xkAaXb7oSK54WttidWIJ0AiyAVEqx8wQlBW1qgZ"),
            query(request.url),
        )
        assertEquals("application/json", request.headers["Accept"])
        assertEquals("https://mangafire.to/", request.headers["Referer"])
        assertEquals("XMLHttpRequest", request.headers["X-Requested-With"])

        assertEquals(listOf("/title/dkw-one-piece", "/title/kw9j9-blue-lockk"), popular.map { it.url })
        assertEquals(popular.map { it.url }, popular.map { it.id })
        assertEquals("One Piece", popular[0].title)
        assertEquals("https://s.mfcdn.nl/p.webp", popular[0].coverUrl)
        assertEquals("https://s.mfcdn.nl/b@300.webp", popular[1].coverUrl)
        assertEquals("https://mangafire.to/title/dkw-one-piece", popular[0].publicUrl)
        assertEquals(MangaState.ONGOING, popular[0].state)
        assertEquals(MangaState.FINISHED, popular[1].state)
        assertEquals("MANGAFIRE_EN", popular[0].source)
    }

    @Test
    fun latestAndSearchCarryTheirOwnSignatures() = runBlocking {
        val (engine, ctx) = engine(responder = ok(titlesBody))

        engine.getLatest(1)
        engine.search(0, "one piece")
        engine.search(0, "", MangaListFilter(sortOrder = SortOrder.UPDATED))

        val latest = query(ctx.requests[0].url)
        assertEquals("desc", latest["order[chapter_updated_at]"])
        assertEquals("2", latest["page"])
        assertEquals("8sK3xtqdFZdD1d-yEmkP1xkAaXb7oSJTkOK_4EZWBxSbApw9C1IPTNIupXVcAcNBlbFbZDCP", latest["vrf"])

        val search = query(ctx.requests[1].url)
        assertEquals("one piece", search["keyword"])
        assertEquals("1", search["page"])
        assertEquals("8sK3xtqdFZfetBhus6bRApNr5zMeEWBTZ95f9C_GdK1bchY3Fv5HBdo", search["vrf"])
        assertTrue("keyword=one+piece" in ctx.requests[1].url, "the raw keyword is form-encoded on the wire")

        assertEquals("desc", query(ctx.requests[2].url)["order[chapter_updated_at]"], "an empty query sorted by UPDATED is the latest listing")
    }

    @Test
    fun detailsCollectEveryChapterPageInReadingOrder() = runBlocking {
        val (engine, ctx) = engine { request ->
            val body = when {
                request.url.contains("/chapters?") && request.url.contains("page=1&") -> chaptersPage1
                request.url.contains("/chapters?") && request.url.contains("page=2&") -> chaptersPage2
                request.url.contains("/api/titles/wQpoj?") -> detailsBody
                else -> error("unexpected request ${request.url}")
            }
            HttpResponse(request.url, 200, body, emptyMap())
        }

        val details = engine.getDetails(Manga(id = "/title/wQpoj-example", title = "", url = "/title/wQpoj-example"))

        assertEquals(3, ctx.requests.size)
        assertEquals("https://mangafire.to/api/titles/wQpoj?vrf=8sK3xtqdFdujacXw-A", ctx.requests[0].url)
        val chapters1 = query(ctx.requests[1].url)
        assertEquals(
            mapOf("language" to "en", "sort" to "number", "order" to "desc", "page" to "1", "limit" to "200",
                "vrf" to "8sK3xtqdFdujacXw-Gp1xBFRreErV_QfKjCaRKewOt_TuPMsTmUHM-L9D9PVZtlXJR94BkXoSq6V-69n7OQyr4Tp0cBjl6_pGes"),
            chapters1,
        )
        assertEquals("2", query(ctx.requests[2].url)["page"])

        assertEquals("/title/wQpoj-example", details.url)
        assertEquals("Example", details.title)
        assertEquals(MangaState.PAUSED, details.state)
        val description = details.description.orEmpty()
        assertTrue("First line." in description && "Second line." in description && "<" !in description, description)
        assertEquals(listOf("Author A", "Artist B"), details.authors.toList())
        assertEquals(listOf("Manhwa", "Action", "Drama", "School Life"), details.tags.map { it.title })

        val chapters = details.chapters.orEmpty()
        assertEquals(listOf("100", "200", "300"), chapters.map { it.id }, "newest-first API pages come back oldest first")
        assertEquals(listOf(10f, 11f, 11.5f), chapters.map { it.number })
        assertEquals("/title/wQpoj-example/100-chapter-10-en", chapters[0].url)
        assertEquals("/title/wQpoj-example/300-chapter-11.5-en", chapters[2].url)
        assertEquals("Ch. 10", chapters[0].title)
        assertEquals("Ch. 11 - Reunion", chapters[1].title)
        assertEquals(1700000100000L, chapters[0].uploadDate)
        assertEquals("Official", chapters[0].scanlator)
    }

    @Test
    fun pageListTargetsTheChapterOrVolumeEndpoint() = runBlocking {
        val (engine, ctx) = engine(responder = ok(pagesBody))

        val chapterPages = engine.getPageList(MangaChapter(id = "12345", url = "/title/wQpoj-example/12345-chapter-10-en"))
        val volumePages = engine.getPageList(MangaChapter(id = "777", url = "/title/wQpoj-example/volume/777"))

        assertEquals("https://mangafire.to/api/chapters/12345?vrf=8vPRXa1JjvVTxq_Rmfmw", ctx.requests[0].url)
        assertEquals("https://mangafire.to/api/volumes/777?vrf=8iollBwznxjRspBx", ctx.requests[1].url)
        assertEquals(listOf("https://cdn.example/1.webp", "https://cdn.example/2.webp"), chapterPages.map { it.url })
        assertEquals(2, volumePages.size)
        assertEquals("https://mangafire.to/", chapterPages[0].headers["Referer"])
        assertEquals("https://cdn.example/1.webp", engine.getPageImageUrl(chapterPages[0]))
        assertEquals("https://mangafire.to/", engine.resolvePageImageRequest(chapterPages[0]).headers["Referer"])
    }

    @Test
    fun blockedResponsesSurfaceInsteadOfAnEmptyListing() = runBlocking {
        val (engine, _) = engine { request -> HttpResponse(request.url, 403, "<html>Just a moment...</html>", emptyMap()) }

        val failure = assertFailsWith<IllegalStateException> { engine.getPopular(0) }

        assertTrue("HTTP 403" in failure.message.orEmpty(), failure.message)
        assertTrue("Cloudflare" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun languageFollowsTheRowConfigThenTheHistoricalId() = runBlocking {
        val (latam, latamCtx) = engine(id = "MANGAFIRE_ES_LA", rawConfig = mapOf("language" to "es-la")) { request ->
            HttpResponse(request.url, 200, if ("/chapters?" in request.url) singleChapterPage else detailsBody, emptyMap())
        }
        val (brazil, brazilCtx) = engine(id = "MANGAFIRE_PT_BR", rawConfig = emptyMap()) { request ->
            HttpResponse(request.url, 200, if ("/chapters?" in request.url) singleChapterPage else detailsBody, emptyMap())
        }

        val latamChapters = latam.getDetails(Manga(id = "/title/wQpoj-example", title = "", url = "/title/wQpoj-example")).chapters.orEmpty()
        val brazilChapters = brazil.getDetails(Manga(id = "/title/wQpoj-example", title = "", url = "/title/wQpoj-example")).chapters.orEmpty()

        assertEquals("es-la", query(latamCtx.requests[1].url)["language"])
        assertEquals("/title/wQpoj-example/100-chapter-10-es-la", latamChapters.single().url)
        assertEquals("pt-br", query(brazilCtx.requests[1].url)["language"])
        assertEquals("/title/wQpoj-example/100-chapter-10-pt-br", brazilChapters.single().url)
        assertEquals("en", MangaFireConfig.languageFromSourceId("data:MANGAFIRE_EN"))
        assertEquals(50, MangaFireConfig.fromRawConfig(emptyMap(), "MANGAFIRE_PT_BR").pageSize, "page size defaults to the site's 50")
    }

    @Test
    fun signerCanonicalisesFieldsByNameAndKeepsRequestOrderForTies() {
        val canonical = MangaFireVrf.canonicalQuery(listOf("page" to "1", "order[views_30d]" to "desc", "limit" to "50", "page" to "2"))

        assertEquals("limit=50&order[views_30d]=desc&page=1&page=2", canonical)
        assertEquals("8sK3xtqdFdujacXw-A", MangaFireVrf.token("/titles/wQpoj"))
        assertFailsWith<IllegalArgumentException> { MangaFireVrf.token("titles") }
    }
}
