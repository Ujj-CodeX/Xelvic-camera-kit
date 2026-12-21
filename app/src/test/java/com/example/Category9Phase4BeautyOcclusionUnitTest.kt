package com.example

import com.example.engine.pkg.UvRegistry
import com.example.engine.render.BeautyOcclusionGate
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.OcclusionQueryBackend
import com.example.engine.render.OcclusionQueryDrawer
import com.example.engine.render.RegionMaskPass
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P4.6b — opt-in one-frame-late `GL_ANY_SAMPLES_PASSED` occlusion gate.
 *
 * The GL query/draw seam is replaced by a fake backend/drawer so the headless suite can assert
 * the state machine: disabled by default, zero-sample → skip only on the next frame with a matching
 * face signature, visible/unknown/stale/unsupported/context-changed coverage always draws.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase4BeautyOcclusionUnitTest {

    private class FakeBackend : OcclusionQueryBackend {
        var glActive = true
        var nextQuery = 1
        var failGen = false
        val available = HashMap<Int, Boolean>()
        val samples = HashMap<Int, Int>()
        val deleted = ArrayList<Int>()
        var begun = 0
        var ended = 0
        var resultReads = 0

        override fun hasActiveGlContext(): Boolean = glActive
        override fun genQuery(): Int = if (failGen) 0 else nextQuery++
        override fun deleteQuery(queryId: Int) { deleted.add(queryId) }
        override fun beginQuery(queryId: Int) { begun++ }
        override fun endQuery() { ended++ }
        override fun isResultAvailable(queryId: Int): Boolean = available[queryId] ?: false
        override fun resultSamples(queryId: Int): Int {
            resultReads++
            return samples[queryId] ?: -1
        }
    }

    private class FakeDrawer : OcclusionQueryDrawer {
        var fail = false
        var draws = 0
        var lost = 0
        var released = 0
        override fun drawQueryMesh(
            faceState: FaceState,
            viewProjectionMatrix: FloatArray,
            viewportAspect: Float,
            targetFboId: Int,
            queryId: Int,
            backend: OcclusionQueryBackend
        ): Boolean {
            if (fail) return false
            backend.beginQuery(queryId)
            draws++
            backend.endQuery()
            return true
        }
        override fun onContextLost() { lost++ }
        override fun release(resourceOwner: GlResourceOwner?) { released++ }
    }

    private fun visibleFace(offX: Float = 0f, tsNs: Long = 100_000_000L): FaceState {
        val uvs = UvRegistry.CANONICAL_UVS
        val landmarks = FloatArray(UvRegistry.TRACKER_LANDMARK_COUNT_WITH_IRIS * 3)
        for (i in 0 until UvRegistry.VERTEX_COUNT) {
            landmarks[i * 3] = 0.25f + uvs[i * 2] * 0.50f + offX
            landmarks[i * 3 + 1] = 0.20f + uvs[i * 2 + 1] * 0.60f
            landmarks[i * 3 + 2] = -0.02f
        }
        val pose = FloatArray(16).apply {
            this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f; this[14] = -0.45f
        }
        return FaceState.create(
            timestampNs = tsNs,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1.0f,
            isVisible = true,
            poseMatrix = pose,
            translation = floatArrayOf(0f, 0f, -0.45f),
            rotation = floatArrayOf(0f, 0f, 0f, 1f),
            scale = floatArrayOf(1f, 1f, 1f),
            yawDeg = 0f, pitchDeg = 0f, rollDeg = 0f,
            faceWidth = 0.14f,
            landmarks = landmarks,
            blendshapes = emptyMap(),
            acquisitionTimeNs = 100_000_000L,
            imageToViewTransform = null,
            imageWidth = 128, imageHeight = 128,
            isFrontCamera = false
        )
    }

    private fun newGate(
        owner: GlResourceOwner?,
        backend: FakeBackend,
        drawer: FakeDrawer
    ): BeautyOcclusionGate = BeautyOcclusionGate(owner, backend, drawer)

    private val vp = FloatArray(16).apply {
        this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f
    }

    @Test
    fun disabledByDefaultIssuesNoQueryAndNeverSkips() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val backend = FakeBackend()
        val drawer = FakeDrawer()
        val gate = newGate(owner, backend, drawer)
        assertFalse("P4.6b must be opt-in until device validation", gate.enabled)
        val mask = RegionMaskPass()
        val face = visibleFace()

        gate.beginFrame()
        assertFalse(gate.issueQuery(face, mask, vp, 1f, 5))
        assertEquals(0, backend.begun)
        assertEquals(0, drawer.draws)
        assertNull(gate.shouldSkipBeauty(face, mask))
        assertFalse(gate.lastQueryIssued)
    }

    @Test
    fun zeroSamplesSkipsOnlyTheNextFrameWithAMatchingSignature() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val backend = FakeBackend()
        val drawer = FakeDrawer()
        val gate = newGate(owner, backend, drawer).apply { enabled = true }
        val mask = RegionMaskPass()
        val face = visibleFace()

        // Frame 1: issue query; result not available yet -> must draw this frame.
        gate.beginFrame()
        assertTrue(gate.issueQuery(face, mask, vp, 1f, 5))
        assertEquals(1, backend.begun)
        assertEquals(1, backend.ended)
        assertEquals(1, drawer.draws)
        assertNull(gate.shouldSkipBeauty(face, mask))
        val queryId = backend.nextQuery - 1

        // Frame 2: result available with zero samples -> skip.
        backend.available[queryId] = true
        backend.samples[queryId] = 0
        gate.beginFrame()
        assertTrue(gate.lastQueryResultAvailable)
        assertTrue(gate.lastOccluded)
        assertEquals(BeautyOcclusionGate.REASON_OCCLUDED, gate.shouldSkipBeauty(face, mask))
        assertTrue(queryId in backend.deleted)
        gate.noteSkipped()
        assertEquals(1, gate.skippedBeautyPassCount)

        // Frame 3: result is one frame only; without a new accepted result it must draw again.
        gate.beginFrame()
        assertNull(gate.shouldSkipBeauty(face, mask))
    }

    @Test
    fun visibleSamplesNeverSkip() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val backend = FakeBackend()
        val gate = newGate(owner, backend, FakeDrawer()).apply { enabled = true }
        val mask = RegionMaskPass()
        val face = visibleFace()

        gate.beginFrame()
        assertTrue(gate.issueQuery(face, mask, vp, 1f, 5))
        val queryId = backend.nextQuery - 1
        backend.available[queryId] = true
        backend.samples[queryId] = 3
        gate.beginFrame()
        assertTrue(gate.lastQueryResultAvailable)
        assertFalse(gate.lastOccluded)
        assertNull(gate.shouldSkipBeauty(face, mask))
    }

    @Test
    fun unknownStaleNotReadyAndUnsupportedCoverageAlwaysDraw() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val backend = FakeBackend()
        val gate = newGate(owner, backend, FakeDrawer()).apply { enabled = true }
        val mask = RegionMaskPass()
        val face = visibleFace()

        // Not available -> stale, never waited on (no result read), query discarded.
        gate.beginFrame()
        assertTrue(gate.issueQuery(face, mask, vp, 1f, 5))
        val q1 = backend.nextQuery - 1
        gate.beginFrame()
        assertFalse(gate.lastQueryResultAvailable)
        assertEquals(0, backend.resultReads)
        assertEquals("resultNotReady", gate.lastStaleReason)
        assertTrue(q1 in backend.deleted)
        assertNull(gate.shouldSkipBeauty(face, mask))

        // Available with an unknown/negative result -> draw.
        gate.beginFrame()
        assertTrue(gate.issueQuery(face, mask, vp, 1f, 5))
        val q2 = backend.nextQuery - 1
        backend.available[q2] = true
        backend.samples[q2] = -1
        gate.beginFrame()
        assertEquals("resultUnavailable", gate.lastStaleReason)
        assertNull(gate.shouldSkipBeauty(face, mask))

        // Signature mismatch: face moved after the queried frame -> draw.
        gate.beginFrame()
        assertTrue(gate.issueQuery(face, mask, vp, 1f, 5))
        val q3 = backend.nextQuery - 1
        backend.available[q3] = true
        backend.samples[q3] = 0
        gate.beginFrame()
        assertEquals(BeautyOcclusionGate.REASON_OCCLUDED, gate.shouldSkipBeauty(face, mask))
        val moved = visibleFace(offX = 0.05f, tsNs = 200_000_000L)
        val b1 = FloatArray(4); val b2 = FloatArray(4)
        val ok1 = mask.computeMaskViewBounds(RegionMaskPass.MaskExpr.LandmarkLoop("face_oval"), face, b1)
        val ok2 = mask.computeMaskViewBounds(RegionMaskPass.MaskExpr.LandmarkLoop("face_oval"), moved, b2)
        assertNull(
            "moved face must draw (ok1=$ok1 b1=${b1.toList()} ok2=$ok2 b2=${b2.toList()})",
            gate.shouldSkipBeauty(moved, mask)
        )

        // Unsupported driver (no query names) -> no query, always draw.
        val failBackend = FakeBackend().apply { failGen = true }
        val failGate = newGate(owner, failBackend, FakeDrawer()).apply { enabled = true }
        failGate.beginFrame()
        assertFalse(failGate.issueQuery(face, mask, vp, 1f, 5))
        assertNull(failGate.shouldSkipBeauty(face, mask))

        // Failed drawer -> query deleted, no pending result.
        val failDraw = FakeDrawer().apply { fail = true }
        val drawBackend = FakeBackend()
        val drawGate = newGate(owner, drawBackend, failDraw).apply { enabled = true }
        drawGate.beginFrame()
        assertFalse(drawGate.issueQuery(face, mask, vp, 1f, 5))
        assertTrue(drawBackend.deleted.isNotEmpty())
        assertNull(drawGate.shouldSkipBeauty(face, mask))

        // No GL context -> no query.
        val noGl = FakeBackend().apply { glActive = false }
        val noGlGate = newGate(owner, noGl, FakeDrawer()).apply { enabled = true }
        noGlGate.beginFrame()
        assertFalse(noGlGate.issueQuery(face, mask, vp, 1f, 5))
    }

    @Test
    fun contextLossDropsThePendingQueryWithoutGlAndInvalidatesTheResult() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val backend = FakeBackend()
        val drawer = FakeDrawer()
        val gate = newGate(owner, backend, drawer).apply { enabled = true }
        val mask = RegionMaskPass()
        val face = visibleFace()

        gate.beginFrame()
        assertTrue(gate.issueQuery(face, mask, vp, 1f, 5))
        val q = backend.nextQuery - 1
        backend.available[q] = true
        backend.samples[q] = 0
        gate.beginFrame()
        assertEquals(BeautyOcclusionGate.REASON_OCCLUDED, gate.shouldSkipBeauty(face, mask))

        // Context loss: pending query dropped with no GL delete; result invalidated.
        gate.beginFrame()
        assertTrue(gate.issueQuery(face, mask, vp, 1f, 5))
        val q2 = backend.nextQuery - 1
        val deletedBefore = backend.deleted.size
        owner.onContextLost()
        // Generation changed without the gate being told: beginFrame drops the dead-context
        // query name without issuing glDeleteQueries against the new context.
        gate.beginFrame()
        assertTrue(q2 !in backend.deleted.drop(deletedBefore))
        assertEquals("contextChanged", gate.lastStaleReason)
        assertNull("context-changed result must draw", gate.shouldSkipBeauty(face, mask))
        gate.onContextLost()
        assertEquals(1, drawer.lost)
    }

    @Test
    fun queryNamesAreOwnedAndContextLossClearsThemWithoutDeleting() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        owner.trackQuery(41)
        assertEquals(1, owner.getTrackedQueryCount())
        assertTrue(owner.isQueryTracked(41))
        owner.queueDeleteQuery(41)
        assertEquals(1, owner.getPendingQueryDeletionCount())
        owner.onContextLost()
        assertEquals(0, owner.getTrackedQueryCount())
        assertEquals(0, owner.getPendingQueryDeletionCount())

        owner.trackQuery(42)
        owner.untrackQuery(42)
        assertEquals(0, owner.getTrackedQueryCount())
    }
}
