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
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale

/**
 * MangaFireEngine — a DATA-DRIVEN [SourceEngine] for mangafire.to.
 *
 * MangaFire relaunched on a JSON API (`/api/titles`, `/api/titles/{hid}`, `/api/titles/{hid}/chapters`,
 * `/api/chapters/{id}`, `/api/volumes/{id}`) whose protected routes require a build-specific `vrf`
 * signature. [MangaFireVrf] reproduces the site's signer, so no browser is involved. One catalogue
 * is shared by every MANGAFIRE_* row; the rows differ only in the chapter language they list
 * (`config.language`).
 *
 * Identity contract: the helper and Android ship a native adapter for the same API, and every Nyora
 * client hashes MangaFire manga ids from the legacy parser name plus the relative url. This engine
 * therefore emits exactly the shapes the native adapters do — manga `/title/<hid>-<slug>`, chapter
 * id = the API chapter id, chapter url `<manga url>/<id>-chapter-<number>-<language>` — so a title
 * followed on iOS (served here) and on desktop (served natively) is the same row in sync.
 *
 * The site blocks datacenter IPs at the Cloudflare edge; on a device it answers directly. A blocked
 * or challenged response is surfaced as an error naming the HTTP code instead of an empty list.
 */
class MangaFireEngine(
	override val source: SourceDef,
	private val ctx: EngineContext,
) : SourceEngine {

	private val cfg: MangaFireConfig = MangaFireConfig.fromRawConfig(source.rawConfig, source.id)

	/** Domain honoring the user runtime override. */
	private val domain: String
		get() = ctx.prefs.getString(KEY_DOMAIN)?.takeIf { it.isNotBlank() } ?: source.domain

	private val baseUrl: String
		get() = "https://$domain"

	override val availableSortOrders: Set<SortOrder> = setOf(SortOrder.POPULARITY, SortOrder.UPDATED)

	override val capabilities: FilterCapabilities = FilterCapabilities(
		multipleTags = false,
		tagsExclusion = false,
		search = true,
		searchWithFilters = false,
	)

	// -----------------------------------------------------------------------------------------
	// Listing
	// -----------------------------------------------------------------------------------------

	override suspend fun getPopular(page: Int): List<Manga> =
		titles(listOf("order[views_30d]" to "desc") + paging(page))

	override suspend fun getLatest(page: Int): List<Manga> =
		titles(listOf("order[chapter_updated_at]" to "desc") + paging(page))

	override suspend fun search(page: Int, query: String?, filter: MangaListFilter): List<Manga> {
		val keyword = query?.trim().orEmpty()
		if (keyword.isEmpty()) {
			return if (filter.sortOrder == SortOrder.UPDATED) getLatest(page) else getPopular(page)
		}
		return titles(listOf("keyword" to keyword) + paging(page))
	}

	/** The contract hands 0-based pages; the API paginator is 1-based. */
	private fun paging(page: Int): List<Pair<String, String>> =
		listOf("page" to (page + 1).toString(), "limit" to cfg.pageSize.toString())

	private suspend fun titles(params: List<Pair<String, String>>): List<Manga> {
		val items = JSONObject(fetchApi("/titles", params)).optJSONArray("items") ?: JSONArray()
		return (0 until items.length()).mapNotNull { i -> items.optJSONObject(i)?.let { parseStub(it) } }
	}

	private fun parseStub(o: JSONObject): Manga {
		val url = titleUrl(o)
		val poster = o.optJSONObject("poster")
		return Manga(
			id = url,
			title = o.optString("title"),
			url = url,
			publicUrl = "$baseUrl$url",
			rating = Manga.RATING_UNKNOWN,
			isNsfw = source.nsfw,
			contentRating = if (source.nsfw) ContentRating.ADULT else ContentRating.SAFE,
			coverUrl = poster.cover(),
			largeCoverUrl = poster.large(),
			state = mapState(o.optString("status")),
			source = source.id,
		)
	}

	/** `/title/<hid>-<slug>`: the shape every Nyora client has hashed MangaFire ids from. */
	private fun titleUrl(o: JSONObject): String {
		val hid = o.optString("hid")
		if (hid.isEmpty()) return o.optString("url")
		val slug = o.optString("slug")
		return if (slug.isEmpty()) "/title/$hid" else "/title/$hid-$slug"
	}

	override suspend fun getAvailableTags(): Set<MangaTag> = emptySet()

	// -----------------------------------------------------------------------------------------
	// Details + chapters
	// -----------------------------------------------------------------------------------------

	override suspend fun getDetails(manga: Manga): Manga {
		val hid = hidOf(manga.url)
		val data = JSONObject(fetchApi("/titles/$hid")).optJSONObject("data")
			?: error("MangaFire returned no title data for ${manga.url}")
		val url = titleUrl(data).ifEmpty { manga.url }
		val poster = data.optJSONObject("poster")

		val tags = LinkedHashSet<String>()
		data.optString("type").takeIf { it.isNotEmpty() }
			?.let { tags.add(it.replaceFirstChar { c -> c.titlecase(Locale.ROOT) }) }
		tags.addAll(titlesOf(data.optJSONArray("genres")))
		tags.addAll(titlesOf(data.optJSONArray("themes")))

		val authors = LinkedHashSet<String>()
		authors.addAll(titlesOf(data.optJSONArray("authors")))
		authors.addAll(titlesOf(data.optJSONArray("artists")))

		val chapters = fetchChapters(hid, url)
		return manga.copy(
			id = url,
			title = data.optString("title").ifEmpty { manga.title },
			url = url,
			publicUrl = "$baseUrl$url",
			coverUrl = poster.cover() ?: manga.coverUrl,
			largeCoverUrl = poster.large() ?: manga.largeCoverUrl,
			state = mapState(data.optString("status")),
			authors = authors.toList(),
			description = data.optString("synopsisHtml").takeIf { it.isNotEmpty() }?.let { Jsoup.parse(it).text() },
			tags = tags.map { MangaTag(title = it, key = it, source = source.id) },
			chapters = chapters,
			source = source.id,
		)
	}

	private suspend fun fetchChapters(hid: String, mangaUrl: String): List<MangaChapter> {
		val chapters = ArrayList<MangaChapter>()
		var page = 1
		var lastPage: Int
		do {
			val params = listOf(
				"language" to cfg.language,
				"sort" to "number",
				"order" to "desc",
				"page" to page.toString(),
				"limit" to CHAPTER_PAGE_SIZE.toString(),
			)
			val json = JSONObject(fetchApi("/titles/$hid/chapters", params))
			val items = json.optJSONArray("items") ?: JSONArray()
			for (i in 0 until items.length()) {
				val chapter = items.optJSONObject(i)
				if (chapter != null) chapters.add(parseChapter(chapter, mangaUrl))
			}
			lastPage = json.optJSONObject("meta")?.optInt("lastPage", 1) ?: 1
			page++
		} while (page <= lastPage)
		// The API lists newest first; Nyora's reading order is oldest first.
		chapters.reverse()
		return chapters
	}

	private fun parseChapter(c: JSONObject, mangaUrl: String): MangaChapter {
		val id = c.opt("id")?.toString().orEmpty()
		val number = c.optDouble("number", 0.0).toFloat()
		val label = number.toString().removeSuffix(".0")
		val name = c.optString("name")
		return MangaChapter(
			id = id,
			title = buildString {
				append("Ch. ").append(label)
				if (name.isNotBlank()) append(" - ").append(name)
			},
			number = number,
			url = "$mangaUrl/$id-chapter-$label-${cfg.language}",
			scanlator = c.optString("type").takeIf { it.isNotEmpty() },
			uploadDate = c.optLong("createdAt", 0L) * 1000L,
			source = source.id,
		)
	}

	/** Manga urls look like `/title/<hid>-<slug>`; older clients may still hand `/manga/<slug>.<hid>`. */
	private fun hidOf(url: String): String {
		val last = url.substringBefore('?').removeSuffix("/").substringAfterLast('/')
		return when {
			last.contains('.') -> last.substringAfterLast('.')
			last.contains('-') -> last.substringBefore('-')
			else -> last
		}
	}

	// -----------------------------------------------------------------------------------------
	// Pages
	// -----------------------------------------------------------------------------------------

	override suspend fun getPageList(chapter: MangaChapter): List<MangaPage> {
		val segments = chapter.url.substringBefore('?').split('/').filter { it.isNotEmpty() }
		val last = segments.lastOrNull().orEmpty()
		val path = if (segments.contains("volume")) "/volumes/$last" else "/chapters/${last.substringBefore('-')}"
		val pages = JSONObject(fetchApi(path)).optJSONObject("data")?.optJSONArray("pages") ?: JSONArray()
		return (0 until pages.length()).mapNotNull { i ->
			pages.optJSONObject(i)?.optString("url")?.takeIf { it.isNotEmpty() }?.let {
				// Plain CDN images (no scrambling); the CDN still wants the site as Referer.
				MangaPage(url = it, source = source.id, headers = mapOf("Referer" to "$baseUrl/"))
			}
		}
	}

	override suspend fun getPageImageUrl(page: MangaPage): String = page.url

	override suspend fun resolvePageImageRequest(page: MangaPage): ImageRequest =
		ImageRequest(page.url, mapOf("Referer" to "$baseUrl/") + page.headers)

	// -----------------------------------------------------------------------------------------
	// Transport
	// -----------------------------------------------------------------------------------------

	private suspend fun fetchApi(path: String, params: List<Pair<String, String>> = emptyList()): String {
		val response = ctx.http(
			HttpRequest(
				url = apiUrl(path, params),
				method = "GET",
				headers = linkedMapOf(
					"Accept" to "application/json",
					"Referer" to "$baseUrl/",
					"X-Requested-With" to "XMLHttpRequest",
				),
			),
		)
		if (response.code !in 200..299) {
			val reason = when (response.code) {
				403, 503 -> " (Cloudflare blocked this network or wants a challenge solved)"
				else -> ""
			}
			val body = response.body.take(200).replace('\n', ' ')
			error("MangaFire request failed with HTTP ${response.code}$reason: $body")
		}
		return response.body
	}

	/** `https://<domain>/api<path>?<params in request order>&vrf=<signature over the canonical query>`. */
	internal fun apiUrl(path: String, params: List<Pair<String, String>> = emptyList()): String {
		val query = StringBuilder()
		for ((field, value) in params) {
			query.append(encode(field)).append('=').append(encode(value)).append('&')
		}
		query.append("vrf=").append(MangaFireVrf.token(path, params))
		return "$baseUrl/api$path?$query"
	}

	private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

	private fun JSONObject?.cover(): String? = this?.let { p ->
		p.optString("large").ifEmpty { p.optString("medium") }.ifEmpty { p.optString("small") }
	}?.takeIf { it.isNotEmpty() }

	private fun JSONObject?.large(): String? = this?.optString("large")?.takeIf { it.isNotEmpty() }

	private fun titlesOf(array: JSONArray?): List<String> {
		if (array == null) return emptyList()
		return (0 until array.length()).mapNotNull { i -> array.optJSONObject(i)?.optString("title")?.takeIf { it.isNotEmpty() } }
	}

	private fun mapState(status: String?): MangaState? = when (status?.lowercase(Locale.ROOT)) {
		"releasing" -> MangaState.ONGOING
		"finished" -> MangaState.FINISHED
		"on_hiatus" -> MangaState.PAUSED
		"discontinued" -> MangaState.ABANDONED
		else -> null
	}

	companion object {
		private const val KEY_DOMAIN = "domain"
		private const val CHAPTER_PAGE_SIZE = 200
	}
}

