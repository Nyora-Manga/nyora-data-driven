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
import org.jsoup.Jsoup
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * MangaTaroEngine — a DATA-DRIVEN [SourceEngine] for the "mangapeak" WordPress theme stack
 * (mangataro.org, the live successor to the dead mangapeak.org, and any sibling on the same backend).
 *
 * The front end is a JS SPA over a WordPress REST API plus a companion `/auth` service. Nothing here
 * needs cookies or a login:
 *  - browse  : `POST {listEndpoint}` body `{"page":N}` -> JSON array of
 *              `{id,title,url,cover,status,year,type,description}`
 *  - search  : `POST {searchEndpoint}` body `{"query":...,"page":N}`
 *  - details : GET the `/manga/{slug}` page and read `data-manga-id` off the <body>
 *  - chapters: `GET {chaptersEndpoint}?manga_id=&offset=0&limit=&order=DESC&_t=&_ts=`
 *              -> `{chapters:[{id,chapter,title,date,url}]}`
 *  - pages   : `GET {contentEndpoint}?chapter_id=` -> `{images:[absolute urls]}`
 *
 * The chapters endpoint is guarded by a per-hour anti-scrape token computed entirely client-side:
 *   `_t = md5(unixSeconds + "mng_ch_" + utc("yyyyMMddHH")).substring(0,16)`, `_ts = unixSeconds`.
 * [generateToken] reproduces it, so no browser is required.
 */
