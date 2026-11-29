package app.nyora.data.engine

import app.nyora.core.model.ContentRating
import app.nyora.core.model.Manga
import app.nyora.core.model.MangaChapter
import app.nyora.core.model.MangaListFilter
import app.nyora.core.model.MangaPage
import app.nyora.core.model.MangaState
import app.nyora.core.model.MangaTag
import app.nyora.core.model.SortOrder
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale

/**
 * MangaBuddyEngine — a bespoke, DATA-DRIVEN [SourceEngine] for the rebuilt MangaBuddy
 * (`mangabuddy1.co.uk` and its takedown-rotation siblings).
 *
 * The legacy MangaBuddy ran on the shared MadTheme stack ([MadthemeEngine]); the site was rebuilt as a
 * server-rendered Tailwind/NextUI app with an entirely different shape, so the madtheme selectors no
 * longer match. This engine targets the new structure directly:
 *
 *  - Browse is server-rendered. `/home` carries the trending/popular carousels; `/latest-updates?page=N`
 *    is the paginated recent-updates grid. Each card is `a[href*="/series/"]` carrying the title in a
 *    `title` attribute (on the anchor or a child) and the cover in a descendant `img` (lazy `data-src`,
 *    on the `cdn4.sags2mobile.com` host).
 *  - Series urls are `/series/{slug}.{base64id}`; chapter urls append `/chapter-{num}`.
 *  - The details page lists chapters inline as `a[href*="/chapter-"]`; there are no per-row upload dates
 *    in the markup, so [MangaChapter.uploadDate] is 0 and the chapter number is parsed from the url.
 *  - The reader page ships every page image as `img[data-number]` with an absolute `data-src` on the CDN,
 *    which loads to a plain client with no Referer gate.
 *
 * Search is NOT server-rendered (the `/manga-list` grid and its `?search=` form are client-rendered via
 * an ad-obscured XHR with no recoverable open endpoint), so [FilterCapabilities.search] is false and
 * [search] returns empty — this is a browse-only source by design.
 *
 * CONTRACT (identical posture to the sibling engines): String ids namespaced `"{sourceId}:{relHref}"`,
 * `List` collections, `uploadDate` epoch-millis, `contentRating` ADULT when [SourceDef.nsfw]. The browse
 * paginator is 1-based, so the url page number is `page + 1`. [EngineContext.http] is the sole network
 * surface; bodies are parsed with [Jsoup] so selectors stay explicit. Per-engine knobs are read from
 * [SourceDef.rawConfig] into [MangaBuddyConfig], each defaulting to the stock value.
 */