/** Pure-data config for [MangaFireEngine], parsed from [SourceDef.rawConfig]. */
internal class MangaFireConfig(
	/** MangaFire's own language code for the chapter list (`en`, `es-la`, `pt-br`, ...). */
	val language: String,
	val pageSize: Int,
) {
	companion object {
		const val DEFAULT_PAGE_SIZE = 50

		fun fromRawConfig(raw: Map<String, Any?>, sourceId: String): MangaFireConfig {
			val language = (raw["language"] as? String)?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
				?: languageFromSourceId(sourceId)
			val pageSize = (raw["pageSize"] as? Number)?.toInt()?.takeIf { it > 0 } ?: DEFAULT_PAGE_SIZE
			return MangaFireConfig(language, pageSize)
		}

		/** Rows without `config.language` fall back to the historical id suffix (MANGAFIRE_ES_LA -> es-la). */
		internal fun languageFromSourceId(sourceId: String): String {
			val bare = sourceId.uppercase(Locale.ROOT)
				.removePrefix("DATA:").removePrefix("PARSER:").removePrefix("DD_")
				.removePrefix("MANGAFIRE_").removePrefix("MANGAFIRE")
			return when (bare) {
				"ES" -> "es"
				"ES_LA", "ESLA" -> "es-la"
				"FR" -> "fr"
				"JA" -> "ja"
				"PT" -> "pt"
				"PT_BR", "PTBR" -> "pt-br"
				else -> "en"
			}
		}
	}
}