class MangaTaroEngine(
	override val source: SourceDef,
	private val ctx: EngineContext,
) : SourceEngine {

	private val cfg: MangaTaroConfig = MangaTaroConfig.fromRawConfig(source.rawConfig)

	/** Domain honoring the user runtime override. */
	private val domain: String
		get() = ctx.prefs.getString(KEY_DOMAIN)?.takeIf { it.isNotBlank() } ?: source.domain

	private val baseUrl: String
		get() = "https://$domain"

	override val availableSortOrders: Set<SortOrder> = setOf(SortOrder.UPDATED, SortOrder.POPULARITY)

	override val capabilities: FilterCapabilities = FilterCapabilities(
		multipleTags = false,
		tagsExclusion = false,
		search = true,
		searchWithFilters = false,
	)

	// -----------------------------------------------------------------------------------------
	// Listing: getPopular / getLatest / search
	// -----------------------------------------------------------------------------------------

	override suspend fun getPopular(page: Int): List<Manga> = loadList(page)

	override suspend fun getLatest(page: Int): List<Manga> = loadList(page)

	override suspend fun search(page: Int, query: String?, filter: MangaListFilter): List<Manga> {
		val q = query?.takeIf { it.isNotBlank() } ?: return loadList(page)
		val body = JSONObject().put("query", q).put("page", page + 1).toString()
		val arr = asArray(postBody("$baseUrl${cfg.searchEndpoint}", body), "results", "data", "mangas")
		return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { parseManga(it) } }
	}

	private suspend fun loadList(page: Int): List<Manga> {
		// The contract hands 0-based pages; the API paginator is 1-based.
		val body = JSONObject().put("page", page + 1).toString()
		val arr = asArray(postBody("$baseUrl${cfg.listEndpoint}", body), "results", "data", "mangas")
		return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { parseManga(it) } }
	}

	private fun parseManga(o: JSONObject): Manga {
		val rawUrl = o.optString("url").ifEmpty { o.optString("permalink") }
		val url = toRelative(rawUrl)
		return Manga(
			id = url,
			title = o.optString("title").ifEmpty { o.optString("name", "Unknown") },
			url = url,
			publicUrl = "$baseUrl$url",
			rating = Manga.RATING_UNKNOWN,
			isNsfw = source.nsfw,
			contentRating = if (source.nsfw) ContentRating.ADULT else ContentRating.SAFE,
			coverUrl = (o.optString("cover").ifEmpty { o.optString("image") }).takeIf { it.isNotEmpty() },
			state = mapState(o.optString("status")),
			description = o.optString("description").takeIf { it.isNotEmpty() },
			source = source.id,
		)
	}

	// -----------------------------------------------------------------------------------------
	// Details + chapters
	// -----------------------------------------------------------------------------------------

	override suspend fun getDetails(manga: Manga): Manga {
		val html = getBody("$baseUrl${manga.url}")
		val doc = Jsoup.parse(html, "$baseUrl/")
		val mangaId = doc.selectFirst("[data-manga-id]")?.attr("data-manga-id")?.takeIf { it.isNotEmpty() }
			?: return manga.copy(chapters = emptyList())

		val (token, ts) = generateToken()
		val chUrl = "$baseUrl${cfg.chaptersEndpoint}?manga_id=$mangaId&offset=0&limit=${cfg.chapterLimit}" +
			"&order=DESC&_t=$token&_ts=$ts"
		val arr = JSONObject(getBody(chUrl)).optJSONArray("chapters") ?: JSONArray()
		val total = arr.length()
		val chapters = ArrayList<MangaChapter>(total)
		for (idx in 0 until total) {
			val c = arr.optJSONObject(idx) ?: continue
			val curl = toRelative(c.optString("url"))
			if (curl.isEmpty()) continue
			val numStr = c.optString("chapter")
			// API returns DESC (newest first); fall back to a descending index when the label is non-numeric.
			val num = numStr.toFloatOrNull() ?: (total - idx).toFloat()
			chapters.add(
				MangaChapter(
					id = curl,
					title = c.optString("title").takeIf { it.isNotEmpty() } ?: numStr.takeIf { it.isNotEmpty() }?.let { "Chapter $it" },
					number = num,
					url = curl,
					scanlator = c.optString("group_name").takeIf { it.isNotEmpty() },
					uploadDate = parseRelativeDate(c.optString("date")),
					source = source.id,
				),
			)
		}
		chapters.sortBy { it.number } // ascending reading order
		return manga.copy(chapters = chapters)
	}

	override suspend fun getAvailableTags(): Set<MangaTag> = emptySet()

	// -----------------------------------------------------------------------------------------
	// Pages
	// -----------------------------------------------------------------------------------------

	override suspend fun getPageList(chapter: MangaChapter): List<MangaPage> {
		// chapter.url = /read/{slug}/ch{n}-{chapterId}: the chapter_id is the trailing numeric segment.
		val path = chapter.url.substringBefore('?')
		val chapterId = Regex("-(\\d+)/?$").find(path)?.groupValues?.get(1)
			?: path.trimEnd('/').substringAfterLast('-')
		val images = JSONObject(getBody("$baseUrl${cfg.contentEndpoint}?chapter_id=$chapterId"))
			.optJSONArray("images") ?: return emptyList()
		return (0 until images.length()).mapNotNull { i ->
			images.optString(i).takeIf { it.isNotEmpty() }?.let { MangaPage(url = it, source = source.id) }
		}
	}

	override suspend fun getPageImageUrl(page: MangaPage): String = page.url

	// -----------------------------------------------------------------------------------------
	// Helpers
	// -----------------------------------------------------------------------------------------

	private suspend fun getBody(url: String): String =
		ctx.http(
			HttpRequest(
				url = url,
				method = "GET",
				headers = linkedMapOf("Accept" to "application/json, text/html, */*", "Referer" to "$baseUrl/"),
			),
		).body

	private suspend fun postBody(url: String, json: String): String =
		ctx.http(
			HttpRequest(
				url = url,
				method = "POST",
				headers = linkedMapOf(
					"Content-Type" to "application/json",
					"Accept" to "application/json",
					"Referer" to "$baseUrl/",
				),
				body = json,
			),
		).body

	/** Accept either a top-level JSON array or an object wrapping the list under one of [keys]. */
	private fun asArray(body: String, vararg keys: String): JSONArray {
		val t = body.trimStart()
		if (t.startsWith("[")) return JSONArray(t)
		if (t.startsWith("{")) {
			val o = JSONObject(t)
			for (k in keys) o.optJSONArray(k)?.let { return it }
		}
		return JSONArray()
	}

	private fun toRelative(u: String): String = when {
		u.isEmpty() -> ""
		u.startsWith("http") -> "/" + u.substringAfter("://").substringAfter("/")
		u.startsWith("/") -> u
		else -> "/$u"
	}

	private fun mapState(status: String?): MangaState? = when (status?.lowercase()) {
		"ongoing", "publishing", "releasing" -> MangaState.ONGOING
		"completed", "finished", "complete" -> MangaState.FINISHED
		"hiatus", "paused", "on hold" -> MangaState.PAUSED
		"cancelled", "canceled", "dropped" -> MangaState.ABANDONED
		else -> null
	}

	/** kotatsu-equivalent anti-scrape token: md5(ts + "mng_ch_" + utc"yyyyMMddHH")[:16], ts in seconds. */
	private fun generateToken(): Pair<String, Long> {
		val ts = System.currentTimeMillis() / 1000L
		val hour = SimpleDateFormat("yyyyMMddHH", Locale.US)
			.apply { timeZone = TimeZone.getTimeZone("UTC") }
			.format(Date(ts * 1000L))
		val digest = MessageDigest.getInstance("MD5")
			.digest((ts.toString() + cfg.tokenSecretPrefix + hour).toByteArray(Charsets.UTF_8))
		val hex = StringBuilder(32)
		for (b in digest) hex.append("%02x".format(b))
		return hex.substring(0, 16) to ts
	}

	/** Best-effort "N unit ago" / "today" / "yesterday" relative date -> epoch millis (0 on miss). */
	private fun parseRelativeDate(text: String?): Long {
		val d = text?.trim()?.lowercase() ?: return 0L
		if (d.isEmpty()) return 0L
		val cal = Calendar.getInstance()
		when {
			d.startsWith("today") || d == "just now" -> return cal.timeInMillis
			d.startsWith("yesterday") -> {
				cal.add(Calendar.DAY_OF_YEAR, -1); return cal.timeInMillis
			}
		}
		val m = Regex("""(\d+)\s*(second|minute|hour|day|week|month|year)""").find(d) ?: return 0L
		val n = m.groupValues[1].toIntOrNull() ?: return 0L
		val field = when (m.groupValues[2]) {
			"second" -> Calendar.SECOND
			"minute" -> Calendar.MINUTE
			"hour" -> Calendar.HOUR_OF_DAY
			"day" -> Calendar.DAY_OF_YEAR
			"week" -> Calendar.WEEK_OF_YEAR
			"month" -> Calendar.MONTH
			"year" -> Calendar.YEAR
			else -> return 0L
		}
		cal.add(field, -n)
		return cal.timeInMillis
	}

	companion object {
		private const val KEY_DOMAIN = "domain"
	}
}

