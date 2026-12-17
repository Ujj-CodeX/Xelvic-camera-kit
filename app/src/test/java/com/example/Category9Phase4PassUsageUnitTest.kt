package com.example

import com.example.engine.pkg.PassUsageAnalysis
import com.example.engine.pkg.PackageValidator
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P4.3 — compile-time pass-usage diagnostics, WARN-first. No package may be rejected by this
 * analysis in the first release.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase4PassUsageUnitTest {

    @Test
    fun anEmptyCustomStageAndAnUnreadOutputProduceNamedWarnings() {
        val manifest = manifest(
            nodes = JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "prop")
                    put("type", "sprite")
                    put("anchor", "head_center")
                    put("material", "mat")
                })
            },
            passes = JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "occluder_stage")
                    put("stage", "occluders")
                })
                put(JSONObject().apply {
                    put("id", "dead_write")
                    put("template", "post.grain@1")
                    put("reads", JSONArray().apply { put("\$scene") })
                    put("writes", "\$rt:unused")
                })
            }
        )

        val findings = PassUsageAnalysis.analyze(manifest)
        assertTrue(findings.any { it.startsWith("pass.zeroDraw: 'occluder_stage' draws nothing") })
        assertTrue(findings.any { it == "pass.unusedOutput: 'dead_write' writes '\$rt:unused' with no later reader" })
    }

    @Test
    fun aConsumedCustomGraphIsSilent() {
        val manifest = manifest(
            nodes = JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "prop")
                    put("type", "sprite")
                    put("anchor", "head_center")
                    put("material", "mat")
                })
            },
            passes = JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "stage_opaque")
                    put("stage", "opaque_nodes")
                    put("reads", JSONArray().apply { put("\$camera") })
                    put("writes", "\$scene")
                })
                put(JSONObject().apply {
                    put("id", "soft")
                    put("template", "post.grain@1")
                    put("reads", JSONArray().apply { put("\$scene") })
                    put("writes", "\$rt:temp")
                })
                put(JSONObject().apply {
                    put("id", "finish")
                    put("template", "post.grain@1")
                    put("reads", JSONArray().apply { put("\$rt:temp") })
                    put("writes", "\$scene")
                })
            }
        )

        assertEquals(emptyList<String>(), PassUsageAnalysis.analyze(manifest))
    }

    @Test
    fun theAnalysisIsWarnOnlyAndNeverRejectsTheManifest() {
        val manifest = manifest(
            nodes = JSONArray(),
            passes = JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "dead_write")
                    put("template", "post.grain@1")
                    put("reads", JSONArray().apply { put("\$scene") })
                    put("writes", "\$rt:unused")
                })
            }
        )

        val result = PackageValidator.validateManifest(manifest)
        assertTrue("warnings must never reject: ${result.errorReason}", result.isValid)
        assertTrue(result.warnings.any { it.startsWith("pass.unusedOutput:") })
    }

    private fun manifest(nodes: JSONArray, passes: JSONArray): JSONObject {
        val json = JSONObject()
        json.put("schema", "xfilter/3")
        json.put("id", "p43_pass_usage")
        json.put("name", "P4.3 pass usage")
        json.put("nodes", nodes)
        json.put("passes", passes)
        return json
    }
}