/**
 * MangaFire's API request signer. The site canonicalises query fields by their unescaped name,
 * appends them to the API-relative path, then runs three chained substitution stages over the
 * bytes and base64url-encodes the result. Kept apart from the engine so every protected endpoint
 * signs identically and a build rotation is a one-place change. The tables are the ones the
 * helper's native adapter has been verified against.
 */
internal object MangaFireVrf {

	private class Stage(
		val substitution: ByteArray,
		val key: ByteArray,
		val initialPrevious: Int,
	)

	private val decoder = Base64.getDecoder()
	private val encoder = Base64.getUrlEncoder().withoutPadding()

	private val stages: List<Stage> by lazy(LazyThreadSafetyMode.PUBLICATION) {
		listOf(
			Stage(
				substitution = decode(
					"yINlmUNho8VYJT+ibTIP+9ESiULpVEtMOoD6U6lRE0R/xwXo/Xp9NrUgC4cw/Lmo33vUyjUE40kUoEWIr/fxfNNcq2s79ShQ5NhNrFnJ4hXPwOu/SuXzIbuTQKGFvfm08E9jvCfqAtoDqvQq3dVWPQFmJjgvkISBeXY3BgANR+yVnjGbcxZ47d6kLNfZPIayTq3/YGySb1KuVZodWp/WGNAO5pfMcpaK53Hhs0allBszaMaxuouOwdxbwgxIw6YunSsXjI05Yi0j9j4eHKfSXR8Ifo/Od+8iamRfCXTyvm7NGRGYdcQ0ywcK/u6RXhrbcCm4t2eCtrDgQVecJGkQ+A==",
				),
				key = decode("0Ec58JOY3uBzJK9m3zqIOpdlF7UFiax9DmA="),
				initialPrevious = 90,
			),
			Stage(
				substitution = decode(
					"IUFltCxD3Oc2cwCgkJffthaOg9cgPUb0LgW6H/VtfcF0kc5F25t+aWj6JH9VOhOaY0rAFdUxlDnl5BLNvwEJvQtP5qcw7vdb/K+chnbwnspSHT8mz5lqwz41TezG0hkO06FTjJZhsyNuFLDpD2ZZxQj/QIRcF90zpmQ7Byu483WsQqUE0C342HL+JXngRB6fRzxRyVTaKu83h7UYTJ0QMt6ixFh6S3F8gqkKwrGTL3jHNBsD45UnifK8+RGtishQV2K3rujLKEkiZxpr2dYcudFW4oFsDKhad3CLBvuyTqsCo4B7mL5IKQ1vXo/MOOvq1I1d8ar9X6Ttu5KF4fZgiA==",
				),
				key = decode("AAdjb1iPY8CiDmq9H34tKTBF8a3oDQ=="),
				initialPrevious = 53,
			),
			Stage(
				substitution = decode(
					"NQHlu1/wVO5EmkwQymF810qqY2xG1k2obcas4Z9mCsPEIFl9pRIjFxbJ7ybMHbBckT5Ton85E0FOeHezbh/mjlEYpmpnlXOS8dgrqeq2KfxImTh1YK9y0PeMNhzA1OQzSY9brYOJq/l2QnE/hwOeZIhPixVSKIUlDb5vLcH6RWKxkIEMuP0bDwIqQ71AJJaEaMJL7A6YtyIwoRT+L5v4aZzodN/0+3nOGsfblFjgxSfPzVDjNFeNl5P26+kEC/8AHgdrpAbt3hHz3HrRN1Y6e+JHgF7ncFWnoF0y3THL1S71WgWGCa6KtSzTCCG58n68nTyj2T3Sshk7utqCtMi/ZQ==",
				),
				key = decode("DELOJgPsVaCcblDtTGMdHzM="),
				initialPrevious = 186,
			),
		).also { configured ->
			check(configured.all { it.substitution.size == 256 && it.key.isNotEmpty() }) {
				"Invalid MangaFire VRF configuration"
			}
		}
	}

