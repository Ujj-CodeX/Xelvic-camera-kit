package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.Matrix
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.TierPolicy
import com.example.engine.photo.OffscreenRenderer
import com.example.engine.pkg.Compiler
import com.example.engine.render.MsaaPolicy
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 8 R3.1 — still-photo MSAA.
 *
 * The owned-EGL path cannot allocate FBOs under the Robolectric GLES stub, so these tests assert
 * the shared sample policy, the device-sample clamp, and explicit CPU-fallback reporting. The
 * device gate (same sample count/edge quality as live, resolve cost, FBO completeness) remains a
 * release check.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R3_1StillPhotoMsaaUnitTest {

    private companion object {
        const val SCENE = "\$scene"
    }

    @Test
    fun stillMsaa_usesTheLiveSamplePolicy() {
        val effect = compile(msaaManifest(with3D = true, samples = 4, strategy = "always"))
        // Live and still share MsaaPolicy.resolveSamples with the effective tier's disableMsaa.
        assertEquals(4, MsaaPolicy.resolveSamples(effect, tierDisablesMsaa = false))
        assertEquals(1, MsaaPolicy.resolveSamples(effect, tierDisablesMsaa = true))

        val tierC = TierPolicy.resolveEffectiveTier(effect, PerformanceGovernor.Tier.C, 1024)
        assertEquals(1, MsaaPolicy.resolveSamples(effect, tierC.disableMsaa))

        val twoD = compile(msaaManifest(with3D = false, samples = 4, strategy = "whenRequired"))
        assertEquals("2D-only still must not request MSAA under whenRequired", 1, MsaaPolicy.resolveSamples(twoD))
    }

    @Test
    fun stillMsaaSamples_clampToDeviceMaxAndDisableBelowMinimum() {
        assertEquals(4, OffscreenRenderer.effectiveStillSamples(requested = 4, maxSamples = 8))
        assertEquals(2, OffscreenRenderer.effectiveStillSamples(requested = 4, maxSamples = 2))
        assertEquals(1, OffscreenRenderer.effectiveStillSamples(requested = 4, maxSamples = 1))
        assertEquals(1, OffscreenRenderer.effectiveStillSamples(requested = 4, maxSamples = 0))
        assertEquals(1, OffscreenRenderer.effectiveStillSamples(requested = 1, maxSamples = 8))
    }

    @Test
    fun cpuFallback_reportsMsaaDisabled() {
        val renderer = OffscreenRenderer()
        val base = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(90, 100, 110))
        }
        val face = trackingFaceState()
        val effect = compile(
            JSONObject(
                """
                {
                  "schema": "xfilter/3",
                  "id": "com.xelvic.test.category8.r3_1.cpu",
                  "name": "R3.1 CPU fallback",
                  "version": "1.0.0",
                  "nodes": []
                }
                """.trimIndent()
            )
        )
        effect.signalBus.evaluate(face, 0.5f)
        val evaluator = SceneEvaluator()
        evaluator.evaluate(effect, face, effect.propertySlots)

        val out = renderer.renderToPhoto(
            baseBitmap = base,
            effect = effect,
            faceState = face,
            evaluator = evaluator,
            forceCpuFallback = true
        )

        assertEquals(OffscreenRenderer.RenderBackend.CPU_FALLBACK, out.backendUsed)
        assertEquals("CPU fallback must report AA disabled", 1, out.msaaSamples)
        assertEquals(1, renderer.lastStillMsaaSamples)
        assertFalse(renderer.lastStillMsaaApplied)
        assertEquals(64, out.bitmap.width)
        assertEquals(64, out.bitmap.height)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun compile(manifest: JSONObject): CompiledEffect = Compiler.compile(manifest, File("."))

    private fun msaaManifest(
        with3D: Boolean,
        samples: Int,
        strategy: String = "whenRequired"
    ): JSONObject {
        val node = if (with3D) {
            """{ "id": "prop", "type": "model", "anchor": "eye_center",
                 "asset": "model_asset", "material": "mat" }"""
        } else {
            """{ "id": "sprite", "type": "sprite", "anchor": "eye_left",
                 "asset": "tex", "material": "mat" }"""
        }
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r3_1",
              "name": "R3.1 still MSAA",
              "version": "1.0.0",
              "assets": [
                { "id": "tex", "type": "image", "path": "tex.png" },
                { "id": "model_asset", "type": "model", "path": "model.glb" }
              ],
              "materials": {
                "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } }
              },
              "nodes": [ $node ],
              "renderGraph": {
                "layers": ["default"],
                "renderTargets": [
                  { "id": "$SCENE", "format": "rgba8", "resolutionScale": 1.0,
                    "depthBuffer": "forceOn", "antialiasing": "msaa",
                    "msaaSamples": $samples, "msaaStrategy": "$strategy" }
                ],
                "cameras": [ { "id": "main", "layers": ["default"], "target": "$SCENE" } ]
              },
              "tiers": [ { "id": "C", "disableMsaa": true } ]
            }
            """.trimIndent()
        )
    }

    private fun trackingFaceState(): FaceState {
        val landmarks = FloatArray(478 * 3) { 0.5f }
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[14] = -0.55f
        return FaceState.EMPTY.copy(
            timestampNs = 100_000_000L,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1.0f,
            isVisible = true,
            poseMatrix = pose,
            faceWidth = 0.16f,
            landmarks = landmarks,
            blendshapes = emptyMap(),
            imageWidth = 64,
            imageHeight = 64,
            isFrontCamera = true
        )
    }
}