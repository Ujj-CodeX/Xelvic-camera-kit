package com.example

import com.example.engine.debug.Category9GoldenGates
import com.example.engine.render.DeviceGoldenGates
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 9 Phase 5 P5.2 gate registry checks.
 *
 * Proves the registry is complete and well-formed, every CI link resolves, the canonical
 * `tools/category9_gate_ids.json` matches the Kotlin registry and thresholds, and the Category-8
 * registry contract is untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9DeviceGoldenGateUnitTest {

    private val expectedIds = listOf(
        "C9-LAT",
        "C9-FRAME-P95",
        "C9-RAM",
        "C9-RT-BYTES",
        "C9-THERMAL-KNEE",
        "C9-NO-OSCILLATION",
        "C9-AA-SHED",
        "C9-ANALYSIS-SHED",
        "C9-SOAK",
        "C9-RECLAIM",
        "C9-PENDING-BUFFER",
        "C9-INSTR-OVERHEAD"
    )

    private val category8Ids = listOf(
        "R2.1-overlay",
        "R2.1-native-overlay",
        "R2.2-capture-res",
        "R2.2-pacing",
        "R3-msaa",
        "R3-alpha",
        "R4a-depth",
        "R4a-earlyz",
        "R4b-depthfade",
        "R4b-opaque",
        "R5-taa",
        "R5-rigid",
        "R6-fp16",
        "R6-astc",
        "R6-gles-guard",
        "R7-oit"
    )

    private fun repoRoot(): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            if (File(dir, "tools/category9_gate_ids.json").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("Could not locate tools/category9_gate_ids.json from ${File(".").absolutePath}")
    }

    private fun canonicalGate(id: String): JSONObject {
        val root = JSONObject(File(repoRoot(), "tools/category9_gate_ids.json").readText())
        val gates = root.getJSONArray("gates")
        for (index in 0 until gates.length()) {
            val gate = gates.getJSONObject(index)
            if (gate.getString("id") == id) return gate
        }
        throw AssertionError("Gate '$id' is missing from tools/category9_gate_ids.json")
    }

    private fun jsonStrings(value: JSONArray): List<String> =
        (0 until value.length()).map { value.getString(it) }

    @Test
    fun registryCoversTheExactGateIds() {
        assertEquals(expectedIds, Category9GoldenGates.all.map { it.id })
    }

    @Test
    fun registryIsStructurallyValid() {
        val issues = Category9GoldenGates.validate()
        assertTrue("Gate registry issues: $issues", issues.isEmpty())
        assertEquals(Category9GoldenGates.all.size, Category9GoldenGates.all.map { it.id }.toSet().size)
    }

    @Test
    fun everyGroupHasAtLeastOneGate() {
        for (group in Category9GoldenGates.Group.values()) {
            assertTrue(
                "Group $group has no gates",
                Category9GoldenGates.forGroup(group).isNotEmpty()
            )
        }
    }

    @Test
    fun ciLinkedTestsExist() {
        val root = repoRoot()
        var linked = 0
        for (gate in Category9GoldenGates.all) {
            for (test in gate.ciTests) {
                if (test.endsWith(".py")) {
                    assertTrue("Missing tool test '$test' for ${gate.id}", File(root, test).isFile)
                } else {
                    Class.forName(test)
                }
                linked++
            }
        }
        assertTrue("Expected CI-linked gates", linked > 0)
    }

    @Test
    fun blockedGatesNameTheirPrerequisite() {
        val blocked = Category9GoldenGates.all.filter {
            it.automation == Category9GoldenGates.Automation.BLOCKED
        }
        assertEquals(listOf("C9-PENDING-BUFFER", "C9-INSTR-OVERHEAD"), blocked.map { it.id })
        for (gate in blocked) {
            assertTrue("${gate.id} must name a prerequisite", gate.prerequisites.isNotEmpty())
            assertTrue("${gate.id} must keep a device check", gate.deviceChecks.isNotEmpty())
        }
    }

    @Test
    fun canonicalJsonMatchesTheRegistry() {
        val root = JSONObject(File(repoRoot(), "tools/category9_gate_ids.json").readText())
        assertEquals("xelvic.category9.gates/1", root.getString("schema"))
        val gates = root.getJSONArray("gates")
        assertEquals(expectedIds.size, gates.length())
        assertNotNull(Category9GoldenGates.byId("C9-LAT"))
        for (index in 0 until gates.length()) {
            val json = gates.getJSONObject(index)
            val gate = Category9GoldenGates.byId(json.getString("id"))
                ?: throw AssertionError("Registry has no gate for '${json.getString("id")}'")
            assertEquals(gate.group.name, json.getString("group"))
            assertEquals(gate.automation.name, json.getString("automation"))
            assertEquals(gate.sourceScenario, json.getString("source_scenario"))
            assertEquals(gate.ciTests, jsonStrings(json.getJSONArray("ci_tests")))
            assertEquals(gate.prerequisites, jsonStrings(json.getJSONArray("prerequisites")))
            assertTrue(
                "Gate '${gate.id}' has no canonical thresholds",
                json.getJSONObject("thresholds").length() > 0
            )
        }
    }

    @Test
    fun canonicalThresholdsMatchTheContract() {
        val lat = canonicalGate("C9-LAT").getJSONObject("thresholds")
        assertEquals(650, lat.getInt("lat_ms_max"))

        val frame = canonicalGate("C9-FRAME-P95").getJSONObject("thresholds")
        assertEquals(33.0, frame.getDouble("p95_ms_max_mid"), 0.0)
        assertEquals(16.6, frame.getDouble("p95_ms_max_flagship"), 0.0)
        assertEquals(15.0, frame.getDouble("entry_min_fps_min"), 0.0)
        assertEquals(30.0, frame.getDouble("target_fps"), 0.0)

        assertEquals(150, canonicalGate("C9-RAM").getJSONObject("thresholds").getInt("resident_ram_mb_max"))
        assertEquals(128, canonicalGate("C9-RT-BYTES").getJSONObject("thresholds").getInt("rt_bytes_max_mb"))
        assertEquals(1, canonicalGate("C9-THERMAL-KNEE").getJSONObject("thresholds").getInt("p99_delta_max_vsync"))
        val noOscillation = canonicalGate("C9-NO-OSCILLATION").getJSONObject("thresholds")
        assertEquals(3000, noOscillation.getInt("dwell_ms"))
        assertEquals(60000, noOscillation.getInt("stability_window_ms"))
        assertEquals(1, canonicalGate("C9-AA-SHED").getJSONObject("thresholds").getInt("msaa_samples_after_shed"))

        val analysis = canonicalGate("C9-ANALYSIS-SHED").getJSONObject("thresholds")
        assertEquals(320, analysis.getInt("default_floor_px"))
        assertTrue(analysis.getBoolean("default_floor_deferred"))
        val sizes = analysis.getJSONArray("analysis_sizes_px")
        assertEquals(listOf(320, 256, 224), (0 until sizes.length()).map { sizes.getInt(it) })

        val soak = canonicalGate("C9-SOAK").getJSONObject("thresholds")
        assertEquals(1.10, soak.getDouble("soak_p99_ratio_max"), 0.0)
        val segments = soak.getJSONArray("segments_s")
        assertEquals(listOf(0, 120, 300, 480, 600), (0 until segments.length()).map { segments.getInt(it) })

        assertTrue(canonicalGate("C9-RECLAIM").getJSONObject("thresholds").getBoolean("monotonic_reclaim_is_fail"))
        assertEquals(0, canonicalGate("C9-PENDING-BUFFER").getJSONObject("thresholds").getInt("max_oscillation"))

        val overhead = canonicalGate("C9-INSTR-OVERHEAD").getJSONObject("thresholds")
        assertEquals(2.0, overhead.getDouble("cpu_p95_overhead_pct_max"), 0.0)
        assertTrue(overhead.getBoolean("golden_hash_identical"))
    }

    @Test
    fun category8RegistryIsUntouched() {
        assertEquals(category8Ids, DeviceGoldenGates.all.map { it.id })
        assertTrue("Category 8 registry issues: ${DeviceGoldenGates.validate()}",
            DeviceGoldenGates.validate().isEmpty())
    }
}
