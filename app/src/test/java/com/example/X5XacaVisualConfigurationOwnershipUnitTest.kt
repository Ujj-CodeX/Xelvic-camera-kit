package com.example

import android.graphics.Bitmap
import android.opengl.Matrix
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.PlanIdentity
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.contract.PreservedSemantics
import com.example.engine.contract.VariantStatus
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.ThermalMonitor
import com.example.engine.governor.TierPolicy
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.UvRegistry
import com.example.engine.render.PostRenderer
import com.example.engine.scene.AnchorResolver
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.CompiledBudgets
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.CompiledNode
import com.example.engine.scene.PropertySlots
import com.example.engine.scene.SceneEvaluator
import com.example.engine.scene.SignalBus
import com.example.engine.scene.TierOverride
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
 * XACA X5.3 — immutable ExecutionPlan-driven visual configuration ownership.
 *
 * Headless/Robolectric coverage:
 * - pinned XACA EffectiveTierConfig is authored, empty of legacy overrides, and immutable;
 * - pinned governor mode never mutates visual state or activeTier under ordinary overload or
 *   thermal HEAVY/FLOOR; safety still drives tracker cadence/analysis;
 * - SceneEvaluator / PostRenderer / StillPipeline / OffscreenRenderer consume the resolved config
 *   rather than mutable activeTier/tierOverrides;
 * - legacy xfilter/3 resolution remains available through the TierPolicy adapter.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5XacaVisualConfigurationOwnershipUnitTest {

    // ---------------------------------------------------------------------------------------------
    // TierPolicy pinned config + legacy adapter
    // ---------------------------------------------------------------------------------------------

    @Test
    fun xacaPinnedConfigIsImmutableAuthoredConfigurationWithNoLegacyOverrides() {
        val config = TierPolicy.xacaPinnedConfig()
        assertEquals("A", config.tierId)
        assertTrue(config.showNodes.isEmpty())
        assertTrue(config.hideNodes.isEmpty())
        assertTrue(config.disabledBehaviors.isEmpty())
        assertTrue(config.disabledPasses.isEmpty())
        assertTrue(config.passScaleOverrides.isEmpty())
        assertTrue(config.paramOverrides.isEmpty())
        assertTrue(config.deviceGatedPassScales.isEmpty())
        assertFalse(config.disableMsaa)
        assertFalse(config.disableTaa)
        assertFalse(config.disableOit)
        assertEquals(PerformanceGovernor.TEXTURE_MAX_HIGH, config.textureMaxSize)
        assertEquals("pinned configuration must be stable", config, TierPolicy.xacaPinnedConfig())

        assertTrue(config.isNodeVisible(0, baseVisible = true))
        assertFalse(config.isNodeVisible(0, baseVisible = false))
        assertEquals(null, config.postParamOverride("grade", "intensity"))
        assertEquals(null, config.materialOpacityOverride("mat"))

        val constrained = TierPolicy.EffectiveTierConfig(
            tierId = "C",
            showNodes = setOf(2),
            hideNodes = setOf(0),
            disabledBehaviors = setOf("b"),
            textureMaxSize = 256,
            paramOverrides = mapOf(
                "post:grade.intensity" to 0.25f,
                "mat:star.opacity" to 0.5f
            )
        )
        assertFalse(constrained.isNodeVisible(0, baseVisible = true))
        assertFalse(constrained.isNodeVisible(1, baseVisible = false))
        assertTrue(constrained.isNodeVisible(1, baseVisible = true))
        assertTrue(constrained.isNodeVisible(2, baseVisible = false))
        assertFalse(constrained.isBehaviorEnabled("b"))
        assertEquals(0.25f, constrained.postParamOverride("grade", "intensity") ?: 0f, 1e-5f)
        assertEquals(0.5f, constrained.materialOpacityOverride("star") ?: 0f, 1e-5f)
    }

    // ---------------------------------------------------------------------------------------------
    // Governor pinned mode: no visual demotion / no activeTier writes; legacy mode preserved
    // ---------------------------------------------------------------------------------------------

    @Test
    fun pinnedGovernorPlanNeverReadsLegacyOverridesAndNeverRewritesActiveTier() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        val effect = tieredVisibilityEffect(activeTier = "C")
        gov.reset(nowMs = 10_000L)
        gov.setXacaPinnedPlanMode(true)
        assertTrue(gov.isXacaPinnedPlanMode)

        val plan = gov.publishQualityPlan(effect)
        assertEquals(TierPolicy.xacaPinnedConfig(), plan.config)
        assertEquals("pinned mode must not rewrite the legacy activeTier selector", "C", effect.activeTier)
        assertEquals(TierPolicy.xacaPinnedConfig(), gov.qualityPlanFor(effect))
        assertTrue(effect.tierOverrides["C"]!!.hideNodes.contains(0))
    }

    @Test
    fun pinnedGovernorBlocksOrdinaryVisualDemotionWhileTrackerPolicyStillDegrades() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        val effect = tieredVisibilityEffect(activeTier = "C")
        var t = 10_000L
        gov.reset(nowMs = t)
        gov.setXacaPinnedPlanMode(true)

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
            "independent tracker policy must still be allowed to degrade under CPU/tracker contention",
            gov.targetTrackerCadenceHz < PerformanceGovernor.MAX_TRACKER_CADENCE_HZ
        )
        assertEquals(PerformanceGovernor.Tier.A, gov.currentTier)
        assertEquals(PerformanceGovernor.TEXTURE_MAX_HIGH, gov.maxTextureSize)
        assertEquals(16, gov.occluderLatSegments)
        assertEquals(24, gov.occluderLonSegments)
        assertFalse(gov.isPreviewQualityReduced)
        assertFalse(gov.governorDisableTaa)
        assertFalse(gov.governorDisableMsaa)
        assertFalse(gov.governorDisableOit)
        assertEquals(TierPolicy.xacaPinnedConfig(), gov.publishQualityPlan(effect).config)
        assertEquals("C", effect.activeTier)
    }

    @Test
    fun pinnedGovernorThermalHeavyAndFloorOnlyDriveSafetyTrackerState() {
        // HEAVY (SEVERE): tracker safety step only; no AA/OIT/tier/texture/occluder changes.
        val heavyGov = PerformanceGovernor(context = null, isLowEndDevice = false)
        var t = 10_000L
        heavyGov.reset(nowMs = t)
        heavyGov.setXacaPinnedPlanMode(true)
        val heavyEffect = tieredVisibilityEffect(activeTier = "C")
        heavyGov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_SEVERE)
        assertEquals(PerformanceGovernor.ThermalActionLevel.HEAVY, heavyGov.thermalActionLevel)
        triggerThermalStep(heavyGov, t)
        assertEquals(24, heavyGov.targetTrackerCadenceHz)
        assertVisualStateUntouched(heavyGov)

        // FLOOR (CRITICAL): tracker safety floor only; pinned visual config unchanged.
        val floorGov = PerformanceGovernor(context = null, isLowEndDevice = false)
        t = 10_000L
        floorGov.reset(nowMs = t)
        floorGov.setXacaPinnedPlanMode(true)
        val floorEffect = tieredVisibilityEffect(activeTier = "C")
        floorGov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, floorGov.thermalActionLevel)
        triggerThermalStep(floorGov, t)
        assertEquals(15, floorGov.targetTrackerCadenceHz)
        assertEquals(320, floorGov.targetAnalysisSizePx)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, floorGov.lastAppliedThermalAction)
        assertEquals(PerformanceGovernor.DegradationStep.THERMAL_FLOOR, floorGov.lastDegradationStep)
        assertTrue(floorGov.lastTransitionReason.contains("xacaSafetyFloor"))
        assertVisualStateUntouched(floorGov)
        assertEquals(TierPolicy.xacaPinnedConfig(), floorGov.publishQualityPlan(floorEffect).config)
        assertEquals("C", floorEffect.activeTier)

        // Emergency suspension remains a separate, immediate safety latch.
        floorGov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_EMERGENCY)
        assertTrue(floorGov.isEmergencyWorkloadSuspended)
        assertEquals(PerformanceGovernor.ThermalActionLevel.SUSPEND, floorGov.thermalActionLevel)
    }

    @Test
    fun disablingPinnedModeRestoresLegacyTierBehavior() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        var t = 10_000L
        gov.reset(nowMs = t)
        gov.setXacaPinnedPlanMode(true)
        gov.publishQualityPlan(tieredVisibilityEffect(activeTier = "A"))
        gov.setXacaPinnedPlanMode(false)
        assertFalse(gov.isXacaPinnedPlanMode)

        val effect = tieredVisibilityEffect(activeTier = "A")
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        triggerThermalStep(gov, t)

        assertEquals(PerformanceGovernor.Tier.C, gov.currentTier)
        assertEquals(256, gov.maxTextureSize)
        assertTrue(gov.governorDisableTaa)
        assertTrue(gov.governorDisableMsaa)
        assertTrue(gov.governorDisableOit)
        val plan = gov.publishQualityPlan(effect)
        assertEquals("C", plan.config.tierId)
        assertEquals("legacy resolver still writes activeTier", "C", effect.activeTier)
        assertTrue(plan.config.hideNodes.contains(0))
        assertFalse(plan.config.paramOverrides.isEmpty())
    }

    // ---------------------------------------------------------------------------------------------
    // SceneEvaluator / PostRenderer consume resolved config; legacy adapter fallback preserved
    // ---------------------------------------------------------------------------------------------

    @Test
    fun sceneEvaluatorUsesResolvedPinnedConfigInsteadOfActiveTierOverride() {
        val effect = tieredVisibilityEffect(activeTier = "C")
        val slots = PropertySlots(2).apply {
            visible.fill(1f)
            opacity.fill(1f)
        }
        val faceState = FaceState(isVisible = true, fadeWeight = 1f, faceWidth = 0.2f)

        val pinnedEvaluator = SceneEvaluator(maxNodes = 4)
        pinnedEvaluator.evaluate(effect, faceState, slots, TierPolicy.xacaPinnedConfig())
        assertTrue("pinned config must preserve authored node 0 despite tier C hideNodes",
            pinnedEvaluator.isNodeVisible[0])
        assertTrue("pinned config must preserve authored node 1",
            pinnedEvaluator.isNodeVisible[1])

        val legacyEvaluator = SceneEvaluator(maxNodes = 4)
        legacyEvaluator.evaluate(effect, faceState, slots)
        assertFalse("legacy adapter must still hide node 0 in tier C",
            legacyEvaluator.isNodeVisible[0])
        assertTrue("legacy adapter must still show node 1 in tier C",
            legacyEvaluator.isNodeVisible[1])
    }

    @Test
    fun postRendererConsumesResolvedConfigAndKeepsLegacyAdapterFallback() {
        val effect = Compiler.compile(postManifest(), File("."))
        effect.activeTier = "C"
        val node = effect.nodes.first { it.id == "grade" }
        val post = PostRenderer()

        val pinnedParams = post.resolveDynamicPostParams(node, effect, TierPolicy.xacaPinnedConfig())
        assertEquals("pinned config must not apply legacy tier C paramOverrides",
            1f, pinnedParams["intensity"] ?: 0f, 1e-4f)
        val legacyParams = post.resolveDynamicPostParams(node, effect)
        assertEquals("legacy fallback must still apply tier C paramOverrides",
            0.25f, legacyParams["intensity"] ?: 0f, 1e-4f)
        val explicitConfig = TierPolicy.xacaPinnedConfig().copy(
            paramOverrides = mapOf("post:grade.intensity" to 0.6f)
        )
        assertEquals(0.6f, post.resolveDynamicPostParams(node, effect, explicitConfig)["intensity"] ?: 0f, 1e-4f)

        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val visible = BooleanArray(effect.nodes.size) { true }
        val faceState = FaceState(isVisible = true, fadeWeight = 1f, faceWidth = 0.2f)
        val pinnedApplied = post.applyPostNodesToBitmap(
            composedBitmap = bitmap,
            effect = effect,
            isNodeVisible = visible,
            faceState = faceState,
            tierConfig = TierPolicy.xacaPinnedConfig()
        )
        assertEquals("pinned config must keep the authored post node visible", 1, pinnedApplied)
        val legacyApplied = post.applyPostNodesToBitmap(
            composedBitmap = bitmap,
            effect = effect,
            isNodeVisible = visible,
            faceState = faceState
        )
        assertEquals("legacy adapter must still honor tier C hideNodes", 0, legacyApplied)
    }

    // ---------------------------------------------------------------------------------------------
    // Still capture pinned snapshot consumes pinned config (pinned vs legacy)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun stillPipelinePinnedSnapshotIgnoresLegacyTierHidingWhileLegacyPathStillHonorsIt() {
        val effect = Compiler.compile(postManifest(), File("."))
        effect.activeTier = "C"
        val snapshot = RuntimeExecutionSnapshot(
            filterId = effect.packageId,
            packageId = effect.packageId,
            effect = effect,
            executionPlan = fakePlan(effect.packageId),
            activationGeneration = 3L
        )

        val pinnedPipeline = StillPipeline(faceProvider = null)
        val pinnedResult = pinnedPipeline.processStillPhoto(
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
        pinnedPipeline.release()
        assertTrue("pinned XACA capture must render the authored post node", pinnedResult.effectApplied)
        assertTrue(pinnedResult.renderedNodeCount > 0)
        assertEquals(snapshot.planId, pinnedResult.planId)
        assertEquals("C", effect.activeTier)

        val legacyPipeline = StillPipeline(faceProvider = null)
        val legacyResult = legacyPipeline.processStillPhoto(
            rawCaptureBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888),
            effect = effect,
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            sourceAlreadyMirrored = false,
            forceCpuFallback = true,
            stillInferenceOverride = { _, _, _, _ -> stillSnapshot() }
        )
        legacyPipeline.release()
        assertFalse("legacy tier C hides the post node", legacyResult.effectApplied)
        assertEquals(0, legacyResult.renderedNodeCount)
    }

    @Test
    fun photoEvaluationUsesResolvedConfigBehaviorsNotLegacyTierOverrides() {
        val effect = tieredVisibilityEffect(activeTier = "C")
        val slots = effect.propertySlots
        slots.visible.fill(1f)
        slots.opacity.fill(1f)
        val faceState = FaceState(isVisible = true, fadeWeight = 1f, faceWidth = 0.2f)
        val pipeline = StillPipeline(faceProvider = null)

        pipeline.evaluateCompiledEffectForPhoto(
            effect = effect,
            freshFaceState = faceState,
            tierConfig = TierPolicy.xacaPinnedConfig()
        )
        assertEquals("pinned config must not disable authored behavior OptionalMap",
            2f, effect.propertySlots.scale[0], 1e-3f)

        val legacy = tieredVisibilityEffect(activeTier = "C")
        legacy.propertySlots.visible.fill(1f)
        legacy.propertySlots.opacity.fill(1f)
        pipeline.evaluateCompiledEffectForPhoto(
            effect = legacy,
            freshFaceState = faceState
        )
        assertEquals("legacy tier C disables OptionalMap",
            1f, legacy.propertySlots.scale[0], 1e-3f)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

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

    private fun assertVisualStateUntouched(gov: PerformanceGovernor) {
        assertEquals(PerformanceGovernor.Tier.A, gov.currentTier)
        assertEquals(PerformanceGovernor.TEXTURE_MAX_HIGH, gov.maxTextureSize)
        assertEquals(16, gov.occluderLatSegments)
        assertEquals(24, gov.occluderLonSegments)
        assertFalse(gov.isPreviewQualityReduced)
        assertFalse(gov.governorDisableTaa)
        assertFalse(gov.governorDisableMsaa)
        assertFalse(gov.governorDisableOit)
    }

    private fun tieredVisibilityEffect(activeTier: String): CompiledEffect {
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
        val tierOverrides = mapOf(
            "A" to TierOverride("A", emptySet(), emptySet(), emptySet(), textureMaxSize = 1024),
            "B" to TierOverride("B", emptySet(), emptySet(), emptySet(), textureMaxSize = 512),
            "C" to TierOverride(
                "C",
                showNodes = emptySet(),
                hideNodes = setOf(0),
                disabledBehaviors = setOf("OptionalMap"),
                textureMaxSize = 256,
                paramOverrides = mapOf("post:detail_node.intensity" to 0.25f)
            )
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
            packageId = "x53_tiered_pkg",
            packageName = "X5.3 tiered",
            schemaVersion = "xfilter/3",
            nodes = listOf(n0, n1),
            materials = emptyMap(),
            assets = emptyMap(),
            lighting = null,
            signalBus = signalBus,
            behaviorRunner = runner,
            anchorResolver = AnchorResolver(emptyMap()),
            propertySlots = slots,
            activeTier = activeTier,
            tierOverrides = tierOverrides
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
            })
        })
        put("tiers", JSONObject().apply {
            put("C", JSONObject().apply {
                put("hide", JSONArray().put("grade"))
                put("paramOverrides", JSONObject().put("post:grade.intensity", 0.25))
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

    private fun fakePlan(packageId: String): ExecutionPlan = ExecutionPlan(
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
        requiredEffects = listOf("effect_main"),
        preserve = PreservedSemantics(true, true, true, true, true, true),
        execution = mapOf("effect_main" to "impl"),
        budgets = CompiledBudgets(maxPackageBytes = 1024),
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
