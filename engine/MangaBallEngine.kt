package app.nyora.data.engine

import app.nyora.core.model.ContentRating
import app.nyora.core.model.Manga
import app.nyora.core.model.MangaChapter
import app.nyora.core.model.MangaListFilter
import app.nyora.core.model.MangaPage
import app.nyora.core.model.MangaState
import app.nyora.core.model.MangaTag
import app.nyora.core.model.SortOrder
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * MangaBallEngine — a single, generic, DATA-DRIVEN [SourceEngine] for **mangaball.com**, covering
 * every language variant with one engine. MangaBall migrated from a Laravel/HTML + CSRF stack to a
 * React/Next.js front-end talking to a public JSON API host (`api.mangaball.com/api/v1/…`). The
 * front-end HTML is behind a Cloudflare interstitial, but the API host is open (no cookie, no CSRF,
 * no challenge), so this engine talks to the API directly and never touches the HTML site.
 *
 * WHY ONE ENGINE FOR ALL LANGUAGE VARIANTS: the only per-variant knob is [MangaBallConfig.siteLanguages]
 * — the site's translation-language codes (English=["en"], German=["de"], Korean=["kr"], …). It is
 * threaded into exactly two params: `translated_language` on the browse/search endpoint and
 * `language` on the chapter-listing endpoint. Everything else is identical, so each catalogue row
 * supplies its own `siteLanguages` and nothing else changes.
 *
 * API SURFACE (all GET, host = [MangaBallConfig.apiHost], prefix `/api/v1`):
 *   browse/search  `/title/search-advanced?sort_by=&sort_order=desc&page=&limit=&user_id=&adult_mode=no_18`
 *                  `&tag_mode=AND&translated_language={lang}[&keyword={q}][&included_tags=id,id]`  → {data:[title]}
 *   details        `/title/detail/{titleId}`                                                        → {data:title}
 *   chapters       `/title/chapter-listing?title_id=&page=1&limit=1000&group_by=chapter_number`
 *                  `&sort_order=asc&language={lang}&search=&user_id=`                                → {data:[chapter], pagination}
 *   pages          `/chapter-detail?chapter_id={id}`                                                 → {data:{chapter:{pages:[absUrl]}}}
 *
 * IMAGES: the reader `pages` come back as ABSOLUTE urls on a rotating storage CDN that gates on the
 * site `Referer`; that Referer is attached to every [MangaPage] via [MangaPage.headers] so the core
 * downloader sends it. Covers come as `image.cover.path` (relative) resolved against the configurable
 * [MangaBallConfig.coverCdnBase]; the cover host fingerprints clients, so covers are best-effort and
 * the base is a config knob so it can be repointed without an engine rebuild.
 *
 * DOMAIN-MODEL / CONFIG ASSUMPTIONS: canonical `app.nyora.core.model` types, String ids, `List`/`Set`
 * collections, `uploadDate` = epoch millis, `source` = [SourceDef.id]. [Manga.url] holds the raw title
 * id (re-read in getDetails); [MangaChapter.url] holds the chapter id (re-read in getPageList). The
 * shared sealed [EngineConfig] is intentionally NOT extended; config comes from the [SourceDef.rawConfig]
 * escape-hatch map into [MangaBallConfig]. Bodies are parsed with [org.json]; [EngineContext.http] is
 * the sole network surface.
 */
