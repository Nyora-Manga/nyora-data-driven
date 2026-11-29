package app.nyora.data.engine

import app.nyora.core.model.ContentRating
import app.nyora.core.model.Manga
import app.nyora.core.model.MangaChapter
import app.nyora.core.model.MangaListFilter
import app.nyora.core.model.MangaPage
import app.nyora.core.model.MangaState
import app.nyora.core.model.SortOrder
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * AfroditScansEngine — a DATA-DRIVEN [SourceEngine] for SvelteKit scanlation sites that expose
 * their route-load data through the framework's `__data.json` endpoint (afroditscans.com and any
 * site sharing the same backend shape).
 *
 * WHY A BESPOKE ENGINE: the site is a SvelteKit SPA with no classic HTML cards and no REST API —
 * every route additionally serves a `…/__data.json` sibling that contains exactly the data the
 * page's `load()` produced. That payload uses SvelteKit's **devalue** flat-array encoding: a single
 * `nodes[].data` array where every object/array value is an *integer index back into the same
 * array* (so repeated strings/objects are stored once), plus a handful of typed tuples such as
 * `["Date","2025-08-17T…Z"]`. [resolveData] rebuilds the real object graph from that flat array.
 *
 * ROUTES (all under the site domain, GET, JSON):
 *   browse  `/manga/__data.json?page={n}`                → root.series[]  (+ totalPages/currentPage)
 *   details `/manga/{slug}/__data.json`                  → root.series (+ series.SeriesEpisode[])
 *   pages   `/manga/{slug}/{episodeSlug}/__data.json`    → root.episode.images[]
 * Cover images (`/images/…`) and page images (`/_manga/{seriesId}/{order}/N.avif`) are site-root
 * relative and resolved against `https://{domain}`.
 *
 * DOMAIN-MODEL / CONFIG ASSUMPTIONS (mirroring the sibling engines): canonical
 * `app.nyora.core.model` types, String ids, `List` collections, `uploadDate` = epoch millis,
 * `source` = [SourceDef.id]. `Manga.url` is the relative series path `/manga/{slug}`;
 * `MangaChapter.url` is the relative reader path `/manga/{slug}/{episodeSlug}`. The shared sealed
 * [EngineConfig] models only madara/mangareader and MUST NOT be modified here, so the (minimal)
 * config is read from the [SourceDef.rawConfig] escape-hatch map. [EngineContext.http] is the sole
 * network surface; bodies are parsed with [org.json] only.
 */