class MangaBuddyEngine(
    override val source: SourceDef,
    private val ctx: EngineContext,
) : SourceEngine {

    private val cfg: MangaBuddyConfig = MangaBuddyConfig.from(source.rawConfig)

    /** Domain honoring the user runtime override (kotatsu `configKeyDomain`). */
    private val domain: String
        get() = ctx.prefs.getString(KEY_DOMAIN)?.takeIf { it.isNotBlank() } ?: source.domain

    private val userAgent: String?
        get() = ctx.prefs.getString(KEY_UA)?.takeIf { it.isNotBlank() } ?: cfg.userAgent

    private val locale: Locale =
        source.lang.takeIf { it.isNotBlank() && it != "all" }?.let(Locale::forLanguageTag) ?: Locale.ROOT

    // -----------------------------------------------------------------------------------------
    // Capabilities / sort orders
    // -----------------------------------------------------------------------------------------

    override val availableSortOrders: Set<SortOrder> =
        linkedSetOf(SortOrder.POPULARITY, SortOrder.UPDATED)

    // Browse-only: no server-rendered search endpoint on the rebuilt site.
    override val capabilities: FilterCapabilities = FilterCapabilities(
        multipleTags = false,
        tagsExclusion = false,
        search = false,
        searchWithFilters = false,
        year = false,
        authorSearch = false,
    )

    // -----------------------------------------------------------------------------------------
    // Listing
    // -----------------------------------------------------------------------------------------

    override suspend fun getPopular(page: Int): List<Manga> {
        // `/home` carousels are a single server-rendered page with no pagination.
        if (page > 0) return emptyList()
        return parseCards(fetchDoc("https://$domain/${cfg.homePath}"))
    }

    override suspend fun getLatest(page: Int): List<Manga> {
        val url = "https://$domain/${cfg.latestPath}?page=${page + 1}"
        return parseCards(fetchDoc(url))
    }

    override suspend fun search(page: Int, query: String?, filter: MangaListFilter): List<Manga> =
        emptyList()

    override suspend fun getAvailableTags(): Set<MangaTag> = emptySet()

    /**
     * Parse the server-rendered series cards shared by `/home` and `/latest-updates`. A card is an
     * `a[href*="/series/"]` whose href is a bare series path (`/series/{slug}.{id}`, no `/chapter-`);
     * the title comes from a `title` attribute (anchor or descendant) or the cover `img[alt]`, and the
     * cover from the descendant `img`'s lazy src. Cards are deduped by their series path.
     */
    private fun parseCards(doc: Document): List<Manga> {
        val out = ArrayList<Manga>()
        val seen = HashSet<String>()
        for (a in doc.select("a[href*=/series/]")) {
            val href = seriesPathOrNull(a.attrAsRelativeUrl("href")) ?: continue
            if (!seen.add(href)) continue
            val title = (a.attr("title").takeIf { it.isNotBlank() }
                ?: a.selectFirst("[title]")?.attr("title")?.takeIf { it.isNotBlank() }
                ?: a.selectFirst("img")?.attr("alt")?.takeIf { it.isNotBlank() })
                ?.trim().orEmpty()
            if (title.isEmpty()) continue
            out.add(
                Manga(
                    id = uid(href),
                    title = title,
                    altTitles = emptyList(),
                    url = href,
                    publicUrl = href.toAbsoluteUrl(domain),
                    rating = RATING_UNKNOWN,
                    isNsfw = source.nsfw,
                    contentRating = if (source.nsfw) ContentRating.ADULT else null,
                    coverUrl = a.selectFirst("img")?.imgSrc(),
                    tags = emptyList(),
                    state = null,
                    authors = emptyList(),
                    largeCoverUrl = null,
                    description = null,
                    chapters = null,
                    source = source.id,
                ),
            )
        }
        return out
    }

    // -----------------------------------------------------------------------------------------
    // Details + chapters
    // -----------------------------------------------------------------------------------------

    override suspend fun getDetails(manga: Manga): Manga {
        val doc = fetchDoc(manga.url.toAbsoluteUrl(domain))

        val title = doc.selectFirst("h1[itemprop=name]")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: manga.title

        val description = doc.selectFirst("[itemprop=description]")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("div.summary, div.description, p.description")?.text()?.takeIf { it.isNotBlank() }

        val cover = doc.selectFirst("img.cover-image, div.cover img, img[itemprop=image]")?.imgSrc()
            ?: manga.coverUrl

        val tags = doc.select("a[href*=/tag/], a[href*=/genre/]").mapNotNull { a ->
            val name = a.text().trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val key = a.attr("href").trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            MangaTag(title = name.toTitleCase(locale), key = key, source = source.id)
        }.distinctBy { it.key }

        val state = doc.selectFirst("*:containsOwn(Status) + *, span.status, div.status")?.text()?.lowercase()?.let {
            when {
                "ongoing" in it || "on going" in it || "releasing" in it -> MangaState.ONGOING
                "completed" in it || "finished" in it -> MangaState.FINISHED
                else -> null
            }
        }

        return manga.copy(
            title = title,
            description = description,
            coverUrl = cover,
            largeCoverUrl = cover,
            tags = tags,
            state = state,
            chapters = parseChapters(doc),
            contentRating = if (source.nsfw || manga.contentRating == ContentRating.ADULT) {
                ContentRating.ADULT
            } else {
                ContentRating.SAFE
            },
        )
    }

    /**
     * Chapters are inline `a[href*="/chapter-"]` links on the details page. There is no upload date in
     * the markup. The chapter number is parsed from the `chapter-{num}` url suffix; rows are deduped by
     * href and returned in ascending chapter order.
     */
    private fun parseChapters(doc: Document): List<MangaChapter> {
        val seen = HashSet<String>()
        val rows = ArrayList<Pair<Float, MangaChapter>>()
        for (a in doc.select("a[href*=/chapter-]")) {
            val href = seriesChapterPathOrNull(a.attrAsRelativeUrl("href")) ?: continue
            if (!seen.add(href)) continue
            val num = CHAPTER_NUM.find(href)?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: 0f
            val label = a.selectFirst("img")?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: a.text().trim().takeIf { it.isNotBlank() }
                ?: "Chapter ${num.pretty()}"
            rows.add(
                num to MangaChapter(
                    id = uid(href),
                    title = label,
                    number = num,
                    volume = 0,
                    url = href,
                    scanlator = null,
                    uploadDate = 0L,
                    branch = null,
                    source = source.id,
                ),
            )
        }
        return rows.sortedBy { it.first }.map { it.second }
    }

    // -----------------------------------------------------------------------------------------
    // Pages
    // -----------------------------------------------------------------------------------------

    override suspend fun getPageList(chapter: MangaChapter): List<MangaPage> {
        val doc = fetchDoc(chapter.url.toAbsoluteUrl(domain))
        val known = HashSet<String>()
        val result = ArrayList<MangaPage>()
        // Reader images: <img data-number="N" ... data-src="https://cdn.../N.webp">
        for (img in doc.select("img[data-number]")) {
            val url = img.imgSrc() ?: continue
            if (known.add(url)) {
                result.add(MangaPage(id = uid(url), url = url, preview = null, source = source.id))
            }
        }
        return result
    }

    override suspend fun getPageImageUrl(page: MangaPage): String = page.url.toAbsoluteUrl(domain)

    // -----------------------------------------------------------------------------------------
    // Networking
    // -----------------------------------------------------------------------------------------

    private suspend fun fetchDoc(url: String): Document {
        val headers = HashMap<String, String>()
        headers["Referer"] = "https://$domain/"
        userAgent?.let { headers["User-Agent"] = it }
        val resp = ctx.http(HttpRequest(url = url, headers = headers))
        return Jsoup.parse(resp.body, resp.url)
    }

    // -----------------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------------

    /** Keep only bare series paths `/series/{slug}.{id}` (reject the index and chapter urls). */
    private fun seriesPathOrNull(relative: String): String? {
        val path = relative.substringBefore('?').substringBefore('#').trimEnd('/')
        return path.takeIf { SERIES_PATH.matches(it) }
    }

    /** Keep only chapter paths `/series/{slug}.{id}/chapter-{num}`. */
    private fun seriesChapterPathOrNull(relative: String): String? {
        val path = relative.substringBefore('?').substringBefore('#').trimEnd('/')
        return path.takeIf { SERIES_CHAPTER_PATH.matches(it) }
    }

    private fun uid(relativeUrl: String): String = "${source.id}:$relativeUrl"

    private fun Element.attrAsRelativeUrl(attr: String): String {
        val abs = absUrl(attr)
        return if (abs.isNotEmpty()) abs.toRelativeUrl(domain) else attr(attr)
    }

    private fun Element.imgSrc(): String? {
        for (a in IMG_ATTRS) {
            val v = attr(a).trim()
            if (v.isNotEmpty() && !v.startsWith("data:")) return v.toAbsoluteUrl(domain)
        }
        return null
    }

    private fun String.toAbsoluteUrl(domain: String): String = when {
        isEmpty() -> "https://$domain"
        startsWith("http://") || startsWith("https://") -> this
        startsWith("//") -> "https:$this"
        startsWith("/") -> "https://$domain$this"
        else -> "https://$domain/$this"
    }

    private fun String.toRelativeUrl(domain: String): String {
        if (isEmpty() || startsWith("/")) return this
        return replace(Regex("^[^/]{2,6}://${Regex.escape(domain)}+/", RegexOption.IGNORE_CASE), "/")
    }

    private fun String.toTitleCase(locale: Locale): String =
        split(' ').joinToString(" ") { w ->
            if (w.isEmpty()) w else w.substring(0, 1).uppercase(locale) + w.substring(1).lowercase(locale)
        }

    private fun Float.pretty(): String =
        if (this % 1f == 0f) toInt().toString() else toString()

    private companion object {
        private const val KEY_DOMAIN = "domain"
        private const val KEY_UA = "userAgent"
        private const val RATING_UNKNOWN = -1f

        // `/series/{slug}.{id}` with exactly one path segment after /series/.
        private val SERIES_PATH = Regex("""^/series/[^/]+$""")
        // `/series/{slug}.{id}/chapter-{num}`.
        private val SERIES_CHAPTER_PATH = Regex("""^/series/[^/]+/chapter-[0-9.]+$""")
        private val CHAPTER_NUM = Regex("""chapter-([0-9.]+)""")

        private val IMG_ATTRS = listOf(
            "data-src", "data-cfsrc", "data-original", "data-lazy-src", "src",
        )
    }
}

