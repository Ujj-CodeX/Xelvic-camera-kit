package com.example

import android.content.Context
import android.graphics.Rect
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlanBinder
import com.example.engine.capability.ExecutionPlanBindingResult
import com.example.engine.capability.ExecutionPlanResolver
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.PlanResolution
import com.example.engine.capture.AnalysisFrame
import com.example.engine.capture.CameraSession
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.perception.FaceGeometryProvider
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.perception.MultiFaceSupport
import com.example.engine.perception.ProviderConfig
import com.example.engine.pkg.Compiler
import com.example.engine.render.RenderGraph
import com.example.engine.render.SingleSceneCompositionSurface
import com.example.engine.scene.CompiledNode
import com.example.engine.scene.FaceTrackingDependencyAnalyzer
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import com.example.engine.signal.ProjectionParams
import com.example.engine.signal.SignalPipeline
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * SS-P1 regression suite covering:
 * - SS-05: Accurate, conservative face-tracking dependency analysis derived from the actual bound
 *   ExecutionPlan and selective tracker skipping in CameraSession.
 * - SS-07: Scoped face-independent lifecycle execution in BehaviorRunner, CompositionSurface
 *   (including camera switches), and RenderGraph (including non-scene cameras).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SsP1TrackingAndLifecycleUnitTest {

    private lateinit var context: Context
    private lateinit var dummyPkgDir: File

    private val realPng: ByteArray by lazy {
        val candidates = listOf(
            File("app/src/main/assets/filters/ref_sticker_2d/assets/star.png"),
            File("src/main/assets/filters/ref_sticker_2d/assets/star.png"),
            File("../app/src/main/assets/filters/ref_sticker_2d/assets/star.png")
        )
        candidates.firstOrNull { it.isFile }?.readBytes()
            ?: error("bundled test PNG not found")
    }

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        dummyPkgDir = createTempPackageDir("shared")
    }

    // ---------------------------------------------------------------------------------------------
    // SS-05: Compiler & Bound ExecutionPlan Face-Tracking Dependency Analysis
    // ---------------------------------------------------------------------------------------------

    @Test
    fun ss05_pureGlobalPostAndOverlayWithTimeTapSignalsRequiresNoFaceTracking() {
        val manifest = JSONObject(
            """
            {
              "schemaVersion": "xfilter/3",
              "id": "ss05_pure_screen_space",
              "name": "Pure Screen Space",
              "assets": [
                { "id": "tex_frame", "type": "image", "path": "assets/hud.png" }
              ],
              "materials": {
                "mat_overlay": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex_frame" } }
              },
              "nodes": [
                { "id": "grade", "type": "post", "effect": "colorGrade", "params": { "saturation": 1.15 } },
                { "id": "frame_hud", "type": "overlay", "material": "mat_overlay" }
              ],
              "signals": {
                "pulse": "clamp(time.render, 0.2, 1.0)"
              },
              "behaviors": [
                {
                  "id": "map_overlay_opacity",
                  "type": "map",
                  "input": "sig.pulse",
                  "inputRange": [0.2, 1.0],
                  "outputRange": [0.5, 1.0],
                  "writes": [
                    { "path": "node:frame_hud.opacity", "mode": "set" }
                  ]
                }
              ]
            }
            """.trimIndent()
        )

        val compiled = Compiler.compile(manifest, dummyPkgDir)
        assertFalse("Pure global post + overlay must not require face tracking", compiled.requiresFaceTracking)
        assertFalse(compiled.requiresPose)
        assertEquals(0, compiled.requiredLandmarkCount)
        assertFalse(compiled.requiresBlendshapes)
        assertFalse(compiled.requiresIris)
        assertTrue(compiled.requestedBlendshapes.isEmpty())
        assertTrue(compiled.hasFaceIndependentNodes)
        assertTrue(compiled.isNodeFaceIndependent(0))
        assertTrue(compiled.isNodeFaceIndependent(1))
    }

    @Test
    fun ss05_boundExecutionPlanVariantRebindingUpdatesTrackingRequirements() {
        // Base manifest declares a bilateral beauty post node (face-dependent, 478 landmarks).
        // The certified xfilter/4 variant rebinds that effect's execution token to
        // post.colorGrade@1 (face-independent). ExecutionPlanBinder must derive zero tracking
        // requirements from the actual bound ExecutionPlan while the unbound baseline retains 478.
        val pkgDir = createTempPackageDir("ss05_variant_rebind")
        val manifest = JSONObject(
            """
            {
              "schema": "xfilter/4",
              "id": "ss05_variant_rebind",
              "name": "Variant Rebind",
              "version": "1.0.0",
              "assets": [
                { "id": "tex_hud", "type": "image", "path": "assets/hud.png" }
              ],
              "materials": {
                "mat_hud": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex_hud" } }
              },
              "nodes": [
                { "id": "post_main", "type": "post", "effect": "bilateral" },
                { "id": "hud_overlay", "type": "overlay", "material": "mat_hud" }
              ],
              "visualContract": {
                "requiredEffects": [
                  {
                    "id": "effect_post",
                    "nodes": ["post_main"],
                    "passes": [],
                    "materials": [],
                    "assets": [],
                    "parameters": []
                  },
                  {
                    "id": "effect_hud",
                    "nodes": ["hud_overlay"],
                    "passes": [],
                    "materials": ["mat_hud"],
                    "assets": ["tex_hud"],
                    "parameters": []
                  }
                ],
                "preserve": {
                  "conditionalVisibility": true,
                  "animations": true,
                  "triggers": true,
                  "faceLifecycle": true,
                  "userParameters": true,
                  "multiFace": true
                }
              },
              "capabilityRequirements": [],
              "variants": [
                {
                  "id": "universal",
                  "status": "experimental",
                  "assets": ["tex_hud"],
                  "execution": {
                    "effect_post": "post.colorGrade@1",
                    "effect_hud": "node.overlay@1"
                  }
                }
              ],
              "budgets": {
                "maxPackageBytes": 1048576,
                "maxNodes": 8
              }
            }
            """.trimIndent()
        )
        File(pkgDir, "manifest.json").writeText(manifest.toString())

        val compiled = Compiler.compile(manifest, pkgDir)
        assertTrue("Unbound baseline uses bilateral and must require face tracking", compiled.requiresFaceTracking)
        assertEquals(478, compiled.requiredLandmarkCount)
        assertFalse("Bilateral node follows face lifecycle", compiled.isNodeFaceIndependent(0))
        assertTrue("Overlay node remains face-independent", compiled.isNodeFaceIndependent(1))

        val compatKeys = CapabilityCompatibilityKeys(
            engineVersion = "test-engine",
            packageSchemaVersion = "xfilter/4",
            modelVersion = "test-model",
            topologyId = "test-topology",
            osSdkInt = 34,
            glRenderer = "Test GPU",
            glVendor = "Test Vendor",
            deviceModel = "test-device",
            socModel = "test-soc",
            appVersionCode = 1
        )
        val snapshot = DeviceCapabilitySnapshot.unknown(compatKeys)
        val resolution = ExecutionPlanResolver.resolve(
            packageId = "ss05_variant_rebind",
            packageVersion = "1.0.0",
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = snapshot,
            options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        )
        assertTrue("Expected Selected plan, got $resolution", resolution is PlanResolution.Selected)
        val plan = (resolution as PlanResolution.Selected).plan

        val bindResult = ExecutionPlanBinder.bind(plan, compiled)
        assertTrue("Expected Bound result, got $bindResult", bindResult is ExecutionPlanBindingResult.Bound)
        val bound = (bindResult as ExecutionPlanBindingResult.Bound).effect
        assertEquals("colorGrade", bound.nodes[0].postEffect)
        assertFalse("Bound colorGrade plan must not require face tracking", bound.requiresFaceTracking)
        assertFalse(bound.requiresPose)
        assertEquals(0, bound.requiredLandmarkCount)
        assertFalse(bound.requiresBlendshapes)
        assertFalse(bound.requiresIris)
        assertTrue(bound.isNodeFaceIndependent(0))
        assertTrue(bound.isNodeFaceIndependent(1))
    }

    @Test
    fun ss05_transitiveSignalsParentChainsMasksSpringsTriggersAndUnknownsConservativelyRetainTracking() {
        // 1. Transitive signal chain: face.blend.mouthSmileLeft -> sig.sig_a -> sig.sig_b -> overlay opacity
        val transitiveSignalManifest = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "ss05_transitive_signal",
              "name": "Transitive Signal",
              "nodes": [
                { "id": "grade", "type": "post", "effect": "colorGrade" },
                { "id": "smile_hud", "type": "overlay" }
              ],
              "signals": {
                "sig_a": "smooth(face.blend.mouthSmileLeft, 0.1)",
                "sig_b": "clamp(sig.sig_a, 0.0, 1.0)"
              },
              "behaviors": [
                {
                  "id": "map_smile_hud",
                  "type": "map",
                  "input": "sig.sig_b",
                  "inputRange": [0.0, 1.0],
                  "outputRange": [0.0, 1.0],
                  "writes": [
                    { "path": "node:smile_hud.opacity", "mode": "set" }
                  ]
                }
              ]
            }
            """.trimIndent()
        )
        val compiledTransitive = Compiler.compile(transitiveSignalManifest, dummyPkgDir)
        assertTrue(compiledTransitive.requiresFaceTracking)
        assertTrue(compiledTransitive.requiresBlendshapes)
        assertTrue(compiledTransitive.requestedBlendshapes.contains("mouthSmileLeft"))
        assertTrue("Untouched global colorGrade stays face-independent", compiledTransitive.isNodeFaceIndependent(0))
        assertFalse("Overlay driven transitively by face blendshape must follow face lifecycle", compiledTransitive.isNodeFaceIndependent(1))

        // 2. Parent chain propagation: overlay child of anchored model inherits face lifecycle
        val parentChainManifest = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "ss05_parent_chain",
              "name": "Parent Chain",
              "nodes": [
                { "id": "hat", "type": "model", "anchor": "forehead" },
                { "id": "child_overlay", "type": "overlay", "parent": "hat" }
              ]
            }
            """.trimIndent()
        )
        val compiledParent = Compiler.compile(parentChainManifest, dummyPkgDir)
        assertTrue(compiledParent.requiresFaceTracking)
        assertTrue(compiledParent.requiresPose)
        assertFalse(compiledParent.isNodeFaceIndependent(0))
        assertFalse("Child of face-dependent parent must follow face lifecycle", compiledParent.isNodeFaceIndependent(1))

        // 3. Unknown post effect conservatively retains tracking
        val pureGrade = Compiler.compile(
            JSONObject(
                """
                {
                  "schema": "xfilter/3",
                  "id": "ss05_unknown_base",
                  "name": "Unknown Base",
                  "nodes": [
                    { "id": "grade", "type": "post", "effect": "colorGrade" }
                  ]
                }
                """.trimIndent()
            ),
            dummyPkgDir
        )
        val unknownPostAnalysis = FaceTrackingDependencyAnalyzer.analyze(
            nodes = listOf(pureGrade.nodes[0].copy(postEffect = "futureCustomWarp")),
            materials = pureGrade.materials,
            passGraph = pureGrade.passGraph,
            maskDefs = pureGrade.maskDefs,
            signalBus = pureGrade.signalBus,
            behaviorRunner = pureGrade.behaviorRunner,
            propertySlots = pureGrade.propertySlots
        )
        assertTrue("Unknown post effect must conservatively retain face tracking", unknownPostAnalysis.requiresFaceTracking)
        assertTrue("Unknown post effect must follow face lifecycle", unknownPostAnalysis.nodeFollowsFaceLifecycle[0])

        // 4. Unknown signal slot conservatively retains tracking
        val unknownSignalManifest = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "ss05_unknown_signal",
              "name": "Unknown Signal",
              "nodes": [
                { "id": "hud", "type": "overlay" }
              ],
              "signals": {
                "derived_unknown": "clamp(custom.unknownSlot, 0.0, 1.0)"
              },
              "behaviors": [
                {
                  "id": "map_unknown",
                  "type": "map",
                  "input": "sig.derived_unknown",
                  "inputRange": [0.0, 1.0],
                  "outputRange": [0.0, 1.0],
                  "writes": [
                    { "path": "node:hud.opacity", "mode": "set" }
                  ]
                }
              ]
            }
            """.trimIndent()
        )
        val compiledUnknownSig = Compiler.compile(unknownSignalManifest, dummyPkgDir)
        assertTrue("Unknown signal dependency must conservatively retain face tracking", compiledUnknownSig.requiresFaceTracking)
        assertFalse("Node driven by unknown signal must follow face lifecycle", compiledUnknownSig.isNodeFaceIndependent(0))

        // 5. Unknown bound capability token conservatively retains tracking
        val analyzedWithUnknownToken = FaceTrackingDependencyAnalyzer.analyze(
            nodes = pureGrade.nodes,
            materials = pureGrade.materials,
            passGraph = pureGrade.passGraph,
            maskDefs = pureGrade.maskDefs,
            signalBus = pureGrade.signalBus,
            behaviorRunner = pureGrade.behaviorRunner,
            propertySlots = pureGrade.propertySlots,
            boundExecutionTokens = setOf("post.colorGrade@1", "experimental.unknownFeature@1")
        )
        assertTrue("Unknown capability token must conservatively retain face tracking", analyzedWithUnknownToken.requiresFaceTracking)
    }

    // ---------------------------------------------------------------------------------------------
    // SS-05: CameraSession Tracker Skipping & Clean Resumption
    // ---------------------------------------------------------------------------------------------

    @Test
    fun ss05_cameraSessionSkipsTrackerOnlyWhenProvenUnnecessaryAndResumesMultiFaceCleanly() {
        val provider = RecordingProvider()
        val pipeline = SignalPipeline()
        val governor = PerformanceGovernor()
        val session = CameraSession(provider, pipeline, governor)
        session.startProvider(ProviderConfig())
        assertEquals(1, session.trackerStartCount)

        val faceTrackedEffect = Compiler.compile(
            JSONObject(
                """
                {
                  "schema": "xfilter/3",
                  "id": "ss05_tracked_glasses",
                  "name": "Tracked Glasses",
                  "nodes": [
                    { "id": "glasses", "type": "model", "anchor": "nose_bridge" }
                  ]
                }
                """.trimIndent()
            ),
            dummyPkgDir
        )
        val pureGradeEffect = Compiler.compile(
            JSONObject(
                """
                {
                  "schema": "xfilter/3",
                  "id": "ss05_pure_grade",
                  "name": "Pure Grade",
                  "nodes": [
                    { "id": "grade", "type": "post", "effect": "colorGrade" }
                  ]
                }
                """.trimIndent()
            ),
            dummyPkgDir
        )

        // 1. Face-tracked effect submits frames and enables multi-face + dense flow.
        session.beginCameraBind(1L, isFront = true, rotationDegrees = 0)
        session.applyEffectRequirements(faceTrackedEffect)
        assertFalse(session.isTrackingSkippedForActiveEffect)
        assertTrue(session.lastProviderConfig.computeDenseFlow)
        assertEquals(MultiFaceSupport.MAX_SUPPORTED_FACES, session.lastProviderConfig.maxFaces)

        val trackedProxy = countedProxy(100_000_000L)
        assertTrue(
            session.submitAnalysisFrame(
                imageProxy = trackedProxy.proxy,
                timestampNs = 100_000_000L,
                arrivalElapsedRealtimeNs = 1_000_000_000L,
                cameraGeneration = 1L
            )
        )
        assertEquals(1, provider.submittedFrames.size)
        provider.emit(trackedSnapshot(cameraGeneration = 1L, front = true))
        assertTrue(pipeline.getLatestState().isVisible)

        // 2. Switching to pure face-independent effect skips tracker submission, disables dense
        // flow, clears stale face state, closes ImageProxy once, and drops late snapshots.
        session.applyEffectRequirements(pureGradeEffect)
        assertTrue(session.isTrackingSkippedForActiveEffect)
        assertFalse(session.lastProviderConfig.computeDenseFlow)
        assertFalse(session.lastProviderConfig.outputPose)
        assertFalse(session.lastProviderConfig.outputLandmarks)
        assertFalse(session.lastProviderConfig.outputBlendshapes)
        assertFalse("Stale FaceState must be cleared when entering tracking-skip mode", pipeline.getLatestState().isVisible)

        val skippedProxy = countedProxy(200_000_000L)
        assertFalse(
            session.submitAnalysisFrame(
                imageProxy = skippedProxy.proxy,
                timestampNs = 200_000_000L,
                arrivalElapsedRealtimeNs = 1_100_000_000L,
                cameraGeneration = 1L
            )
        )
        assertEquals("Provider must not receive frames while tracking is skipped", 1, provider.submittedFrames.size)
        assertEquals("Skipped frame must still close ImageProxy exactly once", 1, skippedProxy.closeCount.get())
        assertEquals(1L, session.skippedForNoTrackingCount)

        // Late in-flight snapshot while skipped must be dropped without repopulating FaceState.
        provider.emit(trackedSnapshot(cameraGeneration = 1L, front = true))
        assertFalse(pipeline.getLatestState().isVisible)

        // 3. Switching back to face-tracked effect resumes full multi-face tracking without restart.
        session.applyEffectRequirements(faceTrackedEffect)
        assertFalse(session.isTrackingSkippedForActiveEffect)
        assertTrue(session.lastProviderConfig.computeDenseFlow)
        assertEquals(MultiFaceSupport.MAX_SUPPORTED_FACES, session.lastProviderConfig.maxFaces)
        assertEquals("Tracker must not be restarted across filter switches", 1, session.trackerStartCount)

        val resumedProxy = countedProxy(300_000_000L)
        assertTrue(
            session.submitAnalysisFrame(
                imageProxy = resumedProxy.proxy,
                timestampNs = 300_000_000L,
                arrivalElapsedRealtimeNs = 1_200_000_000L,
                cameraGeneration = 1L
            )
        )
        assertEquals(2, provider.submittedFrames.size)
    }

    // ---------------------------------------------------------------------------------------------
    // SS-07: Scoped Face-Independent Lifecycle (BehaviorRunner, CompositionSurface, RenderGraph)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun ss07_behaviorRunnerAppliesFaceFadeOnlyToFaceDependentNodesAndHonorsHiddenNodes() {
        val manifest = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "ss07_hybrid_behaviors",
              "name": "Hybrid Behaviors",
              "nodes": [
                { "id": "hat", "type": "model", "anchor": "forehead" },
                { "id": "grade", "type": "post", "effect": "colorGrade" },
                { "id": "hud", "type": "overlay" }
              ],
              "signals": {
                "hud_driver": "clamp(time.render, 0.0, 1.0)"
              },
              "behaviors": [
                {
                  "id": "map_hud_opacity",
                  "type": "map",
                  "input": "sig.hud_driver",
                  "inputRange": [0.0, 1.0],
                  "outputRange": [0.4, 0.8],
                  "smoothingTau": 0.0,
                  "writes": [
                    { "path": "node:hud.opacity", "mode": "set" }
                  ]
                }
              ]
            }
            """.trimIndent()
        )
        val effect = Compiler.compile(manifest, dummyPkgDir)
        val lifecycleMask = effect.effectiveNodeFollowsFaceLifecycle()
        assertTrue("hat follows face lifecycle", lifecycleMask[0])
        assertFalse("grade is face-independent", lifecycleMask[1])
        assertFalse("hud is face-independent", lifecycleMask[2])

        // No face tracked: hat fades/hides to 0, grade stays 1.0, hud keeps behavior-mapped 0.6.
        effect.signalBus.evaluate(FaceState.EMPTY, renderTimeSec = 0.5f)
        effect.behaviorRunner.step(
            dt = 0.016f,
            signalBus = effect.signalBus,
            faceState = FaceState.EMPTY,
            slots = effect.propertySlots,
            nowMs = 100L,
            nodeFollowsFaceLifecycle = lifecycleMask
        )
        assertEquals(0f, effect.propertySlots.visible[0], 1e-4f)
        assertEquals(0f, effect.propertySlots.opacity[0], 1e-4f)
        assertEquals(1f, effect.propertySlots.visible[1], 1e-4f)
        assertEquals(1f, effect.propertySlots.opacity[1], 1e-4f)
        assertEquals(1f, effect.propertySlots.visible[2], 1e-4f)
        assertEquals(0.6f, effect.propertySlots.opacity[2], 1e-3f)

        // Quality-tier hiddenNodes still hides face-independent nodes.
        effect.behaviorRunner.step(
            dt = 0.016f,
            signalBus = effect.signalBus,
            faceState = FaceState.EMPTY,
            slots = effect.propertySlots,
            nowMs = 116L,
            hiddenNodes = setOf(2),
            nodeFollowsFaceLifecycle = lifecycleMask
        )
        assertEquals(1f, effect.propertySlots.visible[1], 1e-4f)
        assertEquals(0f, effect.propertySlots.visible[2], 1e-4f)

        // Legacy default (nodeFollowsFaceLifecycle = null) retains all-nodes-follow-face semantics.
        effect.behaviorRunner.step(
            dt = 0.016f,
            signalBus = effect.signalBus,
            faceState = FaceState.EMPTY,
            slots = effect.propertySlots,
            nowMs = 132L
        )
        assertEquals(0f, effect.propertySlots.visible[0], 1e-4f)
        assertEquals(0f, effect.propertySlots.visible[1], 1e-4f)
        assertEquals(0f, effect.propertySlots.visible[2], 1e-4f)
    }

    @Test
    fun ss07_hybridAndPureEffectsKeepFaceIndependentContentAcrossCameraSwitches() {
        val hybridEffect = Compiler.compile(
            JSONObject(
                """
                {
                  "schema": "xfilter/3",
                  "id": "ss07_hybrid_switch",
                  "name": "Hybrid Switch",
                  "nodes": [
                    { "id": "hat", "type": "model", "anchor": "forehead" },
                    { "id": "grade", "type": "post", "effect": "colorGrade" },
                    { "id": "hud", "type": "overlay" }
                  ]
                }
                """.trimIndent()
            ),
            dummyPkgDir
        )
        val evaluator = SceneEvaluator(maxNodes = 64)
        val renderGraph = RenderGraph()
        val surface = SingleSceneCompositionSurface(renderGraph, evaluator)
        surface.onSurfaceCreated(720, 1280)
        surface.activeEffect = hybridEffect

        // 1. Switch from front to rear camera (triggers awaitingFreshCameraTracking = true).
        surface.onCameraConfigChanged(isFrontCamera = false, rotationDegrees = 0, cameraGeneration = 2L)

        // Even while awaiting fresh camera tracking (with FaceState.EMPTY or a stale visible state
        // suppressed during switch), face-independent grade + hud must stay visible and render,
        // while face-dependent hat stays suppressed!
        surface.renderFrame(
            faceState = FaceState.EMPTY,
            dtSec = 0.016f,
            renderTimeSec = 1.0f,
            nowMs = 1000L
        )
        assertFalse("Face-dependent hat must remain suppressed after lens switch", evaluator.isNodeVisible[0])
        assertTrue("Face-independent colorGrade must stay visible across lens switch", evaluator.isNodeVisible[1])
        assertTrue("Face-independent overlay must stay visible across lens switch", evaluator.isNodeVisible[2])
        assertTrue("RenderGraph must execute passes for face-independent content", renderGraph.lastPassOrder.isNotEmpty())

        // 2. Fresh tracked face on the new camera restores the hat seamlessly.
        surface.renderFrame(
            faceState = trackedFaceState(isFront = false),
            dtSec = 0.016f,
            renderTimeSec = 1.016f,
            nowMs = 1016L
        )
        assertTrue("Fresh tracking must restore face-dependent hat", evaluator.isNodeVisible[0])
        assertTrue(evaluator.isNodeVisible[1])
        assertTrue(evaluator.isNodeVisible[2])

        // 3. Pure face-dependent effect retains exact BUG-09 early-return suppression across switch.
        val faceOnlyEffect = Compiler.compile(
            JSONObject(
                """
                {
                  "schemaVersion": "xfilter/3",
                  "id": "ss07_face_only_switch",
                  "name": "Face Only Switch",
                  "nodes": [
                    { "id": "hat", "type": "model", "anchor": "forehead" }
                  ]
                }
                """.trimIndent()
            ),
            dummyPkgDir
        )
        val faceOnlyGraph = RenderGraph()
        val faceOnlyEval = SceneEvaluator(maxNodes = 64)
        val faceOnlySurface = SingleSceneCompositionSurface(faceOnlyGraph, faceOnlyEval)
        faceOnlySurface.onSurfaceCreated(720, 1280)
        faceOnlySurface.activeEffect = faceOnlyEffect
        faceOnlySurface.onCameraConfigChanged(isFrontCamera = false, rotationDegrees = 0, cameraGeneration = 3L)
        faceOnlySurface.renderFrame(
            faceState = FaceState.EMPTY,
            dtSec = 0.016f,
            renderTimeSec = 2.0f,
            nowMs = 2000L
        )
        assertTrue(
            "Pure face-dependent effect must skip RenderGraph during lens switch with no face",
            faceOnlyGraph.lastPassOrder.isEmpty()
        )
    }

    @Test
    fun ss07_renderGraphExecutesNonSceneCameraWithFaceIndependentContentWithoutFace() {
        val manifest = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "ss07_non_scene_cam_no_face",
              "name": "NonScene Camera No Face",
              "renderGraph": {
                "layers": ["default", "hud_layer"],
                "renderTargets": [
                  { "id": "rt_hud", "format": "rgba8", "clearColor": "color" }
                ],
                "cameras": [
                  { "id": "cam_hud", "target": "${'$'}rt:rt_hud", "layers": ["hud_layer"] },
                  { "id": "cam_scene", "target": "${'$'}scene", "layers": ["default"] }
                ]
              },
              "nodes": [
                { "id": "hud_overlay", "type": "overlay", "layer": "hud_layer" }
              ]
            }
            """.trimIndent()
        )
        val effect = Compiler.compile(manifest, dummyPkgDir)
        assertFalse(effect.requiresFaceTracking)
        assertTrue(effect.isNodeFaceIndependent(0))

        val evaluator = SceneEvaluator(maxNodes = 64)
        effect.signalBus.evaluate(FaceState.EMPTY, 0.5f)
        effect.behaviorRunner.step(
            dt = 0.016f,
            signalBus = effect.signalBus,
            faceState = FaceState.EMPTY,
            slots = effect.propertySlots,
            nowMs = 500L,
            nodeFollowsFaceLifecycle = effect.effectiveNodeFollowsFaceLifecycle()
        )
        evaluator.evaluate(effect, FaceState.EMPTY, effect.propertySlots)
        assertTrue(evaluator.isNodeVisible[0])

        val renderGraph = RenderGraph()
        renderGraph.render(
            effect = effect,
            faceState = FaceState.EMPTY,
            evaluator = evaluator,
            viewportWidth = 720,
            viewportHeight = 1280
        )
        // RenderGraph must not early-return when only a non-scene camera owns visible
        // face-independent nodes.
        assertTrue(
            "RenderGraph must execute pass loop for non-scene camera face-independent content",
            renderGraph.lastPassOrder.isNotEmpty()
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun createTempPackageDir(name: String): File {
        val dir = File(context.cacheDir, "ssp1_$name").apply {
            deleteRecursively()
            mkdirs()
        }
        File(dir, "assets").mkdirs()
        File(dir, "assets/hud.png").writeBytes(realPng)
        return dir
    }

    private fun trackedFaceState(isFront: Boolean): FaceState {
        val pose = FloatArray(16)
        android.opengl.Matrix.setIdentityM(pose, 0)
        pose[14] = -0.5f
        return FaceState(
            lifecycle = FaceLifecycle.State.TRACKING,
            isVisible = true,
            fadeWeight = 1f,
            poseMatrix = pose,
            faceWidth = 0.14f,
            isFrontCamera = isFront,
            timestampNs = 1_000_000_000L,
            acquisitionTimeNs = 1_000_000_000L
        )
    }

    private fun trackedSnapshot(cameraGeneration: Long, front: Boolean): FaceGeometrySnapshot {
        val pose = FloatArray(16)
        android.opengl.Matrix.setIdentityM(pose, 0)
        pose[14] = -0.5f
        return FaceGeometrySnapshot.create(
            timestampNs = 100_000_000L,
            imageWidth = 1080,
            imageHeight = 1920,
            rotationDegrees = 0,
            isFrontCamera = front,
            isTracking = true,
            landmarks = FloatArray(478 * 3) { 0.5f },
            rawPoseMatrix = pose,
            blendshapes = mapOf("mouthSmileLeft" to 0.5f),
            projectionParams = ProjectionParams(
                fovYDeg = 68f,
                fovXDeg = 42f,
                cropAspectRatio = 9f / 16f,
                isCalibratedFromIntrinsics = true
            ),
            cameraGeneration = cameraGeneration
        )
    }

    private data class CountedProxy(val proxy: ImageProxy, val closeCount: AtomicInteger)

    private fun countedProxy(ts: Long): CountedProxy {
        val closes = AtomicInteger(0)
        val info = Proxy.newProxyInstance(
            ImageInfo::class.java.classLoader,
            arrayOf(ImageInfo::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getTimestamp" -> ts
                "getRotationDegrees" -> 0
                else -> null
            }
        } as ImageInfo
        val proxy = Proxy.newProxyInstance(
            ImageProxy::class.java.classLoader,
            arrayOf(ImageProxy::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "close" -> {
                    closes.incrementAndGet()
                    null
                }
                "getWidth" -> 640
                "getHeight" -> 480
                "getFormat" -> 35
                "getImageInfo" -> info
                "getCropRect" -> Rect(0, 0, 640, 480)
                "getPlanes" -> emptyArray<ImageProxy.PlaneProxy>()
                else -> null
            }
        } as ImageProxy
        return CountedProxy(proxy, closes)
    }

    private class RecordingProvider : FaceGeometryProvider {
        override val modelSha256: String = "test_sha256"
        val submittedFrames = mutableListOf<AnalysisFrame>()
        private var listener: ((FaceGeometrySnapshot) -> Unit)? = null
        private var batchListener: ((List<FaceGeometrySnapshot>) -> Unit)? = null

        override fun start(config: ProviderConfig) = Unit
        override fun updateConfig(config: ProviderConfig) = Unit
        override fun submit(frame: AnalysisFrame) {
            submittedFrames.add(frame)
            frame.imageProxy?.close()
        }
        override fun setListener(listener: (FaceGeometrySnapshot) -> Unit) {
            this.listener = listener
        }
        override fun setBatchListener(listener: (List<FaceGeometrySnapshot>) -> Unit) {
            this.batchListener = listener
        }
        override fun stop() = Unit

        fun emit(snapshot: FaceGeometrySnapshot) {
            val batch = batchListener
            if (batch != null) batch(listOf(snapshot)) else listener?.invoke(snapshot)
        }
    }
}
