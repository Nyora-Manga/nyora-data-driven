package app.nyora.data.engine

import app.nyora.data.catalogue.CatalogueGate
import app.nyora.data.catalogue.ClientPlatform
import app.nyora.data.catalogue.GatePolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The contract between the three halves of a source: its engine file, its registry entry and its
 * catalogue rows. A new engine that misses any of them is a build failure here, on every host that
 * runs this suite, instead of a source that quietly never appears.
 */
class EngineRegistryCoverageTest {
    private val engineDir = File("engine")
    private val registrySource = File(engineDir, "EngineRegistry.kt").readText()
    private val repoRows: List<JSONObject> = File("repo").listFiles { f -> f.extension == "json" }!!
        .sortedBy { it.name }
        .flatMap { file -> JSONArray(file.readText()).let { rows -> (0 until rows.length()).map(rows::getJSONObject) } }

    /**
     * Engines a host may serve with its own native adapter instead of a bundled data engine. Empty since
     * MangaFire gained a bundled engine: every live row now renders on every host from this repo alone.
     */
    private val nativelyServed = emptySet<String>()

    @Test
    fun everyDeclaredEngineFactoryIsRegistered() {
        val factoryPattern = Regex("""^(?:object|class)\s+(\w+EngineFactory)\b""", RegexOption.MULTILINE)
        val declared = engineDir.listFiles { f -> f.extension == "kt" && f.name != "EngineRegistry.kt" }!!
            .flatMap { file -> factoryPattern.findAll(file.readText()).map { it.groupValues[1] }.toList() }
            .sorted()
        assertTrue(declared.size >= 49, "expected the bundled engine set, found ${declared.size}")
        val unregistered = declared.filterNot { registrySource.contains(it) }
        assertEquals(emptyList(), unregistered, "engine factories missing from EngineRegistry.kt")
    }

    @Test
    fun everyLiveCatalogueRowHasABundledEngine() {
        val live = repoRows.filterNot { it.optBoolean("broken", false) }
        val unsupported = live.map { it.getString("engine") }.filterNot { EngineRegistry.supports(it) || it in nativelyServed }.toSortedSet()
        assertEquals(emptySet(), unsupported, "live rows reference engines this build cannot render")
    }

    @Test
    fun everyRegisteredEngineHasAtLeastOneCatalogueRow() {
        val referenced = repoRows.map { it.getString("engine").lowercase() }.toSet()
        val orphans = EngineRegistry.engineIds.filterNot { it in referenced }
        assertEquals(emptyList(), orphans, "registered engines with no repo/*.json row can never be reached")
    }

    @Test
    fun generatedCatalogueIsCompleteForEveryNativePlatformAndOnlyHidesWallBOnTheWeb() {
        val catalogue = JSONObject(File("catalogue.json").readText())
        val policy = GatePolicy(nativelyServedEngines = nativelyServed)
        val byPlatform = ClientPlatform.entries.associateWith { CatalogueGate.audit(catalogue, it, policy) }
        byPlatform.forEach { (platform, audit) -> assertTrue(audit.isComplete, audit.summary()) }
        val web = byPlatform.getValue(ClientPlatform.WEB)
        val ios = byPlatform.getValue(ClientPlatform.IOS)
        assertTrue(web.hiddenWallB > 0, "the catalogue should classify some Cloudflare Wall-B sources")
        assertEquals(0, ios.hiddenWallB, "native apps solve Cloudflare on the device and must show Wall-B sources")
        assertEquals(ios.visible, web.visible + web.hiddenWallB)
    }
}
