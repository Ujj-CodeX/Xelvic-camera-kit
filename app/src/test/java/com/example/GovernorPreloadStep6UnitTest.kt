package com.example

import android.content.ComponentCallbacks2
import com.example.engine.capture.AnalysisFrame
import com.example.engine.capture.CameraSession
import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.PlanIdentity
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.contract.CertificationMetadata
import com.example.engine.contract.PreservedSemantics
import com.example.engine.contract.RuntimeControlDeclaration
import com.example.engine.contract.RuntimeControlKind
import com.example.engine.contract.VariantStatus
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.ThermalMonitor
import com.example.engine.perception.FaceGeometryProvider
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.perception.ProviderConfig
import com.example.engine.pkg.PackagePreloader
import com.example.engine.photo.StillPipeline
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.TextureCache
import com.example.engine.scene.*
import com.example.engine.signal.FaceState
import com.example.engine.signal.SignalPipeline
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Step 6 Unit Tests — PerformanceGovernor, ThermalMonitor, PackagePreloader & TextureCache.
 *
 * XACA A01 migration: the legacy Tier A/B/C plane and `TierPolicy` are permanently retired.
 * Governor tests now cover the independent tracker safety policy, thermal/memory safety, warm-up
 * and evidence-driven plan-owned [com.example.engine.runtime.RuntimeVisualConfig].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GovernorPreloadStep6UnitTest {

    @Test
    fun testStartingTrackerSizingByDeviceClass() {
        val highEndGov = PerformanceGovernor(context = null, isLowEndDevice = false)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, highEndGov.capability.startingAnalysisSizePx)
        assertEquals(30, highEndGov.targetTrackerCadenceHz)
        assertEquals(320, highEndGov.targetAnalysisSizePx)

        val lowEndGov = PerformanceGovernor(context = null, isLowEndDevice = true)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, lowEndGov.capability.startingAnalysisSizePx)
        assertEquals(30, lowEndGov.targetTrackerCadenceHz)
        assertEquals("Default minAnalysisLongEdgePx floor is 320 on startup", 320, lowEndGov.targetAnalysisSizePx)

        val customLowFloorGov = PerformanceGovernor(
            context = null,
            isLowEndDevice = true,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        assertEquals(224, customLowFloorGov.targetAnalysisSizePx)
        assertLegacyTierPlaneRetired()
    }

    @Test
    fun testGovernorThresholdsHysteresisAndDwellWindow() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        gov.reset(nowMs = 10_000L)

        // 1. Inside 3-second dwell window (10_000 .. 12_999 ms): no changes allowed even under high load (> 40ms)
        for (i in 0 until 30) {
            gov.recordFrameDuration(durationMs = 45.0f, nowMs = 11_000L + i * 50L)
        }
        assertEquals("No changes allowed inside 3s dwell window", 30, gov.targetTrackerCadenceHz)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, gov.targetAnalysisSizePx)

        // 2. Outside 3s dwell window (at 13_500 ms): start high load (> 40ms p95)
        gov.recordFrameDuration(durationMs = 42.0f, nowMs = 13_500L)
        // Before 1.5s (1500ms) demotion hysteresis expires: still at 30 Hz
        gov.recordFrameDuration(durationMs = 42.0f, nowMs = 14_500L)
        assertEquals("Must not degrade before 1.5s sustained high p95", 30, gov.targetTrackerCadenceHz)

        // At 15_050 ms (>= 1500ms of >40ms p95): first degradation step triggers!
        // WS-2: measured CPU contention selects the tracker-cadence step.
        gov.reportFrameAttribution(
            displayCapped = false,
            cadenceMs = Float.NaN,
            atMs = 15_050L,
            loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
        )
        gov.recordFrameDuration(durationMs = 42.0f, nowMs = 15_050L)
        assertEquals("First degradation must reduce tracker cadence from 30Hz to 24Hz", 24, gov.targetTrackerCadenceHz)

        // 3. Anti-flip-flop: Immediately dropping frame time to 12ms inside the new 3s dwell window
        // (15_050 .. 18_049 ms) must NOT promote back
        for (i in 0 until 60) {
            gov.recordFrameDuration(durationMs = 12.0f, nowMs = 15_500L + i * 40L)
        }
        assertEquals("Must not promote inside 3s dwell window", 24, gov.targetTrackerCadenceHz)

        // 4. Outside dwell window (18_500 ms), require 3 seconds (3_000 ms) of sustained headroom (<= 34ms) to promote
        gov.recordFrameDuration(durationMs = 12.0f, nowMs = 18_500L) // starts headroom timer
        gov.recordFrameDuration(durationMs = 12.0f, nowMs = 20_500L) // only 2.0s of headroom -> not yet promoted
        assertEquals(24, gov.targetTrackerCadenceHz)

        gov.recordFrameDuration(durationMs = 12.0f, nowMs = 21_600L) // > 3s of headroom -> promotes back to 30Hz!
        assertEquals("Must promote back to 30Hz after 3s of sustained headroom", 30, gov.targetTrackerCadenceHz)
    }

    @Test
    fun testTrackerStepPriorityOrderAnd15HzAnalysisFloor() {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = false,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        var t = 10_000L
        gov.reset(nowMs = t)

        fun sustainOverloadAndTriggerStep() {
            // Advance past the dwell window
            t += PerformanceGovernor.DWELL_WINDOW_MS + 100L
            for (i in 0 until 20) {
                gov.recordFrameDuration(durationMs = 45.0f, nowMs = t)
            }
            // Advance past 1.5-second demotion hysteresis
            t += PerformanceGovernor.DEMOTE_DELAY_MS + 100L
            // WS-2: tracker steps require demonstrated CPU/tracker contention.
            gov.reportFrameAttribution(
                displayCapped = false,
                cadenceMs = Float.NaN,
                atMs = t,
                loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
            )
            gov.recordFrameDuration(durationMs = 45.0f, nowMs = t)
        }

        // Priority 1a: Tracker cadence 30 -> 24 -> 20 -> 15 Hz (never below 15 Hz!)
        sustainOverloadAndTriggerStep()
        assertEquals(24, gov.targetTrackerCadenceHz)
        assertEquals(PerformanceGovernor.DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE, gov.lastDegradationStep)

        sustainOverloadAndTriggerStep()
        assertEquals(20, gov.targetTrackerCadenceHz)

        sustainOverloadAndTriggerStep()
        assertEquals(15, gov.targetTrackerCadenceHz)

        // Priority 1b: Analysis size 320 -> 256 -> 224 (cadence stays at 15 Hz floor!)
        sustainOverloadAndTriggerStep()
        assertEquals("Tracker cadence must never drop below 15 Hz", 15, gov.targetTrackerCadenceHz)
        assertEquals(256, gov.targetAnalysisSizePx)

        sustainOverloadAndTriggerStep()
        assertEquals(15, gov.targetTrackerCadenceHz)
        assertEquals(224, gov.targetAnalysisSizePx)

        // A01: no further degradation exists — repeated overload keeps the tracker at its floor
        // and never touches authored visuals or legacy tier/AA/OIT/preview state.
        repeat(6) { sustainOverloadAndTriggerStep() }
        assertEquals(15, gov.targetTrackerCadenceHz)
        assertEquals(224, gov.targetAnalysisSizePx)
        assertEquals(
            PerformanceGovernor.DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE,
            gov.lastDegradationStep
        )
        assertLegacyTierPlaneRetired()
    }

    @Test
    fun testThermalAndMemoryPressureIntegration() {
        val monitor = ThermalMonitor(context = null)
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false, thermalMonitor = monitor)
        var memoryTrimmed = false
        gov.onMemoryTrimRequested = { memoryTrimmed = true }

        var t = 10_000L
        gov.reset(nowMs = t)

        // Fast frame time (14ms), but thermal status becomes MODERATE
        monitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_MODERATE)
        assertTrue(monitor.isThermalElevated())
        assertEquals(ThermalMonitor.THERMAL_STATUS_MODERATE, gov.thermalStatus)

        t += PerformanceGovernor.DWELL_WINDOW_MS + 100L
        gov.recordFrameDuration(durationMs = 14.0f, nowMs = t)
        t += PerformanceGovernor.DEMOTE_DELAY_MS + 100L
        // WS-2: the graded thermal ladder takes the tracker step only on demonstrated CPU contention.
        gov.reportFrameAttribution(
            displayCapped = false,
            cadenceMs = Float.NaN,
            atMs = t,
            loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
        )
        gov.recordFrameDuration(durationMs = 14.0f, nowMs = t)

        assertEquals("Elevated thermal status must trigger governor degradation", 24, gov.targetTrackerCadenceHz)

        // Memory pressure trim callback must notify governor and trigger TextureCache trim
        monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, lowMemory = true)
        assertTrue(gov.isMemoryPressured)
        assertTrue("Memory pressure must trigger cache trim callback", memoryTrimmed)
    }

    @Test
    fun testLegacyTierOverridesAreRetiredAndExplicitDisabledBehaviorsStillWork() {
        val n0 = CompiledNode(
            index = 0, id = "lod_a_node", parentIndex = -1, tags = listOf("lod_a"), type = "model",
            anchor = "head_center", basePosition = floatArrayOf(0f, 0f, 0f),
            baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
            rotationFollow = "full", materialId = null, baseVisible = false, baseOpacity = 1f, renderOrder = 0
        )
        val n1 = CompiledNode(
            index = 1, id = "lod_c_node", parentIndex = -1, tags = listOf("lod_c"), type = "model",
            anchor = "head_center", basePosition = floatArrayOf(0f, 0f, 0f),
            baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
            rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f, renderOrder = 1
        )

        // 1. A01: CompiledEffect carries no legacy tier/minTier fields and no TierPolicy exists.
        val effectFields = CompiledEffect::class.java.declaredFields.map { it.name }.toSet()
        for (legacy in listOf("minTier", "tierOverrides", "activeTier")) {
            assertFalse("CompiledEffect must not retain legacy field '$legacy'", legacy in effectFields)
        }
        assertTrue(
            "TierPolicy must be removed from the production classpath",
            runCatching { Class.forName("com.example.engine.governor.TierPolicy") }.isFailure
        )
        assertTrue(
            "TierOverride must be removed from the production classpath",
            runCatching { Class.forName("com.example.engine.scene.TierOverride") }.isFailure
        )

        val mapBehavior = BehaviorRunner.CompiledMap(
            id = "OptionalMap", inputSlotIndex = 0, inMin = 0f, inMax = 1f, outMin = 1f, outMax = 2f,
            easing = "linear", clamp = true, smoothingTau = 0.001f, initial = 1f,
            writes = listOf(BehaviorRunner.PropertyWrite(1, BehaviorRunner.PropertyType.SCALE, 0, BehaviorRunner.WriteMode.SET))
        )
        val runner = BehaviorRunner(emptyList(), listOf(mapBehavior), emptyList(), emptyList(), 2)
        val slots = PropertySlots(2)
        val sigBus = SignalBus(2, emptyList(), mapOf("s" to 0)).apply { slotValues[0] = 1f }
        val effect = CompiledEffect(
            packageId = "no_tier_pkg", packageName = "NoTier", schemaVersion = "xfilter/3",
            nodes = listOf(n0, n1), materials = emptyMap(), assets = emptyMap(), lighting = null,
            signalBus = sigBus, behaviorRunner = runner, anchorResolver = AnchorResolver(emptyMap()),
            propertySlots = slots
        )

        // 2. Low-level explicit disabledBehaviors/hiddenNodes options still behave correctly.
        val faceState = FaceState(isVisible = true, fadeWeight = 1.0f, faceWidth = 0.2f)
        runner.step(
            dt = 0.016f,
            signalBus = sigBus,
            faceState = faceState,
            slots = slots,
            disabledBehaviors = setOf("OptionalMap"),
            hiddenNodes = setOf(0)
        )
        // OptionalMap disabled -> node 1 scale[0] stays at rest 1.0 instead of 2.0
        assertEquals(1.0f, slots.scale[1 * 3], 0.001f)
        // Node 0 hidden -> visible slot is 0
        assertEquals(0.0f, slots.visible[0], 0.001f)

        // 3. SceneEvaluator honors authored per-node visibility.
        val evaluator = SceneEvaluator(maxNodes = 4)
        evaluator.evaluate(effect, faceState, slots)
        assertFalse("Authored hidden node 0 must be invisible", evaluator.isNodeVisible[0])
        assertTrue("Authored visible node 1 must be visible", evaluator.isNodeVisible[1])
    }

    @Test
    fun testTextureCacheLruBoundsTextureMaxSizeGlThreadOwnershipAndSafeEviction() {
        val owner = GlResourceOwner()
        val mainGlThreadId = Thread.currentThread().id
        owner.bindGlThread(mainGlThreadId)

        // Create bounded LRU with maxEntries = 3
        val cache = TextureCache(resourceOwner = owner, maxEntries = 3, maxTotalBytes = 10L * 1024L * 1024L)

        // 1. Verify tier-specific textureMaxSize downscaling dimensions
        val (w512, h512) = TextureCache.computeBoundedDimensions(2048, 1024, maxSize = 512)
        assertTrue("Width ($w512) must respect tier maxSize 512", w512 <= 512)
        assertTrue("Height ($h512) must respect tier maxSize 512", h512 <= 512)

        val (w256, h256) = TextureCache.computeBoundedDimensions(2048, 2048, maxSize = 256)
        assertEquals(256, w256)
        assertEquals(256, h256)

        // 2. Stage 4 textures on background worker and spread uploads across frames (1 per frame)
        cache.stageDecodedDimensions("tex_1.png", 1024, 1024, maxSize = 512)
        cache.stageDecodedDimensions("tex_2.png", 1024, 1024, maxSize = 512)
        cache.stageDecodedDimensions("tex_3.png", 1024, 1024, maxSize = 512)
        cache.stageDecodedDimensions("tex_4.png", 1024, 1024, maxSize = 512)
        assertEquals(4, cache.pendingUploadCount())

        // Frame 1: upload 1 texture
        assertEquals(1, cache.stepFrameUploads(maxUploadsPerFrame = 1))
        assertEquals(1, cache.size())
        assertEquals(3, cache.pendingUploadCount())

        // Frame 2 & 3: upload 2 more textures -> cache reaches maxEntries = 3
        assertEquals(1, cache.stepFrameUploads(maxUploadsPerFrame = 1))
        assertEquals(1, cache.stepFrameUploads(maxUploadsPerFrame = 1))
        assertEquals(3, cache.size())
        assertEquals(0, cache.evictionCount)

        // Access tex_1 so tex_2 becomes least-recently-used
        assertNotNull(cache.getEntry("tex_1.png", 512))

        // Frame 4: upload 4th texture -> evicts LRU entry (tex_2) and queues GL deletion!
        assertEquals(1, cache.stepFrameUploads(maxUploadsPerFrame = 1))
        assertEquals("Cache size must stay bounded at maxEntries=3", 3, cache.size())
        assertEquals(1, cache.evictionCount)
        assertNull("LRU entry tex_2 must be evicted", cache.getEntry("tex_2.png", 512))
        assertNotNull("Recently accessed tex_1 must remain in cache", cache.getEntry("tex_1.png", 512))
        assertEquals("Evicted texture must be queued in GlResourceOwner for deferred deletion", 1, owner.getPendingTextureDeletionCount())

        // Drain pending deletions on the GL thread
        val drained = owner.drainPendingDeletions()
        assertEquals(1, drained)
        assertEquals(0, owner.getPendingTextureDeletionCount())

        // 3. Verify GL-thread ownership check rejects uploads/drains from a non-GL thread
        var wrongThreadRejected = false
        val worker = Thread {
            try {
                cache.stepFrameUploads(1)
            } catch (e: IllegalStateException) {
                wrongThreadRejected = true
            }
        }
        worker.start()
        worker.join()
        assertTrue("GL uploads from a non-GL thread must be rejected", wrongThreadRejected)

        // 4. Verify static topology and UV buffer reuse across packages
        val uv1 = cache.sharedCanonicalUvs
        val uv2 = cache.sharedCanonicalUvs
        val tri1 = cache.sharedCanonicalTriangles
        val tri2 = cache.sharedCanonicalTriangles
        assertTrue("Canonical UV buffer must not be empty", uv1.isNotEmpty())
        assertTrue("Canonical triangle index buffer must not be empty", tri1.isNotEmpty())
        assertSame("Static UV buffers must be reused across packages without reallocation", uv1, uv2)
        assertSame("Static topology triangle buffers must be reused across packages without reallocation", tri1, tri2)
    }

    @Test
    fun testPreloadSequencingDistributedUploadsRollbackAndSwitchWithoutRestart() {
        val preloader = PackagePreloader()
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 16)

        // Resolve bundled reference filter directories
        val firstFilterDir = listOf(
            File("app/src/main/assets/filters/sunflower_forehead"),
            File("src/main/assets/filters/sunflower_forehead")
        ).firstOrNull { it.exists() }
        val secondFilterDir = listOf(
            File("app/src/main/assets/filters/ref_sticker_2d"),
            File("src/main/assets/filters/ref_sticker_2d")
        ).firstOrNull { it.exists() }

        assertNotNull("Reference filter directory must exist", firstFilterDir)
        assertNotNull("Second reference filter directory must exist", secondFilterDir)

        // 1. Preload first package: Validate -> Compile -> Decode
        val preloadRes1 = preloader.preloadSync("pkg_one", firstFilterDir!!, cache, tierMaxTextureSize = 512)
        assertTrue(preloadRes1 is PackagePreloader.PreloadResult.Success)
        val compiled1 = (preloadRes1 as PackagePreloader.PreloadResult.Success).effect
        val stages1 = preloader.getCompletedStages("pkg_one")
        assertTrue(stages1.contains(PackagePreloader.Stage.VALIDATED))
        assertTrue(stages1.contains(PackagePreloader.Stage.COMPILED))
        assertTrue(stages1.contains(PackagePreloader.Stage.DECODED))

        // Step GL preload uploads on the GL thread to complete GPU_RESOURCES_BUILT and SHADERS_WARMED
        while (preloader.getPendingGpuUploadCount() > 0 || cache.pendingUploadCount() > 0 || !preloader.shadersWarmed) {
            preloader.stepGlUploads(renderGraph = null, textureCache = cache, maxUploadsPerFrame = 1)
        }
        val finalStages1 = preloader.getCompletedStages("pkg_one")
        assertTrue(finalStages1.contains(PackagePreloader.Stage.GPU_RESOURCES_BUILT))
        assertTrue(finalStages1.contains(PackagePreloader.Stage.SHADERS_WARMED))

        val preloadRes2 = preloader.preloadSync("pkg_two", secondFilterDir!!, cache, tierMaxTextureSize = 512)
        assertTrue(preloadRes2 is PackagePreloader.PreloadResult.Success)
        val compiled2 = (preloadRes2 as PackagePreloader.PreloadResult.Success).effect

        // 2. Verify applying effect requirements never restarts camera or tracker; only tracker output flags change
        val configUpdates = AtomicInteger(0)
        var lastConfig = ProviderConfig()
        val mockProvider = object : FaceGeometryProvider {
            override val modelSha256: String = "mock_sha"
            override fun start(config: ProviderConfig) { lastConfig = config }
            override fun stop() {}
            override fun submit(frame: AnalysisFrame) { frame.imageProxy?.close() }
            override fun setListener(listener: (FaceGeometrySnapshot) -> Unit) {}
            override fun updateConfig(config: ProviderConfig) {
                lastConfig = config
                configUpdates.incrementAndGet()
            }
        }
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        val session = CameraSession(mockProvider, SignalPipeline(), gov)
        session.recordCameraBound()
        session.startProvider()
        assertEquals(1, session.cameraStartCount)
        assertEquals(1, session.trackerStartCount)

        session.applyEffectRequirements(compiled1)
        session.applyEffectRequirements(compiled2)

        // Camera and tracker start counts must still be 1 (zero restarts!)
        assertEquals("Camera must NOT restart on filter switch", 1, session.cameraStartCount)
        assertEquals("Tracker must NOT restart on filter switch", 1, session.trackerStartCount)
        assertTrue("Provider output config must be updated dynamically", configUpdates.get() >= 2)

        // 3. Failure path: preloading an invalid/missing package fails with an explicit reason and
        // leaves the previously preloaded effect intact.
        val missingDir = File("non_existent_filter_dir_xyz")
        val failedPreload = preloader.preloadSync("bad_pkg", missingDir, cache)
        assertTrue("Missing package must fail preload", failedPreload is PackagePreloader.PreloadResult.Failure)
        assertTrue(
            "Explicit failure reason must be exposed",
            (failedPreload as PackagePreloader.PreloadResult.Failure).reason.isNotBlank()
        )
        assertSame(
            "Previous preloaded effect must be preserved on failure",
            compiled2,
            preloader.getPreloaded("pkg_two")
        )
    }

    @Test
    fun testPrefetchHonoursPlanTextureCap() {
        val preloader = PackagePreloader()
        val owner = GlResourceOwner().apply { bindGlThread(Thread.currentThread().id) }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 16)

        val stickerDir = listOf(
            File("app/src/main/assets/filters/ref_sticker_2d"),
            File("src/main/assets/filters/ref_sticker_2d")
        ).firstOrNull { it.exists() }
        assertNotNull("Reference sticker directory must exist", stickerDir)

        val res = preloader.preloadSync("cap_neighbor", stickerDir!!, cache, tierMaxTextureSize = 256)
        assertTrue(res is PackagePreloader.PreloadResult.Success)
        val neighbor = (res as PackagePreloader.PreloadResult.Success).effect

        var guard = 0
        while ((preloader.getPendingGpuUploadCount() > 0 || cache.pendingUploadCount() > 0) && guard++ < 10_000) {
            preloader.stepGlUploads(renderGraph = null, textureCache = cache, maxUploadsPerFrame = 1)
        }

        val image = neighbor.assets.values.first { it.type == "image" }
        assertNotNull(
            "Prefetched texture must be cached at the plan texture cap",
            cache.getEntry(image.localPath, 256)
        )
        assertNull(
            "Prefetch must not upload at the 1024 default when the cap is 256",
            cache.getEntry(image.localPath, 1024)
        )
    }

    @Test
    fun testTextureCacheEvictsSupersededSizesWhenTierCapDrops() {
        val owner = GlResourceOwner().apply { bindGlThread(Thread.currentThread().id) }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 16, maxTotalBytes = 64L * 1024L * 1024L)

        val path = "/virtual/lens_texture.png"
        cache.stageDecodedDimensions(path, 2048, 2048, maxSize = 1024)
        cache.stageDecodedDimensions(path, 2048, 2048, maxSize = 512)
        cache.stageDecodedDimensions(path, 2048, 2048, maxSize = 256)
        assertEquals(3, cache.stepFrameUploads(maxUploadsPerFrame = 3))
        assertEquals(3, cache.size())

        val evicted = cache.evictOversized(256)
        assertEquals("Only the two superseded sizes must be evicted", 2, evicted)
        assertNull("1024 copy must be evicted", cache.getEntry(path, 1024))
        assertNull("512 copy must be evicted", cache.getEntry(path, 512))
        assertNotNull("256 copy must survive", cache.getEntry(path, 256))
        assertEquals(1, cache.size())
    }

    @Test
    fun testSingleSourceOfTruthForRuntimeVisualConfigAcrossPreviewAndPhoto() {
        val effect = buildSimpleEffect("d4_pkg")
        val plan = fakePlan("d4_pkg", maxTextureDim = 512)
        val config = com.example.engine.runtime.RuntimeVisualConfig.fromExecutionPlan(plan)

        // Preview and photo consume the same immutable plan-derived configuration.
        assertEquals(plan.planId, config.planId)
        assertEquals("universal", config.variantId)
        assertEquals(512, config.textureMaxSize)
        assertEquals(config, com.example.engine.runtime.RuntimeVisualConfig.fromExecutionPlan(plan))

        // Photo path accepts the same snapshot without mutating the compiled effect.
        StillPipeline(faceProvider = null).evaluateCompiledEffectForPhoto(
            effect = effect,
            freshFaceState = FaceState(isVisible = true, fadeWeight = 1.0f, faceWidth = 0.2f),
            governor = PerformanceGovernor(context = null, isLowEndDevice = true),
            visualConfig = config
        )
        val effectFields = CompiledEffect::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("activeTier" in effectFields)
        assertFalse("tierOverrides" in effectFields)
        assertFalse("minTier" in effectFields)
        assertEquals(512, config.textureMaxSize)
    }

    @Test
    fun testSpringsStayAtEquilibriumWhileSkippedAndRebaseOnTierChange() {
        val spring = BehaviorRunner.CompiledSpring(
            id = "inertia", targetNodeIndex = 0, mode = "positionInertia",
            stiffness = 120f, dampingRatio = 0.4f, gain = 1f, maxAngleDeg = 45f, lowPassTau = 0f
        )
        val slots = PropertySlots(1)
        val bus = SignalBus(1, emptyList(), emptyMap())
        val runner = BehaviorRunner(emptyList(), emptyList(), emptyList(), listOf(spring), 1)
        val face = FaceState(isVisible = true, fadeWeight = 1.0f, faceWidth = 0.2f, rollDeg = 0f)

        // A pose delta drives the spring away from equilibrium.
        runner.step(0.016f, bus, face, slots, nowMs = 0L)
        runner.step(0.016f, bus, face.copy(rollDeg = 30f), slots, nowMs = 16L)
        assertTrue("Spring must be displaced by a pose delta", spring.pos != 0f || spring.vel != 0f)

        // Hiding the node skips the spring; it must relax to equilibrium and re-anchor to the pose.
        runner.step(0.016f, bus, face.copy(rollDeg = 30f), slots, nowMs = 32L, hiddenNodes = setOf(0))
        assertEquals(0f, spring.pos, 1e-6f)
        assertEquals(0f, spring.vel, 1e-6f)
        assertEquals(30f, spring.prevPoseAngle, 1e-4f)

        // Re-entry at the same pose must not jump on stale velocity.
        runner.step(0.016f, bus, face.copy(rollDeg = 30f), slots, nowMs = 48L)
        assertEquals("No stale-velocity jump on re-entry", 0f, spring.pos, 1e-4f)

        val effect = CompiledEffect(
            packageId = "d5_pkg", packageName = "D5", schemaVersion = "xfilter/3",
            nodes = emptyList(), materials = emptyMap(), assets = emptyMap(), lighting = null,
            signalBus = bus, behaviorRunner = runner, anchorResolver = AnchorResolver(emptyMap()),
            propertySlots = slots
        )

        // Drive the spring away from rest again, then request a rebase (the replacement for a
        // legacy tier transition).
        runner.step(0.016f, bus, face.copy(rollDeg = 60f), slots, nowMs = 64L)
        assertTrue("Spring must be moving before the rebase", spring.pos != 0f || spring.vel != 0f)

        runner.requestSpringRebase()
        assertEquals("D5: rebase leaves the compiled effect untouched", "d5_pkg", effect.packageId)

        // The next step consumes the rebase, so the boundary leaves no stale delta behind.
        runner.step(0.016f, bus, face.copy(rollDeg = 60f), slots, nowMs = 80L)
        assertEquals("Rebase must re-anchor springs at rest", 0f, spring.pos, 1e-4f)
        assertEquals("Rebase must clear spring velocity", 0f, spring.vel, 1e-4f)
    }

    /** Minimal effect without any legacy tier state. */
    private fun buildSimpleEffect(packageId: String): CompiledEffect {
        val node = CompiledNode(
            index = 0, id = "n0", parentIndex = -1, tags = emptyList(), type = "model",
            anchor = "head_center", basePosition = floatArrayOf(0f, 0f, 0f),
            baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
            rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f, renderOrder = 0
        )
        return CompiledEffect(
            packageId = packageId, packageName = packageId, schemaVersion = "xfilter/3",
            nodes = listOf(node), materials = emptyMap(), assets = emptyMap(), lighting = null,
            signalBus = SignalBus(1, emptyList(), emptyMap()),
            behaviorRunner = BehaviorRunner(emptyList(), emptyList(), emptyList(), emptyList(), 1),
            anchorResolver = AnchorResolver(emptyMap()),
            propertySlots = PropertySlots(1)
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

    @Test
    fun testRuntimeVisualConfigConsistentAcrossRenderPaths() {
        val effect = buildSimpleEffect("consistency_pkg")
        val plan = fakePlan("consistency_pkg", maxTextureDim = 1024)
        val config = com.example.engine.runtime.RuntimeVisualConfig.fromExecutionPlan(plan)
        assertEquals(plan.planId, config.planId)
        assertEquals("universal", config.variantId)
        assertEquals(1024, config.textureMaxSize)

        // Re-deriving from unchanged inputs yields an equal immutable configuration.
        assertEquals(config, com.example.engine.runtime.RuntimeVisualConfig.fromExecutionPlan(plan))

        StillPipeline(faceProvider = null).evaluateCompiledEffectForPhoto(
            effect = effect,
            freshFaceState = FaceState(isVisible = true, fadeWeight = 1.0f, faceWidth = 0.2f),
            governor = PerformanceGovernor(context = null, isLowEndDevice = false),
            visualConfig = config
        )
        assertEquals(1024, config.textureMaxSize)
        assertEquals(plan.planId, config.planId)
    }

    @Test
    fun testRuntimeVisualConfigIsImmutableAcrossCertifiedControlTransitions() {
        val certification = CertificationMetadata(
            evidenceId = "ev-1",
            evidenceHash = "a".repeat(64),
            engineVersion = "test-engine",
            approvedBy = "test",
            approvedAt = "2026-01-01T00:00:00Z",
            referenceFixtures = listOf("ref")
        )
        val control = RuntimeControlDeclaration(
            id = "skin_half",
            kind = RuntimeControlKind.POST_SCALE,
            nodeIds = listOf("skin_pass"),
            scale = 0.5f,
            certification = certification,
            evidenceApproved = true,
            productionCompatible = true
        )
        val plan = fakePlan("immutable_pkg", maxTextureDim = 512).copy(runtimeControls = listOf(control))

        val baseConfig = com.example.engine.runtime.RuntimeVisualConfig.fromExecutionPlan(plan)
        assertTrue("Authored base config carries no scale overrides", baseConfig.passScaleOverrides.isEmpty())

        val activeState = com.example.engine.runtime.RuntimeControlState(
            planId = plan.planId,
            activationGeneration = plan.activationGeneration,
            activeControlIds = setOf("skin_half"),
            activeScales = mapOf("skin_pass" to 0.5f),
            reason = "test"
        )
        val controlledConfig = com.example.engine.runtime.RuntimeVisualConfig.fromExecutionPlan(plan, activeState)
        assertEquals(0.5f, controlledConfig.resolvePostScale("skin_pass"), 1e-5f)
        assertEquals(512, controlledConfig.textureMaxSize)
        assertTrue("Earlier snapshot is never mutated in place", baseConfig.passScaleOverrides.isEmpty())
        assertEquals(1.0f, baseConfig.resolvePostScale("skin_pass"), 1e-5f)
        assertNotEquals(baseConfig, controlledConfig)
    }

    @Test
    fun testRuntimeVisualConfigConcurrentReadsSeeConsistentSnapshots() {
        val plan = fakePlan("concurrent_pkg", maxTextureDim = 512)
        val expected = com.example.engine.runtime.RuntimeVisualConfig.fromExecutionPlan(plan)
        val inconsistencies = AtomicInteger(0)
        val reads = AtomicInteger(0)
        val startGate = CountDownLatch(1)

        val readers = (0 until 6).map {
            Thread {
                startGate.await()
                repeat(2_000) {
                    val config = com.example.engine.runtime.RuntimeVisualConfig.fromExecutionPlan(plan)
                    if (config != expected ||
                        config.planId != plan.planId ||
                        config.textureMaxSize != 512
                    ) {
                        inconsistencies.incrementAndGet()
                    } else {
                        reads.incrementAndGet()
                    }
                }
            }
        }
        readers.forEach { it.start() }
        startGate.countDown()
        readers.forEach { it.join() }

        assertEquals("Readers must never observe a torn or inconsistent config", 0, inconsistencies.get())
        assertTrue("Readers must have completed reads", reads.get() > 0)
    }

    @Test
    fun testCapabilityPlaneIsStaticAndSeparateFromRuntimeLoad() {
        val low = PerformanceGovernor(context = null, isLowEndDevice = true)
        assertTrue(low.capability.isLowEndDevice)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, low.capability.startingAnalysisSizePx)

        val high = PerformanceGovernor(
            context = null,
            isLowEndDevice = false,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        assertFalse(high.capability.isLowEndDevice)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, high.capability.startingAnalysisSizePx)

        var t = 10_000L
        high.reset(nowMs = t)

        fun sustainOverloadAndTriggerStep() {
            t += PerformanceGovernor.DWELL_WINDOW_MS + 100L
            for (i in 0 until 20) {
                high.recordFrameDuration(durationMs = 45.0f, nowMs = t)
            }
            t += PerformanceGovernor.DEMOTE_DELAY_MS + 100L
            // WS-2: demonstrated CPU contention for tracker steps.
            high.reportFrameAttribution(
                displayCapped = false,
                cadenceMs = Float.NaN,
                atMs = t,
                loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
            )
            high.recordFrameDuration(durationMs = 45.0f, nowMs = t)
        }

        repeat(9) { sustainOverloadAndTriggerStep() }
        assertEquals(
            "Tracker sizing must move with load",
            PerformanceGovernor.ANALYSIS_SIZE_LOW_PX,
            high.targetAnalysisSizePx
        )
        assertEquals(
            "Capability must not move with runtime load",
            PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX,
            high.capability.startingAnalysisSizePx
        )
        assertLegacyTierPlaneRetired()
    }

    @Test
    fun testLegacyContentFloorAndTierCompositionAreRetired() {
        val fieldNames = PerformanceGovernor::class.java.declaredFields.map { it.name }.toSet()
        for (legacy in listOf("packageMinTier", "currentTier", "tierTransitionCount")) {
            assertFalse("PerformanceGovernor must not retain legacy field '$legacy'", legacy in fieldNames)
        }
        val methodNames = PerformanceGovernor::class.java.declaredMethods.map { it.name }.toSet()
        for (legacy in listOf("composeEffectiveTier", "contentFloorTier", "publishQualityPlan")) {
            assertFalse("PerformanceGovernor must not retain legacy API '$legacy'", legacy in methodNames)
        }
    }

    @Test
    fun testLegacyContentFloorPlannerStateIsRetired() {
        assertLegacyTierPlaneRetired()
        val governor = PerformanceGovernor(context = null, isLowEndDevice = true)
        val methodNames = PerformanceGovernor::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse("publishQualityPlan" in methodNames)
        assertFalse("composeEffectiveTier" in methodNames)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, governor.capability.startingAnalysisSizePx)
    }

    @Test
    fun testWarmupEndsWhenResourcesArePreparedNotOnlyByClock() {
        val governor = PerformanceGovernor(context = null, isLowEndDevice = false)
        val t = 10_000L
        var ready = false
        governor.warmupResourceReady = { ready }

        governor.startWarmup(
            nowMs = t,
            durationMs = PerformanceGovernor.WARMUP_GPU_DELEGATE_DURATION_MS,
            reason = "filter_switch"
        )

        // Clock alone is not enough while resources are unprepared.
        assertTrue("Warm-up must persist while resources are unprepared", governor.isInWarmup(t + 1L))
        assertTrue("Warm-up must not lapse purely on time", governor.isInWarmup(t + 1_000L))

        // Readiness ends the exemption immediately, even though the window has time left.
        ready = true
        assertFalse("Warm-up must end as soon as resources are prepared", governor.isInWarmup(t + 1_001L))

        // The time window still acts as a safety cap when readiness is never reported.
        ready = false
        assertFalse(
            "Safety cap must end warm-up when resources never report ready",
            governor.isInWarmup(t + PerformanceGovernor.WARMUP_GPU_DELEGATE_DURATION_MS + 1L)
        )
    }

    @Test
    fun testWarmupRemainsTimeBasedWithoutAResourceProbe() {
        val governor = PerformanceGovernor(context = null, isLowEndDevice = false)
        val t = 20_000L
        governor.startWarmup(
            nowMs = t,
            durationMs = PerformanceGovernor.WARMUP_DEFAULT_DURATION_MS,
            reason = "resume"
        )
        assertTrue("Warm-up window must still gate load signals", governor.isInWarmup(t + 1_000L))
        assertFalse(
            "Warm-up must expire at the safety cap without a probe",
            governor.isInWarmup(t + PerformanceGovernor.WARMUP_DEFAULT_DURATION_MS + 1L)
        )
    }

    private fun assertLegacyTierPlaneRetired() {
        val fieldNames = PerformanceGovernor::class.java.declaredFields.map { it.name }.toSet()
        for (legacy in listOf(
            "currentTier", "packageMinTier", "tierTransitionCount", "maxTextureSize",
            "occluderLatSegments", "occluderLonSegments",
            "governorDisableTaa", "governorDisableMsaa", "governorDisableOit",
            "allowPreviewQualityReduction", "isPreviewQualityReduced"
        )) {
            assertFalse("PerformanceGovernor must not retain legacy state '$legacy'", legacy in fieldNames)
        }
        val methodNames = PerformanceGovernor::class.java.declaredMethods.map { it.name }.toSet()
        for (legacy in listOf(
            "publishQualityPlan", "currentQualityPlan", "qualityPlanFor", "applyQualityPlan",
            "composeEffectiveTier", "maxAttainableTier", "setDebugPreviewQualityReduced"
        )) {
            assertFalse("PerformanceGovernor must not retain legacy API '$legacy'", legacy in methodNames)
        }
        val capabilityFields = PerformanceGovernor.DeviceCapability::class.java.declaredFields.map { it.name }.toSet()
        for (legacy in listOf("startingTier", "ceilingTier", "startingTextureMaxSize", "ceilingTextureMaxSize")) {
            assertFalse("DeviceCapability must not retain legacy field '$legacy'", legacy in capabilityFields)
        }
    }
}
