package app.nyora.data.catalogue

import app.nyora.data.engine.EngineRegistry
import org.json.JSONArray
import org.json.JSONObject

/**
 * The one place that decides which catalogue rows a client may show.
 *
 * Every host used to re-implement this in its own loader (the cloud/desktop helper, the Android
 * runtime catalogue, the iOS native engine) and each copy drifted: a row could be dropped on one
 * platform for a reason no other platform knew about, and nothing reported the drop. The three
 * loaders now ask this gate for a [Verdict] per row and publish the [CatalogueAudit] it produces, so
 * a missing engine or a hidden source is a number on screen instead of a silent gap.
 *
 * Rules, in order:
 *  1. [Verdict.HIDDEN_DEAD]    — the id is on the canonical dead list (blocked-sources.json / patches).
 *  2. [Verdict.HIDDEN_BROKEN]  — the row says `broken: true` (dead upstream, no bundled engine, …).
 *  3. [Verdict.UNSUPPORTED]    — the build has no engine for the row's `engine` key. This is what the
 *                                audit is for: the compiled registry is behind the catalogue.
 *  4. [Verdict.HIDDEN_WALL_B]  — `cfWall: "B"` (a Cloudflare JavaScript interstitial) on a platform that
 *                                cannot clear it per user. Only the web app is in that position: it
 *                                reads through the shared cloud helper. The desktop, Android and iOS
 *                                apps run the engine on the device with a browser-backed solver.
 *  5. [Verdict.VISIBLE]        — everything else, including `cfWall: "A"` (fingerprint-only, served
 *                                by OkHttp everywhere).
 *
 * The gate reads plain values so that it has no opinion about the host's JSON library or its
 * source model; [RowGate.of] adapts an org.json catalogue row because every loader already parses
 * `catalogue.json` with org.json.
 */
object CatalogueGate {

    fun verdict(
        row: RowGate,
        platform: ClientPlatform,
        policy: GatePolicy = GatePolicy(),
    ): Verdict = when {
        row.id.uppercase() in policy.deadIds -> Verdict.HIDDEN_DEAD
        row.broken && row.engine !in policy.nativelyServedEngines -> Verdict.HIDDEN_BROKEN
        !policy.engineSupported(row.engine) && row.engine !in policy.nativelyServedEngines -> Verdict.UNSUPPORTED
        !platform.solvesCloudflare && row.cfWall.equals("B", ignoreCase = true) -> Verdict.HIDDEN_WALL_B
        else -> Verdict.VISIBLE
    }

    fun audit(
        rows: Iterable<RowGate>,
        platform: ClientPlatform,
        policy: GatePolicy = GatePolicy(),
    ): CatalogueAudit {
        var visible = 0
        var broken = 0
        var dead = 0
        var wallB = 0
        val unsupported = sortedMapOf<String, MutableList<String>>()
        for (row in rows) {
            when (verdict(row, platform, policy)) {
                Verdict.VISIBLE -> visible++
                Verdict.HIDDEN_BROKEN -> broken++
                Verdict.HIDDEN_DEAD -> dead++
                Verdict.HIDDEN_WALL_B -> wallB++
                Verdict.UNSUPPORTED -> unsupported.getOrPut(row.engine.ifBlank { "<blank>" }) { mutableListOf() }.add(row.id)
            }
        }
        return CatalogueAudit(
            platform = platform,
            visible = visible,
            hiddenBroken = broken,
            hiddenDead = dead,
            hiddenWallB = wallB,
            unsupported = unsupported.mapValues { it.value.toList() },
        )
    }

    /** Convenience over a parsed `catalogue.json` document (`{"sources": [...]}`). */
    fun audit(catalogue: JSONObject, platform: ClientPlatform, policy: GatePolicy = GatePolicy()): CatalogueAudit {
        val rows = catalogue.optJSONArray("sources") ?: JSONArray()
        return audit((0 until rows.length()).map { RowGate.of(rows.getJSONObject(it)) }, platform, policy)
    }
}

/** The client asking for the catalogue. The only per-platform rule is the Cloudflare Wall-B one. */
enum class ClientPlatform(val key: String, val solvesCloudflare: Boolean) {
    /** Electron shell: fetches run through a Chromium session that clears the interstitial. */
    DESKTOP("desktop", true),
    /** WebView-backed CloudflareInterceptor. */
    ANDROID("android", true),
    /** Hidden WKWebView solver (NyoraCloudflareSolver) feeding the on-device engine. */
    IOS("ios", true),
    /** Reads through the shared cloud helper, which cannot mint a per-user cf_clearance. */
    WEB("web", false),
    /** Aidoku extension: same cloud helper as the web app. */
    AIDOKU("aidoku", false);

    companion object {
        fun parse(key: String?): ClientPlatform? = key?.trim()?.lowercase()?.let { k -> entries.firstOrNull { it.key == k } }
    }
}

enum class Verdict { VISIBLE, HIDDEN_BROKEN, HIDDEN_DEAD, HIDDEN_WALL_B, UNSUPPORTED }

/** The few row fields the gate reads. */
data class RowGate(
    val id: String,
    val engine: String,
    val broken: Boolean = false,
    val cfWall: String? = null,
) {
    companion object {
        fun of(row: JSONObject): RowGate = RowGate(
            id = row.optString("id").trim(),
            engine = row.optString("engine").trim().lowercase(),
            broken = row.optBoolean("broken", false),
            cfWall = if (row.isNull("cfWall")) null else row.optString("cfWall", null)?.takeIf { it.isNotBlank() },
        )
    }
}

/**
 * Host knobs. [engineSupported] defaults to the compiled [EngineRegistry]; [nativelyServedEngines]
 * names engine keys a host serves with its own adapter instead of the data engine (the helper and
 * Android serve `mangafire` that way), so their rows are neither unsupported nor broken there.
 */
data class GatePolicy(
    val deadIds: Set<String> = emptySet(),
    val nativelyServedEngines: Set<String> = emptySet(),
    val engineSupported: (String) -> Boolean = EngineRegistry::supports,
)

data class CatalogueAudit(
    val platform: ClientPlatform,
    val visible: Int,
    val hiddenBroken: Int,
    val hiddenDead: Int,
    val hiddenWallB: Int,
    /** engine key -> catalogue ids of non-broken rows this build cannot render. Empty means the build is complete. */
    val unsupported: Map<String, List<String>>,
) {
    val unsupportedRows: Int get() = unsupported.values.sumOf { it.size }
    val isComplete: Boolean get() = unsupported.isEmpty()

    fun toJson(): JSONObject = JSONObject()
        .put("platform", platform.key)
        .put("visible", visible)
        .put("hidden", JSONObject().put("broken", hiddenBroken).put("dead", hiddenDead).put("cloudflareWallB", hiddenWallB))
        .put("unsupportedRows", unsupportedRows)
        .put("unsupportedEngines", JSONArray().apply {
            unsupported.forEach { (engine, ids) ->
                put(JSONObject().put("engine", engine).put("rows", ids.size).put("ids", JSONArray(ids)))
            }
        })

    /** One line for logs and build output. */
    fun summary(): String = buildString {
        append(platform.key).append(": ").append(visible).append(" visible")
        append(", hidden broken=").append(hiddenBroken).append(" dead=").append(hiddenDead).append(" wallB=").append(hiddenWallB)
        if (unsupported.isNotEmpty()) {
            append(", UNSUPPORTED ").append(unsupportedRows).append(" rows: ")
            append(unsupported.entries.joinToString { "${it.key}(${it.value.size})" })
        }
    }
}
