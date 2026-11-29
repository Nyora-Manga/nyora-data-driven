package app.nyora.data.engine

import app.nyora.core.model.MangaListFilter
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The listing routes (admin-ajax → `?s=` → archive) are a liveness fallback for sites whose AJAX
 * endpoint died. They must never turn a host's anti-bot signal, a cancellation, or a site that is
 * unreachable on every route into a quiet empty page.
 */
class MadaraListingFallbackTest {
    private val card = """<div class="page-item-detail"><a href="/manga/example/">Example</a><div class="post-title">Example</div></div>"""
    private val empty = "<html><body></body></html>"

    private fun route(request: HttpRequest): String = when {
        request.url.endsWith("/wp-admin/admin-ajax.php") -> "ajax"
        "?s=" in request.url -> "search"
        else -> "archive"
    }

    @Test
    fun emptyAjaxFallsThroughSearchToTheArchive() = runBlocking {
        val context = RecordingEngineContext { request ->
            HttpResponse(request.url, 200, if (route(request) == "archive") card else empty, emptyMap())
        }
        val list = MadaraEngine(testSource("FIXTURE"), context).getPopular(0)
        assertEquals(1, list.size)
        assertEquals(listOf("ajax", "search", "archive"), context.requests.map(::route))
    }

    @Test
    fun aDeadAjaxEndpointIsSkippedWhenAnotherRouteAnswers() = runBlocking {
        val context = RecordingEngineContext { request ->
            when (route(request)) {
                "ajax" -> throw IOException("HTTP 403 for ${request.url}")
                "search" -> HttpResponse(request.url, 200, empty, emptyMap())
                else -> HttpResponse(request.url, 200, card, emptyMap())
            }
        }
        val list = MadaraEngine(testSource("FIXTURE"), context).getPopular(0)
        assertEquals(1, list.size)
        assertEquals(3, context.requests.size)
    }

    @Test
    fun anAntiBotSignalIsRethrownBeforeAnyRetry() = runBlocking {
        for (message in listOf(
            "verification_required sourceId=data:fixture origin=https://example.com/",
            "Cloudflare challenge on https://example.com/",
            "NetShield blocked the request",
        )) {
            val context = RecordingEngineContext { throw IOException(message) }
            val failure = assertFailsWith<IOException> { MadaraEngine(testSource("FIXTURE"), context).getPopular(0) }
            assertEquals(message, failure.message)
            assertEquals(1, context.requests.size, "no second route after an anti-bot signal: $message")
        }
    }

    @Test
    fun aWrappedAntiBotSignalCountsToo() = runBlocking {
        val context = RecordingEngineContext { throw IOException("relay failed", IOException("verification_required sourceId=data:fixture")) }
        assertFailsWith<IOException> { MadaraEngine(testSource("FIXTURE"), context).getPopular(0) }
        assertEquals(1, context.requests.size)
    }

    @Test
    fun cancellationIsNeverRetried() = runBlocking {
        val context = RecordingEngineContext { throw CancellationException("closed") }
        assertFailsWith<CancellationException> { MadaraEngine(testSource("FIXTURE"), context).getPopular(0) }
        assertEquals(1, context.requests.size)
    }

    @Test
    fun whenEveryRouteFailsTheFirstErrorSurfacesInsteadOfAnEmptyList() = runBlocking {
        val context = RecordingEngineContext { request -> throw IOException("timeout on ${route(request)}") }
        val failure = assertFailsWith<IOException> { MadaraEngine(testSource("FIXTURE"), context).getPopular(0) }
        assertEquals("timeout on ajax", failure.message)
        assertEquals(3, context.requests.size)
    }

    @Test
    fun aGenuinelyEmptyListingStaysEmpty() = runBlocking {
        val context = RecordingEngineContext { request -> HttpResponse(request.url, 200, empty, emptyMap()) }
        assertTrue(MadaraEngine(testSource("FIXTURE"), context).getPopular(0).isEmpty())
        assertEquals(3, context.requests.size)
    }

    @Test
    fun aSearchNeverFallsBackToTheArchive() = runBlocking {
        val context = RecordingEngineContext { request -> HttpResponse(request.url, 200, empty, emptyMap()) }
        assertTrue(MadaraEngine(testSource("FIXTURE"), context).search(0, "hero", MangaListFilter.EMPTY).isEmpty())
        assertEquals(listOf("ajax", "search"), context.requests.map(::route))
    }

    @Test
    fun withoutAjaxSitesUseSearchThenArchive() = runBlocking {
        val context = RecordingEngineContext { request ->
            HttpResponse(request.url, 200, if (route(request) == "archive") card else empty, emptyMap())
        }
        val source = testSource("FIXTURE", rawConfig = mapOf("withoutAjax" to true), config = EngineConfig.Madara(withoutAjax = true))
        assertEquals(1, MadaraEngine(source, context).getPopular(0).size)
        assertEquals(listOf("search", "archive"), context.requests.map(::route))
    }
}