	fun token(relativePath: String, params: List<Pair<String, String>> = emptyList()): String {
		require(relativePath.startsWith('/')) { "MangaFire API path must be relative and start with '/'" }
		val canonical = canonicalQuery(params)
		val payload = if (canonical.isEmpty()) relativePath else "$relativePath?$canonical"
		var bytes = payload.toByteArray(StandardCharsets.UTF_8)

		for (stage in stages) {
			var previous = stage.initialPrevious
			val input = bytes
			bytes = ByteArray(input.size) { index ->
				val plain = input[index].toInt() and 0xff
				val key = stage.key[index % stage.key.size].toInt() and 0xff
				val encrypted = stage.substitution[plain xor key xor previous]
				previous = encrypted.toInt() and 0xff
				encrypted
			}
		}

		return encoder.encodeToString(bytes)
	}

	/** Fields sorted by name; ties keep request order. Values stay unescaped, as the site hashes them. */
	internal fun canonicalQuery(params: List<Pair<String, String>>): String =
		params.withIndex()
			.sortedWith(compareBy<IndexedValue<Pair<String, String>>> { it.value.first }.thenBy { it.index })
			.joinToString("&") { (_, field) -> "${field.first}=${field.second}" }

	private fun decode(value: String): ByteArray = decoder.decode(value)
}

/** Factory keyed by the published engine id; wired in [EngineRegistry]. */
object MangaFireEngineFactory {
	const val ENGINE_KEY = "mangafire"

	fun create(def: SourceDef, context: EngineContext): SourceEngine = MangaFireEngine(def, context)
}
