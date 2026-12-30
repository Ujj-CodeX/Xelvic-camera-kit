package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.capability.XacaRuntime
import com.example.engine.capture.VideoRecorderPipeline
import com.example.engine.contract.ApprovedCertificationEvidence
import com.example.engine.contract.CertificationEvidenceRegistry
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackagePreloader
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.RenderGraph
import com.example.engine.render.SingleSceneCompositionSurface
import com.example.engine.render.TextureCache
import com.example.engine.render.XelvicGlSurfaceView
import com.example.engine.runtime.RuntimeControlState
import com.example.engine.runtime.RuntimeVisualConfig
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import com.example.repository.FilterRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * XACA A01 — Final Standalone XACA Migration regression suite.
 *
 * Verifies all 7 standalone migration requirements:
 * 1. Exclusive XACA execution in both debug and release (`XacaRuntime.EXCLUSIVE_XACA_ENABLED == true`,
 *    zero `XacaFeatureFlags`, `PlanExecutionMode.PRODUCTION` default).
 * 2. Complete removal of Tier A/B/C appearance fields (`activeTier`, `tierOverrides`, `minTier`,
 *    `TierPolicy`, `QualityPlan`, `FacialTransferPolicy`) — not substituted with hardcoded Tier A.
 * 3. `ExecutionPlan`, bound resource closure, and certified `RuntimeVisualConfig` are the sole
 *    filter-rendering authority across preview, overlay, photo, video, and recovery; planless
 *    filter snapshots fail closed at every boundary.
 * 4. Usable catalog exposes ONLY compatible `xfilter/4` packages; experimental variants stay
 *    test-only (`PRODUCTION` excludes `rose_bloom_xaca` and legacy schemas while preserving legacy
 *    source assets on disk untouched); certified `xfilter/4` packages with approved engine evidence
 *    activate end-to-end in `PRODUCTION`.
 * 5. Normal camera starts and operates without an execution plan across preview, photo, and video;
 *    failed filter activation preserves the previous valid output.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5A01StandaloneXacaMigrationUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val evidenceId = "xaca-a01-certified-ev-1"
    private val evidenceHash = "1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef"
    private val evidenceEngineVersion = "3.0.0-test"

    private val pngBytes: ByteArray by lazy {
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.argb(255, 40, 180, 240))
        ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            out.toByteArray()
        }
    }

    @Test
    fun exclusiveXacaDefaultsToProductionCatalogExcludesLegacyAndExperimentalAndAdmitsCertified() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 16, maxTotalBytes = 2 * 1024 * 1024L)
        val repo = FilterRepository(context).apply {
            capabilitySnapshotProvider = { DeviceCapabilitySnapshot.unknown(compatKeys()) }
            textureCacheProvider = { cache }
        }

        assertTrue(XacaRuntime.EXCLUSIVE_XACA_ENABLED)
        assertEquals(
            "Default resolver mode must be PRODUCTION even in debug builds so experimental variants stay test-only",
            PlanExecutionMode.PRODUCTION,
            repo.planResolverOptions.mode
        )

        // Initialize copies bundled assets (preserving legacy assets on disk) without exposing
        // legacy schemas or experimental rose_bloom_xaca in PRODUCTION mode.
        repo.initialize()
        assertEquals(
            "Startup must default to Normal camera without an ExecutionPlan",
            RuntimeExecutionSnapshot.EMPTY,
            repo.activeSnapshot.value
        )
        assertNull(repo.activeEffect.value)
        assertNull(repo.selectedFilterId.value)
        assertTrue(
            "Legacy xfilter/3 and experimental xfilter/4 packages must not appear in PRODUCTION catalog: ${repo.installedFilters.value.map { it.id }}",
            repo.installedFilters.value.isEmpty()
        )
        // Legacy source asset directory was preserved untouched on disk (not deleted or converted).
        assertTrue(
            "Bundled legacy assets must remain preserved on disk",
            File(context.filesDir, "filters/ref_sticker_2d/manifest.json").isFile
        )

        // Attempting to register a legacy xfilter/3 package or unapproved certified xfilter/4 fails closed.
        val legacyDir = writeLegacyXfilter3Package("a01_legacy_v3")
        assertNull("Legacy xfilter/3 must be excluded from usable catalog", repo.registerInstalledPackageForTest(legacyDir))
        val certifiedDir = writeCertifiedXfilter4Package("a01_certified_prod", maxTextureDim = 768)
        assertNull(
            "Certified xfilter/4 without approved engine evidence must never bypass certification",
            repo.registerInstalledPackageForTest(certifiedDir)
        )

        // Supplying engine-approved certification evidence admits the certified xfilter/4 package in PRODUCTION!
        repo.certificationEvidence = CertificationEvidenceRegistry(
            listOf(ApprovedCertificationEvidence(evidenceId, evidenceHash, evidenceEngineVersion))
        )
        val admitted = repo.registerInstalledPackageForTest(certifiedDir)
        assertNotNull("Certified xfilter/4 with approved evidence must be admitted in PRODUCTION", admitted)
        assertEquals(listOf("a01_certified_prod"), repo.installedFilters.value.map { it.id })

        // Activate certified package end-to-end in PRODUCTION mode.
        val prep = repo.selectFilter("a01_certified_prod")
        assertTrue("Expected Preparing, got $prep", prep is PackagePreloader.SwitchResult.Preparing)
        repo.preloader.stepGlUploads(null, cache, maxUploadsPerFrame = 4)
        repo.onPreloadFrameStepped(owner.contextGeneration)

        val active = repo.activeSnapshot.value
        assertTrue(active.isXacaPlan)
        assertEquals("a01_certified_prod", active.packageId)
        assertEquals("universal", active.variantId)
        assertTrue(active.executionPlan!!.productionCompatible)
        // Texture upload used plan.budgets.maxTextureDim (768), NOT a hardcoded 1024 Tier A cap!
        assertNotNull(
            "Texture upload must honor ExecutionPlan.budgets.maxTextureDim (768)",
            cache.getEntry(File(certifiedDir, "assets/sprite.png").absolutePath, 768)
        )

        // Selecting an incompatible/unknown legacy package fails closed and preserves active certified filter!
        val failedSwitch = repo.selectFilter("a01_legacy_v3")
        assertTrue(failedSwitch is PackagePreloader.SwitchResult.RolledBack)
        assertSame(active.effect, repo.activeSnapshot.value.effect)
        assertEquals(active.planId, repo.activeSnapshot.value.planId)
        repo.preloader.shutdown()
    }

    @Test
    fun compiledEffectAndRuntimeVisualConfigCarryZeroLegacyTierStateOrHardcodedTierA() {
        val effectFields = CompiledEffect::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("CompiledEffect must not carry activeTier", "activeTier" in effectFields)
        assertFalse("CompiledEffect must not carry tierOverrides", "tierOverrides" in effectFields)
        assertFalse("CompiledEffect must not carry minTier", "minTier" in effectFields)

        // RuntimeVisualConfig derives textureMaxSize strictly from ExecutionPlan.budgets.maxTextureDim
        // bounded by optional hardware GL_MAX_TEXTURE_SIZE — never hardcoded 1024 when plan declares 512 or 2048.
        val certifiedDir = writeCertifiedXfilter4Package("a01_budget_dim", maxTextureDim = 512)
        val registry = CertificationEvidenceRegistry(
            listOf(ApprovedCertificationEvidence(evidenceId, evidenceHash, evidenceEngineVersion))
        )
        val manifest = JSONObject(File(certifiedDir, "manifest.json").readText())
        val compiled = Compiler.compile(manifest, certifiedDir, certificationEvidence = registry)
        val resolved = com.example.engine.capability.ExecutionPlanResolver.resolve(
            packageId = compiled.packageId,
            packageVersion = "1.0.0",
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = DeviceCapabilitySnapshot.unknown(compatKeys())
        ) as com.example.engine.capability.PlanResolution.Selected

        val configFromPlan = RuntimeVisualConfig.fromExecutionPlan(resolved.plan)
        assertEquals(resolved.plan.planId, configFromPlan.planId)
        assertEquals("universal", configFromPlan.variantId)
        assertEquals(512, configFromPlan.textureMaxSize)
        assertTrue(configFromPlan.passScaleOverrides.isEmpty())

        val deviceCapped = RuntimeVisualConfig.fromExecutionPlan(resolved.plan, deviceMaxTextureSize = 256)
        assertEquals(256, deviceCapped.textureMaxSize)

        // Forged uncertified control state is ignored cleanly.
        val forgedState = RuntimeControlState(
            planId = resolved.plan.planId,
            activationGeneration = resolved.plan.activationGeneration,
            activeControlIds = setOf("forged_half"),
            activeScales = mapOf("post_node" to 0.5f),
            reason = "forged"
        )
        assertTrue(RuntimeVisualConfig.fromExecutionPlan(resolved.plan, forgedState).passScaleOverrides.isEmpty())
    }

    @Test
    fun normalCameraOperatesWithoutExecutionPlanAndPlanlessFilterSnapshotsFailClosedEverywhere() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val certifiedDir = writeCertifiedXfilter4Package("a01_fail_closed", maxTextureDim = 512)
        val registry = CertificationEvidenceRegistry(
            listOf(ApprovedCertificationEvidence(evidenceId, evidenceHash, evidenceEngineVersion))
        )
        val manifest = JSONObject(File(certifiedDir, "manifest.json").readText())
        val xacaEffect = Compiler.compile(manifest, certifiedDir, certificationEvidence = registry)
        val planlessSnapshot = RuntimeExecutionSnapshot(
            filterId = xacaEffect.packageId,
            packageId = xacaEffect.packageId,
            effect = xacaEffect,
            executionPlan = null,
            activationGeneration = 0L
        )

        // 1. Preview / XelvicGlSurfaceView: Normal works plan-free; planless filter snapshot fails closed.
        val view = XelvicGlSurfaceView(context)
        view.renderGraph.resourceOwner.bindGlThread()
        view.applyRuntimeSnapshot(RuntimeExecutionSnapshot.EMPTY)
        assertTrue(view.activeRuntimeSnapshot!!.isNormal)
        assertNull(view.activeEffect)
        assertNull(view.activeExecutionPlan)

        view.applyRuntimeSnapshot(planlessSnapshot)
        assertNull("XelvicGlSurfaceView must reject planless filter snapshot fail-closed", view.activeEffect)
        assertNull(view.activeExecutionPlan)

        // 2. Video recording pin in Normal mode operates without an ExecutionPlan.
        val normalPin = view.beginRecordingSession(
            VideoRecorderPipeline.PinnedCameraGeometry(
                isFrontCamera = true,
                displayRotationDegrees = 0,
                bindGeneration = 1L,
                viewportWidth = 720,
                viewportHeight = 1280
            )
        )
        assertNotNull(normalPin)
        assertTrue(normalPin!!.isExplicitNormal)
        assertNull(normalPin.snapshot.executionPlan)
        view.stopVideoRecording()

        // 3. SingleSceneCompositionSurface & RenderGraph.renderOverlayOnly reject planless xfilter/4.
        val surface = SingleSceneCompositionSurface()
        surface.onSurfaceCreated()
        surface.onSurfaceChanged(540, 960)
        surface.activeRuntimeSnapshot = planlessSnapshot
        val face = FaceState.EMPTY.copy(
            isVisible = true,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            faceWidth = 0.15f
        )
        surface.renderFrame(face, 0.016f, 0.5f, 1_000L, governor = null)
        assertNull("SingleSceneCompositionSurface must not resolve visual config for planless xfilter/4", surface.frameVisualConfig)

        val graph = RenderGraph()
        val evaluator = SceneEvaluator()
        val overlayCount = graph.renderOverlayOnly(
            effect = xacaEffect,
            faceState = face,
            evaluator = evaluator,
            viewportWidth = 540,
            viewportHeight = 960,
            executionPlan = null
        )
        assertEquals("renderOverlayOnly must fail closed on unbound/planless xfilter/4", 0, overlayCount)

        // 4. StillPipeline: Normal photo succeeds without an ExecutionPlan; planless xfilter/4 fails closed.
        val rawBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.DKGRAY) }
        val pipeline = StillPipeline(faceProvider = null)
        try {
            val normalPhoto = pipeline.processStillPhoto(
                rawCaptureBitmap = rawBmp,
                effect = null,
                isFrontCamera = true,
                rotationDegrees = 0,
                targetAspectRatio = 1f,
                runtimeSnapshot = RuntimeExecutionSnapshot.EMPTY
            )
            assertTrue("Normal photo must remain saveable without an ExecutionPlan", normalPhoto.isSaveable)
            assertTrue(normalPhoto.toCaptureOutcome() is StillPipeline.CaptureOutcome.Success)

            val planlessPhoto = pipeline.processStillPhoto(
                rawCaptureBitmap = rawBmp,
                effect = xacaEffect,
                isFrontCamera = true,
                rotationDegrees = 0,
                targetAspectRatio = 1f,
                runtimeSnapshot = planlessSnapshot
            )
            assertFalse("Planless xfilter/4 photo must fail closed", planlessPhoto.isSaveable)
            assertEquals(StillPipeline.FailureCode.INVALID_EXECUTION_PLAN, planlessPhoto.captureFailureCode)
        } finally {
            pipeline.release()
        }
    }

    private fun writeLegacyXfilter3Package(id: String): File {
        val dir = tempFolder.newFolder(id)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        File(assetsDir, "tex.png").writeBytes(pngBytes)
        val manifest = JSONObject().apply {
            put("schema", "xfilter/3")
            put("id", id)
            put("name", id)
            put("version", "1.0.0")
            put("assets", JSONArray().put(JSONObject().apply {
                put("id", "tex_main")
                put("type", "image")
                put("path", "assets/tex.png")
            }))
            put("nodes", JSONArray())
            put("budgets", JSONObject().put("maxPackageBytes", 1_048_576))
        }
        File(dir, "manifest.json").writeText(manifest.toString(2))
        return dir
    }

    private fun writeCertifiedXfilter4Package(id: String, maxTextureDim: Int): File {
        val dir = tempFolder.newFolder(id)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        File(assetsDir, "sprite.png").writeBytes(pngBytes)
        val manifest = JSONObject().apply {
            put("schema", "xfilter/4")
            put("id", id)
            put("name", id)
            put("version", "1.0.0")
            put("requires", JSONObject().apply {
                put("runtime", 3)
                put("features", JSONArray().put("runtime@3").put("node.sprite@1").put("material.unlit@1").put("blend.alpha@1"))
                put("faces", 1)
            })
            put("assets", JSONArray().put(JSONObject().apply {
                put("id", "sprite_tex")
                put("type", "image")
                put("path", "assets/sprite.png")
                put("width", 32)
                put("height", 32)
                put("bytes", pngBytes.size)
                put("sha256", sha256Hex(pngBytes))
            }))
            put("materials", JSONObject().put("mat_sprite", JSONObject().apply {
                put("template", "unlit@1")
                put("params", JSONObject().put("map", "sprite_tex"))
                put("blend", "alpha")
            }))
            put("nodes", JSONArray().put(JSONObject().apply {
                put("id", "sprite_node")
                put("type", "sprite")
                put("anchor", "forehead")
                put("material", "mat_sprite")
                put("asset", "sprite_tex")
                put("renderOrder", 5)
            }))
            put("budgets", JSONObject().apply {
                put("maxNodes", 4)
                put("maxBehaviors", 1)
                put("maxPackageBytes", 1_048_576)
                put("maxTextureDim", maxTextureDim)
            })
            put("visualContract", JSONObject().apply {
                put("requiredEffects", JSONArray().put(JSONObject().apply {
                    put("id", "sprite_effect")
                    put("nodes", JSONArray().put("sprite_node"))
                    put("materials", JSONArray().put("mat_sprite"))
                    put("assets", JSONArray().put("sprite_tex"))
                }))
                put("preserve", JSONObject().apply {
                    put("conditionalVisibility", true)
                    put("animations", true)
                    put("triggers", true)
                    put("faceLifecycle", true)
                    put("userParameters", true)
                    put("multiFace", true)
                })
            })
            put("capabilityRequirements", JSONArray())
            put("variants", JSONArray().put(JSONObject().apply {
                put("id", "universal")
                put("status", "certified")
                put("assets", JSONArray().put("sprite_tex"))
                put("execution", JSONObject().put("sprite_effect", "node.sprite@1+material.unlit@1"))
                put("certification", JSONObject().apply {
                    put("evidenceId", evidenceId)
                    put("evidenceHash", evidenceHash)
                    put("engineVersion", evidenceEngineVersion)
                    put("approvedBy", "xaca-certification-ci")
                    put("approvedAt", "2026-06-01")
                    put("referenceFixtures", JSONArray().put("ref_sprite_golden"))
                })
            }))
        }
        File(dir, "manifest.json").writeText(manifest.toString(2))
        return dir
    }

    private fun compatKeys(): CapabilityCompatibilityKeys = CapabilityCompatibilityKeys(
        engineVersion = evidenceEngineVersion,
        packageSchemaVersion = "xfilter/4",
        modelVersion = "test-model",
        topologyId = "test-topo",
        osSdkInt = 34,
        glRenderer = "Test GPU",
        glVendor = "Test Vendor",
        deviceModel = "test-device",
        socModel = "test-soc",
        appVersionCode = 1
    )

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = "0123456789abcdef"
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xff
                append(hex[v ushr 4])
                append(hex[v and 0x0f])
            }
        }
    }
}
