package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capture.AnalysisFrame
import com.example.engine.capture.CameraSession
import com.example.engine.capture.FrameClock
import com.example.engine.debug.ActivationProbeState
import com.example.engine.debug.LatencyProbe
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.pkg.PackagePreloader
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.TextureCache
import com.example.engine.render.XelvicGlSurfaceView
import com.example.engine.scene.AnchorResolver
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.PropertySlots
import com.example.engine.scene.SignalBus
import com.example.engine.perception.FaceGeometryProvider
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.perception.ProviderConfig
import com.example.engine.signal.SignalPipeline
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Low-end performance correction — WS-7: switch-time warm-up, resource upload ordering and
 * activation responsiveness. Headless: Robolectric for the view/session wiring; texture staging is
 * driven on a bound headless GL thread with bundled package assets.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9LowEndWs7SwitchWarmupUnitTest {

    @After
    fun tearDown() {
        FrameClock.customElapsedRealtimeSource = null
    }

    @Test
    fun filterSwitchStartsThreeSecondWarmupOnGovernorAndLatencyProbeAtTheActivationGeneration() {
        var fakeClockNs = 10_000_000_000L
        FrameClock.customElapsedRealtimeSource = { fakeClockNs }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = XelvicGlSurfaceView(context)
        val probe = LatencyProbe()
        val session = CameraSession(
            provider = object : FaceGeometryProvider {
                override val modelSha256: String = FaceGeometrySnapshot.EXPECTED_MODEL_SHA256
                override fun start(config: ProviderConfig) {}
                override fun stop() {}
                override fun setListener(listener: (FaceGeometrySnapshot) -> Unit) {}
                override fun submit(frame: AnalysisFrame) { frame.imageProxy?.close() }
            },
            signalPipeline = SignalPipeline(),
            governor = view.governor,
            latencyProbe = probe
        )
        view.cameraSession = session

        val effectA = effect("pkg_a")
        val switchANs = fakeClockNs
        view.activeEffect = effectA

        // Governor + latency probe warm-up starts at the switch instant, same window as the arm.
        assertEquals("filterSwitch:pkg_a", view.governor.warmupTriggerReason)
        assertEquals(switchANs / 1_000_000L + PerformanceGovernor.WARMUP_DEFAULT_DURATION_MS, view.governor.warmupUntilMs)
        assertTrue(probe.isInWarmup(switchANs + 1L))
        assertTrue(probe.isInWarmup(switchANs + 2_999_000_000L))
        assertFalse(probe.isInWarmup(switchANs + 3_000_000_000L))

        // Activation is armed at the same instant with its own generation; an in-flight frame from
        // the previous generation cannot close it.
        val genA = view.phase0Telemetry.activation.generation
        assertEquals(ActivationProbeState.AWAITING_FIRST_FRAME, view.phase0Telemetry.activation.state)
        view.phase0Telemetry.activation.markFramePresented(switchANs + 1L, genA - 1L)
        assertEquals(ActivationProbeState.AWAITING_FIRST_FRAME, view.phase0Telemetry.activation.state)
        view.phase0Telemetry.activation.markFramePresented(switchANs + 1L, genA)
        assertEquals(ActivationProbeState.MEASURED, view.phase0Telemetry.activation.state)

        // Recomposition with the same package must not re-arm or restart the warm-up.
        fakeClockNs += 500_000_000L
        view.activeEffect = effectA
        assertEquals(genA, view.phase0Telemetry.activation.generation)
        assertEquals("filterSwitch:pkg_a", view.governor.warmupTriggerReason)
        assertEquals(switchANs / 1_000_000L + PerformanceGovernor.WARMUP_DEFAULT_DURATION_MS, view.governor.warmupUntilMs)

        // A rapid switch to a different package re-arms and starts a fresh 3 s window for it.
        val effectB = effect("pkg_b")
        val switchBNs = fakeClockNs
        view.activeEffect = effectB
        val genB = view.phase0Telemetry.activation.generation
        assertNotEquals(genA, genB)
        assertEquals(ActivationProbeState.AWAITING_FIRST_FRAME, view.phase0Telemetry.activation.state)
        assertEquals("filterSwitch:pkg_b", view.governor.warmupTriggerReason)
        assertEquals(switchBNs / 1_000_000L + PerformanceGovernor.WARMUP_DEFAULT_DURATION_MS, view.governor.warmupUntilMs)
        assertTrue(probe.isInWarmup(switchBNs + 2_999_000_000L))
        assertFalse(probe.isInWarmup(switchBNs + 3_000_000_000L))
        // WS-2 contract preserved: no stale transition text carried across packages.
        assertEquals("none", view.governor.lastTransitionReason)
        assertEquals(PerformanceGovernor.DegradationStep.NONE, view.governor.lastDegradationStep)
    }

    @Test
    fun firstFrameGetOrLoadUploadsOnlyItsOwnStagedTextureNotTheWholeQueue() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 8, maxTotalBytes = 256 * 1024L)
        val pngA = File(packageDir("ref_sticker_2d"), "assets/star.png").absolutePath
        val pngB = File(packageDir("ref_face_image_parity"), "assets/star.png").absolutePath
        assertTrue(File(pngA).isFile)
        assertTrue(File(pngB).isFile)

        assertTrue(cache.preloadDecodeToStaging(pngA, maxSize = 512))
        assertTrue(cache.preloadDecodeToStaging(pngB, maxSize = 512))
        assertEquals(2, cache.pendingUploadCount())

        // The newly selected Lens's first draw asks for one texture: only that staged entry may be
        // uploaded synchronously; the neighbour's staged upload stays for the 1/frame budget.
        val texA = cache.getOrLoad(pngA, maxSize = 512)
        assertTrue("requested texture must be uploaded", texA != 0)
        assertEquals("neighbour staged upload must remain queued", 1, cache.pendingUploadCount())

        val texB = cache.getOrLoad(pngB, maxSize = 512)
        assertTrue("neighbour texture must still be available on demand", texB != 0)
        assertEquals(0, cache.pendingUploadCount())
        assertEquals(2, cache.size())
    }

    @Test
    fun warmupUploadsPrioritizeTheSelectedPackageAndReadinessIsGenerationScoped() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 8, maxTotalBytes = 256 * 1024L)
        val preloader = PackagePreloader()
        val selected = "ref_face_image_parity"
        val neighbor = "ref_sticker_2d"

        assertTrue(preloader.preloadSync(selected, packageDir(selected), cache, 512) is PackagePreloader.PreloadResult.Success)
        assertTrue(preloader.preloadSync(neighbor, packageDir(neighbor), cache, 512) is PackagePreloader.PreloadResult.Success)
        assertEquals(2, preloader.getPendingGpuUploadCount())
        assertEquals(
            "unwarmed context (-1) must never report warm-up ready",
            false,
            preloader.isWarmupReady(selected, preloader.warmedContextGeneration)
        )

        // During the switch warm-up only the selected package's task is drained (its own texture is
        // uploaded through the bounded per-key getOrLoad; the neighbour's staged upload stays queued).
        val done = preloader.stepGlUploads(
            renderGraph = null,
            textureCache = cache,
            maxUploadsPerFrame = 1,
            prioritizePackageId = selected
        )
        assertEquals(1, done)
        val gen = owner.contextGeneration
        assertTrue(preloader.isPackageGpuValidForGeneration(selected, gen))
        assertFalse("neighbour upload must not be drained during the switch window", preloader.isPackageGpuValidForGeneration(neighbor, gen))
        assertEquals(1, preloader.getPendingGpuUploadCount())
        assertEquals("neighbour staged texture must remain queued during warm-up", 1, cache.pendingUploadCount())

        // Generation-scoped readiness: ready for the warmed generation only.
        val warmedGen = preloader.warmedContextGeneration
        assertEquals(gen, warmedGen)
        assertTrue(preloader.isWarmupReady(selected, warmedGen))
        assertFalse(preloader.isWarmupReady(selected, warmedGen + 1))
        assertFalse(preloader.isWarmupReady(neighbor, warmedGen))

        // After warm-up, normal FIFO draining completes the neighbour (staged upload, then task).
        assertEquals(1, preloader.stepGlUploads(renderGraph = null, textureCache = cache, maxUploadsPerFrame = 1))
        assertEquals(1, preloader.stepGlUploads(renderGraph = null, textureCache = cache, maxUploadsPerFrame = 1))
        assertTrue(preloader.isPackageGpuValidForGeneration(neighbor, gen))
        assertTrue(preloader.isWarmupReady(neighbor, warmedGen))
    }

    private fun packageDir(name: String): File {
        val candidates = listOf(
            File("app/src/main/assets/filters/$name"),
            File("src/main/assets/filters/$name"),
            File("../app/src/main/assets/filters/$name")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("package $name not found")
    }

    private fun effect(packageId: String): CompiledEffect = CompiledEffect(
        packageId = packageId,
        packageName = packageId,
        schemaVersion = "xfilter/3",
        nodes = emptyList(),
        materials = emptyMap(),
        assets = emptyMap(),
        lighting = null,
        signalBus = SignalBus(0, emptyList(), emptyMap()),
        behaviorRunner = BehaviorRunner(emptyList(), emptyList(), emptyList(), emptyList(), 0),
        anchorResolver = AnchorResolver(emptyMap()),
        propertySlots = PropertySlots(0)
    )
}