/**
 * Pure-data config for [MangaTaroEngine], parsed from [SourceDef.rawConfig]. Defaults match
 * mangataro.org; a sibling site on the same "mangapeak" theme overrides only what differs.
 */
data class MangaTaroConfig(
	val listEndpoint: String = "/wp-json/manga/v1/load",
	val searchEndpoint: String = "/wp-json/manga/v1/search",
	val chaptersEndpoint: String = "/auth/manga-chapters",
	val contentEndpoint: String = "/auth/chapter-content",
	val tokenSecretPrefix: String = "mng_ch_",
	val chapterLimit: Int = 500,
) {
	companion object {
		fun fromRawConfig(raw: Map<String, Any?>): MangaTaroConfig {
			val d = MangaTaroConfig()
			fun str(k: String, def: String) = (raw[k] as? String)?.takeIf { it.isNotBlank() } ?: def
			fun int(k: String, def: Int) = when (val v = raw[k]) {
				is Number -> v.toInt()
				is String -> v.toIntOrNull() ?: def
				else -> def
			}
			return MangaTaroConfig(
				listEndpoint = str("listEndpoint", d.listEndpoint),
				searchEndpoint = str("searchEndpoint", d.searchEndpoint),
				chaptersEndpoint = str("chaptersEndpoint", d.chaptersEndpoint),
				contentEndpoint = str("contentEndpoint", d.contentEndpoint),
				tokenSecretPrefix = str("tokenSecretPrefix", d.tokenSecretPrefix),
				chapterLimit = int("chapterLimit", d.chapterLimit),
			)
		}
	}
}

/**
 * Factory wiring the mangataro engine into the registry (no code loading). Keyed by the string
 * "mangataro". The shared [EngineId] enum has no MANGATARO member and adding one would modify a
 * shared contract file, so [engineId] throws until the enum is extended.
 */
object MangaTaroEngineFactory : EngineFactory {
	const val ENGINE_KEY: String = "mangataro"

	override val engineId: EngineId
		get() = throw UnsupportedOperationException(
			"MangaTaroEngine is keyed by the string \"mangataro\"; add EngineId.MANGATARO to wire it via the enum.",
		)

	override fun create(def: SourceDef, context: EngineContext): SourceEngine =
		MangaTaroEngine(def, context)
}