class AfroditScansEngine(
	override val source: SourceDef,
	private val ctx: EngineContext,
) : SourceEngine {

	private val cfg: AfroditScansConfig = AfroditScansConfig.fromRawConfig(source.rawConfig)

	/** Domain honoring the user runtime override. */
	private val domain: String
		get() = ctx.prefs.getString(KEY_DOMAIN)?.takeIf { it.isNotBlank() } ?: source.domain

	private val baseUrl: String
		get() = "https://$domain"

	private val dateFormat: SimpleDateFormat
		get() = SimpleDateFormat(cfg.datePattern, Locale.ENGLISH).apply {
			timeZone = TimeZone.getTimeZone("UTC")
		}

	override val availableSortOrders: Set<SortOrder> = setOf(SortOrder.UPDATED)

	override val capabilities: FilterCapabilities = FilterCapabilities(
		multipleTags = false,
		tagsExclusion = false,
		search = true,
		searchWithFilters = false,
	)

	// -----------------------------------------------------------------------------------------
	// Listing: getPopular / getLatest / search
	// -----------------------------------------------------------------------------------------

	override suspend fun getPopular(page: Int): List<Manga> = fetchList(page, null)

	override suspend fun getLatest(page: Int): List<Manga> = fetchList(page, null)

	override suspend fun search(page: Int, query: String?, filter: MangaListFilter): List<Manga> =
		fetchList(page, query?.takeIf { it.isNotBlank() })

	private suspend fun fetchList(page: Int, query: String?): List<Manga> {
		val sb = StringBuilder("$baseUrl${cfg.listPath}/__data.json?page=$page")
		if (query != null) sb.append("&${cfg.searchParam}=").append(urlEncode(query))
		val root = loadRoute(sb.toString())
		val series = root.optJSONArray("series") ?: return emptyList()
		return (0 until series.length()).mapNotNull { i ->
			series.optJSONObject(i)?.let { parseManga(it) }
		}
	}

	private fun parseManga(s: JSONObject): Manga {
		val slug = s.optString("slug")
		val name = s.optString("name").ifEmpty { s.optString("nameRomaji", "Unknown") }
		return Manga(
			id = "${cfg.listPath}/$slug",
			title = name,
			url = "${cfg.listPath}/$slug",
			publicUrl = "$baseUrl${cfg.listPath}/$slug",
			rating = Manga.RATING_UNKNOWN,
			isNsfw = source.nsfw,
			contentRating = if (source.nsfw) ContentRating.ADULT else ContentRating.SAFE,
			coverUrl = resolveUrl(s.optString("image")),
			state = mapState(s.opt("status")),
			description = s.optString("description").takeIf { it.isNotEmpty() },
			source = source.id,
		)
	}

	// -----------------------------------------------------------------------------------------
	// Details + chapters
	// -----------------------------------------------------------------------------------------

	override suspend fun getDetails(manga: Manga): Manga {
		val root = loadRoute("$baseUrl${manga.url}/__data.json")
		val series = root.optJSONObject("series") ?: return manga
		val seriesSlug = series.optString("slug").ifEmpty { manga.url.substringAfterLast('/') }
		val episodes = series.optJSONArray("SeriesEpisode") ?: JSONArray()

		// SeriesEpisode arrives newest-first; sort ascending by `order` for reading order.
		val parsed = (0 until episodes.length()).mapNotNull { i -> episodes.optJSONObject(i) }
			.sortedBy { it.optInt("order", 0) }
		val chapters = parsed.mapIndexed { idx, ep ->
			val epSlug = ep.optString("slug")
			MangaChapter(
				id = "${manga.url}/$epSlug",
				title = ep.optString("name").takeIf { it.isNotEmpty() },
				number = (idx + 1).toFloat(),
				url = "${manga.url}/$epSlug",
				uploadDate = parseDate(ep.opt("createdDate")),
				source = source.id,
			)
		}
		return manga.copy(
			title = series.optString("name").ifEmpty { manga.title },
			coverUrl = resolveUrl(series.optString("image")).takeIf { it != null } ?: manga.coverUrl,
			description = series.optString("description").takeIf { it.isNotEmpty() } ?: manga.description,
			state = mapState(series.opt("status")) ?: manga.state,
			chapters = chapters,
		)
	}

	override suspend fun getAvailableTags(): Set<app.nyora.core.model.MangaTag> = emptySet()

	// -----------------------------------------------------------------------------------------
	// Pages
	// -----------------------------------------------------------------------------------------

	override suspend fun getPageList(chapter: MangaChapter): List<MangaPage> {
		val root = loadRoute("$baseUrl${chapter.url}/__data.json")
		val episode = root.optJSONObject("episode") ?: return emptyList()
		val images = episode.optJSONArray("images") ?: return emptyList()
		return (0 until images.length()).mapNotNull { i ->
			images.optString(i).takeIf { it.isNotEmpty() }?.let { img ->
				val url = resolveUrl(img) ?: return@let null
				MangaPage(url = url, source = source.id)
			}
		}
	}

	override suspend fun getPageImageUrl(page: MangaPage): String = page.url

	// -----------------------------------------------------------------------------------------
	// Helpers
	// -----------------------------------------------------------------------------------------

	private suspend fun loadRoute(url: String): JSONObject {
		val resp = ctx.http(HttpRequest(url = url, method = "GET", headers = mapOf("Accept" to "application/json")))
		val envelope = JSONObject(resp.body)
		val nodes = envelope.optJSONArray("nodes") ?: throw IllegalStateException("no nodes in $url")
		for (n in nodes.length() - 1 downTo 0) {
			val node = nodes.optJSONObject(n) ?: continue
			val data = node.optJSONArray("data") ?: continue
			val root = resolveData(data)
			if (root != null) return root
		}
		throw IllegalStateException("no data node in __data.json for $url")
	}

	/**
	 * Rebuild the real object graph from SvelteKit/devalue's flat, index-referenced [flat] array.
	 * Index 0 is the route value; every object/array member is itself an index back into [flat].
	 * Negative indices are the devalue "hole"/undefined sentinels (resolve to null). Two-element
	 * typed tuples whose head is a known tag (`Date`, …) decode to their payload value.
	 */
	private fun resolveData(flat: JSONArray): JSONObject? {
		val memo = HashMap<Int, Any?>()
		fun res(i: Int): Any? {
			if (i < 0) return null
			if (memo.containsKey(i)) return memo[i]
			val raw = flat.opt(i)
			val out: Any? = when (raw) {
				is JSONObject -> {
					val o = JSONObject()
					memo[i] = o
					val keys = raw.keys()
					while (keys.hasNext()) {
						val k = keys.next()
						val ref = raw.opt(k)
						val rv = if (ref is Number) res(ref.toInt()) else ref
						if (rv != null) o.put(k, rv)
					}
					o
				}
				is JSONArray -> {
					val head = raw.opt(0)
					if (head is String && head in DEVALUE_TYPES) {
						if (head == "Date") raw.opt(1) else null
					} else {
						val a = JSONArray()
						memo[i] = a
						for (j in 0 until raw.length()) {
							val ref = raw.opt(j)
							val rv = if (ref is Number) res(ref.toInt()) else ref
							a.put(rv ?: JSONObject.NULL)
						}
						a
					}
				}
				else -> raw
			}
			memo[i] = out
			return out
		}
		return res(0) as? JSONObject
	}

	private fun resolveUrl(path: String?): String? {
		if (path.isNullOrEmpty()) return null
		return when {
			path.startsWith("http") -> path
			path.startsWith("/") -> "$baseUrl$path"
			else -> "$baseUrl/$path"
		}
	}

	private fun mapState(status: Any?): MangaState? = when ((status as? Number)?.toInt()) {
		1 -> MangaState.ONGOING
		2 -> MangaState.FINISHED
		3 -> MangaState.PAUSED
		else -> null
	}

	private fun parseDate(v: Any?): Long {
		val s = (v as? String) ?: return 0L
		return try {
			dateFormat.parse(s)?.time ?: 0L
		} catch (e: Exception) {
			0L
		}
	}

	private fun urlEncode(s: String): String =
		java.net.URLEncoder.encode(s, "UTF-8")

	companion object {
		private const val KEY_DOMAIN = "domain"
		private val DEVALUE_TYPES = setOf("Date", "Set", "Map", "BigInt", "RegExp", "Object")
	}
}

