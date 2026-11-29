package app.nyora.data.catalogue

import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CatalogueGateTest {
    private val supported = GatePolicy(engineSupported = { it in setOf("madara", "mangareader") })

    private fun row(id: String, engine: String = "madara", broken: Boolean = false, cfWall: String? = null) =
        RowGate(id, engine, broken, cfWall)

    @Test
    fun cloudflareWallBIsHiddenOnlyWhereNoSolverExists() {
        val wallB = row("WALL", cfWall = "B")
        assertEquals(Verdict.HIDDEN_WALL_B, CatalogueGate.verdict(wallB, ClientPlatform.WEB, supported))
        assertEquals(Verdict.HIDDEN_WALL_B, CatalogueGate.verdict(wallB, ClientPlatform.AIDOKU, supported))
        assertEquals(Verdict.VISIBLE, CatalogueGate.verdict(wallB, ClientPlatform.DESKTOP, supported))
        assertEquals(Verdict.VISIBLE, CatalogueGate.verdict(wallB, ClientPlatform.ANDROID, supported))
        assertEquals(Verdict.VISIBLE, CatalogueGate.verdict(wallB, ClientPlatform.IOS, supported))
    }

    @Test
    fun wallAIsVisibleEverywhere() {
        val wallA = row("FP", cfWall = "A")
        ClientPlatform.entries.forEach { assertEquals(Verdict.VISIBLE, CatalogueGate.verdict(wallA, it, supported), it.key) }
    }

    @Test
    fun brokenAndDeadRowsAreHiddenEverywhereAndDeadWinsOverEverything() {
        ClientPlatform.entries.forEach { platform ->
            assertEquals(Verdict.HIDDEN_BROKEN, CatalogueGate.verdict(row("X", broken = true), platform, supported))
            val dead = supported.copy(deadIds = setOf("GONE"))
            assertEquals(Verdict.HIDDEN_DEAD, CatalogueGate.verdict(row("gone", engine = "nope", cfWall = "B"), platform, dead))
        }
    }

    @Test
    fun unknownEngineIsReportedNotSilentlyDroppedAndNativeAdaptersCount() {
        assertEquals(Verdict.UNSUPPORTED, CatalogueGate.verdict(row("NEW", engine = "shinynew"), ClientPlatform.IOS, supported))
        val native = supported.copy(nativelyServedEngines = setOf("mangafire"))
        assertEquals(Verdict.VISIBLE, CatalogueGate.verdict(row("MF", engine = "mangafire", broken = true), ClientPlatform.DESKTOP, native))
        // A broken row with an unknown engine is just broken: the audit must not blame the registry for it.
        assertEquals(Verdict.HIDDEN_BROKEN, CatalogueGate.verdict(row("OLD", engine = "shinynew", broken = true), ClientPlatform.IOS, supported))
    }

    @Test
    fun auditCountsEveryVerdictAndGroupsUnsupportedByEngine() {
        val rows = listOf(
            row("a"), row("b", engine = "mangareader"), row("c", broken = true), row("d", cfWall = "B"),
            row("e", engine = "future"), row("f", engine = "future"), row("g", engine = "other"), row("DEAD"),
        )
        val policy = supported.copy(deadIds = setOf("DEAD"))
        val web = CatalogueGate.audit(rows, ClientPlatform.WEB, policy)
        assertEquals(2, web.visible)
        assertEquals(1, web.hiddenBroken)
        assertEquals(1, web.hiddenDead)
        assertEquals(1, web.hiddenWallB)
        assertEquals(mapOf("future" to listOf("e", "f"), "other" to listOf("g")), web.unsupported)
        assertEquals(3, web.unsupportedRows)
        assertFalse(web.isComplete)

        val ios = CatalogueGate.audit(rows, ClientPlatform.IOS, policy)
        assertEquals(3, ios.visible)
        assertEquals(0, ios.hiddenWallB)

        val json = web.toJson()
        assertEquals("web", json.getString("platform"))
        assertEquals(3, json.getInt("unsupportedRows"))
        assertEquals("future", json.getJSONArray("unsupportedEngines").getJSONObject(0).getString("engine"))
        assertEquals(2, json.getJSONArray("unsupportedEngines").getJSONObject(0).getInt("rows"))
        assertTrue(web.summary().contains("UNSUPPORTED 3 rows: future(2), other(1)"), web.summary())
    }

    @Test
    fun adaptsOrgJsonRowsAndParsesPlatformKeys() {
        val gate = RowGate.of(JSONObject("""{"id":" Mixed ","engine":"MADARA","broken":false,"cfWall":"B"}"""))
        assertEquals(RowGate("Mixed", "madara", false, "B"), gate)
        assertEquals(RowGate("n", "", false, null), RowGate.of(JSONObject("""{"id":"n","cfWall":null}""")))
        assertEquals(ClientPlatform.IOS, ClientPlatform.parse(" iOS "))
        assertEquals(null, ClientPlatform.parse("tv"))
        val doc = JSONObject("""{"sources":[{"id":"a","engine":"madara"},{"id":"b","engine":"zz"}]}""")
        assertEquals(mapOf("zz" to listOf("b")), CatalogueGate.audit(doc, ClientPlatform.WEB, supported).unsupported)
    }
}