class MangaBallEngine(
	override val source: SourceDef,
	private val ctx: EngineContext,
) : SourceEngine {

	private val cfg: MangaBallConfig = MangaBallConfig.fromRawConfig(source.rawConfig)

	/** Domain honoring the user runtime override (kotatsu `configKeyDomain`). */
	private val domain: String
		get() = ctx.prefs.getString(KEY_DOMAIN)?.takeIf { it.isNotBlank() } ?: source.domain

	private val baseUrl: String
		get() = "https://$domain"

	/** JSON API base, e.g. `https://api.mangaball.com/api/v1`. */
	private val apiBase: String
		get() = "https://${cfg.apiHost}/api/v1"

	/** The single translation-language code threaded into the browse + chapter filters. */
	/** First configured language, normalized to the API's code (jp->ja, kr->ko, zh*->cn). */
	private val siteLanguage: String
		get() {
			val raw = cfg.siteLanguages.firstOrNull()?.takeIf { it.isNotBlank() } ?: "en"
			return LANG_MAP[raw.lowercase(Locale.ROOT)] ?: raw
		}

	private val isoDateFormat: SimpleDateFormat
		get() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ENGLISH).apply {
			timeZone = TimeZone.getTimeZone("UTC")
		}

	// -----------------------------------------------------------------------------------------
	// Capabilities / sort orders
	// -----------------------------------------------------------------------------------------

	override val availableSortOrders: Set<SortOrder> = linkedSetOf(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.NEWEST,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
		SortOrder.RELEVANCE,
	)

	override val capabilities: FilterCapabilities = FilterCapabilities(
		multipleTags = true,
		tagsExclusion = false,
		search = true,
		searchWithFilters = true,
		year = false,
		authorSearch = false,
	)

	// -----------------------------------------------------------------------------------------
	// Listing: getPopular / getLatest / search (all funnel to the search-advanced endpoint)
	// -----------------------------------------------------------------------------------------

	override suspend fun getPopular(page: Int): List<Manga> =
		listPage(page, "views_total", null, MangaListFilter.EMPTY)

	override suspend fun getLatest(page: Int): List<Manga> =
		listPage(page, "lastupdate", null, MangaListFilter.EMPTY)

	override suspend fun search(page: Int, query: String?, filter: MangaListFilter): List<Manga> {
		val q = (query?.takeIf { it.isNotEmpty() } ?: filter.query)?.trim().orEmpty()
		val sortBy = if (q.isNotEmpty()) "views_total" else sortParam(filter)
		return listPage(page, sortBy, q.ifEmpty { null }, filter)
	}

	override suspend fun getAvailableTags(): Set<MangaTag> =
		TAG_DEFINITIONS.mapTo(LinkedHashSet(TAG_DEFINITIONS.size)) {
			MangaTag(title = it.title, key = it.id, source = source.id)
		}

	private fun sortParam(filter: MangaListFilter): String = "lastupdate"

	/** The contract hands 0-indexed pages; the API paginator is 1-based (page = contractPage + 1). */
	private suspend fun listPage(
		page: Int,
		sortBy: String,
		keyword: String?,
		filter: MangaListFilter,
	): List<Manga> {
		val url = buildString {
			append(apiBase).append("/title/search-advanced")
			append("?sort_by=").append(sortBy)
			append("&sort_order=desc")
			append("&adult_mode=no_18")
			append("&tag_mode=AND")
			append("&page=").append((page + 1).toString())
			append("&limit=").append(cfg.pageSize.toString())
			append("&user_id=").append(cfg.userId.enc())
			append("&translated_language=").append(siteLanguage.enc())
			if (!keyword.isNullOrEmpty()) append("&keyword=").append(keyword.enc())
			val includeIds = filter.tags.mapNotNull { it.key.takeIf { k -> k.isNotBlank() } }
			if (includeIds.isNotEmpty()) append("&included_tags=").append(includeIds.joinToString(",").enc())
		}
		val data = getJson(url).optJSONArray("data") ?: return emptyList()
		return (0 until data.length()).mapNotNull { i -> parseManga(data.optJSONObject(i) ?: return@mapNotNull null) }
	}

	private fun parseManga(obj: JSONObject): Manga {
		val id = obj.optString("id").ifEmpty { obj.optString("_id") }
		val slug = obj.optString("slug")
		val name = obj.optString("name").ifEmpty { obj.optString("title", id) }
		val altTitles = obj.optJSONArray("alternateName").toStringList().filter { it.isNotBlank() && it != name }
		val nsfw = obj.optBoolean("is18plus") || obj.optBoolean("is_manhwa18") || obj.optBoolean("is_manhwah")
		return Manga(
			id = id,
			title = name,
			altTitles = altTitles,
			url = id,
			publicUrl = if (slug.isNotEmpty()) "$baseUrl/title-detail/$id-$slug" else "$baseUrl/title-detail/$id",
			isNsfw = nsfw,
			contentRating = if (nsfw) ContentRating.ADULT else ContentRating.SAFE,
			coverUrl = resolveCover(obj.optJSONObject("image")),
			source = source.id,
		)
	}

	/** Covers: `image.cover.path` against the configurable CDN base, else the external mangaupdates url. */
	private fun resolveCover(image: JSONObject?): String? {
		if (image == null) return null
		val path = image.optJSONObject("cover")?.optString("path").orEmpty()
		if (path.isNotEmpty()) {
			val base = cfg.coverCdnBase.trimEnd('/')
			return "$base/$path"
		}
		image.optString("cdn_mangaupdates").takeIf { it.startsWith("http") }?.let { return it }
		image.optString("file").takeIf { it.startsWith("http") }?.let { return it }
		return null
	}

	// -----------------------------------------------------------------------------------------
	// Details + chapters
	// -----------------------------------------------------------------------------------------

	override suspend fun getDetails(manga: Manga): Manga {
		val titleId = manga.url.ifEmpty { manga.id }
		val data = getJson("$apiBase/title/detail/${titleId.enc()}").optJSONObject("data")
			?: return manga.copy(chapters = fetchChapters(titleId))

		val name = data.optString("name").ifEmpty { manga.title }
		val description = data.optString("description").takeIf { it.isNotEmpty() }
		val authorsArr = data.optJSONArray("author")
		val authors = when {
			authorsArr != null -> authorsArr.toStringList()
			data.optString("author").isNotEmpty() -> listOf(data.optString("author"))
			else -> emptyList()
		}.filter { it.isNotBlank() }

		val tags = data.optJSONArray("tags").let { arr ->
			if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { i ->
				val t = arr.optJSONObject(i) ?: return@mapNotNull null
				val key = t.optString("id").ifEmpty { t.optString("_id") }
				val title = t.optString("name").ifEmpty { t.optString("title") }
				if (title.isEmpty()) null else MangaTag(title = title, key = key, source = source.id)
			}
		}

		val state = when (data.optString("status").lowercase(Locale.ROOT)) {
			"ongoing", "releasing", "publishing" -> MangaState.ONGOING
			"completed", "finished", "complete" -> MangaState.FINISHED
			"hiatus", "paused" -> MangaState.PAUSED
			"cancelled", "canceled", "dropped" -> MangaState.ABANDONED
			else -> null
		}
		val nsfw = data.optBoolean("is18plus") || data.optBoolean("is_manhwa18") || data.optBoolean("is_manhwah") || manga.isNsfw

		return manga.copy(
			title = name,
			altTitles = data.optJSONArray("alternateName").toStringList().filter { it.isNotBlank() && it != name }.ifEmpty { manga.altTitles },
			description = description,
			coverUrl = resolveCover(data.optJSONObject("image")) ?: manga.coverUrl,
			tags = tags.ifEmpty { manga.tags },
			authors = authors,
			state = state,
			isNsfw = nsfw,
			contentRating = if (nsfw) ContentRating.ADULT else ContentRating.SAFE,
			chapters = fetchChapters(titleId),
		)
	}

	/**
	 * All chapters for the configured language in one call (`limit=1000`); grouped by chapter_number,
	 * ascending. Duplicate numbers (same chapter from different scan groups) are collapsed to the first.
	 */
	private suspend fun fetchChapters(titleId: String): List<MangaChapter> {
		val url = buildString {
			append(apiBase).append("/title/chapter-listing")
			append("?title_id=").append(titleId.enc())
			append("&page=1&limit=1000&group_by=chapter_number&sort_order=asc")
			append("&language=").append(siteLanguage.enc())
			append("&search=&user_id=")
		}
		val data = getJson(url).optJSONArray("data") ?: return emptyList()
		val seen = HashSet<Float>()
		val out = ArrayList<MangaChapter>(data.length())
		for (i in 0 until data.length()) {
			val c = data.optJSONObject(i) ?: continue
			val chId = c.optString("id").ifEmpty { c.optString("_id") }
			if (chId.isEmpty()) continue
			val number = c.optDouble("number", 0.0).toFloat().let { if (it.isFinite()) it else 0f }
			if (!seen.add(number)) continue
			out += MangaChapter(
				id = chId,
				title = c.optString("name").takeIf { it.isNotEmpty() },
				number = number,
				volume = c.optInt("volume", 0),
				url = chId,
				scanlator = c.optString("site").takeIf { it.isNotEmpty() } ?: c.optString("group").takeIf { it.isNotEmpty() },
				uploadDate = parseDate(c.opt("created_at")),
				source = source.id,
			)
		}
		return out.sortedBy { it.number }
	}

	private fun parseDate(raw: Any?): Long = when (raw) {
		is Number -> raw.toLong().let { if (it < 1_000_000_000_000L) it * 1000L else it }
		is String -> if (raw.isEmpty()) 0L else runCatching {
			isoDateFormat.parse(raw.substringBefore('.').removeSuffix("Z"))?.time ?: 0L
		}.getOrDefault(0L)
		else -> 0L
	}

	// -----------------------------------------------------------------------------------------
	// Pages
	// -----------------------------------------------------------------------------------------

	override suspend fun getPageList(chapter: MangaChapter): List<MangaPage> {
		val chId = chapter.url.ifEmpty { chapter.id }
		val chapterObj = getJson("$apiBase/chapter-detail?chapter_id=${chId.enc()}")
			.optJSONObject("data")?.optJSONObject("chapter") ?: return emptyList()
		val pages = chapterObj.optJSONArray("pages") ?: return emptyList()
		val headers = mapOf("Referer" to "$baseUrl/")
		return (0 until pages.length()).mapNotNull { i ->
			val u = pages.optString(i).takeIf { it.isNotEmpty() } ?: return@mapNotNull null
			MangaPage(url = u, id = u, source = source.id, headers = headers)
		}
	}

	// Reader page urls are already absolute; the Referer rides along via MangaPage.headers.
	override suspend fun getPageImageUrl(page: MangaPage): String = page.url

	// -----------------------------------------------------------------------------------------
	// Networking (JSON GET with site Referer + optional pinned UA)
	// -----------------------------------------------------------------------------------------

	private suspend fun getJson(url: String): JSONObject {
		val headers = buildMap {
			put("Accept", "application/json, text/plain, */*")
			put("Referer", "$baseUrl/")
			put("Origin", baseUrl)
			cfg.userAgent?.let { put("User-Agent", it) }
		}
		val resp = ctx.http(HttpRequest(url = url, method = "GET", headers = headers))
		return JSONObject(resp.body)
	}

	private fun String.enc(): String = URLEncoder.encode(this, "UTF-8").replace("+", "%20")

	private fun JSONArray?.toStringList(): List<String> {
		if (this == null) return emptyList()
		return (0 until length()).mapNotNull { i -> optString(i).takeIf { it.isNotEmpty() } }
	}

	private companion object {
		private const val KEY_DOMAIN = "domain"

		/** MangaBall's translation-language codes differ from the catalogue's: map the odd ones. */
		private val LANG_MAP = mapOf(
			"jp" to "ja",
			"kr" to "ko",
			"zh" to "cn", "zh-cn" to "cn", "zh-hk" to "cn",
			"zh-mo" to "cn", "zh-sg" to "cn", "zh-tw" to "cn",
		)

		private val GROUP_ID_REGEX = Regex("[a-z0-9]{24}")
		private val CHAPTER_IMAGES_REGEX = Regex("""const\s+chapterImages\s*=\s*JSON\.parse\(`([^`]+)`\)""")

		private val ADULT_TAG_TITLES = setOf(
			"Adult", "Ecchi", "Mature", "Smut", "Hentai", "Manhwa 18+", "Sexual Violence",
		)

		private val TYPE_TAG_IDS = mapOf(
			ContentType.COMICS to "68ecab8507ec62d87e62780f",
			ContentType.MANGA to "68ecab1e07ec62d87e627806",
			ContentType.MANHUA to "68ecab4807ec62d87e62780b",
			ContentType.MANHWA to "68ecab3b07ec62d87e627809",
		)

		private data class TagDef(val id: String, val title: String)

		private val TAG_DEFINITIONS = listOf(
			TagDef("685148d115e8b86aae68e4f3", "Gore"),
			TagDef("685146c5f3ed681c80f257e7", "Sexual Violence"),
			TagDef("685148d115e8b86aae68e4ec", "4-Koma"),
			TagDef("685148cf15e8b86aae68e4de", "Adaptation"),
			TagDef("685148e915e8b86aae68e558", "Anthology"),
			TagDef("685148fe15e8b86aae68e5a7", "Award Winning"),
			TagDef("6851490e15e8b86aae68e5da", "Doujinshi"),
			TagDef("6851498215e8b86aae68e704", "Fan Colored"),
			TagDef("685148d615e8b86aae68e502", "Full Color"),
			TagDef("685148d915e8b86aae68e517", "Long Strip"),
			TagDef("6851493515e8b86aae68e64a", "Official Colored"),
			TagDef("685148eb15e8b86aae68e56c", "Oneshot"),
			TagDef("6851492e15e8b86aae68e633", "Self-Published"),
			TagDef("685148d715e8b86aae68e50d", "Web Comic"),
			TagDef("685146c5f3ed681c80f257e3", "Action"),
			TagDef("689371f0a943baf927094f03", "Adult"),
			TagDef("685146c5f3ed681c80f257e6", "Adventure"),
			TagDef("685148ef15e8b86aae68e573", "Boys' Love"),
			TagDef("685146c5f3ed681c80f257e5", "Comedy"),
			TagDef("685148da15e8b86aae68e51f", "Crime"),
			TagDef("685148cf15e8b86aae68e4dd", "Drama"),
			TagDef("6892a73ba943baf927094e37", "Ecchi"),
			TagDef("685146c5f3ed681c80f257ea", "Fantasy"),
			TagDef("685148da15e8b86aae68e524", "Girls' Love"),
			TagDef("685148db15e8b86aae68e527", "Historical"),
			TagDef("685148da15e8b86aae68e520", "Horror"),
			TagDef("685146c5f3ed681c80f257e9", "Isekai"),
			TagDef("6851490d15e8b86aae68e5d4", "Magical Girls"),
			TagDef("68932d11a943baf927094e7b", "Mature"),
			TagDef("6851490c15e8b86aae68e5d2", "Mecha"),
			TagDef("6851494e15e8b86aae68e66e", "Medical"),
			TagDef("685148d215e8b86aae68e4f4", "Mystery"),
			TagDef("685148e215e8b86aae68e544", "Philosophical"),
			TagDef("685148d715e8b86aae68e507", "Psychological"),
			TagDef("685148cf15e8b86aae68e4db", "Romance"),
			TagDef("685148cf15e8b86aae68e4da", "Sci-Fi"),
			TagDef("689f0ab1f2e66744c6091524", "Shounen Ai"),
			TagDef("685148d015e8b86aae68e4e3", "Slice of Life"),
			TagDef("689371f2a943baf927094f04", "Smut"),
			TagDef("685148f515e8b86aae68e588", "Sports"),
			TagDef("6851492915e8b86aae68e61c", "Superhero"),
			TagDef("685148d915e8b86aae68e51e", "Thriller"),
			TagDef("685148db15e8b86aae68e529", "Tragedy"),
			TagDef("68932c3ea943baf927094e77", "User Created"),
			TagDef("6851490715e8b86aae68e5c3", "Wuxia"),
			TagDef("68932f68a943baf927094eaa", "Yaoi"),
			TagDef("6896a885a943baf927094f66", "Yuri"),
			TagDef("6851490d15e8b86aae68e5d5", "Aliens"),
			TagDef("685148e715e8b86aae68e54b", "Animals"),
			TagDef("68bf09ff8fdeab0b6a9bc2b7", "Comics"),
			TagDef("685148d215e8b86aae68e4f8", "Cooking"),
			TagDef("685148df15e8b86aae68e534", "Crossdressing"),
			TagDef("685148d915e8b86aae68e519", "Delinquents"),
			TagDef("685146c5f3ed681c80f257e4", "Demons"),
			TagDef("685148d715e8b86aae68e505", "Genderswap"),
			TagDef("685148d615e8b86aae68e501", "Ghosts"),
			TagDef("685148d015e8b86aae68e4e8", "Gyaru"),
			TagDef("685146c5f3ed681c80f257e8", "Harem"),
			TagDef("68bfceaf4dbc442a26519889", "Hentai"),
			TagDef("685148f215e8b86aae68e584", "Incest"),
			TagDef("685148d715e8b86aae68e506", "Loli"),
			TagDef("685148d915e8b86aae68e518", "Mafia"),
			TagDef("685148d715e8b86aae68e509", "Magic"),
			TagDef("68f5f5ce5f29d3c1863dec3a", "Manhwa 18+"),
			TagDef("6851490615e8b86aae68e5c2", "Martial Arts"),
			TagDef("685148e215e8b86aae68e541", "Military"),
			TagDef("685148db15e8b86aae68e52c", "Monster Girls"),
			TagDef("685146c5f3ed681c80f257e2", "Monsters"),
			TagDef("685148d015e8b86aae68e4e4", "Music"),
			TagDef("685148d715e8b86aae68e508", "Ninja"),
			TagDef("685148d315e8b86aae68e4fd", "Office Workers"),
			TagDef("6851498815e8b86aae68e714", "Police"),
			TagDef("685148e215e8b86aae68e540", "Post-Apocalyptic"),
			TagDef("685146c5f3ed681c80f257e1", "Reincarnation"),
			TagDef("685148df15e8b86aae68e533", "Reverse Harem"),
			TagDef("6851490415e8b86aae68e5b9", "Samurai"),
			TagDef("685148d015e8b86aae68e4e7", "School Life"),
			TagDef("685148d115e8b86aae68e4ed", "Shota"),
			TagDef("685148db15e8b86aae68e528", "Supernatural"),
			TagDef("685148cf15e8b86aae68e4dc", "Survival"),
			TagDef("6851490c15e8b86aae68e5d1", "Time Travel"),
			TagDef("6851493515e8b86aae68e645", "Traditional Games"),
			TagDef("685148f915e8b86aae68e597", "Vampires"),
			TagDef("685148e115e8b86aae68e53c", "Video Games"),
			TagDef("6851492115e8b86aae68e602", "Villainess"),
			TagDef("68514a1115e8b86aae68e83e", "Virtual Reality"),
			TagDef("6851490c15e8b86aae68e5d3", "Zombies"),
		)
	}
}