/**
 * Pure-data config for [AfroditScansEngine], parsed from [SourceDef.rawConfig]. All fields default
 * to the afroditscans.com layout; a sibling SvelteKit site overrides only what differs.
 */
data class AfroditScansConfig(
	val listPath: String = "/manga",
	val searchParam: String = "search",
	val datePattern: String = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
) {
	companion object {
		fun fromRawConfig(raw: Map<String, Any?>): AfroditScansConfig {
			val d = AfroditScansConfig()
			return AfroditScansConfig(
				listPath = (raw["listPath"] as? String)?.takeIf { it.isNotBlank() } ?: d.listPath,
				searchParam = (raw["searchParam"] as? String)?.takeIf { it.isNotBlank() } ?: d.searchParam,
				datePattern = (raw["datePattern"] as? String)?.takeIf { it.isNotBlank() } ?: d.datePattern,
			)
		}
	}
}

/**
 * Factory wiring the afroditscans engine into the registry (no code loading). Keyed by the string
 * "afroditscans". The shared [EngineId] enum has no AFRODITSCANS member yet and adding one would
 * modify a shared file owned by the contract, so [engineId] throws until the enum is extended.
 */
object AfroditScansEngineFactory : EngineFactory {
	const val ENGINE_KEY: String = "afroditscans"

	override val engineId: EngineId
		get() = throw UnsupportedOperationException(
			"AfroditScansEngine is keyed by the string \"afroditscans\"; add EngineId.AFRODITSCANS to wire it via the enum.",
		)

	override fun create(def: SourceDef, context: EngineContext): SourceEngine =
		AfroditScansEngine(def, context)
}
