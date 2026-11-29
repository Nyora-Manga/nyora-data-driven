package app.nyora.data.engine

import app.nyora.core.model.Manga
import app.nyora.data.runtime.DefaultEngineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Live proof for the MangaFire engine: popular -> details -> pages against mangafire.to. Runs only
 * when NYORA_LIVE_SOURCES=1, because the site blocks datacenter IPs and CI runners never reach it.
 */
class MangaFireLiveTest {
    @Test
    fun popularDetailsAndPagesAnswerFromTheLiveSite() {
        if (System.getenv("NYORA_LIVE_SOURCES") != "1") return
        runBlocking {
            val engine = MangaFireEngine(productionMangaFireSource("MANGAFIRE_EN"), DefaultEngineContext())
            val popular = withTimeout(30_000) { engine.getPopular(0) }
            assertTrue(popular.isNotEmpty(), "popular listing is empty")
            val details = withTimeout(30_000) { engine.getDetails(popular.first()) }
            val chapters = details.chapters.orEmpty()
            assertTrue(chapters.isNotEmpty(), "no chapters for ${details.url}")
            val pages = withTimeout(30_000) { engine.getPageList(chapters.first()) }
            assertTrue(pages.isNotEmpty(), "no pages for ${chapters.first().url}")
            println("MangaFire live: popular=${popular.size} first=${details.title} (${details.url}) chapters=${chapters.size} " +
                "firstChapter=${chapters.first().url} pages=${pages.size} firstPage=${pages.first().url}")
        }
    }

    private fun productionMangaFireSource(id: String): SourceDef {
        val row = productionRow("mangafire", id)
        val config = row.optJSONObject("config")
        val rawConfig = buildMap<String, Any?> {
            if (config != null) for (key in config.keys()) put(key, config.get(key))
            put("pageSize", row.optInt("pageSize", 50))
        }
        return SourceDef(
            id = row.getString("id"), name = row.getString("name"), lang = row.optString("lang", "en"),
            nsfw = row.optBoolean("nsfw", false), engine = EngineId.MADARA, domain = row.getString("domain"),
            config = EngineConfig.Madara(), rawConfig = rawConfig,
        )
    }
}
