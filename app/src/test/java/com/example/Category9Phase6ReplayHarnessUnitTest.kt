package com.example

import com.example.engine.debug.ReplayHarness
import com.example.engine.pkg.Compiler
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 9 Phase 6 (P6.1) — versioned snapshot replay, deterministic digests, signal/scene
 * replay. Headless only: no GL, no device, no wall-clock timing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase6ReplayHarnessUnitTest {

    private fun fixture(name: String): String {
        val candidates = listOf(
            File("app/src/test/resources/replay/$name"),
            File("src/test/resources/replay/$name")
        )
        return candidates.first { it.isFile }.readText()
    }

    private fun packageDir(name: String): File =
        listOf(File("app/src/main/assets/filters/$name"), File("src/main/assets/filters/$name"))
            .first { it.isDirectory }

    private fun effect(name: String = "round_glasses") =
        Compiler.compile(
            JSONObject(File(packageDir(name), "manifest.json").readText()),
            packageDir(name)
        )

    @Test
    fun replayIsDeterministicAcrossRunsAndReportsSignalAndSceneDigests() {
        val script = fixture("steady_jitter.json")
        val compiled = effect()
        val first = ReplayHarness.replayScript(script, compiled)
        val second = ReplayHarness.replayScript(script, compiled)

        assertEquals(ReplayHarness.REPLAY_FORMAT_VERSION, first.formatVersion)
        assertEquals(10, first.frameCount)
        assertEquals(ReplayHarness.REPLAY_LABEL, first.label)
        assertNotNull(first.signalDigest)
        assertNotNull(first.sceneDigest)
        assertEquals(first.signalDigest, second.signalDigest)
        assertEquals(first.sceneDigest, second.sceneDigest)
        assertEquals(first.combinedDigest, second.combinedDigest)
        assertEquals(64, first.combinedDigest.length)
        assertEquals(first.lifecycleStates, second.lifecycleStates)
        assertEquals(first.sceneVisibleNodeCounts, second.sceneVisibleNodeCounts)
        assertTrue("scene should report visible nodes for an active filter",
            first.sceneVisibleNodeCounts.any { it > 0 })
    }

    @Test
    fun signalOnlyReplayHasNoSceneDigestAndIsStillDeterministic() {
        val script = fixture("fast_motion.json")
        val a = ReplayHarness.replayScript(script)
        val b = ReplayHarness.replayScript(script)
        assertNull(a.sceneDigest)
        assertTrue(a.sceneVisibleNodeCounts.isEmpty())
        assertEquals(a.signalDigest, b.signalDigest)
        assertEquals(a.combinedDigest, b.combinedDigest)
        assertEquals(10, a.frameCount)
    }

    @Test
    fun lifecycleFixtureShowsLostAndReacquiredStates() {
        val report = ReplayHarness.replayScript(fixture("lifecycle.json"))
        assertTrue(report.lifecycleStates.any { it == "TRACKING" })
        assertTrue("expected a non-tracking state in the lost segment: ${report.lifecycleStates}",
            report.lifecycleStates.any { it != "TRACKING" })
        assertEquals(10, report.lifecycleStates.size)
    }

    @Test
    fun perturbingOnePoseSampleChangesBothDigests() {
        val base = fixture("steady_jitter.json")
        val obj = JSONObject(base)
        val frame = obj.getJSONArray("frames").getJSONObject(3)
        frame.getJSONArray("rawPoseMatrix").put(12, frame.getJSONArray("rawPoseMatrix").getDouble(12) + 0.02)
        val perturbed = obj.toString()
        val compiled = effect()
        val a = ReplayHarness.replayScript(base, compiled)
        val b = ReplayHarness.replayScript(perturbed, compiled)
        assertNotEquals(a.signalDigest, b.signalDigest)
        assertNotEquals(a.sceneDigest, b.sceneDigest)
        assertNotEquals(a.combinedDigest, b.combinedDigest)
    }

    @Test
    fun formatVersionAndShapeAreValidated() {
        val base = JSONObject(fixture("steady_jitter.json"))
        base.put("formatVersion", 2)
        try {
            ReplayHarness.parseScript(base.toString())
            throw AssertionError("unsupported formatVersion must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("formatVersion"))
        }

        val badLandmarks = JSONObject(fixture("steady_jitter.json"))
        badLandmarks.getJSONArray("frames").getJSONObject(0)
            .put("landmarks", org.json.JSONArray().put(0.5))
        try {
            ReplayHarness.parseScript(badLandmarks.toString())
            throw AssertionError("wrong landmark count must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("landmarks"))
        }

        val parsed = ReplayHarness.parseScript(fixture("steady_jitter.json"))
        assertEquals(10, parsed.frames.size)
        assertEquals(ReplayHarness.REPLAY_DEFAULT_RENDER_OFFSET_NS, parsed.renderOffsetNs)
    }
}