// =================================================================================================
// Per-engine config parsed from SourceDef.rawConfig (the shared sealed EngineConfig is intentionally
// NOT extended by this agent; the rawConfig map is the forward-compat escape hatch).
// =================================================================================================

/**
 * DATA config for the MangaBall engine. The only per-variant knob is [siteLanguages] — the site's
 * translation-language code set the kotatsu subclass fixed (e.g. German=["de"], Japanese=["jp"],
 * Korean=["kr"], Chinese=["zh","zh-cn",…]). It is read from the rawConfig key `siteLanguages`
 * (a JSON string array) or, failing that, the single-string `lang` key, or finally [SourceDef.lang].
 *
 * @property siteLanguages         translation-language codes threaded into search + chapter filters.
 * @property showSuspiciousContent sends `show18PlusContent=<this>` as the adult cookie (kotatsu
 *                                 ShowSuspiciousContent, default false).
 * @property userAgent             optional pinned User-Agent (kotatsu userAgentKey).
 */
data class MangaBallConfig(
	val siteLanguages: Set<String> = setOf("en"),
	val showSuspiciousContent: Boolean = false,
	val userAgent: String? = null,
	val apiHost: String = "api.mangaball.com",
	val coverCdnBase: String = "https://bulbasaur.poke-black-and-white.net/covers/",
	val userId: String = "demo_user",
	val pageSize: Int = 24,
) {
	companion object {
		fun fromRawConfig(raw: Map<String, Any?>): MangaBallConfig {
			val langs: Set<String> = when (val v = raw["siteLanguages"]) {
				is List<*> -> v.mapNotNull { (it as? String)?.takeIf { s -> s.isNotBlank() } }
					.toCollection(LinkedHashSet())
				is String -> v.split(',').mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
					.toCollection(LinkedHashSet())
				else -> when (val l = raw["lang"] ?: raw["locale"]) {
					is String -> l.split(',').mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
						.toCollection(LinkedHashSet())
					else -> emptySet()
				}
			}.ifEmpty { setOf("en") }

			val showSuspicious = when (val v = raw["showSuspiciousContent"]) {
				is Boolean -> v
				is String -> v.toBooleanStrictOrNull() ?: false
				else -> false
			}
			val ua = (raw["userAgent"] as? String)?.takeIf { it.isNotBlank() }

			return MangaBallConfig(
				siteLanguages = langs,
				showSuspiciousContent = showSuspicious,
				userAgent = ua,
				apiHost = (raw["apiHost"] as? String)?.takeIf { it.isNotBlank() } ?: "api.mangaball.com",
				coverCdnBase = (raw["coverCdnBase"] as? String)?.takeIf { it.isNotBlank() }
					?: "https://bulbasaur.poke-black-and-white.net/covers/",
				userId = (raw["userId"] as? String)?.takeIf { it.isNotBlank() } ?: "demo_user",
				pageSize = when (val v = raw["pageSize"]) {
					is Number -> v.toInt().takeIf { it > 0 } ?: 24
					is String -> v.toIntOrNull()?.takeIf { it > 0 } ?: 24
					else -> 24
				},
			)
		}
	}
}

/**
 * Factory wiring the MangaBall engine into the registry (no code loading). Keyed by the string
 * "mangaball". NOTE: the shared [EngineId] enum has no MANGABALL member and adding one would modify
 * a shared file owned by the contract, which this agent must not do; the registry stores this
 * factory's [create] under the "mangaball" string id.
 */
object MangaBallEngineFactory {
	const val ENGINE_KEY: String = "mangaball"

	fun create(def: SourceDef, context: EngineContext): SourceEngine =
		MangaBallEngine(def, context)
}
