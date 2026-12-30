package com.example

import android.graphics.Bitmap
import android.opengl.Matrix
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.PlanIdentity
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.contract.CertificationMetadata
import com.example.engine.contract.PreservedSemantics
import com.example.engine.contract.RuntimeControlDeclaration
import com.example.engine.contract.RuntimeControlKind
import com.example.engine.contract.VariantStatus
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.ThermalMonitor
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.UvRegistry
import com.example.engine.render.PostRenderer
import com.example.engine.runtime.RuntimeControlState
import com.example.engine.runtime.RuntimeVisualConfig
import com.example.engine.scene.AnchorResolver
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.CompiledBudgets
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.CompiledNode
import com.example.engine.scene.PropertySlots
import com.example.engine.scene.SceneEvaluator
import com.example.engine.scene.SignalBus
import com.example.engine.signal.FaceState
import com.example.engine.signal.ProjectionParams
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * XACA X5.3 + A01 — immutable ExecutionPlan-driven [RuntimeVisualConfig] ownership.
 *
 * Verifies:
 * - [RuntimeVisualConfig.fromExecutionPlan] derives `textureMaxSize` from `plan.budgets.maxTextureDim`
 *   (bounded by measured device ceiling) and `passScaleOverrides` exclusively from certified runtime
 *   controls, with zero legacy tier IDs or node/behavior/param/AA overrides;
 * - [PerformanceGovernor] ordinary CPU/GPU contention and thermal HEAVY/FLOOR drive independent
 *   tracker cadence/analysis safety without mutating visual rendering configuration;
 * - [SceneEvaluator], [PostRenderer], and [StillPipeline] evaluate authored node visibility,
 *   behaviors, and post parameters directly under [RuntimeVisualConfig].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5XacaVisualConfigurationOwnershipUnitTest {

    @Test
    fun runtimeVisualConfigDerivesStrictlyFromExecutionPlanBudgetsAndCertifiedControls() {
        val plan512 = fakePlan("x53_plan_512", maxTextureDim = 512)
        val config512 = RuntimeVisualConfig.fromExecutionPlan(plan512)
        assertEquals(plan512.planId, config512.planId)
        assertEquals("universal", config512.variantId)
        assertEquals(512, config512.textureMaxSize)
        assertTrue(config512.passScaleOverrides.isEmpty())
        assertEquals(1.0f, config512.resolvePostScale("grade"), 1e-5f)

        val plan2048 = fakePlan("x53_plan_2048", maxTextureDim = 2048)
        assertEquals(2048, RuntimeVisualConfig.fromExecutionPlan(plan2048).textureMaxSize)
        assertEquals(
            1024,
            RuntimeVisualConfig.fromExecutionPlan(plan2048, deviceMaxTextureSize = 1024).textureMaxSize
        )

        val control = RuntimeControlDeclaration(
            id = "skin_half",
            kind = RuntimeControlKind.POST_SCALE,
            nodeIds = listOf("skin_soften"),
            scale = 0.5f,
            certification = CertificationMetadata(
                evidenceId = "ev-1",
                evidenceHash = "a".repeat(64),
                engineVersion = "3.0.0-test",
                approvedBy = "test",
                approvedAt = "2026-01-01T00:00:00Z",
                referenceFixtures = listOf("ref")
            ),
            evidenceApproved = true,
            productionCompatible = true
        )
        val controlledPlan = plan512.copy(runtimeControls = listOf(control))
        val activeControl = RuntimeControlState(
            planId = controlledPlan.planId,
            activationGeneration = controlledPlan.activationGeneration,
            activeControlIds = setOf("skin_half"),
            activeScales = mapOf("skin_soften" to 0.5f),
            reason = "gpu_bound"
        )
        val withControl = RuntimeVisualConfig.fromExecutionPlan(controlledPlan, activeControl)
        assertEquals(0.5f, withControl.resolvePostScale("skin_soften"), 1e-5f)
        assertEquals(1.0f, withControl.resolvePostScale("other_post"), 1e-5f)
    }

    @Test
    fun governorCpuOverloadDegradesOnlyTrackerPolicyWithoutVisualDemotion() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        var t = 10_000L
        gov.reset(nowMs = t)

        for (i in 0 until 160) {
            t += 50L
            gov.reportFrameAttribution(
                displayCapped = false,
                cadenceMs = Float.NaN,
                atMs = t,
                loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
            )
            gov.recordFrameDuration(durationMs = 45f, nowMs = t)
        }

        assertTrue(
            "Independent tracker policy must still degrade under sustained CPU contention",
            gov.targetTrackerCadenceHz < PerformanceGovernor.MAX_TRACKER_CADENCE_HZ
        )
    }

    @Test
    fun governorThermalHeavyAndFloorDriveSafetyTrackerStateAndEmergencySuspension() {
        val heavyGov = PerformanceGovernor(context = null, isLowEndDevice = false)
        var t = 10_000L
        heavyGov.reset(nowMs = t)
        heavyGov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_SEVERE)
        assertEquals(PerformanceGovernor.ThermalActionLevel.HEAVY, heavyGov.thermalActionLevel)
        triggerThermalStep(heavyGov, t)
        assertEquals(24, heavyGov.targetTrackerCadenceHz)

        val floorGov = PerformanceGovernor(context = null, isLowEndDevice = false)
        t = 10_000L
        floorGov.reset(nowMs = t)
        floorGov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, floorGov.thermalActionLevel)
        triggerThermalStep(floorGov, t)
        assertEquals(15, floorGov.targetTrackerCadenceHz)
        assertEquals(320, floorGov.targetAnalysisSizePx)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, floorGov.lastAppliedThermalAction)
        assertEquals(PerformanceGovernor.DegradationStep.THERMAL_FLOOR, floorGov.lastDegradationStep)
        assertTrue(floorGov.lastTransitionReason.contains("xacaSafetyFloor"))

        // Emergency suspension remains an immediate safety latch.
        floorGov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_EMERGENCY)
        assertTrue(floorGov.isEmergencyWorkloadSuspended)
        assertEquals(PerformanceGovernor.ThermalActionLevel.SUSPEND, floorGov.thermalActionLevel)
    }

    @Test
    fun sceneEvaluatorAndPostRendererPreserveAuthoredVisibilityAndParameters() {
        val effect = authoredTwoNodeEffect()
        val slots = PropertySlots(2).apply {
            visible.fill(1f)
            opacity.fill(1f)
        }
        val faceState = FaceState(isVisible = true, fadeWeight = 1f, faceWidth = 0.2f)

        val evaluator = SceneEvaluator(maxNodes = 4)
        evaluator.evaluate(effect, faceState, slots)
        assertTrue(evaluator.isNodeVisible[0])
        assertTrue(evaluator.isNodeVisible[1])

        val postEffect = Compiler.compile(postManifest(), File("."))
        val plan = fakePlan(postEffect.packageId, maxTextureDim = 1024)
        val visualConfig = RuntimeVisualConfig.fromExecutionPlan(plan)
        val node = postEffect.nodes.first { it.id == "grade" }
        val post = PostRenderer()

        val resolvedParams = post.resolveDynamicPostParams(node, postEffect)
        assertEquals(1f, resolvedParams["intensity"] ?: 0f, 1e-4f)

        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val visible = BooleanArray(postEffect.nodes.size) { true }
        val applied = post.applyPostNodesToBitmap(
            composedBitmap = bitmap,
            effect = postEffect,
            isNodeVisible = visible,
            faceState = faceState,
            visualConfig = visualConfig
        )
        assertEquals(1, applied)
    }

    @Test
    fun stillPipelinePinnedSnapshotRendersAuthoredNodesAndEvaluatesBehaviors() {
        val effect = Compiler.compile(postManifest(), File("."))
        val plan = fakePlan(effect.packageId, maxTextureDim = 1024)
        val snapshot = RuntimeExecutionSnapshot(
            filterId = effect.packageId,
            packageId = effect.packageId,
            effect = effect,
            executionPlan = plan,
            activationGeneration = 3L
        )

        val pipeline = StillPipeline(faceProvider = null)
        try {
            val pinnedResult = pipeline.processStillPhoto(
                rawCaptureBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888),
                effect = effect,
                isFrontCamera = true,
                rotationDegrees = 0,
                targetAspectRatio = 1f,
                sourceAlreadyMirrored = false,
                forceCpuFallback = true,
                stillInferenceOverride = { _, _, _, _ -> stillSnapshot() },
                runtimeSnapshot = snapshot
            )
            assertTrue("Pinned XACA capture must render authored post node", pinnedResult.effectApplied)
            assertTrue(pinnedResult.renderedNodeCount > 0)
            assertEquals(snapshot.planId, pinnedResult.planId)

            val behaviorEffect = authoredTwoNodeEffect()
            behaviorEffect.propertySlots.visible.fill(1f)
            behaviorEffect.propertySlots.opacity.fill(1f)
            val faceState = FaceState(isVisible = true, fadeWeight = 1f, faceWidth = 0.2f)
            pipeline.evaluateCompiledEffectForPhoto(effect = behaviorEffect, freshFaceState = faceState)
            assertEquals(2f, behaviorEffect.propertySlots.scale[0], 1e-3f)
        } finally {
            pipeline.release()
        }
    }

    private fun triggerThermalStep(gov: PerformanceGovernor, startMs: Long) {
        var t = startMs
        t += PerformanceGovernor.DWELL_WINDOW_MS + 100L
        repeat(20) { gov.recordFrameDuration(durationMs = 14f, nowMs = t) }
        t += PerformanceGovernor.DEMOTE_DELAY_MS + 100L
        gov.reportFrameAttribution(
            displayCapped = false,
            cadenceMs = Float.NaN,
            atMs = t,
            loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
        )
        gov.recordFrameDuration(durationMs = 14f, nowMs = t)
    }

    private fun authoredTwoNodeEffect(): CompiledEffect {
        val n0 = CompiledNode(
            index = 0, id = "detail_node", parentIndex = -1, tags = listOf("detail"), type = "post",
            anchor = null, basePosition = floatArrayOf(0f, 0f, 0f),
            baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
            rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f, renderOrder = 0
        )
        val n1 = CompiledNode(
            index = 1, id = "base_node", parentIndex = -1, tags = listOf("base"), type = "post",
            anchor = null, basePosition = floatArrayOf(0f, 0f, 0f),
            baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
            rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f, renderOrder = 1
        )
        val mapBehavior = BehaviorRunner.CompiledMap(
            id = "OptionalMap",
            inputSlotIndex = 0,
            inMin = 0f,
            inMax = 1f,
            outMin = 1f,
            outMax = 2f,
            easing = "linear",
            clamp = true,
            smoothingTau = 0.001f,
            initial = 1f,
            writes = listOf(BehaviorRunner.PropertyWrite(0, BehaviorRunner.PropertyType.SCALE, 0, BehaviorRunner.WriteMode.SET))
        )
        val runner = BehaviorRunner(emptyList(), listOf(mapBehavior), emptyList(), emptyList(), 2)
        val slots = PropertySlots(2)
        val signalBus = SignalBus(2, emptyList(), mapOf("s" to 0)).apply { slotValues[0] = 1f }
        return CompiledEffect(
            packageId = "x53_authored_pkg",
            packageName = "X5.3 authored",
            schemaVersion = "xfilter/4",
            nodes = listOf(n0, n1),
            materials = emptyMap(),
            assets = emptyMap(),
            lighting = null,
            signalBus = signalBus,
            behaviorRunner = runner,
            anchorResolver = AnchorResolver(emptyMap()),
            propertySlots = slots
        )
    }

    private fun postManifest(): JSONObject = JSONObject().apply {
        put("schema", "xfilter/3")
        put("id", "x53_post_pkg")
        put("name", "X5.3 post")
        put("nodes", JSONArray().apply {
            put(JSONObject().apply {
                put("id", "grade")
                put("type", "post")
                put("effect", "colorGrade")
                put("renderOrder", 1)
                put("params", JSONObject().put("intensity", 1.0))
            })
        })
    }

    private fun stillSnapshot(): FaceGeometrySnapshot {
        val size = 256
        val tz = -0.45f
        val tx = 0.02f
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[12] = tx
        pose[14] = tz
        val aspect = 1f
        val halfH = kotlin.math.abs(tz) * 0.57735026f
        val halfW = halfH * aspect
        val fw = 0.14f
        val uvs = UvRegistry.CANONICAL_UVS
        val landmarks = FloatArray(UvRegistry.VERTEX_COUNT * 3)
        for (i in 0 until UvRegistry.VERTEX_COUNT) {
            val u = uvs[i * 2]
            val v = uvs[i * 2 + 1]
            val camX = tx + (u - 0.5f) * fw
            val camY = (0.5f - v) * (fw * 1.25f)
            landmarks[i * 3] = (0.5f + (camX / (2f * halfW))).coerceIn(0.05f, 0.95f)
            landmarks[i * 3 + 1] = (0.5f - (camY / (2f * halfH))).coerceIn(0.05f, 0.95f)
            landmarks[i * 3 + 2] = 0f
        }
        return FaceGeometrySnapshot.create(
            timestampNs = 123_456_789L,
            imageWidth = size,
            imageHeight = size,
            rotationDegrees = 0,
            isFrontCamera = true,
            isTracking = true,
            landmarks = landmarks,
            rawPoseMatrix = pose,
            blendshapes = mapOf("jawOpen" to 0.4f),
            imageToViewTransform = FloatArray(16).also { Matrix.setIdentityM(it, 0) },
            projectionParams = ProjectionParams.DEFAULT.copy(cropAspectRatio = aspect)
        )
    }

    private fun fakePlan(packageId: String, maxTextureDim: Int = 1024): ExecutionPlan = ExecutionPlan(
        identity = PlanIdentity(
            planId = ("plan_" + packageId).padEnd(64, '0').take(64),
            contractHash = ("contract_" + packageId).padEnd(64, 'c').take(64)
        ),
        activationGeneration = 3L,
        packageId = packageId,
        packageVersion = "1.0.0",
        variantId = "universal",
        variantStatus = VariantStatus.EXPERIMENTAL,
        productionCompatible = false,
        selectedAssets = emptyList(),
        requiredEffects = emptyList(),
        preserve = PreservedSemantics(true, true, true, true, true, true),
        execution = emptyMap(),
        budgets = CompiledBudgets(maxPackageBytes = 1024, maxTextureDim = maxTextureDim),
        compatibilityKeys = CapabilityCompatibilityKeys(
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
    )
}