/** Per-engine pure-data config for [MangaBuddyEngine], parsed from [SourceDef.rawConfig]. */
data class MangaBuddyConfig(
    val userAgent: String? = null,
    val homePath: String = "home",
    val latestPath: String = "latest-updates",
) {
    companion object {
        private fun Map<String, Any?>.str(key: String, default: String): String =
            (this[key] as? String)?.takeIf { it.isNotBlank() } ?: default

        private fun Map<String, Any?>.strOrNull(key: String): String? =
            (this[key] as? String)?.takeIf { it.isNotBlank() }

        fun from(raw: Map<String, Any?>): MangaBuddyConfig {
            if (raw.isEmpty()) return MangaBuddyConfig()
            val d = MangaBuddyConfig()
            return MangaBuddyConfig(
                userAgent = raw.strOrNull("userAgent"),
                homePath = raw.str("homePath", d.homePath),
                latestPath = raw.str("latestPath", d.latestPath),
            )
        }
    }
}

/**
 * Factory wiring the MangaBuddy engine into the registry (no code loading). Keyed by the string
 * "mangabuddy". The shared [EngineId] enum has no MANGABUDDY member yet and adding one would modify a
 * shared file owned by the contract, which this agent must not do; [engineId] therefore throws. When
 * [EngineId] is extended, point [engineId] at EngineId.MANGABUDDY and drop the override.
 */
object MangaBuddyEngineFactory : EngineFactory {
    const val ENGINE_KEY: String = "mangabuddy"

    override val engineId: EngineId
        get() = throw UnsupportedOperationException(
            "MangaBuddyEngine is keyed by the string \"mangabuddy\"; add EngineId.MANGABUDDY to wire it via the enum.",
        )

    override fun create(def: SourceDef, context: EngineContext): SourceEngine =
        MangaBuddyEngine(def, context)
}
