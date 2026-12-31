package com.example.engine.render

import android.opengl.GLES30
import android.opengl.Matrix
import android.util.Log
import com.example.engine.debug.FrameTraceSections
import com.example.engine.debug.FrameTracing
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.perception.MultiFaceSupport
import com.example.engine.runtime.RuntimeVisualConfig
import com.example.engine.scene.*
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState
import java.io.File

/**
 * RenderGraph coordinates the data-driven PassGraph architecture (Flow 1 — Chunk B0 & Flow 2 — Chunk G0):
 * Default 9-stage canonical PassGraph:
 * 1. Camera frame (`CAMERA_FRAME`, no depth)
 * 2. Camera-pixel passes (`CAMERA_PIXEL_PASSES`: `faceMesh` paint, `eyeColor`) — before 3D occluders/models
 * 3. Depth clear (`CLEAR_DEPTH`)
 * 4. Occluder nodes (`OCCLUDERS`: depth-only `faceMesh`, `ellipsoid`, `box`, `noseBridge`, `customMesh`)
 * 5. Opaque nodes (`OPAQUE_NODES`: depth test/write enabled)
 * 6. Transparent nodes (`TRANSPARENT_NODES`: alpha lenses & props sorted by renderOrder, then depth)
 * 7. Post nodes (`POST_NODES`: sorted by renderOrder)
 * 8. Screen-space overlay nodes (`OVERLAY_NODES`: sorted by renderOrder)
 * 9. Final output (`FINAL_OUTPUT`: present to Surface / Photo FBO)
 *
 * Preallocates scratch buffers for zero frame-loop allocations and integrates with
 * GlResourceOwner, RtPool, PassGraph, TextureCache, TierPolicy, and PerformanceGovernor.
 */
class RenderGraph {

    companion object {
        private const val TAG = "RenderGraph"

        /**
         * Node indices this renderer may touch. Referenced from the evaluator's capacity so the
         * renderer can never iterate past the slots the evaluator wrote (Category 9 F2).
         */
        private const val MAX_SCENE_NODES = SceneEvaluator.DEFAULT_CAPACITY
    }

    /**
     * The last package for which the capacity diagnostic was logged. Per package, not per frame: a
     * package that exceeds the capacity would otherwise emit once per frame forever.
     */
    private var capacityDiagnosedPackageId: String? = null

    val resourceOwner = GlResourceOwner()
    val rtPool = RtPool()
    /** P4.2: records/executes transient framebuffer invalidation for the current render frame. */
    val transientInvalidator = GlFramebufferInvalidator(resourceOwner)
    /** P4.6b: opt-in, one-frame-late `GL_ANY_SAMPLES_PASSED` occlusion gate (disabled by default). */
    val beautyOcclusionGate = BeautyOcclusionGate(resourceOwner)
    val materials = MaterialRegistry()
    val textures = TextureCache(resourceOwner = resourceOwner)
    val sprites = SpriteRenderer()
    val faceMesh = FaceMeshRenderer()
    val regionMask = RegionMaskPass()
    val recolor = RecolorPass()
    val occluder = OccluderPass()
    val glbLoader = GlbLoader()

    /**
     * Category 10 W2 (P-W2.0): capacity used for package GLB loads. A shared effect can render on
     * up to [MultiFaceSupport.MAX_SUPPORTED_FACES] faces, so the morph workload guard is divided
     * by that configured face count. The negotiated high-capacity expansion remains gated off
     * until hardware verification ([AnimationCapacity.HIGH_CAPACITY_VERIFIED]).
     */
    /**
     * Category 10 W4 (P-W4.2/P-W4.3): resolves the live landmark frame for a material's facial
     * transfer on character assets (PNG sprite / GLB model). Returns null when transfer is
     * inactive, the independent camera source is unavailable, or the face has no landmarks
     * (authored fallback). The frame is computed from the per-face smoothed landmarks owned by
     * [regionMask] (same smoother as the transfer mask) and recorded in a per-`faceIndex` table
     * so two faces never share a frame.
     */
    private fun resolveCharacterTransferFrame(
        mat: CompiledMaterial?,
        faceState: FaceState,
        effectiveStrength: Float,
        captureScreen: Boolean = false
    ): FloatArray? {
        val transfer = mat?.facialTransfer ?: return null
        if (activeCameraColorTextureId == 0 || effectiveStrength <= 0f) return null
        val smoothed = regionMask.smoothedLandmarksFor(faceState) ?: faceState.landmarks
        // The canvas defines eye locations in selfie order; in a non-mirrored view swap
        // the anatomical sources so the on-screen eyes retain their natural ordering.
        val source = if (captureScreen && !FacialTransferFrame.isViewMirroredInX(faceState)) {
            when (transfer.source) {
                FacialTransferFrame.LEFT_EYE -> FacialTransferFrame.RIGHT_EYE
                FacialTransferFrame.RIGHT_EYE -> FacialTransferFrame.LEFT_EYE
                else -> transfer.source
            }
        } else transfer.source
        val frame = FacialTransferFrame.compute(faceState, source, smoothed) ?: return null
        return recordCharacterTransferFrame(faceState.faceIndex, frame)
    }

    private val characterTransferFrameTable =
        Array(MultiFaceSupport.MAX_SUPPORTED_FACES) { FloatArray(4) }
    private val characterTransferFrameValid = BooleanArray(MultiFaceSupport.MAX_SUPPORTED_FACES)
    private var characterTransferMaxFaceIndex = -1

    /**
     * Category 10 W4.6: per-face live contour runtime slots for opt-in deformable transfer.
     * Allocated once; overwritten every frame from that face's smoothed landmarks. Never shared
     * between faces (no per-face bleed) and no allocation happens in the render loop.
     */
    private val contourTransferSlots =
        Array(MultiFaceSupport.MAX_SUPPORTED_FACES) { FacialTransferContourFrame() }
    private val contourTransferSlotValid = BooleanArray(MultiFaceSupport.MAX_SUPPORTED_FACES)
    private var contourTransferMaxFaceIndex = -1

    /**
     * Category 10 W4.6: computes the live source contour for [faceState] into its per-face slot.
     * Returns null when transfer is inactive, landmarks are unavailable (authored fallback) or the
     * source contour is invalid.
     */
    private fun resolveContourTransfer(
        mat: CompiledMaterial?,
        plan: com.example.engine.scene.FacialTransferContourPlan?,
        faceState: FaceState,
        effectiveStrength: Float,
        captureScreen: Boolean
    ): FacialTransferContourFrame? {
        val transfer = mat?.facialTransfer ?: return null
        if (plan == null || activeCameraColorTextureId == 0 || effectiveStrength <= 0f) return null
        val smoothed = regionMask.smoothedLandmarksFor(faceState) ?: faceState.landmarks
        // Same fixed-canvas anatomical swap as the legacy frame path.
        val source = if (captureScreen && !FacialTransferFrame.isViewMirroredInX(faceState)) {
            when (transfer.source) {
                FacialTransferFrame.LEFT_EYE -> FacialTransferFrame.RIGHT_EYE
                FacialTransferFrame.RIGHT_EYE -> FacialTransferFrame.LEFT_EYE
                else -> transfer.source
            }
        } else transfer.source
        val idx = faceState.faceIndex.coerceIn(0, MultiFaceSupport.MAX_SUPPORTED_FACES - 1)
        val slot = contourTransferSlots[idx]
        if (!FacialTransferContour.computeInto(
                frame = slot, plan = plan, faceState = faceState, source = source,
                landmarksOverride = smoothed, captureScreen = captureScreen
            )
        ) {
            slot.valid = false
            return null
        }
        contourTransferSlotValid[idx] = true
        if (idx > contourTransferMaxFaceIndex) contourTransferMaxFaceIndex = idx
        return slot
    }

    /** Category 10 W4.6: face indices that resolved a live contour transfer frame this frame. */
    val lastContourTransferFaceIndices: List<Int>
        get() = (0..contourTransferMaxFaceIndex).filter { contourTransferSlotValid[it] }

    /** Category 10 W4.6: live source outer contour (camera UV) for [faceIndex], or null. */
    fun lastContourTransferSourceFor(faceIndex: Int): FloatArray? {
        if (faceIndex !in 0 until MultiFaceSupport.MAX_SUPPORTED_FACES) return null
        if (!contourTransferSlotValid[faceIndex]) return null
        val slot = contourTransferSlots[faceIndex]
        if (!slot.valid || slot.outerCount <= 0) return null
        return slot.sourceOuter.copyOf(slot.outerCount * 2)
    }

    /** Category 10 W4.6: live source inner contour (camera UV) for [faceIndex], or null. */
    fun lastContourTransferInnerFor(faceIndex: Int): FloatArray? {
        if (faceIndex !in 0 until MultiFaceSupport.MAX_SUPPORTED_FACES) return null
        if (!contourTransferSlotValid[faceIndex]) return null
        val slot = contourTransferSlots[faceIndex]
        if (!slot.valid || slot.innerCount <= 0) return null
        return slot.sourceInner.copyOf(slot.innerCount * 2)
    }

    private fun recordCharacterTransferFrame(faceIndex: Int, frame: FloatArray): FloatArray {
        val idx = faceIndex.coerceIn(0, MultiFaceSupport.MAX_SUPPORTED_FACES - 1)
        val slot = characterTransferFrameTable[idx]
        slot[0] = frame[0]; slot[1] = frame[1]; slot[2] = frame[2]; slot[3] = frame[3]
        characterTransferFrameValid[idx] = true
        if (idx > characterTransferMaxFaceIndex) characterTransferMaxFaceIndex = idx
        return slot
    }

    /** Category 10 W4 (P-W4.3): face indices that resolved a character transfer frame this frame. */
    val lastCharacterTransferFaceIndices: List<Int>
        get() = (0..characterTransferMaxFaceIndex).filter { characterTransferFrameValid[it] }

    /** Category 10 W4 (P-W4.3): last transfer frame resolved for [faceIndex] this frame, or null. */
    fun lastCharacterTransferFrameFor(faceIndex: Int): FloatArray? {
        if (faceIndex !in 0 until MultiFaceSupport.MAX_SUPPORTED_FACES) return null
        if (!characterTransferFrameValid[faceIndex]) return null
        return characterTransferFrameTable[faceIndex].clone()
    }

    private fun refreshGlbLoaderCapacity() {
        glbLoader.capacity = AnimationCapacity.negotiate(
            faceInstances = MultiFaceSupport.MAX_SUPPORTED_FACES
        )
    }
    val modelRenderer = ModelRenderer()
    val post = PostRenderer()
    val taa = TaaRenderer()
    val oit = OitRenderer()

    /**
     * XACA A02: GLB models keyed by physical resource identity (canonical path + size + mtime),
     * never by package-local asset id. Shared by preload, readiness, model draw, external faceMesh,
     * TAA velocity, context restore and eviction. Failed/empty loads are never cached as usable.
     */
    val modelCache = GlbModelCache(
        resourceOwner = resourceOwner,
        loader = { file ->
            refreshGlbLoaderCapacity()
            glbLoader.load(file)
        },
        onLoaded = { model -> trackGlbModelResources(model) },
        parsedUploader = { parsed ->
            glbLoader.uploadParsedOnGlThread(parsed)
        }
    )

    /** Test seam: replaces the GL GLB loader (JVM tests without an EGL context). */
    internal fun setModelLoaderForTest(loader: (File) -> GlbLoader.GlbModel?) {
        modelCache.parsedUploader = null
        modelCache.loader = loader
    }

    /** A10 test seam: replaces the GL-thread uploader for CPU-staged [GlbLoader.ParsedGlb]. */
    internal fun setParsedModelUploaderForTest(uploader: ((GlbLoader.ParsedGlb) -> GlbLoader.GlbModel?)?) {
        modelCache.parsedUploader = uploader
    }

    /** A10: parses a `.glb` file purely on CPU (safe for background threads, zero GL calls). */
    fun parseModelOnCpuThread(file: File, isCancelled: (() -> Boolean)? = null): GlbLoader.ParsedGlb? {
        val cpuLoader = GlbLoader(
            AnimationCapacity.negotiate(faceInstances = MultiFaceSupport.MAX_SUPPORTED_FACES)
        )
        return cpuLoader.parseCpu(file, isCancelled)
    }

    /** A10: stages a CPU-parsed GLB payload for subsequent GL-thread upload. */
    fun stageParsedModelFromCpu(file: File, parsed: GlbLoader.ParsedGlb): Boolean =
        modelCache.stageParsed(file, parsed)

    /** A10: discards and recycles any CPU-staged GLB payloads for cancelled/failed/retired paths. */
    fun discardStagedModels(localPaths: Collection<String>): Int =
        modelCache.discardStaged(localPaths.map { File(it) })

    /** Model files referenced by [effect] (for recording/capture leases). */
    fun modelFilesFor(effect: CompiledEffect?): List<File> =
        effect?.assets?.values
            ?.filter { it.type == "model" || it.type == "glb" }
            ?.map { File(it.localPath) }
            ?: emptyList()

    /** GL thread: requests eviction of model files no longer owned by the active plan. */
    fun evictModelResources(localPaths: Collection<String>): Int =
        modelCache.evict(localPaths.map { File(it) })

    /**
     * Category 10 W2 (P-W2.5): per-face/per-node animation pose state. Keyed by
     * `packageId|faceIndex|compiledNodeIndex`; owned here so two faces (or two nodes sharing one
     * cached GLB) never overwrite each other's evaluated TRS/matrices, and the TAA velocity pass
     * reads the same per-face state as the colour pass.
     */
    private val poseStates = HashMap<String, GlbPoseState>()
    private var poseStatesPackageId: String? = null

    private fun poseStateFor(
        effect: CompiledEffect,
        faceIndex: Int,
        nodeIndex: Int,
        model: GlbLoader.GlbModel
    ): GlbPoseState {
        if (poseStatesPackageId != effect.packageId) {
            poseStates.clear()
            poseStatesPackageId = effect.packageId
        }
        val key = "${effect.packageId}|$faceIndex|$nodeIndex"
        val nodeCount = model.nodes.size
        val existing = poseStates[key]
        if (existing != null && existing.nodeCount == nodeCount) return existing
        val created = GlbPoseState(nodeCount)
        poseStates[key] = created
        return created
    }

    private fun clearPoseStates() {
        poseStates.clear()
        poseStatesPackageId = null
    }
    private val viewProjectionMatrix = FloatArray(16)
    private val nodeMvp = FloatArray(16)
    private val captureScreenTransferScratch = FloatArray(4)
    private val scratchNodeMat = FloatArray(16)

    // Last tier texture cap applied to the cache; used to evict superseded sizes when it falls.
    private var lastAppliedTextureCap: Int = Int.MAX_VALUE

    @Volatile
    var areGlResourcesAllocated: Boolean = false
        private set

    @Volatile
    var allocatedContextGeneration: Int = -1
        private set

    enum class RenderPass {
        CAMERA_FRAME,
        CAMERA_PIXEL_PASSES,
        CLEAR_DEPTH,
        OCCLUDERS,
        OPAQUE_NODES,
        TRANSPARENT_NODES,
        POST_NODES,
        CAPTURE_SCREEN_NODES,
        OVERLAY_NODES,
        FINAL_OUTPUT
    }

    // Pre-allocated node index arrays for zero-allocation pass sorting
    private val cameraPixelIndices = IntArray(MAX_SCENE_NODES)
    private val opaqueIndices = IntArray(MAX_SCENE_NODES)
    // R4c: opaque sub-list for `blend: "mask"` geometry (discard), drawn after discard-free core.
    private val opaqueMaskIndices = IntArray(MAX_SCENE_NODES)
    private val transparentIndices = IntArray(MAX_SCENE_NODES)
    private val postIndices = IntArray(MAX_SCENE_NODES)
    private val capturePostScreenIndices = IntArray(MAX_SCENE_NODES)
    private val overlayIndices = IntArray(MAX_SCENE_NODES)
    // Reused for each additional face instance (shared-effect multi-face).
    private val instanceNodeIndices = IntArray(MAX_SCENE_NODES)
    private val instanceOpaqueMaskIndices = IntArray(MAX_SCENE_NODES)

    private val passOrderScratch = ArrayList<RenderPass>(12)
    val lastPassOrder: List<RenderPass>
        get() = passOrderScratch

    private val executedPassNodeIdsScratch = ArrayList<String>(16)
    val lastExecutedPassNodeIds: List<String>
        get() = executedPassNodeIdsScratch

    private val skippedPassNodeIdsScratch = ArrayList<String>(8)
    val lastSkippedPassNodeIds: List<String>
        get() = skippedPassNodeIdsScratch

    private val executedPassRecordsScratch = ArrayList<PassExecutionRecord>(16)
    val lastExecutedPassRecords: List<PassExecutionRecord>
        get() = executedPassRecordsScratch

    private val renderedNodeIdsScratch = ArrayList<String>(MAX_SCENE_NODES)
    val lastRenderedNodeIds: List<String>
        get() = renderedNodeIdsScratch

    // SS-P2: Stage 7b (CAPTURE_SCREEN_NODES) telemetry.
    private val captureScreenNodeIdsScratch = ArrayList<String>(MAX_SCENE_NODES)
    val lastCaptureScreenNodeIds: List<String>
        get() = captureScreenNodeIdsScratch
    var lastRenderedCaptureScreenCount: Int = 0
        private set
    var lastCaptureScreenVisualConfig: RuntimeVisualConfig? = null
        private set

    // R1.2b: non-scene camera prepass telemetry.
    private val prepassRenderedNodeIdsScratch = ArrayList<String>(MAX_SCENE_NODES)
    val lastPrepassRenderedNodeIds: List<String>
        get() = prepassRenderedNodeIdsScratch

    /**
     * R1.3c: per-camera, per-face prepass telemetry. `faceOrder` is the render order in the prepass
     * (0 = primary, then additional instances); `faceIndex` is the tracking slot.
     */
    data class PrepassFaceRecord(
        val cameraId: String,
        val faceOrder: Int,
        val faceIndex: Int,
        val renderedNodeIds: List<String>
    )

    private val prepassFaceRecordsScratch =
        ArrayList<PrepassFaceRecord>(RenderGraphContract.MAX_CAMERAS * MultiFaceSupport.MAX_SUPPORTED_FACES)
    val lastPrepassFaceRecords: List<PrepassFaceRecord>
        get() = prepassFaceRecordsScratch

    /** Total face renders across all non-scene cameras this frame. */
    var lastPrepassFaceRenderCount: Int = 0
        private set

    private val prepassFaceNodeIdsScratch = ArrayList<String>(MAX_SCENE_NODES)

    /** R1.3: the projection actually used for each camera this frame (scene + prepass). */
    data class CameraProjectionRecord(
        val cameraId: String,
        val type: CameraType,
        val orthographicSize: Float
    )

    private val cameraProjectionRecordsScratch =
        ArrayList<CameraProjectionRecord>(RenderGraphContract.MAX_CAMERAS)
    val lastCameraProjections: List<CameraProjectionRecord>
        get() = cameraProjectionRecordsScratch

    /** R1.3: projection type used by the main scene camera this frame. */
    var lastSceneProjectionType: CameraType = CameraType.PERSPECTIVE
        private set

    /**
     * R1.3: per-camera post execution, in execution order (prepass cameras first, scene camera
     * last). Each record is the layer-filtered post nodes that ran into that camera's target.
     */
    data class CameraPostRecord(val cameraId: String, val executedNodeIds: List<String>)

    private val cameraPostRecordsScratch = ArrayList<CameraPostRecord>(RenderGraphContract.MAX_CAMERAS)
    val lastCameraPostRecords: List<CameraPostRecord>
        get() = cameraPostRecordsScratch

    /**
     * R1.3d: per-camera overlay execution, in execution order (prepass cameras first, scene camera
     * last). Each record is the layer-filtered overlay nodes that ran into that camera's target.
     */
    data class CameraOverlayRecord(val cameraId: String, val executedNodeIds: List<String>)

    private val cameraOverlayRecordsScratch =
        ArrayList<CameraOverlayRecord>(RenderGraphContract.MAX_CAMERAS)
    val lastCameraOverlayRecords: List<CameraOverlayRecord>
        get() = cameraOverlayRecordsScratch

    var lastFrameContext: DeterministicFrameContext = DeterministicFrameContext.DEFAULT
        private set

    var lastRenderedCameraPixelCount: Int = 0
        private set
    var lastRenderedOpaqueCount: Int = 0
        private set
    var lastRenderedTransparentCount: Int = 0
        private set
    var lastRenderedOccluderCount: Int = 0
        private set
    var lastRenderedPostCount: Int = 0
        private set
    var lastRenderedOverlayCount: Int = 0
        private set
    /** A09/R2: overlays rendered into the scene/Capture pass (`render`), 0 when separated. */
    var lastSceneOverlayCount: Int = 0
        private set
    /** A09/R2: overlays rendered into the separate display-only target (`renderOverlayOnly`). */
    var lastOverlayOnlyPassCount: Int = 0
        private set

    /** A03: executable-plan observability recorded on the last rendered frame. */
    var lastBoundExecutionPlanId: String? = null
        private set
    var lastBoundVariantId: String? = null
        private set
    private val drawnModelAssetIdsScratch = ArrayList<String>(8)
    val lastDrawnModelAssetIds: List<String> get() = drawnModelAssetIdsScratch
    private val drawnSpriteAssetIdsScratch = ArrayList<String>(8)
    val lastDrawnSpriteAssetIds: List<String> get() = drawnSpriteAssetIdsScratch
    private val drawnOverlayAssetIdsScratch = ArrayList<String>(8)
    val lastDrawnOverlayAssetIds: List<String> get() = drawnOverlayAssetIdsScratch
    private val drawnMaterialTemplatesScratch = LinkedHashMap<String, String>(8)
    val lastDrawnMaterialTemplates: Map<String, String> get() = drawnMaterialTemplatesScratch

    /** A09/A01: immutable frame visual config & bound plan observability for overlay rendering. */
    var lastOverlayVisualConfig: RuntimeVisualConfig? = null
        private set
    var lastOverlayBoundPlanId: String? = null
        private set
    var lastOverlayBoundVariantId: String? = null
        private set

    /** R3: true when the multisample scene target was resolved this frame. */
    var lastSceneMsaaResolved: Boolean = false
        private set

    /** R4c: true when the scene camera rendered with logarithmic depth this frame. */
    var lastLogDepthEnabled: Boolean = false
        private set

    /** R4c: `1 / log2(1 + far)` bound as `uLogDepthFC`; 0 in regular mode. */
    var lastLogDepthFarScale: Float = 0f
        private set

    private var activeLogDepthEnabled: Boolean = false
    private var activeLogDepthFarScale: Float = 0f

    /**
     * Category 10 W4 (P-W4.0): independent camera-source texture for facial transfer. Never the
     * active scene render target (live: camera copy; photo: separate base-photo copy).
     */
    private var activeCameraColorTextureId: Int = 0
    private var activeCameraColorTextureIsExternalOes: Boolean = false

    /** A01: immutable visual config resolved for the current frame. */
    private var activeFrameVisualConfig: RuntimeVisualConfig? = null

    /** Category 10 W4 (P-W4.0): true when the transfer source would alias the active scene target. */
    var lastFacialTransferSourceRejected: Boolean = false
        private set

    // R5: rigid-only TAA state and telemetry.
    private val taaPreviousViewProjection = FloatArray(16)
    private var taaHasPreviousFrame: Boolean = false
    private val taaPreviousWorldMatrices = FloatArray(MAX_SCENE_NODES * 16)
    private val taaPreviousWorldValid = BooleanArray(MAX_SCENE_NODES)
    private var taaFrameIndex: Int = 0
    private var taaNear: Float = 0.1f
    private var taaFar: Float = 1000f
    private var taaResolvedThisFrame: Boolean = false
    private var taaLastKey: String? = null
    private var taaLastWidth: Int = 0
    private var taaLastHeight: Int = 0
    private var taaLastContext: Int = -1
    private var taaEffect: CompiledEffect? = null
    private var taaEvaluator: SceneEvaluator? = null
    private var taaSceneCamera: CompiledCamera? = null
    private var taaSceneFboId: Int = 0
    private var taaSceneColorTexId: Int = 0
    private var taaSceneDepthTexId: Int = 0
    private val taaCurrentMvp = FloatArray(16)
    private val taaPreviousMvp = FloatArray(16)

    // R7: four-layer OIT state.
    private val oitEligibleNodes = BooleanArray(MAX_SCENE_NODES)
    private var activeOitPass: Int = -1
    private var activeOitPrevDepthTexId: Int = 0
    private var activeOitInvW: Float = 0f
    private var activeOitInvH: Float = 0f

    var lastOitActive: Boolean = false
        private set
    var lastOitResolved: Boolean = false
        private set
    var lastOitDrawCount: Int = 0
        private set
    private val taaCurrentRoot = FloatArray(16)
    private val taaPreviousRoot = FloatArray(16)

    var lastTaaActive: Boolean = false
        private set
    var lastTaaJitterX: Float = 0f
        private set
    var lastTaaJitterY: Float = 0f
        private set
    var lastTaaHistoryGeneration: Int = 0
        private set
    var lastTaaResetReason: String? = null
        private set
    var lastTaaVelocityDrawCount: Int = 0
        private set

    /**
     * Category 9 Phase 3: owner-scoped target estimate outside `RtPool` — TAA velocity/resolve/history
     * plus the OIT layer set. MSAA is owned by the composition surface and added there. `0` is a valid
     * estimate (no such targets allocated); the telemetry layer distinguishes it from `UNAVAILABLE`.
     */
    val ownerTargetBytes: Long
        get() = taa.estimatedTargetBytes + oit.estimatedTargetBytes

    /**
     * Releases targets whose feature is currently inactive. Must run on the GL thread; callers on
     * another thread queue it via `GLSurfaceView.queueEvent`.
     *
     * [expectedContextGeneration] is the generation observed when the release was requested. If the
     * EGL context was lost in between, the handles belong to the old context and the trim is a no-op:
     * issuing `glDelete*` against the new context is the context-loss invalid-delete failure class
     * this guard prevents.
     *
     * @return the estimated bytes released.
     */
    fun trimIdlePostTargets(expectedContextGeneration: Int): Long {
        if (resourceOwner.contextGeneration != expectedContextGeneration) return 0L
        var released = 0L
        if (!lastTaaActive) {
            released += taa.trimIdleTargets(resourceOwner, expectedContextGeneration)
        }
        if (!lastOitActive) {
            released += oit.trimIdleTargets(resourceOwner, expectedContextGeneration)
        }
        return released
    }

    /**
     * EMERGENCY/SHUTDOWN: invalidate temporal state so the first frame after the suspension resumes
     * without blending history from before the pause. Runs on the GL thread from `onDrawFrame`.
     */
    fun onWorkloadSuspended() {
        taa.clearHistory()
        taaLastKey = null
        lastTaaActive = false
        lastOitActive = false
    }

    var lastTaaResolved: Boolean = false
        private set

    /** R6: effective scene AA sample count (1 when TAA/disabled). */
    var lastResolvedAaSamples: Int = 1
        private set

    /** R6: RT/AA telemetry for the HUD and diagnostics. */
    data class RenderDiagnostics(
        val renderTargetCount: Int,
        val totalRenderTargetBytes: Long,
        val sceneSamples: Int,
        val antiAliasing: AntiAliasingMode,
        val taaActive: Boolean,
        val taaHistoryGeneration: Int,
        val depthTextureId: Int,
        /** R7: peeled OIT layers composited this frame (0 when OIT is off or fell back). */
        val oitLayers: Int = 0
    ) {
        fun toHudLine(): String {
            val mb = totalRenderTargetBytes / (1024.0 * 1024.0)
            val aa = when (antiAliasing) {
                AntiAliasingMode.TAA -> if (taaActive) "TAA" else "TAA(off)"
                AntiAliasingMode.MSAA -> "MSAA ${sceneSamples}x"
                else -> "off"
            }
            val oit = if (oitLayers > 0) "${oitLayers}L" else "off"
            return "RTs: $renderTargetCount • ${"%.1f".format(mb)}MB • AA: $aa • " +
                "TAA hist: $taaHistoryGeneration • OIT: $oit"
        }
    }

    fun diagnosticsSnapshot(): RenderDiagnostics {
        val aa = when {
            lastTaaActive -> AntiAliasingMode.TAA
            lastResolvedAaSamples > 1 -> AntiAliasingMode.MSAA
            else -> AntiAliasingMode.DISABLED
        }
        return try {
            RenderDiagnostics(
                renderTargetCount = rtPool.totalAllocatedTargets,
                totalRenderTargetBytes = rtPool.totalAllocatedBytes,
                sceneSamples = lastResolvedAaSamples,
                antiAliasing = aa,
                taaActive = lastTaaActive,
                taaHistoryGeneration = lastTaaHistoryGeneration,
                depthTextureId = post.lastResolvedDepthTextureId,
                oitLayers = if (lastOitResolved) oit.lastLayersRendered else 0
            )
        } catch (_: Throwable) {
            RenderDiagnostics(0, 0L, 1, AntiAliasingMode.DISABLED, false, 0, 0)
        }
    }

    private var activeSceneResolveFboId: Int = 0
    private var activeSceneMsaaFboId: Int = 0
    private var activeSceneMsaaSamples: Int = 1
    private var sceneMsaaResolvedThisFrame: Boolean = false

    var viewportWidth: Int = 1080
        private set
    var viewportHeight: Int = 1920
        private set
    var lastUsedFovYViewDeg: Float = 60.0f
        private set

    fun init() {
        resourceOwner.bindGlThread()
        val currentGen = resourceOwner.contextGeneration
        if (areGlResourcesAllocated && allocatedContextGeneration == currentGen) {
            return
        }
        materials.init()
        resourceOwner.trackProgram(materials.programUnlit)
        resourceOwner.trackProgram(materials.programLambert)
        resourceOwner.trackProgram(materials.programPbr)
        resourceOwner.trackProgram(materials.programFaceTexture)
        resourceOwner.trackProgram(materials.programFaceTextureTransfer)
        resourceOwner.trackProgram(materials.programOccluder)
        resourceOwner.trackProgram(materials.programUnlitLog)
        resourceOwner.trackProgram(materials.programLambertLog)
        resourceOwner.trackProgram(materials.programPbrLog)
        resourceOwner.trackProgram(materials.programFaceTextureLog)
        resourceOwner.trackProgram(materials.programFaceTextureTransferLog)
        resourceOwner.trackProgram(materials.programOccluderLog)
        // R7: the peel variants are owned by the registry too, so they must be tracked for release.
        resourceOwner.trackProgram(materials.programUnlitOit)
        resourceOwner.trackProgram(materials.programLambertOit)
        resourceOwner.trackProgram(materials.programPbrOit)
        sprites.init(resourceOwner)
        faceMesh.init(resourceOwner)
        regionMask.init(resourceOwner)
        recolor.init(resourceOwner)
        occluder.init(resourceOwner)
        post.init(resourceOwner)
        taa.init(resourceOwner)
        oit.init(resourceOwner)
        warmShaders()
        areGlResourcesAllocated = true
        allocatedContextGeneration = currentGen
        Log.i(TAG, "RenderGraph initialized GLES 3.0 multi-pass pipeline (generation=$currentGen)")
    }

    fun resize(width: Int, height: Int) {
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
    }

    /**
     * Restores all GPU resources (shader programs, static VBOs/VAOs, cached textures, and
     * active effect GLB models/textures) on the GL thread after an EGL/OpenGL context loss
     * or surface recreation (README Section 11.4, 14 & 21 Step 7).
     */
    fun onContextRecreated(activeEffect: CompiledEffect? = null, tierMaxTexSize: Int = 1024) {
        resourceOwner.bindGlThread()
        // 1. Discard dead-context handles without issuing invalid glDelete* calls on the new context
        rtPool.discardAllReferences()
        resourceOwner.onContextLost()
        val newGen = resourceOwner.contextGeneration
        modelCache.onContextLost()
        clearPoseStates()

        // 2. Re-compile and link shader programs and static renderer buffers on the new context
        materials.init()
        resourceOwner.trackProgram(materials.programUnlit)
        resourceOwner.trackProgram(materials.programLambert)
        resourceOwner.trackProgram(materials.programPbr)
        resourceOwner.trackProgram(materials.programFaceTexture)
        resourceOwner.trackProgram(materials.programFaceTextureTransfer)
        resourceOwner.trackProgram(materials.programOccluder)
        resourceOwner.trackProgram(materials.programUnlitLog)
        resourceOwner.trackProgram(materials.programLambertLog)
        resourceOwner.trackProgram(materials.programPbrLog)
        resourceOwner.trackProgram(materials.programFaceTextureLog)
        resourceOwner.trackProgram(materials.programFaceTextureTransferLog)
        resourceOwner.trackProgram(materials.programOccluderLog)
        // R7: the peel variants are owned by the registry too, so they must be tracked for release.
        resourceOwner.trackProgram(materials.programUnlitOit)
        resourceOwner.trackProgram(materials.programLambertOit)
        resourceOwner.trackProgram(materials.programPbrOit)
        sprites.init(resourceOwner)
        faceMesh.init(resourceOwner)
        regionMask.init(resourceOwner)
        recolor.init(resourceOwner)
        occluder.init(resourceOwner)
        post.init(resourceOwner)
        taa.onContextLost()
        taa.init(resourceOwner)
        oit.onContextLost()
        oit.init(resourceOwner)
        beautyOcclusionGate.onContextLost()
        warmShaders()

        // 3. Re-upload cached textures from disk / staged entries
        textures.onContextLostAndRecreate(reuploadImmediately = true)

        // 4. Restore active effect GLB models and textures so rendering resumes immediately
        if (activeEffect != null) {
            restoreEffectResourcesOnGlThread(activeEffect, tierMaxTexSize)
        }
        areGlResourcesAllocated = true
        allocatedContextGeneration = newGen
        Log.i(TAG, "RenderGraph restored all GPU resources after context recreation (generation=$newGen)")
    }

    /**
     * Ensures textures and GLB models in `effect`'s authoritative resource closure are loaded on
     * the current GL context. For plan-bound effects ([CompiledEffect.executionClosure] != null),
     * unselected assets are never loaded or restored.
     */
    fun restoreEffectResourcesOnGlThread(effect: CompiledEffect, tierMaxTexSize: Int = 1024) {
        resourceOwner.bindGlThread()
        val closure = effect.executionClosure
        for (asset in effect.assets.values) {
            if (closure != null && !closure.containsAsset(asset.id)) continue
            val file = File(asset.localPath)
            when (asset.type) {
                "texture", "mask", "image", "lut" -> {
                    if (file.exists()) {
                        val isLut = PostRenderer.isAssetUsedAsLut(effect, asset.id)
                        textures.getOrLoad(asset.localPath, tierMaxTexSize, isLut = isLut)
                    }
                }
                "model", "glb" -> {
                    preloadModelOnGlThread(asset.id, file)
                }
            }
        }
    }

    fun getLoadedModelCount(): Int = modelCache.residentCount

    /** A02: readiness by physical resource identity; false for missing/failed/empty models. */
    fun isModelResourceLoaded(localPath: String): Boolean = modelCache.isLoaded(File(localPath))

    /**
     * Warms all engine shader programs on the GL thread so a filter's first frame never hitches.
     */
    fun warmShaders() {
        if (materials.programUnlit != 0) GLES30.glUseProgram(materials.programUnlit)
        if (materials.programLambert != 0) GLES30.glUseProgram(materials.programLambert)
        if (materials.programPbr != 0) GLES30.glUseProgram(materials.programPbr)
        if (materials.programFaceTexture != 0) GLES30.glUseProgram(materials.programFaceTexture)
        if (materials.programFaceTextureTransfer != 0) GLES30.glUseProgram(materials.programFaceTextureTransfer)
        if (materials.programOccluder != 0) GLES30.glUseProgram(materials.programOccluder)
        if (materials.programUnlitLog != 0) GLES30.glUseProgram(materials.programUnlitLog)
        if (materials.programLambertLog != 0) GLES30.glUseProgram(materials.programLambertLog)
        if (materials.programPbrLog != 0) GLES30.glUseProgram(materials.programPbrLog)
        if (materials.programFaceTextureLog != 0) GLES30.glUseProgram(materials.programFaceTextureLog)
        if (materials.programFaceTextureTransferLog != 0) GLES30.glUseProgram(materials.programFaceTextureTransferLog)
        if (materials.programOccluderLog != 0) GLES30.glUseProgram(materials.programOccluderLog)
        recolor.warmShaders()
        post.warmShaders()
        GLES30.glUseProgram(0)
    }

    /**
     * Preloads a GLB model on the GL thread as part of distributed PackagePreloader uploads.
     * Any model loaded under an older contextGeneration is treated as invalid and rebuilt on demand.
     */
    @Suppress("UNUSED_PARAMETER")
    fun preloadModelOnGlThread(assetId: String, file: File): Boolean = modelCache.preload(file)

    private fun trackGlbModelResources(model: GlbLoader.GlbModel) {
        for (m in model.meshes) {
            resourceOwner.trackVao(m.vao)
            resourceOwner.trackBuffer(m.vbo)
            resourceOwner.trackBuffer(m.ibo)
            if (m.skinVbo != 0) resourceOwner.trackBuffer(m.skinVbo)
            if (m.morphPositionVbo != 0) resourceOwner.trackBuffer(m.morphPositionVbo)
        }
        for (t in model.textures) {
            resourceOwner.trackTexture(t)
        }
    }

    /**
     * Marks every GL handle owned by this graph as belonging to a dead surface/context, **without
     * issuing any GL call**. Called from `onSurfaceDestroyed`, where there may be no current
     * context. The next `onSurfaceCreated`/`renderFrame` sees `areGlResourcesAllocated == false`
     * and restores through [onContextRecreated] exactly once.
     *
     * This is the BUG-01 context-generation guard: a surface destroy must not leave the graph
     * claiming that handles from the old context are still valid.
     */
    fun markSurfaceLost() {
        rtPool.discardAllReferences()
        modelCache.onContextLost()
        clearPoseStates()
        taa.onContextLost()
        oit.onContextLost()
        beautyOcclusionGate.onContextLost()
        areGlResourcesAllocated = false
        allocatedContextGeneration = -1
    }

    fun release() {
        resourceOwner.bindGlThread()
        if (!areGlResourcesAllocated && modelCache.residentCount == 0 && textures.size() == 0 && rtPool.totalAllocatedTargets == 0) {
            return
        }
        rtPool.releaseAll(resourceOwner)
        materials.release()
        textures.releaseAll()
        sprites.release(resourceOwner)
        faceMesh.release(resourceOwner)
        regionMask.release(resourceOwner)
        recolor.release(resourceOwner)
        occluder.release(resourceOwner)
        post.release(resourceOwner)
        taa.release(resourceOwner)
        oit.release(resourceOwner)
        beautyOcclusionGate.release(resourceOwner)
        modelCache.releaseAll()
        clearPoseStates()
        resourceOwner.releaseAll()
        areGlResourcesAllocated = false
        allocatedContextGeneration = -1
    }

    /**
     * Executes `effect.passGraph` (which defaults to the 9-stage canonical PassGraph when no custom
     * `"passes"` array is declared in the manifest):
     * 1. Camera frame (`CAMERA_FRAME`)
     * 2. Camera-pixel passes (`CAMERA_PIXEL_PASSES`: `faceMesh` paint, `eyeColor`) — before 3D occluders/models
     * 3. Clear depth (`CLEAR_DEPTH`)
     * 4. Occluders (`OCCLUDERS`: depth-only `faceMesh`, `ellipsoid`, `box`, `noseBridge`, `customMesh`)
     * 5. Opaque 3D/2D nodes (`OPAQUE_NODES`)
     * 6. Alpha lenses / transparent 3D/2D props (`TRANSPARENT_NODES`, sorted by renderOrder, then depth)
     * 7. Post-processing nodes (`POST_NODES`, sorted by renderOrder)
     * 8. Screen-space overlay nodes (`OVERLAY_NODES`, sorted by renderOrder)
     * 9. Final output (`FINAL_OUTPUT`)
     */
    @JvmOverloads
    fun render(
        effect: CompiledEffect,
        faceState: FaceState,
        evaluator: SceneEvaluator,
        viewportWidth: Int = this.viewportWidth,
        viewportHeight: Int = this.viewportHeight,
        governor: PerformanceGovernor? = null,
        frameContext: DeterministicFrameContext = DeterministicFrameContext.DEFAULT,
        visualConfig: RuntimeVisualConfig? = null,
        additionalInstances: List<FaceRenderInstance> = emptyList(),
        /**
         * R2: when false, the `OVERLAY_NODES` stage is recorded but draws nothing. The composition
         * surface renders those nodes into a separate display-only Overlay target instead.
         */
        renderOverlayNodes: Boolean = true,
        /**
         * R1.2 explicit resource binding. `sceneFboId`/`sceneColorTexId` identify the scene target;
         * `cameraColorTextureId` is the sampleable 2D camera copy used by `$camera` reads. Zero
         * means "not provided" and declared reads that need them fail closed on GL.
         */
        sceneFboId: Int = 0,
        sceneColorTexId: Int = 0,
        /** R4: sampleable scene depth texture for `$depth` reads (0 when unavailable). */
        sceneDepthTexId: Int = 0,
        cameraColorTextureId: Int = 0,
        cameraColorTextureIsExternalOes: Boolean = false,
        /** R3: multisample scene draw FBO. When non-zero, content renders here and resolves to
         * [sceneFboId] before post/presentation. */
        sceneMsaaFboId: Int = 0,
        sceneMsaaSamples: Int = 1,
        /**
         * R5: false for still capture. TAA needs temporal history; stills use a non-jittered frame
         * and fall back to MSAA sample selection instead.
         */
        allowTemporalFrame: Boolean = true
    ) {
        diagnoseNodeCapacity(effect, evaluator)
        resourceOwner.bindGlThread()
        modelCache.beginFrame()
        transientInvalidator.beginFrame()
        beautyOcclusionGate.beginFrame()
        activeSceneResolveFboId = sceneFboId
        activeSceneMsaaFboId = sceneMsaaFboId
        activeSceneMsaaSamples = sceneMsaaSamples
        taaSceneFboId = sceneFboId
        taaSceneColorTexId = sceneColorTexId
        taaSceneDepthTexId = sceneDepthTexId
        lastResolvedAaSamples = sceneMsaaSamples.coerceAtLeast(1)
        sceneMsaaResolvedThisFrame = false
        lastSceneMsaaResolved = false
        activeLogDepthEnabled = false
        activeLogDepthFarScale = 0f
        lastLogDepthEnabled = false
        lastLogDepthFarScale = 0f
        // Category 10 W4 (P-W4.0): transfer samples an independent camera-source texture; if the
        // supplied id aliases the scene colour attachment, fail closed to 0 (authored texture).
        activeCameraColorTextureIsExternalOes = cameraColorTextureIsExternalOes
        val aliasesSceneTarget = cameraColorTextureId != 0 &&
            (cameraColorTextureId == sceneColorTexId)
        lastFacialTransferSourceRejected = aliasesSceneTarget
        activeCameraColorTextureId = if (aliasesSceneTarget) 0 else cameraColorTextureId
        lastSceneProjectionType = CameraType.PERSPECTIVE
        lastTaaActive = false
        lastTaaJitterX = 0f
        lastTaaJitterY = 0f
        lastTaaVelocityDrawCount = 0
        lastTaaResolved = false
        taaResolvedThisFrame = false
        lastOitActive = false
        lastOitResolved = false
        lastOitDrawCount = 0
        activeOitPass = -1
        activeOitPrevDepthTexId = 0
        if (sceneMsaaFboId != 0) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sceneMsaaFboId)
        } else if (sceneFboId != 0) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sceneFboId)
        }
        this.viewportWidth = viewportWidth.coerceAtLeast(1)
        this.viewportHeight = viewportHeight.coerceAtLeast(1)
        this.lastFrameContext = frameContext
        // Drain pending deletions and step distributed texture uploads on the GL thread
        resourceOwner.drainPendingDeletions()
        textures.stepFrameUploads(maxUploadsPerFrame = 1)

        passOrderScratch.clear()
        executedPassNodeIdsScratch.clear()
        skippedPassNodeIdsScratch.clear()
        executedPassRecordsScratch.clear()
        renderedNodeIdsScratch.clear()
        captureScreenNodeIdsScratch.clear()
        lastRenderedCaptureScreenCount = 0
        lastCaptureScreenVisualConfig = null
        prepassRenderedNodeIdsScratch.clear()
        prepassFaceRecordsScratch.clear()
        prepassFaceNodeIdsScratch.clear()
        lastPrepassFaceRenderCount = 0
        cameraProjectionRecordsScratch.clear()
        cameraPostRecordsScratch.clear()
        cameraOverlayRecordsScratch.clear()
        lastRenderedCameraPixelCount = 0
        lastRenderedOccluderCount = 0
        lastRenderedOpaqueCount = 0
        lastRenderedTransparentCount = 0
        lastRenderedPostCount = 0
        lastRenderedOverlayCount = 0
        lastSceneOverlayCount = 0
        lastOverlayOnlyPassCount = 0
        lastOverlayVisualConfig = null
        lastOverlayBoundPlanId = null
        lastOverlayBoundVariantId = null
        lastBoundExecutionPlanId = effect.executionClosure?.planId
        lastBoundVariantId = effect.executionClosure?.variantId
        drawnModelAssetIdsScratch.clear()
        drawnSpriteAssetIdsScratch.clear()
        drawnOverlayAssetIdsScratch.clear()
        drawnMaterialTemplatesScratch.clear()
        post.clearExecutedPasses()
        regionMask.clearEvaluatedMasks()
        recolor.clearExecutedRecords()
        characterTransferFrameValid.fill(false)
        characterTransferMaxFaceIndex = -1
        contourTransferSlotValid.fill(false)
        contourTransferMaxFaceIndex = -1

        val isFaceTracked = faceState.isVisible && faceState.fadeWeight >= 0.001f
        val anyFaceTracked = isFaceTracked || additionalInstances.any {
            it.faceState.isVisible && it.faceState.fadeWeight >= 0.001f
        }
        val nodeLimit = nodeBound(effect.nodes.size, effect.nodes, evaluator)
        val nonSceneCameras = effect.renderResources.nonSceneCameras
        var hasVisibleFaceIndependentContent = false
        if (!anyFaceTracked) {
            for (i in 0 until nodeLimit) {
                val n = effect.nodes[i]
                if (!n.baseVisible) continue
                if (!effect.isNodeFaceIndependent(i)) continue
                val onSceneCamera = isNodeOnActiveCameraLayer(n, effect)
                val onNonSceneCamera = !onSceneCamera && nonSceneCameras.any { n.layer in it.layers }
                if (!onSceneCamera && !onNonSceneCamera) continue
                val nodeVisible = i < evaluator.isNodeVisible.size && evaluator.isNodeVisible[i]
                if (nodeVisible || n.captureScreenRect != null) {
                    hasVisibleFaceIndependentContent = true
                    break
                }
            }
        }
        if (!anyFaceTracked && !hasVisibleFaceIndependentContent) {
            return
        }

        GLES30.glViewport(0, 0, this.viewportWidth, this.viewportHeight)

        // All faces of one analysis frame share projection parameters. If the primary slot is not
        // visible, take them from the first visible additional instance.
        val projectionFaceState = if (isFaceTracked) {
            faceState
        } else {
            additionalInstances.firstOrNull {
                it.faceState.isVisible && it.faceState.fadeWeight >= 0.001f
            }?.faceState ?: faceState
        }

        // Compute Camera Perspective Projection Matrix using VISIBLE-VIEW FOV after FILL_CENTER
        val aspect = this.viewportWidth.toFloat() / this.viewportHeight.toFloat().coerceAtLeast(1f)
        val fovYViewDeg = projectionFaceState.projectionParams.visibleViewFovYDeg(aspect)
        lastUsedFovYViewDeg = fovYViewDeg
        // R1.1: an explicit renderGraph camera owns near/far. The implicit camera keeps the
        // per-face projection range so pre-R1 packages are byte-identical.
        val activeCamera = effect.renderResources.sceneCamera
        val usesExplicitCamera = !activeCamera.isImplicit
        val projectionNear = if (usesExplicitCamera) {
            activeCamera.near
        } else {
            projectionFaceState.projectionParams.near
        }
        val projectionFar = if (usesExplicitCamera) {
            activeCamera.far
        } else {
            projectionFaceState.projectionParams.far
        }
        buildCameraProjection(
            camera = activeCamera,
            aspectRatio = aspect,
            fovYDeg = fovYViewDeg,
            near = projectionNear,
            far = projectionFar,
            frontFacing = projectionFaceState.isFrontCamera,
            out = viewProjectionMatrix
        )
        lastSceneProjectionType = activeCamera.type

        val effectiveConfig = resolveFrameVisualConfig(effect, governor, visualConfig)
        activeFrameVisualConfig = effectiveConfig

        // R5: TAA is opt-in on the `$scene` target, canonical graph, perspective scene camera and a
        // temporal frame. Stills pass allowTemporalFrame=false and use the MSAA fallback instead.
        val taaRequested = effect.renderResources
            .renderTargets[CompiledRenderResources.SCENE_TARGET]?.antiAliasing == AntiAliasingMode.TAA
        val taaPolicyActive = taaRequested &&
            allowTemporalFrame &&
            usesExplicitCamera &&
            activeCamera.type == CameraType.PERSPECTIVE
        if (taaPolicyActive) {
            val key = "${effect.packageId}|${activeCamera.id}|" +
                "${projectionFaceState.isFrontCamera}|${activeCamera.near}|${activeCamera.far}"
            val sizeChanged = this.viewportWidth != taaLastWidth ||
                this.viewportHeight != taaLastHeight
            val contextChanged = resourceOwner.contextGeneration != taaLastContext
            if (taaLastKey == null || key != taaLastKey || sizeChanged || contextChanged) {
                val reason = when {
                    taaLastKey == null -> "taa_enable"
                    contextChanged -> "context_loss"
                    sizeChanged -> "resize"
                    else -> "filter_or_camera_change"
                }
                resetTaaHistoryInternal(reason)
                taaLastKey = key
                taaLastWidth = this.viewportWidth
                taaLastHeight = this.viewportHeight
                taaLastContext = resourceOwner.contextGeneration
            }
            val jitter = TaaPolicy.jitterPixels(taaFrameIndex++)
            lastTaaJitterX = jitter[0]
            lastTaaJitterY = jitter[1]
            // Column-major projection: adding to [8]/[9] shifts clip x/y by jitter*w (a constant
            // NDC offset for a perspective projection).
            viewProjectionMatrix[8] += jitter[0] * 2f / this.viewportWidth.toFloat()
            viewProjectionMatrix[9] += jitter[1] * 2f / this.viewportHeight.toFloat()
            taaNear = projectionNear
            taaFar = projectionFar
        } else if (taaLastKey != null) {
            taa.clearHistory()
            taaLastKey = null
        }
        lastTaaActive = taaPolicyActive
        if (!taaPolicyActive) {
            // P3.3: shed the idle TAA targets on the GL thread. `trimIdleTargets` is a no-op once
            // they are already free, and reactivation remains `ensureTargets`.
            taa.trimIdleTargets(resourceOwner, resourceOwner.contextGeneration)
        }
        // R7: OIT is opt-in on the scene camera (`oitLayers` non-empty) and needs the scene depth
        // texture as the first peel layer. Targets are validated/allocated at the transparent stage.
        // A peel variant must exist too: with none compiled, running the peel would write
        // undisrupted fragments into every layer (see `MaterialRegistry.oitProgramAvailableFor`).
        lastOitActive = activeCamera.oitLayers.isNotEmpty() &&
            usesExplicitCamera &&
            sceneDepthTexId != 0 &&
            materials.hasAnyOitProgram
        if (!lastOitActive) {
            // P3.3: mirror the TAA release for the opt-in four-layer peel.
            oit.trimIdleTargets(resourceOwner, resourceOwner.contextGeneration)
        }
        if (taaPolicyActive) {
            taaEffect = effect
            taaEvaluator = evaluator
            taaSceneCamera = activeCamera
        } else {
            taaEffect = null
            taaEvaluator = null
            taaSceneCamera = null
        }

        val nodes = effect.nodes
        val tierTexMaxSize = effectiveConfig.textureMaxSize
        if (tierTexMaxSize < lastAppliedTextureCap) {
            textures.evictOversized(tierTexMaxSize)
        }
        lastAppliedTextureCap = tierTexMaxSize
        val nodeCount = nodeBound(nodes.size, nodes, evaluator)

        // R1.2b / SS-07: non-scene cameras render their layer content into declared named RTs
        // before the scene camera pass. Run each camera when any face is tracked OR when it has
        // visible face-independent content (e.g. global post or screen-space overlay layers).
        if (nonSceneCameras.isNotEmpty()) {
            val savedVp = viewProjectionMatrix.copyOf()
            val savedW = viewportWidth
            val savedH = viewportHeight
            var ranAnyNonSceneCamera = false
            for (camera in nonSceneCameras) {
                if (!anyFaceTracked && !hasVisibleFaceIndependentNodesForCamera(camera, effect, evaluator, nodeCount)) {
                    continue
                }
                ranAnyNonSceneCamera = true
                renderCameraContent(
                    camera = camera,
                    effect = effect,
                    faceState = faceState,
                    evaluator = evaluator,
                    frameConfig = effectiveConfig,
                    tierTexMaxSize = tierTexMaxSize,
                    additionalInstances = additionalInstances
                )
            }
            if (ranAnyNonSceneCamera) {
                System.arraycopy(savedVp, 0, viewProjectionMatrix, 0, 16)
                this.viewportWidth = savedW
                this.viewportHeight = savedH
                GLES30.glBindFramebuffer(
                    GLES30.GL_FRAMEBUFFER,
                    when {
                        sceneMsaaFboId != 0 -> sceneMsaaFboId
                        sceneFboId != 0 -> sceneFboId
                        else -> 0
                    }
                )
                GLES30.glViewport(0, 0, savedW, savedH)
            }
        }

        // R4c: logarithmic depth is a scene-camera, canonical-graph opt-in (the validator enforces
        // the canonical-graph half). The implicit camera never selects it, so pre-R4c packages keep
        // the untouched linear programs and byte-identical output.
        activeLogDepthEnabled = usesExplicitCamera &&
            activeCamera.depthMode == DepthMode.LOGARITHMIC &&
            activeCamera.type == CameraType.PERSPECTIVE
        activeLogDepthFarScale = if (activeLogDepthEnabled) {
            MaterialRegistry.logDepthFarScale(projectionFar)
        } else {
            0f
        }
        lastLogDepthEnabled = activeLogDepthEnabled
        lastLogDepthFarScale = activeLogDepthFarScale

        // Partition visible renderable nodes into camera-pixel, opaque, transparent (alpha lenses/props),
        // post, capture post-post screen-space (Stage 7b), and display-only overlay arrays.
        var cameraPixelCount = 0
        var opaqueCount = 0
        var opaqueMaskCount = 0
        var transparentCount = 0
        var postCount = 0
        var capturePostScreenCount = 0
        var overlayCount = 0
        for (i in 0 until nodeCount) {
            val node = nodes[i]
            val isFaceIndependent = effect.isNodeFaceIndependent(i)
            val screenComp = node.effectiveScreenComposition(effect.materials)
            if ((node.captureScreenRect == null || !isFaceIndependent) && !evaluator.isNodeVisible[i]) continue
            if (!node.baseVisible) continue
            if (!isNodeOnActiveCameraLayer(node, effect)) continue

            when {
                node.type == "occluder" || node.type == "group" -> Unit
                node.type == "faceMesh" || node.type == "eyeColor" || node.type == "recolor" -> {
                    if (isFaceTracked) {
                        cameraPixelIndices[cameraPixelCount++] = i
                    }
                }
                node.type == "post" -> {
                    if (anyFaceTracked || isFaceIndependent) {
                        postIndices[postCount++] = i
                    }
                }
                screenComp != null && screenComp.target == com.example.engine.scene.ScreenCompositionTarget.DISPLAY_ONLY -> {
                    if (anyFaceTracked || isFaceIndependent) {
                        overlayIndices[overlayCount++] = i
                    }
                }
                screenComp != null &&
                    screenComp.target == com.example.engine.scene.ScreenCompositionTarget.CAPTURE &&
                    screenComp.stage == com.example.engine.scene.ScreenCompositionStage.POST_POST -> {
                    if (anyFaceTracked || isFaceIndependent) {
                        capturePostScreenIndices[capturePostScreenCount++] = i
                    }
                }
                else -> {
                    val isPrePostScreen = screenComp != null &&
                        screenComp.target == com.example.engine.scene.ScreenCompositionTarget.CAPTURE &&
                        screenComp.stage == com.example.engine.scene.ScreenCompositionStage.PRE_POST
                    if (isFaceTracked || (isPrePostScreen && (anyFaceTracked || isFaceIndependent))) {
                        val mat = ModelRenderer.resolvePrimaryModelMaterial(node, effect.materials)
                        when {
                            mat?.blend == "opaque" -> opaqueIndices[opaqueCount++] = i
                            isAlphaTestOpaqueNode(node, effect) -> opaqueMaskIndices[opaqueMaskCount++] = i
                            else -> {
                                transparentIndices[transparentCount++] = i
                                // R7: only props on the camera's `oitLayers` with an order-dependent
                                // alpha blend participate in the peel.
                                oitEligibleNodes[i] = OitPolicy.isEligibleNode(
                                    type = node.type,
                                    blend = mat?.blend,
                                    layer = node.layer,
                                    oitLayers = effect.renderResources.sceneCamera.oitLayers
                                ) && materials.oitProgramAvailableFor(node.type, mat?.template)
                            }
                        }
                    }
                }
            }
        }

        val passGraph = effect.passGraph
        val passNodes = passGraph.passes
        var canonicalCameraPixelNodesRendered = false
        var additionalCameraPixelNodesRendered = false
        var capturePostScreenStageExecuted = false
        for (pIdx in 0 until passNodes.size) {
            val passNode = passNodes[pIdx]
            if (!passGraph.isPassEnabled(passNode)) {
                skippedPassNodeIdsScratch.add(passNode.id)
                continue
            }

            val startNs = System.nanoTime()
            val trace = FrameTracing.shared
            trace.begin(FrameTraceSections.passSection(passNode.id))
            val effectiveScale = passGraph.resolveEffectiveScale(passNode, effectiveConfig)
            val resolvedParams = passGraph.resolvePassParams(passNode, effect.propertySlots, effectiveConfig)

            // Ensure any named render target ($rt:<name> or $mask:<id>) referenced by custom passes is leased from RtPool
            if (passGraph.isCustomManifestGraph) {
                for (readRef in passNode.parsedReads) {
                    if (readRef.kind == RenderTargetRef.TargetKind.MASK) {
                        val maskExpr = effect.maskDefs[readRef.identifier]
                            ?: RegionMaskPass.BUILTIN_MASKS[readRef.identifier]
                            ?: RegionMaskPass.MaskExpr.LandmarkLoop("face_oval")
                        regionMask.evaluateMaskToRtPool(
                            maskId = readRef.identifier,
                            expr = maskExpr,
                            faceState = faceState,
                            viewportWidth = this.viewportWidth,
                            viewportHeight = this.viewportHeight,
                            rtPool = rtPool,
                            propertySlots = effect.propertySlots,
                            scaleFactor = RtPool.RtScale.HALF.factor,
                            resourceOwner = resourceOwner
                        )
                    }
                }
                val writeRef = passNode.parsedWrites
                when (writeRef.kind) {
                    RenderTargetRef.TargetKind.NAMED_RT -> {
                        rtPool.acquireNamed(
                            name = writeRef.raw,
                            baseWidth = this.viewportWidth,
                            baseHeight = this.viewportHeight,
                            format = rtFormatFor(
                                effect.renderResources.renderTargets[writeRef.identifier]?.format
                            ),
                            scaleFactor = effectiveScale,
                            withDepth = false,
                            resourceOwner = resourceOwner
                        )
                    }
                    RenderTargetRef.TargetKind.MASK -> {
                        val maskExpr = effect.maskDefs[writeRef.identifier]
                            ?: RegionMaskPass.BUILTIN_MASKS[writeRef.identifier]
                            ?: RegionMaskPass.MaskExpr.LandmarkLoop("face_oval")
                        regionMask.evaluateMaskToRtPool(
                            maskId = writeRef.identifier,
                            expr = maskExpr,
                            faceState = faceState,
                            viewportWidth = this.viewportWidth,
                            viewportHeight = this.viewportHeight,
                            rtPool = rtPool,
                            propertySlots = effect.propertySlots,
                            scaleFactor = effectiveScale,
                            resourceOwner = resourceOwner
                        )
                    }
                    else -> Unit
                }
            }

            when (passNode.stageKind) {
                PassStageKind.CAMERA_FRAME -> {
                    passOrderScratch.add(RenderPass.CAMERA_FRAME)
                }
                PassStageKind.CAMERA_PIXEL_PASSES -> {
                    passOrderScratch.add(RenderPass.CAMERA_PIXEL_PASSES)
                    var passRenderedCameraPixelCount = 0
                    val isRecolorPassTemplate = passNode.templateId == "recolor@1" ||
                        passNode.templateId == "pass.recolor@1" ||
                        passNode.templateId == "pixel.recolor@1" ||
                        passNode.templateId == "eyeColor@1"
                    val isStandaloneRecolorPass = passGraph.isCustomManifestGraph &&
                        isFaceTracked &&
                        isRecolorPassTemplate &&
                        nodes.none { it.id == passNode.id }
                    var matchedCameraPixelNodeIdx = -1
                    if (passGraph.isCustomManifestGraph && cameraPixelCount > 0) {
                        for (k in 0 until cameraPixelCount) {
                            val idx = cameraPixelIndices[k]
                            if (nodes[idx].id == passNode.id) {
                                matchedCameraPixelNodeIdx = idx
                                break
                            }
                        }
                    }

                    val shouldRenderCanonicalCameraPixelNodes = if (!passGraph.isCustomManifestGraph) {
                        !canonicalCameraPixelNodesRendered
                    } else if (matchedCameraPixelNodeIdx >= 0) {
                        false
                    } else if (!isStandaloneRecolorPass) {
                        !canonicalCameraPixelNodesRendered
                    } else {
                        // Standalone recolor pass in a custom manifest graph: only render unmatched canonical
                        // cameraPixelIndices once if no pass in passNodes explicitly targets their IDs.
                        !canonicalCameraPixelNodesRendered && cameraPixelCount > 0 &&
                            (0 until cameraPixelCount).any { k ->
                                val nId = nodes[cameraPixelIndices[k]].id
                                passNodes.none { it.id == nId }
                            }
                    }

                    if (matchedCameraPixelNodeIdx >= 0) {
                        regionMask.renderRegionsToHalfResFbo(
                            faceState = faceState,
                            viewportWidth = this.viewportWidth,
                            viewportHeight = this.viewportHeight,
                            resourceOwner = resourceOwner
                        )
                        GLES30.glViewport(0, 0, this.viewportWidth, this.viewportHeight)
                        renderNode(matchedCameraPixelNodeIdx, effect, faceState, evaluator, tierTexMaxSize)
                        renderedNodeIdsScratch.add(nodes[matchedCameraPixelNodeIdx].id)
                        passRenderedCameraPixelCount += 1
                    } else if (shouldRenderCanonicalCameraPixelNodes) {
                        if (cameraPixelCount > 0) {
                            regionMask.renderRegionsToHalfResFbo(
                                faceState = faceState,
                                viewportWidth = this.viewportWidth,
                                viewportHeight = this.viewportHeight,
                                resourceOwner = resourceOwner
                            )
                            GLES30.glViewport(0, 0, this.viewportWidth, this.viewportHeight)
                        }
                        for (a in 1 until cameraPixelCount) {
                            val keyIdx = cameraPixelIndices[a]
                            val keyOrder = nodes[keyIdx].renderOrder
                            var b = a - 1
                            while (b >= 0) {
                                val cmpIdx = cameraPixelIndices[b]
                                if (nodes[cmpIdx].renderOrder <= keyOrder) break
                                cameraPixelIndices[b + 1] = cmpIdx
                                b--
                            }
                            cameraPixelIndices[b + 1] = keyIdx
                        }
                        for (k in 0 until cameraPixelCount) {
                            val idx = cameraPixelIndices[k]
                            if (passGraph.isCustomManifestGraph && passNodes.any { it.id == nodes[idx].id && it.id != passNode.id }) {
                                continue
                            }
                            renderNode(idx, effect, faceState, evaluator, tierTexMaxSize)
                            renderedNodeIdsScratch.add(nodes[idx].id)
                            passRenderedCameraPixelCount += 1
                        }
                        canonicalCameraPixelNodesRendered = true
                    }

                    // Shared-effect multi-face: faceMesh/eyeColor/recolor nodes for every additional
                    // face are drawn once in this stage, each with its own geometry/evaluator.
                    if (!additionalCameraPixelNodesRendered && additionalInstances.isNotEmpty()) {
                        for (instance in additionalInstances) {
                            passRenderedCameraPixelCount += renderCameraPixelInstance(
                                instance = instance,
                                nodeCount = nodeCount,
                                tierTexMaxSize = tierTexMaxSize
                            )
                        }
                        additionalCameraPixelNodesRendered = true
                    }

                    if (isStandaloneRecolorPass) {
                        val maskRefId = passNode.parsedReads.firstOrNull { it.kind == RenderTargetRef.TargetKind.MASK }?.identifier ?: "iris"
                        val cleanMaskId = maskRefId.removePrefix("\$mask:").trim().lowercase().replace('-', '_')
                        val maskExpr = effect.maskDefs[cleanMaskId]
                            ?: effect.maskDefs[maskRefId]
                            ?: RegionMaskPass.BUILTIN_MASKS[cleanMaskId]
                            ?: RegionMaskPass.BUILTIN_IRIS_MASK
                        val maskRt = regionMask.evaluateMaskToRtPool(
                            maskId = cleanMaskId,
                            expr = maskExpr,
                            faceState = faceState,
                            viewportWidth = this.viewportWidth,
                            viewportHeight = this.viewportHeight,
                            rtPool = rtPool,
                            propertySlots = effect.propertySlots,
                            scaleFactor = RtPool.RtScale.HALF.factor,
                            resourceOwner = resourceOwner
                        )
                        GLES30.glViewport(0, 0, this.viewportWidth, this.viewportHeight)
                        val synthNode = com.example.engine.scene.CompiledNode(
                            index = nodes.size + pIdx,
                            id = passNode.id,
                            parentIndex = -1,
                            tags = emptyList(),
                            type = "recolor",
                            anchor = null,
                            basePosition = floatArrayOf(0f, 0f, 0f),
                            baseRotation = floatArrayOf(0f, 0f, 0f, 1f),
                            baseScale = floatArrayOf(1f, 1f, 1f),
                            rotationFollow = "none",
                            materialId = null,
                            baseVisible = true,
                            baseOpacity = 1f,
                            renderOrder = pIdx,
                            faceMeshRegion = "\$mask:$cleanMaskId",
                            postEffect = "recolor@1",
                            postParams = resolvedParams
                        )
                        recolor.renderNode(
                            node = synthNode,
                            effect = effect,
                            faceState = faceState,
                            opacity = 1.0f,
                            viewportWidth = this.viewportWidth,
                            viewportHeight = this.viewportHeight,
                            maskTextureId = maskRt.texId
                        )
                        renderedNodeIdsScratch.add(passNode.id)
                        passRenderedCameraPixelCount += 1
                    }
                    lastRenderedCameraPixelCount += passRenderedCameraPixelCount
                }
                PassStageKind.CLEAR_DEPTH -> {
                    passOrderScratch.add(RenderPass.CLEAR_DEPTH)
                    GLES30.glDepthMask(true)
                    GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT)
                }
                PassStageKind.OCCLUDERS -> {
                    passOrderScratch.add(RenderPass.OCCLUDERS)
                    val occluderProgram = if (activeLogDepthEnabled && materials.programOccluderLog != 0) {
                        materials.programOccluderLog
                    } else {
                        materials.programOccluder
                    }
                    occluder.beginPass(
                        frontFacing = faceState.isFrontCamera,
                        logDepthEnabled = activeLogDepthEnabled,
                        logDepthFarScale = activeLogDepthFarScale
                    )
                    var occluderCount = 0
                    for (i in 0 until nodeCount) {
                        val node = nodes[i]
                        if (node.type == "occluder" && evaluator.isNodeVisible[i]) {
                            if (!node.baseVisible) continue
                            if (!isNodeOnActiveCameraLayer(node, effect)) continue

                            val worldOffset = i * 16
                            Matrix.multiplyMM(nodeMvp, 0, viewProjectionMatrix, 0, evaluator.worldMatrices, worldOffset)

                            val effectiveLatSegs = node.occluderSegments?.getOrNull(0) ?: 16

                            when (node.occluderShape) {
                                "ellipsoid" -> occluder.renderEllipsoid(nodeMvp, occluderProgram, effectiveLatSegs)
                                "faceMesh" -> occluder.renderFaceMesh(
                                    faceState = faceState,
                                    viewProjectionMatrix = viewProjectionMatrix,
                                    program = occluderProgram,
                                    pushBackFW = node.pushBackFW,
                                    viewportAspect = aspect
                                )
                                "box" -> occluder.renderBox(nodeMvp, occluderProgram)
                                "noseBridge" -> occluder.renderBox(nodeMvp, occluderProgram)
                                "customMesh" -> {
                                    val customAsset = node.modelAssetId?.let { effect.assets[it] }
                                    if (customAsset != null) {
                                        occluder.renderCustomMesh(
                                            assetPath = customAsset.localPath,
                                            mvpMatrix = nodeMvp,
                                            program = occluderProgram,
                                            resourceOwner = resourceOwner
                                        )
                                    }
                                }
                                else -> occluder.renderEllipsoid(nodeMvp, occluderProgram, effectiveLatSegs)
                            }
                            occluderCount++
                            renderedNodeIdsScratch.add(node.id)
                        }
                    }
                    for (instance in additionalInstances) {
                        occluderCount += renderOccluderInstance(
                            instance = instance,
                            nodeCount = nodeCount,
                            aspect = aspect
                        )
                    }
                    occluder.endPass()
                    lastRenderedOccluderCount = occluderCount
                }
                PassStageKind.OPAQUE_NODES -> {
                    passOrderScratch.add(RenderPass.OPAQUE_NODES)
                    // R4c: discard-free opaqueCore first, then the discard-based alpha-mask list.
                    sortOpaqueFrontToBack(opaqueIndices, opaqueCount, nodes, evaluator)
                    for (k in 0 until opaqueCount) {
                        val idx = opaqueIndices[k]
                        renderNode(idx, effect, faceState, evaluator, tierTexMaxSize)
                        renderedNodeIdsScratch.add(nodes[idx].id)
                    }
                    sortOpaqueFrontToBack(opaqueMaskIndices, opaqueMaskCount, nodes, evaluator)
                    for (k in 0 until opaqueMaskCount) {
                        val idx = opaqueMaskIndices[k]
                        renderNode(idx, effect, faceState, evaluator, tierTexMaxSize)
                        renderedNodeIdsScratch.add(nodes[idx].id)
                    }
                    var additionalOpaqueCount = 0
                    for (instance in additionalInstances) {
                        additionalOpaqueCount += renderNodeStageInstance(
                            instance = instance,
                            nodeCount = nodeCount,
                            transparent = false,
                            tierTexMaxSize = tierTexMaxSize
                        )
                    }
                    lastRenderedOpaqueCount = opaqueCount + opaqueMaskCount + additionalOpaqueCount
                    // P4.6b: opt-in, one-frame-late occlusion query over the conservative face
                    // region against the scene depth after opaque rendering. Canonical graph only;
                    // the result is read next frame and never waited on.
                    if (beautyOcclusionGate.enabled && !passGraph.isCustomManifestGraph &&
                        (sceneMsaaFboId != 0 || sceneDepthTexId != 0 ||
                            effect.renderResources.renderTargets[CompiledRenderResources.SCENE_TARGET]?.depthBuffer != DepthBufferMode.FORCE_OFF)
                    ) {
                        val queryTargetFbo = if (sceneMsaaFboId != 0) sceneMsaaFboId else sceneFboId
                        beautyOcclusionGate.issueQuery(
                            faceState = projectionFaceState,
                            regionMask = regionMask,
                            viewProjectionMatrix = viewProjectionMatrix,
                            viewportAspect = aspect,
                            targetFboId = queryTargetFbo
                        )
                    }
                }
                PassStageKind.TRANSPARENT_NODES -> {
                    passOrderScratch.add(RenderPass.TRANSPARENT_NODES)
                    for (a in 1 until transparentCount) {
                        val keyIdx = transparentIndices[a]
                        val keyOrder = nodes[keyIdx].renderOrder
                        val keyZ = evaluator.worldMatrices[keyIdx * 16 + 14]
                        var b = a - 1
                        while (b >= 0) {
                            val cmpIdx = transparentIndices[b]
                            val cmpOrder = nodes[cmpIdx].renderOrder
                            val cmpZ = evaluator.worldMatrices[cmpIdx * 16 + 14]
                            val shouldSwap = (cmpOrder > keyOrder) || (cmpOrder == keyOrder && cmpZ < keyZ)
                            if (!shouldSwap) break
                            transparentIndices[b + 1] = cmpIdx
                            b--
                        }
                        transparentIndices[b + 1] = keyIdx
                    }

                    // R7: four-layer OIT peel for the opted-in layers (alpha blends only).
                    // Non-eligible props keep the sorted pass; when OIT is off, unavailable, or the
                    // opt-in layers hold nothing peelable, this allocates nothing and is a no-op.
                    var oitEligibleCount = 0
                    for (k in 0 until transparentCount) {
                        if (oitEligibleNodes[transparentIndices[k]]) oitEligibleCount++
                    }
                    if (lastOitActive && oitEligibleCount > 0 &&
                        oit.ensureTargets(
                            this.viewportWidth, this.viewportHeight, sceneDepthTexId, resourceOwner
                        )
                    ) {
                        activeOitInvW = 1f / this.viewportWidth.toFloat()
                        activeOitInvH = 1f / this.viewportHeight.toFloat()
                        var draws = 0
                        for (layer in 0 until OitPolicy.MAX_LAYERS) {
                            if (!oit.beginLayer(layer)) break
                            activeOitPass = layer
                            activeOitPrevDepthTexId = oit.previousDepthTextureFor(layer)
                            for (k in 0 until transparentCount) {
                                val idx = transparentIndices[k]
                                if (!oitEligibleNodes[idx]) continue
                                renderNode(idx, effect, faceState, evaluator, tierTexMaxSize)
                                draws++
                            }
                        }
                        activeOitPass = -1
                        activeOitPrevDepthTexId = 0
                        // The composite must land in the framebuffer this pass is drawing into, so
                        // that an active MSAA resolve does not overwrite it.
                        val oitTarget = if (sceneMsaaFboId != 0) sceneMsaaFboId else sceneFboId
                        // Fail closed: only skip the peeled props in the sorted pass when something
                        // was actually peeled and composited. Otherwise they render there instead of
                        // vanishing.
                        if (draws > 0 && oit.composite(oitTarget)) {
                            lastOitResolved = true
                            lastOitDrawCount = draws
                            oit.invalidateTransientFramebuffers(transientInvalidator)
                        }
                    }

                    for (k in 0 until transparentCount) {
                        val idx = transparentIndices[k]
                        if (lastOitResolved && oitEligibleNodes[idx]) {
                            renderedNodeIdsScratch.add(nodes[idx].id)
                            continue
                        }
                        renderNode(idx, effect, faceState, evaluator, tierTexMaxSize)
                        renderedNodeIdsScratch.add(nodes[idx].id)
                    }
                    var additionalTransparentCount = 0
                    for (instance in additionalInstances) {
                        additionalTransparentCount += renderNodeStageInstance(
                            instance = instance,
                            nodeCount = nodeCount,
                            transparent = true,
                            tierTexMaxSize = tierTexMaxSize
                        )
                    }
                    lastRenderedTransparentCount = transparentCount + additionalTransparentCount
                }
                PassStageKind.POST_NODES -> {
                    passOrderScratch.add(RenderPass.POST_NODES)
                    resolveTaaIfNeeded()
                    resolveSceneMsaaIfNeeded()
                    // PostRenderer renders into the currently bound draw framebuffer. Bind the
                    // resolved scene target explicitly so a node/mask pass can never leave post
                    // output on another FBO (which would present/record a stale or black scene).
                    if (sceneFboId != 0) {
                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sceneFboId)
                        GLES30.glViewport(0, 0, this.viewportWidth, this.viewportHeight)
                    }
                    for (a in 1 until postCount) {
                        val keyIdx = postIndices[a]
                        val keyOrder = nodes[keyIdx].renderOrder
                        var b = a - 1
                        while (b >= 0) {
                            val cmpIdx = postIndices[b]
                            if (nodes[cmpIdx].renderOrder <= keyOrder) break
                            postIndices[b + 1] = cmpIdx
                            b--
                        }
                        postIndices[b + 1] = keyIdx
                    }

                    post.renderPass(
                        effect = effect,
                        postIndices = postIndices,
                        postCount = postCount,
                        viewportWidth = this.viewportWidth,
                        viewportHeight = this.viewportHeight,
                        resourceOwner = resourceOwner,
                        faceState = projectionFaceState,
                        regionMask = regionMask,
                        rtPool = rtPool,
                        textures = textures,
                        frameContext = frameContext,
                        postScales = resolvePostScales(effect, postIndices, postCount, effectiveConfig),
                        invalidator = transientInvalidator,
                        occlusionGate = beautyOcclusionGate,
                        visualConfig = effectiveConfig
                    )
                    lastRenderedPostCount = post.lastExecutedPasses.size
                    for (p in post.lastExecutedPasses) {
                        renderedNodeIdsScratch.add(p.nodeId)
                    }
                    if (cameraPostRecordsScratch.size < RenderGraphContract.MAX_CAMERAS) {
                        cameraPostRecordsScratch.add(
                            CameraPostRecord(
                                effect.renderResources.sceneCamera.id,
                                post.lastExecutedPasses.map { it.nodeId }
                            )
                        )
                    }
                    // SS-P2 Stage 7b: capture-integrated POST_POST screen-space composition runs
                    // once per frame directly into the resolved $scene target strictly after
                    // POST_NODES and before OVERLAY_NODES (0 extra RTs, 0 readbacks).
                    if (capturePostScreenCount > 0 && !capturePostScreenStageExecuted) {
                        executeCaptureScreenNodesStage(
                            effect = effect,
                            faceState = projectionFaceState,
                            evaluator = evaluator,
                            captureCount = capturePostScreenCount,
                            tierTexMaxSize = tierTexMaxSize,
                            sceneFboId = sceneFboId,
                            effectiveConfig = effectiveConfig
                        )
                        capturePostScreenStageExecuted = true
                    }
                }
                PassStageKind.CAPTURE_SCREEN_NODES -> {
                    if (capturePostScreenCount > 0 && !capturePostScreenStageExecuted) {
                        resolveTaaIfNeeded()
                        resolveSceneMsaaIfNeeded()
                        executeCaptureScreenNodesStage(
                            effect = effect,
                            faceState = projectionFaceState,
                            evaluator = evaluator,
                            captureCount = capturePostScreenCount,
                            tierTexMaxSize = tierTexMaxSize,
                            sceneFboId = sceneFboId,
                            effectiveConfig = effectiveConfig
                        )
                        capturePostScreenStageExecuted = true
                    }
                }
                PassStageKind.OVERLAY_NODES -> {
                    if (capturePostScreenCount > 0 && !capturePostScreenStageExecuted) {
                        resolveTaaIfNeeded()
                        resolveSceneMsaaIfNeeded()
                        executeCaptureScreenNodesStage(
                            effect = effect,
                            faceState = projectionFaceState,
                            evaluator = evaluator,
                            captureCount = capturePostScreenCount,
                            tierTexMaxSize = tierTexMaxSize,
                            sceneFboId = sceneFboId,
                            effectiveConfig = effectiveConfig
                        )
                        capturePostScreenStageExecuted = true
                    }
                    passOrderScratch.add(RenderPass.OVERLAY_NODES)
                    resolveTaaIfNeeded()
                    resolveSceneMsaaIfNeeded()
                    if (renderOverlayNodes) {
                        for (a in 1 until overlayCount) {
                            val keyIdx = overlayIndices[a]
                            val keyOrder = nodes[keyIdx].renderOrder
                            var b = a - 1
                            while (b >= 0) {
                                val cmpIdx = overlayIndices[b]
                                if (nodes[cmpIdx].renderOrder <= keyOrder) break
                                overlayIndices[b + 1] = cmpIdx
                                b--
                            }
                            overlayIndices[b + 1] = keyIdx
                        }
                        for (k in 0 until overlayCount) {
                            val idx = overlayIndices[k]
                            renderNode(idx, effect, faceState, evaluator, tierTexMaxSize)
                            renderedNodeIdsScratch.add(nodes[idx].id)
                        }
                        // Overlay nodes are screen-space (`SpriteRenderer.renderOverlay` ignores the
                        // face MVP/anchor), so they are a single full-frame pass, not per face.
                        lastSceneOverlayCount = overlayCount
                        lastRenderedOverlayCount = overlayCount
                        if (overlayCount > 0) {
                            lastOverlayVisualConfig = effectiveConfig
                            lastOverlayBoundPlanId = effect.executionClosure?.planId
                            lastOverlayBoundVariantId = effect.executionClosure?.variantId
                        }
                        if (overlayCount > 0 &&
                            cameraOverlayRecordsScratch.size < RenderGraphContract.MAX_CAMERAS
                        ) {
                            cameraOverlayRecordsScratch.add(
                                CameraOverlayRecord(
                                    effect.renderResources.sceneCamera.id,
                                    (0 until overlayCount).map { nodes[overlayIndices[it]].id }
                                )
                            )
                        }
                    } else {
                        lastSceneOverlayCount = 0
                        lastRenderedOverlayCount = 0
                    }
                }
                PassStageKind.FINAL_OUTPUT -> {
                    if (capturePostScreenCount > 0 && !capturePostScreenStageExecuted) {
                        resolveTaaIfNeeded()
                        resolveSceneMsaaIfNeeded()
                        executeCaptureScreenNodesStage(
                            effect = effect,
                            faceState = projectionFaceState,
                            evaluator = evaluator,
                            captureCount = capturePostScreenCount,
                            tierTexMaxSize = tierTexMaxSize,
                            sceneFboId = sceneFboId,
                            effectiveConfig = effectiveConfig
                        )
                        capturePostScreenStageExecuted = true
                    }
                    passOrderScratch.add(RenderPass.FINAL_OUTPUT)
                }
                PassStageKind.CUSTOM_PASS -> {
                    resolveTaaIfNeeded()
                    resolveSceneMsaaIfNeeded()
                    // Custom data-driven pass node (e.g. pass.lut@1, pass.grain@1, pass.sharpen@1, pass.skinSoften@1, pass.softFocus@1)
                    val executedCustom = post.renderCustomPass(
                        passNode = passNode,
                        resolvedParams = resolvedParams,
                        effect = effect,
                        viewportWidth = this.viewportWidth,
                        viewportHeight = this.viewportHeight,
                        effectiveScale = effectiveScale,
                        resourceOwner = resourceOwner,
                        faceState = projectionFaceState,
                        regionMask = regionMask,
                        rtPool = rtPool,
                        textures = textures,
                        frameContext = frameContext,
                        cameraColorTextureId = cameraColorTextureId,
                        cameraColorTextureIsExternalOes = cameraColorTextureIsExternalOes,
                        sceneColorTexId = sceneColorTexId,
                        sceneDepthTexId = sceneDepthTexId,
                        sceneFboId = sceneFboId
                    )
                    if (executedCustom) {
                        lastRenderedPostCount = post.lastExecutedPasses.size
                        renderedNodeIdsScratch.add(passNode.id)
                    }
                }
            }

            val elapsedMs = ((System.nanoTime() - startNs).coerceAtLeast(0L)) / 1_000_000f
            executedPassNodeIdsScratch.add(passNode.id)
            executedPassRecordsScratch.add(
                PassExecutionRecord(
                    passId = passNode.id,
                    stageKind = passNode.stageKind,
                    templateId = passNode.templateId,
                    reads = passNode.reads,
                    writes = passNode.writes,
                    effectiveScaleFactor = effectiveScale,
                    durationMs = elapsedMs,
                    resolvedParams = resolvedParams
                )
            )
            trace.end()
        }

        // Safety net: resolve TAA even when tier policy disabled the post/overlay/custom stages.
        resolveTaaIfNeeded()
        // P4.2: mask targets have no reader after the final pass for this frame; their contents are
        // re-evaluated before any later read. Named $rt:* outputs are deliberately not invalidated.
        rtPool.invalidateMaskTargets(transientInvalidator)
        // Return temporary frame targets to the pool without freeing GL allocations
        rtPool.endFrame()
    }

    /**
     * R2: renders only the `OVERLAY_NODES` stage into the caller-bound display-only Overlay target.
     *
     * Called after [render] with `renderOverlayNodes = false` for the capture/Live scene target, so
     * overlay content never reaches the recorded Capture target. The caller binds and clears the
     * Overlay FBO and sets its viewport; this method appends rendered ids to [lastRenderedNodeIds]
     * and updates [lastRenderedOverlayCount] without disturbing the main-pass counters.
     */
    /**
     * A01/A09: resolves the single immutable [RuntimeVisualConfig] for this frame or overlay pass
     * strictly from the explicit snapshot or bound [ExecutionPlan] + certified [RuntimeControlState].
     * Contains zero legacy tier adapter calls and never substitutes a hardcoded Tier A configuration.
     */
    private fun resolveFrameVisualConfig(
        effect: CompiledEffect,
        governor: PerformanceGovernor?,
        visualConfig: RuntimeVisualConfig?,
        executionPlan: com.example.engine.capability.ExecutionPlan? = null
    ): RuntimeVisualConfig {
        if (visualConfig != null) return visualConfig
        if (executionPlan != null) {
            return RuntimeVisualConfig.fromExecutionPlan(
                plan = executionPlan,
                controlState = governor?.runtimeControlStateFor(executionPlan)
            )
        }
        return RuntimeVisualConfig(
            planId = effect.executionClosure?.planId,
            variantId = effect.executionClosure?.variantId,
            textureMaxSize = effect.budgets.maxTextureDim
                ?.takeIf { it >= RuntimeVisualConfig.MIN_TEXTURE_MAX_SIZE }
                ?: RuntimeVisualConfig.DEFAULT_TEXTURE_MAX_SIZE
        )
    }

    /**
     * P4.1/X5.4: per-post-node scale aligned with [postIndices], resolved strictly from certified
     * runtime control `passScaleOverrides` on [visualConfig].
     */
    private fun resolvePostScales(
        effect: CompiledEffect,
        postIndices: IntArray,
        postCount: Int,
        visualConfig: RuntimeVisualConfig
    ): FloatArray {
        val scales = FloatArray(postCount)
        for (i in 0 until postCount) {
            val idx = postIndices[i]
            if (idx !in effect.nodes.indices) {
                scales[i] = 1f
                continue
            }
            val node = effect.nodes[idx]
            val effectName = PostRenderer.normalizeEffectName(node.postEffect ?: "")
            scales[i] = if (PostRenderer.isScalablePostEffect(effectName)) {
                visualConfig.resolvePostScale(node.id, effectName)
            } else {
                1f
            }
        }
        return scales
    }

    fun renderOverlayOnly(
        effect: CompiledEffect,
        faceState: FaceState,
        evaluator: SceneEvaluator,
        viewportWidth: Int = this.viewportWidth,
        viewportHeight: Int = this.viewportHeight,
        visualConfig: RuntimeVisualConfig? = null,
        governor: PerformanceGovernor? = null,
        executionPlan: com.example.engine.capability.ExecutionPlan? = null
    ): Int {
        resourceOwner.bindGlThread()
        this.viewportWidth = viewportWidth.coerceAtLeast(1)
        this.viewportHeight = viewportHeight.coerceAtLeast(1)
        drawnOverlayAssetIdsScratch.clear()

        // A01/A09: enforce the exact bound ExecutionPlan closure as the main scene pass.
        val boundEffect: CompiledEffect = if (effect.visualContract != null) {
            if (executionPlan != null) {
                if (effect.executionClosure?.planId == executionPlan.planId &&
                    effect.executionClosure.variantId == executionPlan.variantId
                ) {
                    effect
                } else {
                    when (val bound = com.example.engine.capability.ExecutionPlanBinder.bind(executionPlan, effect)) {
                        is com.example.engine.capability.ExecutionPlanBindingResult.Bound -> bound.effect
                        is com.example.engine.capability.ExecutionPlanBindingResult.Invalid -> {
                            Log.w(TAG, "Rejecting invalid execution plan '${executionPlan.planId}' in renderOverlayOnly: ${bound.reason}")
                            lastRenderedOverlayCount = 0
                            lastOverlayOnlyPassCount = 0
                            lastOverlayVisualConfig = null
                            lastOverlayBoundPlanId = null
                            lastOverlayBoundVariantId = null
                            return 0
                        }
                    }
                }
            } else if (effect.executionClosure != null) {
                effect
            } else {
                Log.w(TAG, "Rejecting unbound xfilter/4 effect '${effect.packageId}' in renderOverlayOnly")
                lastRenderedOverlayCount = 0
                lastOverlayOnlyPassCount = 0
                lastOverlayVisualConfig = null
                lastOverlayBoundPlanId = null
                lastOverlayBoundVariantId = null
                return 0
            }
        } else {
            effect
        }

        val effectiveConfig = resolveFrameVisualConfig(boundEffect, governor, visualConfig, executionPlan)
        activeFrameVisualConfig = effectiveConfig
        lastOverlayVisualConfig = effectiveConfig
        lastOverlayBoundPlanId = boundEffect.executionClosure?.planId ?: executionPlan?.planId
        lastOverlayBoundVariantId = boundEffect.executionClosure?.variantId ?: executionPlan?.variantId
        val tierTexMaxSize = effectiveConfig.textureMaxSize

        val nodes = boundEffect.nodes
        val nodeCount = nodeBound(nodes.size, nodes, evaluator)
        var count = 0
        for (i in 0 until nodeCount) {
            val node = nodes[i]
            val screenComp = node.effectiveScreenComposition(boundEffect.materials)
            val isDisplayOnly = node.type == "overlay" ||
                screenComp?.target == com.example.engine.scene.ScreenCompositionTarget.DISPLAY_ONLY
            if (!isDisplayOnly) continue
            if (i >= evaluator.isNodeVisible.size || !evaluator.isNodeVisible[i]) continue
            if (!node.baseVisible) continue
            if (!isNodeOnActiveCameraLayer(node, boundEffect)) continue
            overlayIndices[count++] = i
        }
        if (count == 0) {
            lastRenderedOverlayCount = 0
            lastOverlayOnlyPassCount = 0
            return 0
        }

        // Overlay nodes are a single screen-space pass; order by renderOrder.
        for (a in 1 until count) {
            val keyIdx = overlayIndices[a]
            val keyOrder = nodes[keyIdx].renderOrder
            var b = a - 1
            while (b >= 0) {
                val cmpIdx = overlayIndices[b]
                if (nodes[cmpIdx].renderOrder <= keyOrder) break
                overlayIndices[b + 1] = cmpIdx
                b--
            }
            overlayIndices[b + 1] = keyIdx
        }
        for (k in 0 until count) {
            val idx = overlayIndices[k]
            renderNode(idx, boundEffect, faceState, evaluator, tierTexMaxSize)
            renderedNodeIdsScratch.add(nodes[idx].id)
        }
        lastRenderedOverlayCount = count
        lastOverlayOnlyPassCount = count
        return count
    }

    /**
     * R3: resolves the multisample scene target into the single-sample `$scene` texture. Called
     * before post/custom/overlay stages and by the composition surface before presentation/record
     * when the post stage was skipped by tier policy. Idempotent within a frame.
     */
    /**
     * R5: resets the TAA history. Called automatically on filter/camera/size/context changes; the
     * app may also call it on an explicit camera cut.
     */
    @JvmOverloads
    fun resetTaaHistory(reason: String = "camera_cut") {
        resetTaaHistoryInternal(reason)
    }

    private fun resetTaaHistoryInternal(reason: String) {
        lastTaaHistoryGeneration++
        lastTaaResetReason = reason
        taaHasPreviousFrame = false
        taaPreviousWorldValid.fill(false)
        taa.clearHistory()
        System.arraycopy(viewProjectionMatrix, 0, taaPreviousViewProjection, 0, 16)
    }

    /**
     * R5: builds the rigid velocity buffer and resolves TAA into the scene target. Idempotent per
     * frame; called before post/custom/overlay read the scene. No-op when TAA is not active.
     */
    fun resolveTaaIfNeeded() {
        if (!lastTaaActive || taaResolvedThisFrame) return
        taaResolvedThisFrame = true
        lastTaaResolved = false
        val effect = taaEffect ?: return
        val evaluator = taaEvaluator ?: return
        val sceneCamera = taaSceneCamera ?: return
        if (taaSceneFboId == 0 || taaSceneColorTexId == 0 || taaSceneDepthTexId == 0) return
        val w = viewportWidth.coerceAtLeast(1)
        val h = viewportHeight.coerceAtLeast(1)
        if (!taa.ensureTargets(w, h, taaSceneDepthTexId, resourceOwner)) return
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, taaSceneFboId)
        GLES30.glViewport(0, 0, w, h)
        if (!taa.beginVelocity()) return

        val previousViewProjection = if (taaHasPreviousFrame) {
            taaPreviousViewProjection
        } else {
            viewProjectionMatrix
        }
        val nodes = effect.nodes
        val nodeCount = nodeBound(nodes.size, nodes, evaluator)
        var draws = 0
        for (i in 0 until nodeCount) {
            val node = nodes[i]
            if (!TaaPolicy.isRigidVelocityCandidate(node, effect.materials)) continue
            if (!evaluator.isNodeVisible[i]) continue
            if (!node.baseVisible) continue
            if (node.layer !in sceneCamera.layers) continue
            val asset = node.modelAssetId?.let { effect.assets[it] } ?: continue
            val model = modelCache.getOrLoad(File(asset.localPath)) ?: continue
            val worldOffset = i * 16
            System.arraycopy(evaluator.worldMatrices, worldOffset, taaCurrentRoot, 0, 16)
            if (taaHasPreviousFrame && taaPreviousWorldValid[i]) {
                System.arraycopy(taaPreviousWorldMatrices, worldOffset, taaPreviousRoot, 0, 16)
            } else {
                System.arraycopy(taaCurrentRoot, 0, taaPreviousRoot, 0, 16)
            }
            draws += modelRenderer.renderVelocity(
                model = model,
                node = node,
                worldMatrix = taaCurrentRoot,
                previousWorldMatrix = taaPreviousRoot,
                currentViewProjection = viewProjectionMatrix,
                previousViewProjection = previousViewProjection,
                taa = taa,
                allMaterials = effect.materials,
                poseState = poseStateFor(effect, 0, i, model)
            )
            System.arraycopy(taaCurrentRoot, 0, taaPreviousWorldMatrices, worldOffset, 16)
            taaPreviousWorldValid[i] = true
        }
        lastTaaVelocityDrawCount = draws
        System.arraycopy(viewProjectionMatrix, 0, taaPreviousViewProjection, 0, 16)
        taaHasPreviousFrame = true
        lastTaaResolved = taa.resolve(
            sceneColorTextureId = taaSceneColorTexId,
            sceneFboId = taaSceneFboId,
            sceneDepthTextureId = taaSceneDepthTexId,
            targetWidth = w,
            targetHeight = h,
            near = taaNear,
            far = taaFar,
            historyWeight = TaaPolicy.HISTORY_WEIGHT
        )
        if (lastTaaResolved) {
            taa.invalidateTransientFramebuffers(transientInvalidator)
        }
    }

    fun resolveSceneMsaaIfNeeded() {
        if (sceneMsaaResolvedThisFrame) return
        if (activeSceneMsaaFboId == 0 || activeSceneResolveFboId == 0 ||
            activeSceneMsaaSamples <= 1
        ) {
            return
        }
        val w = viewportWidth.coerceAtLeast(1)
        val h = viewportHeight.coerceAtLeast(1)
        try {
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, activeSceneMsaaFboId)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, activeSceneResolveFboId)
            GLES30.glBlitFramebuffer(
                0, 0, w, h,
                0, 0, w, h,
                GLES30.GL_COLOR_BUFFER_BIT,
                GLES30.GL_NEAREST
            )
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, activeSceneResolveFboId)
        } catch (_: Throwable) {
        }
        sceneMsaaResolvedThisFrame = true
        lastSceneMsaaResolved = true
        // P4.2: the multisample colour/depth contents have been blitted to the resolve target.
        transientInvalidator.invalidateColorAndDepth(activeSceneMsaaFboId, "sceneMsaa")
    }

    /**
     * R1.2b: renders one non-scene camera's layer content into its declared named RT. Only
     * camera-pixel, occluder, opaque and transparent stages run here; post/overlay/final and
     * custom passes stay on the scene camera so they execute once and can read these RTs.
     */
    private fun renderCameraContent(
        camera: CompiledCamera,
        effect: CompiledEffect,
        faceState: FaceState,
        evaluator: SceneEvaluator,
        frameConfig: RuntimeVisualConfig,
        tierTexMaxSize: Int,
        additionalInstances: List<FaceRenderInstance>
    ) {
        // R4c: logarithmic depth is scoped to the scene camera. Non-scene RTs always use linear
        // depth; the validator also rejects log mode on non-`$scene` cameras.
        activeLogDepthEnabled = false
        activeLogDepthFarScale = 0f
        val normalized = camera.targetId.removePrefix("\$rt:")
        val declared = effect.renderResources.renderTargets[normalized]
        val target = rtPool.acquireNamed(
            name = "\$rt:$normalized",
            baseWidth = viewportWidth,
            baseHeight = viewportHeight,
            format = rtFormatFor(declared?.format),
            scaleFactor = declared?.resolutionScale ?: 1.0f,
            withDepth = declared == null || declared.depthBuffer != DepthBufferMode.FORCE_OFF,
            resourceOwner = resourceOwner
        )
        if (target.fboId == 0 || target.width <= 0 || target.height <= 0) return
        val tw = target.width
        val th = target.height

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fboId)
        GLES30.glViewport(0, 0, tw, th)
        GLES30.glColorMask(true, true, true, true)
        when (declared?.clearColor ?: ClearColorMode.NONE) {
            ClearColorMode.COLOR -> {
                val c = declared?.clearColorValue ?: floatArrayOf(0f, 0f, 0f, 1f)
                GLES30.glClearColor(c[0], c[1], c[2], c[3])
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            }
            ClearColorMode.NONE -> Unit
            else -> {
                GLES30.glClearColor(0f, 0f, 0f, 0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            }
        }
        if (camera.clearDepth && (declared == null || declared.depthBuffer != DepthBufferMode.FORCE_OFF)) {
            GLES30.glDepthMask(true)
            GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT)
        }

        this.viewportWidth = tw
        this.viewportHeight = th
        val aspect = tw.toFloat() / th.toFloat().coerceAtLeast(1f)
        // All faces of one analysis frame share projection parameters. If the primary slot is not
        // visible, take them from the first visible additional instance (same as the scene pass).
        val primaryTracked = faceState.isVisible && faceState.fadeWeight >= 0.001f
        val projectionFaceState = if (primaryTracked) {
            faceState
        } else {
            additionalInstances.firstOrNull {
                it.faceState.isVisible && it.faceState.fadeWeight >= 0.001f
            }?.faceState ?: faceState
        }
        val fov = projectionFaceState.projectionParams.visibleViewFovYDeg(aspect)
        buildCameraProjection(
            camera = camera,
            aspectRatio = aspect,
            fovYDeg = fov,
            near = camera.near,
            far = camera.far,
            frontFacing = projectionFaceState.isFrontCamera,
            out = viewProjectionMatrix
        )

        val nodes = effect.nodes
        val nodeCount = nodeBound(nodes.size, nodes, evaluator)
        // R1.3c: render every visible face into this camera's target (shared-effect multi-face).
        // The face order is deterministic: primary first, then additionalInstances in list order.
        var faceOrder = 0
        if (primaryTracked) {
            renderPrepassFace(
                camera = camera,
                effect = effect,
                faceState = faceState,
                evaluator = evaluator,
                tierTexMaxSize = tierTexMaxSize,
                targetFbo = target.fboId,
                targetWidth = tw,
                targetHeight = th,
                aspect = aspect,
                faceOrder = faceOrder++,
                faceIndex = faceState.faceIndex
            )
        }
        for (instance in additionalInstances) {
            if (faceOrder >= MultiFaceSupport.MAX_SUPPORTED_FACES) break
            if (!instance.faceState.isVisible || instance.faceState.fadeWeight < 0.001f) continue
            renderPrepassFace(
                camera = camera,
                effect = instance.effect,
                faceState = instance.faceState,
                evaluator = instance.evaluator,
                tierTexMaxSize = tierTexMaxSize,
                targetFbo = target.fboId,
                targetWidth = tw,
                targetHeight = th,
                aspect = aspect,
                faceOrder = faceOrder++,
                faceIndex = instance.faceState.faceIndex
            )
        }
        lastPrepassFaceRenderCount += faceOrder
        val anyCameraFaceTracked = faceOrder > 0

        var postCount = 0
        for (i in 0 until nodeCount) {
            val node = nodes[i]
            if (node.type != "post") continue
            if (!anyCameraFaceTracked && !effect.isNodeFaceIndependent(i)) continue
            if (!evaluator.isNodeVisible[i]) continue
            if (!node.baseVisible) continue
            if (node.layer !in camera.layers) continue
            if (postCount < MAX_SCENE_NODES) postIndices[postCount++] = i
        }
        if (postCount > 0) {
            for (a in 1 until postCount) {
                val keyIdx = postIndices[a]
                val keyOrder = nodes[keyIdx].renderOrder
                var b = a - 1
                while (b >= 0) {
                    val cmpIdx = postIndices[b]
                    if (nodes[cmpIdx].renderOrder <= keyOrder) break
                    postIndices[b + 1] = cmpIdx
                    b--
                }
                postIndices[b + 1] = keyIdx
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fboId)
            GLES30.glViewport(0, 0, tw, th)
            post.renderPass(
                effect = effect,
                postIndices = postIndices,
                postCount = postCount,
                viewportWidth = tw,
                viewportHeight = th,
                resourceOwner = resourceOwner,
                faceState = faceState,
                regionMask = regionMask,
                rtPool = rtPool,
                textures = textures,
                frameContext = lastFrameContext,
                pingPongInternalFormat = glFormatFor(declared?.format),
                postScales = resolvePostScales(effect, postIndices, postCount, frameConfig),
                invalidator = transientInvalidator,
                visualConfig = frameConfig
            )
            if (cameraPostRecordsScratch.size < RenderGraphContract.MAX_CAMERAS) {
                cameraPostRecordsScratch.add(
                    CameraPostRecord(camera.id, post.lastExecutedPasses.map { it.nodeId })
                )
            }
        }

        var overlayCount = 0
        for (i in 0 until nodeCount) {
            val node = nodes[i]
            if (node.type != "overlay") continue
            if (!anyCameraFaceTracked && !effect.isNodeFaceIndependent(i)) continue
            if (!evaluator.isNodeVisible[i]) continue
            if (!node.baseVisible) continue
            if (node.layer !in camera.layers) continue
            if (overlayCount < MAX_SCENE_NODES) overlayIndices[overlayCount++] = i
        }
        if (overlayCount > 0) {
            for (a in 1 until overlayCount) {
                val keyIdx = overlayIndices[a]
                val keyOrder = nodes[keyIdx].renderOrder
                var b = a - 1
                while (b >= 0) {
                    val cmpIdx = overlayIndices[b]
                    if (nodes[cmpIdx].renderOrder <= keyOrder) break
                    overlayIndices[b + 1] = cmpIdx
                    b--
                }
                overlayIndices[b + 1] = keyIdx
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fboId)
            GLES30.glViewport(0, 0, tw, th)
            val executed = ArrayList<String>(overlayCount)
            for (k in 0 until overlayCount) {
                val idx = overlayIndices[k]
                renderNode(idx, effect, faceState, evaluator, tierTexMaxSize)
                executed.add(nodes[idx].id)
                prepassRenderedNodeIdsScratch.add(nodes[idx].id)
            }
            if (cameraOverlayRecordsScratch.size < RenderGraphContract.MAX_CAMERAS) {
                cameraOverlayRecordsScratch.add(CameraOverlayRecord(camera.id, executed))
            }
        }
        GLES30.glViewport(0, 0, tw, th)
    }

    /**
     * SS-P2 Stage 7b (`CAPTURE_SCREEN_NODES`): renders capture-integrated `POST_POST` screen-space
     * nodes directly into the resolved `$scene` framebuffer strictly after `POST_NODES` and before
     * `OVERLAY_NODES`, once per frame regardless of face count (0 extra RTs, 0 readbacks).
     */
    private fun executeCaptureScreenNodesStage(
        effect: CompiledEffect,
        faceState: FaceState,
        evaluator: SceneEvaluator,
        captureCount: Int,
        tierTexMaxSize: Int,
        sceneFboId: Int,
        effectiveConfig: RuntimeVisualConfig
    ) {
        passOrderScratch.add(RenderPass.CAPTURE_SCREEN_NODES)
        if (sceneFboId != 0) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sceneFboId)
            GLES30.glViewport(0, 0, this.viewportWidth, this.viewportHeight)
        }
        val nodes = effect.nodes
        for (a in 1 until captureCount) {
            val keyIdx = capturePostScreenIndices[a]
            val keyOrder = nodes[keyIdx].renderOrder
            var b = a - 1
            while (b >= 0) {
                val cmpIdx = capturePostScreenIndices[b]
                if (nodes[cmpIdx].renderOrder <= keyOrder) break
                capturePostScreenIndices[b + 1] = cmpIdx
                b--
            }
            capturePostScreenIndices[b + 1] = keyIdx
        }
        for (k in 0 until captureCount) {
            val idx = capturePostScreenIndices[k]
            renderNode(idx, effect, faceState, evaluator, tierTexMaxSize)
            val nodeId = nodes[idx].id
            renderedNodeIdsScratch.add(nodeId)
            captureScreenNodeIdsScratch.add(nodeId)
        }
        lastRenderedCaptureScreenCount = captureCount
        lastCaptureScreenVisualConfig = effectiveConfig
    }

    /**
     * SS-07: returns true when [camera] owns at least one visible face-independent node (global
     * `post` or screen-space `overlay`) so non-scene camera passes still execute without a face.
     */
    private fun hasVisibleFaceIndependentNodesForCamera(
        camera: CompiledCamera,
        effect: CompiledEffect,
        evaluator: SceneEvaluator,
        nodeLimit: Int
    ): Boolean {
        val nodes = effect.nodes
        for (i in 0 until nodeLimit) {
            val node = nodes[i]
            if (!node.baseVisible) continue
            if (node.layer !in camera.layers) continue
            if (node.type != "post" && node.type != "overlay") continue
            if (!effect.isNodeFaceIndependent(i)) continue
            if (i < evaluator.isNodeVisible.size && evaluator.isNodeVisible[i]) {
                return true
            }
        }
        return false
    }

    /**
     * R1.3c: renders one face's layer-filtered content into a non-scene camera target. Called once
     * per visible face so mask regeneration, face-mesh uploads, occluders and node geometry are all
     * face-local — no state bleeds between faces.
     */
    private fun renderPrepassFace(
        camera: CompiledCamera,
        effect: CompiledEffect,
        faceState: FaceState,
        evaluator: SceneEvaluator,
        tierTexMaxSize: Int,
        targetFbo: Int,
        targetWidth: Int,
        targetHeight: Int,
        aspect: Float,
        faceOrder: Int,
        faceIndex: Int
    ) {
        val nodes = effect.nodes
        val nodeCount = nodeBound(nodes.size, nodes, evaluator)
        var cameraPixelCount = 0
        var opaqueCount = 0
        var opaqueMaskCount = 0
        var transparentCount = 0
        for (i in 0 until nodeCount) {
            val node = nodes[i]
            if (!evaluator.isNodeVisible[i]) continue
            if (!node.baseVisible) continue
            if (node.layer !in camera.layers) continue
            if (node.effectiveScreenComposition(effect.materials) != null) continue
            when (node.type) {
                "faceMesh", "eyeColor", "recolor" -> cameraPixelIndices[cameraPixelCount++] = i
                "occluder", "post", "overlay", "group" -> Unit
                else -> {
                    val mat = ModelRenderer.resolvePrimaryModelMaterial(node, effect.materials)
                    when {
                        mat?.blend == "opaque" -> opaqueIndices[opaqueCount++] = i
                        isAlphaTestOpaqueNode(node, effect) -> opaqueMaskIndices[opaqueMaskCount++] = i
                        else -> transparentIndices[transparentCount++] = i
                    }
                }
            }
        }

        prepassFaceNodeIdsScratch.clear()

        if (cameraPixelCount > 0) {
            regionMask.renderRegionsToHalfResFbo(
                faceState = faceState,
                viewportWidth = targetWidth,
                viewportHeight = targetHeight,
                resourceOwner = resourceOwner
            )
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFbo)
            GLES30.glViewport(0, 0, targetWidth, targetHeight)
            for (k in 0 until cameraPixelCount) {
                val idx = cameraPixelIndices[k]
                renderNode(idx, effect, faceState, evaluator, tierTexMaxSize)
                prepassFaceNodeIdsScratch.add(nodes[idx].id)
            }
        }

        occluder.beginPass(frontFacing = faceState.isFrontCamera)
        for (i in 0 until nodeCount) {
            val node = nodes[i]
            if (node.type != "occluder" || !evaluator.isNodeVisible[i]) continue
            if (!node.baseVisible) continue
            if (node.layer !in camera.layers) continue
            val worldOffset = i * 16
            Matrix.multiplyMM(
                nodeMvp, 0, viewProjectionMatrix, 0, evaluator.worldMatrices, worldOffset
            )
            val nodeLatSegs = node.occluderSegments?.getOrNull(0) ?: 16
            when (node.occluderShape) {
                "ellipsoid" -> occluder.renderEllipsoid(
                    nodeMvp, materials.programOccluder, nodeLatSegs
                )
                "faceMesh" -> occluder.renderFaceMesh(
                    faceState = faceState,
                    viewProjectionMatrix = viewProjectionMatrix,
                    program = materials.programOccluder,
                    pushBackFW = node.pushBackFW,
                    viewportAspect = aspect
                )
                "box", "noseBridge" -> occluder.renderBox(nodeMvp, materials.programOccluder)
                "customMesh" -> {
                    val customAsset = node.modelAssetId?.let { effect.assets[it] }
                    if (customAsset != null) {
                        occluder.renderCustomMesh(
                            assetPath = customAsset.localPath,
                            mvpMatrix = nodeMvp,
                            program = materials.programOccluder,
                            resourceOwner = resourceOwner
                        )
                    }
                }
                else -> occluder.renderEllipsoid(
                    nodeMvp, materials.programOccluder, nodeLatSegs
                )
            }
            prepassFaceNodeIdsScratch.add(node.id)
        }
        occluder.endPass()

        sortOpaqueFrontToBack(opaqueIndices, opaqueCount, nodes, evaluator)
        for (k in 0 until opaqueCount) {
            val idx = opaqueIndices[k]
            renderNode(idx, effect, faceState, evaluator, tierTexMaxSize)
            prepassFaceNodeIdsScratch.add(nodes[idx].id)
        }
        sortOpaqueFrontToBack(opaqueMaskIndices, opaqueMaskCount, nodes, evaluator)
        for (k in 0 until opaqueMaskCount) {
            val idx = opaqueMaskIndices[k]
            renderNode(idx, effect, faceState, evaluator, tierTexMaxSize)
            prepassFaceNodeIdsScratch.add(nodes[idx].id)
        }
        for (a in 1 until transparentCount) {
            val keyIdx = transparentIndices[a]
            val keyOrder = nodes[keyIdx].renderOrder
            val keyZ = evaluator.worldMatrices[keyIdx * 16 + 14]
            var b = a - 1
            while (b >= 0) {
                val cmpIdx = transparentIndices[b]
                val cmpOrder = nodes[cmpIdx].renderOrder
                val cmpZ = evaluator.worldMatrices[cmpIdx * 16 + 14]
                val shouldSwap = (cmpOrder > keyOrder) || (cmpOrder == keyOrder && cmpZ < keyZ)
                if (!shouldSwap) break
                transparentIndices[b + 1] = cmpIdx
                b--
            }
            transparentIndices[b + 1] = keyIdx
        }
        for (k in 0 until transparentCount) {
            val idx = transparentIndices[k]
            renderNode(idx, effect, faceState, evaluator, tierTexMaxSize)
            prepassFaceNodeIdsScratch.add(nodes[idx].id)
        }

        prepassRenderedNodeIdsScratch.addAll(prepassFaceNodeIdsScratch)
        prepassFaceRecordsScratch.add(
            PrepassFaceRecord(
                cameraId = camera.id,
                faceOrder = faceOrder,
                faceIndex = faceIndex,
                renderedNodeIds = prepassFaceNodeIdsScratch.toList()
            )
        )
    }

    /**
     * X5.3: material opacity override comes from the resolved immutable frame config, never a
     * direct `effect.tierOverrides[effect.activeTier]` lookup.
     */
    private fun resolveMaterialOpacity(
        mat: CompiledMaterial?,
        effect: CompiledEffect
    ): Float {
        if (mat == null) return 1f
        val op = effect.propertySlots.getDynamicParam("mat:${mat.id}.opacity", mat.opacity)
        return op.coerceIn(0f, 1f)
    }

    /**
     * Shared-effect multi-face: draw this instance's camera-pixel nodes (faceMesh/eyeColor/recolor)
     * once. Each face gets its own mask/geometry upload before the draw.
     */
    private fun renderCameraPixelInstance(
        instance: FaceRenderInstance,
        nodeCount: Int,
        tierTexMaxSize: Int
    ): Int {
        val nodes = instance.effect.nodes
        val bound = nodeBound(nodeCount, nodes, instance.evaluator)
        var count = 0
        for (i in 0 until bound) {
            val node = nodes[i]
            if (node.type != "faceMesh" && node.type != "eyeColor" && node.type != "recolor") continue
            if (!instance.evaluator.isNodeVisible[i]) continue
            if (!node.baseVisible) continue
            if (!isNodeOnActiveCameraLayer(node, instance.effect)) continue
            instanceNodeIndices[count++] = i
        }
        if (count == 0) return 0

        regionMask.renderRegionsToHalfResFbo(
            faceState = instance.faceState,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            resourceOwner = resourceOwner
        )
        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
        sortInstanceNodes(nodes, count, instance.evaluator, byDepth = false)
        for (k in 0 until count) {
            val idx = instanceNodeIndices[k]
            renderNode(idx, instance.effect, instance.faceState, instance.evaluator, tierTexMaxSize)
            renderedNodeIdsScratch.add(nodes[idx].id)
        }
        return count
    }

    /** Shared-effect multi-face: opaque/transparent sprites/models for one additional face. */
    private fun renderNodeStageInstance(
        instance: FaceRenderInstance,
        nodeCount: Int,
        transparent: Boolean,
        tierTexMaxSize: Int
    ): Int {
        val nodes = instance.effect.nodes
        val bound = nodeBound(nodeCount, nodes, instance.evaluator)
        var coreCount = 0
        var maskCount = 0
        for (i in 0 until bound) {
            val node = nodes[i]
            // Global screen-space nodes (captureScreenRect, POST_POST, DISPLAY_ONLY) render once
            // per frame on the primary pass, never per additional face.
            if (node.effectiveScreenComposition(instance.effect.materials) != null) continue
            if (!isStageRenderableNode(node.type)) continue
            if (!instance.evaluator.isNodeVisible[i]) continue
            if (!node.baseVisible) continue
            if (!isNodeOnActiveCameraLayer(node, instance.effect)) continue
            val material = ModelRenderer.resolvePrimaryModelMaterial(node, instance.effect.materials)
            if (transparent) {
                val opaque = material?.blend == "opaque" || isAlphaTestOpaqueNode(node, instance.effect)
                if (opaque) continue
                instanceNodeIndices[coreCount++] = i
            } else {
                when {
                    material?.blend == "opaque" -> instanceNodeIndices[coreCount++] = i
                    isAlphaTestOpaqueNode(node, instance.effect) ->
                        instanceOpaqueMaskIndices[maskCount++] = i
                }
            }
        }
        if (coreCount == 0 && maskCount == 0) return 0

        sortInstanceIndices(instanceNodeIndices, nodes, coreCount, instance.evaluator, byDepth = transparent)
        for (k in 0 until coreCount) {
            val idx = instanceNodeIndices[k]
            renderNode(idx, instance.effect, instance.faceState, instance.evaluator, tierTexMaxSize)
            renderedNodeIdsScratch.add(nodes[idx].id)
        }
        if (!transparent && maskCount > 0) {
            sortInstanceIndices(instanceOpaqueMaskIndices, nodes, maskCount, instance.evaluator, byDepth = false)
            for (k in 0 until maskCount) {
                val idx = instanceOpaqueMaskIndices[k]
                renderNode(idx, instance.effect, instance.faceState, instance.evaluator, tierTexMaxSize)
                renderedNodeIdsScratch.add(nodes[idx].id)
            }
        }
        return coreCount + maskCount
    }

    /** Shared-effect multi-face: depth-only occluders for one additional face. */
    private fun renderOccluderInstance(
        instance: FaceRenderInstance,
        nodeCount: Int,
        aspect: Float
    ): Int {
        val nodes = instance.effect.nodes
        val bound = nodeBound(nodeCount, nodes, instance.evaluator)
        val occluderProgram = if (activeLogDepthEnabled && materials.programOccluderLog != 0) {
            materials.programOccluderLog
        } else {
            materials.programOccluder
        }
        var count = 0
        for (i in 0 until bound) {
            val node = nodes[i]
            if (node.type != "occluder" || !instance.evaluator.isNodeVisible[i]) continue
            if (!node.baseVisible) continue
            if (!isNodeOnActiveCameraLayer(node, instance.effect)) continue

            val worldOffset = i * 16
            Matrix.multiplyMM(
                nodeMvp,
                0,
                viewProjectionMatrix,
                0,
                instance.evaluator.worldMatrices,
                worldOffset
            )
            val effectiveLatSegs = node.occluderSegments?.getOrNull(0) ?: 16
            when (node.occluderShape) {
                "ellipsoid" -> occluder.renderEllipsoid(nodeMvp, occluderProgram, effectiveLatSegs)
                "faceMesh" -> occluder.renderFaceMesh(
                    faceState = instance.faceState,
                    viewProjectionMatrix = viewProjectionMatrix,
                    program = occluderProgram,
                    pushBackFW = node.pushBackFW,
                    viewportAspect = aspect
                )
                "box" -> occluder.renderBox(nodeMvp, occluderProgram)
                "noseBridge" -> occluder.renderBox(nodeMvp, occluderProgram)
                "customMesh" -> {
                    val customAsset = node.modelAssetId?.let { instance.effect.assets[it] }
                    if (customAsset != null) {
                        occluder.renderCustomMesh(
                            assetPath = customAsset.localPath,
                            mvpMatrix = nodeMvp,
                            program = occluderProgram,
                            resourceOwner = resourceOwner
                        )
                    }
                }
                else -> occluder.renderEllipsoid(nodeMvp, occluderProgram, effectiveLatSegs)
            }
            renderedNodeIdsScratch.add(node.id)
            count++
        }
        return count
    }

    /**
     * R1.1 layer selection: a node renders only when its layer is selected by the effect's primary
     * camera. The implicit default camera selects `default`, and every existing node defaults to
     * `default`, so pre-R1 packages are unaffected.
     */
    private fun isNodeOnActiveCameraLayer(node: CompiledNode, effect: CompiledEffect): Boolean {
        return node.layer in effect.renderResources.sceneCamera.layers
    }

    private fun isStageRenderableNode(type: String): Boolean {
        return type != "occluder" && type != "group" && type != "faceMesh" &&
            type != "eyeColor" && type != "recolor" && type != "post" && type != "overlay"
    }

    /**
     * R4c: opaque geometry whose fragment shader may `discard` (alpha test). Only `blend: "mask"`
     * model materials are identifiable before the GLB is loaded, so they form the `opaqueMask`
     * sub-list drawn after the discard-free core. GLB-level `MASK` primitives under an `opaque`
     * material still discard in-shader but stay in the core list; packages that need strict
     * core-first ordering for them should declare `blend: "mask"`.
     */
    /** R6: maps a declared target format to a post ping-pong GL internal format. */
    private fun glFormatFor(format: RenderTargetFormat?): Int = when (format) {
        RenderTargetFormat.RGBA16F -> GLES30.GL_RGBA16F
        else -> GLES30.GL_RGBA8
    }

    /** R6: maps a declared render-target format to the pool's GL format. */
    private fun rtFormatFor(format: RenderTargetFormat?): RtPool.RtFormat = when (format) {
        RenderTargetFormat.R8 -> RtPool.RtFormat.R8
        RenderTargetFormat.RGBA16F -> RtPool.RtFormat.RGBA16F
        RenderTargetFormat.RG16F -> RtPool.RtFormat.RG16F
        else -> RtPool.RtFormat.RGBA8
    }

    private fun isAlphaTestOpaqueNode(node: CompiledNode, effect: CompiledEffect): Boolean {
        if (node.type != "model") return false
        val mat = ModelRenderer.resolvePrimaryModelMaterial(node, effect.materials) ?: return false
        return mat.blend.equals("mask", ignoreCase = true)
    }

    /**
     * R1.3: builds the compiled camera's projection into [out] and records the projection type for
     * telemetry/tests. Perspective keeps the existing FOV path; orthographic uses the camera's
     * vertical `orthographicSize` and the current aspect.
     */
    private fun buildCameraProjection(
        camera: CompiledCamera,
        aspectRatio: Float,
        fovYDeg: Float,
        near: Float,
        far: Float,
        frontFacing: Boolean,
        out: FloatArray
    ) {
        if (cameraProjectionRecordsScratch.size < RenderGraphContract.MAX_CAMERAS) {
            cameraProjectionRecordsScratch.add(
                CameraProjectionRecord(camera.id, camera.type, camera.orthographicSize)
            )
        }
        if (camera.type == CameraType.ORTHOGRAPHIC) {
            FacePoseAdapter.createOrthographicProjection(
                size = camera.orthographicSize,
                aspectRatio = aspectRatio,
                near = near,
                far = far,
                frontFacing = frontFacing,
                out = out
            )
        } else {
            FacePoseAdapter.createCameraProjection(
                fovYDeg = fovYDeg,
                aspectRatio = aspectRatio,
                near = near,
                far = far,
                frontFacing = frontFacing,
                out = out
            )
        }
    }

    /** R4: opaque nodes render front-to-back (larger camera-space z first) to maximize Early-Z. */
    private fun sortOpaqueFrontToBack(
        indices: IntArray,
        count: Int,
        nodes: List<CompiledNode>,
        evaluator: SceneEvaluator
    ) {
        for (a in 1 until count) {
            val keyIdx = indices[a]
            val keyZ = evaluator.worldMatrices[keyIdx * 16 + 14]
            val keyOrder = nodes[keyIdx].renderOrder
            var b = a - 1
            while (b >= 0) {
                val cmpIdx = indices[b]
                val cmpZ = evaluator.worldMatrices[cmpIdx * 16 + 14]
                val cmpOrder = nodes[cmpIdx].renderOrder
                val shouldSwap = (cmpZ < keyZ) || (cmpZ == keyZ && cmpOrder > keyOrder)
                if (!shouldSwap) break
                indices[b + 1] = cmpIdx
                b--
            }
            indices[b + 1] = keyIdx
        }
    }

    private fun sortInstanceNodes(
        nodes: List<CompiledNode>,
        count: Int,
        evaluator: SceneEvaluator,
        byDepth: Boolean
    ) {
        sortInstanceIndices(instanceNodeIndices, nodes, count, evaluator, byDepth)
    }

    private fun sortInstanceIndices(
        indices: IntArray,
        nodes: List<CompiledNode>,
        count: Int,
        evaluator: SceneEvaluator,
        byDepth: Boolean
    ) {
        for (a in 1 until count) {
            val keyIdx = indices[a]
            val keyOrder = nodes[keyIdx].renderOrder
            val keyZ = if (byDepth) evaluator.worldMatrices[keyIdx * 16 + 14] else 0f
            var b = a - 1
            while (b >= 0) {
                val cmpIdx = indices[b]
                val cmpOrder = nodes[cmpIdx].renderOrder
                val cmpZ = if (byDepth) evaluator.worldMatrices[cmpIdx * 16 + 14] else 0f
                val shouldSwap = (cmpOrder > keyOrder) ||
                    (byDepth && cmpOrder == keyOrder && cmpZ < keyZ)
                if (!shouldSwap) break
                indices[b + 1] = cmpIdx
                b--
            }
            indices[b + 1] = keyIdx
        }
    }

    /**
     * Clamps a requested node count to what the node list **and** the evaluator can actually supply.
     *
     * The node list and the evaluator are sized independently: the list is whatever the package
     * declares, while [SceneEvaluator] allocates a fixed capacity. Reading `isNodeVisible[i]` or
     * `worldMatrices[i * 16]` for an index the evaluator never wrote is an out-of-bounds read on the
     * GL thread — there is no try/catch around the render call — so every loop bound goes through
     * here rather than trusting a single constant.
     */
    private fun nodeBound(
        requested: Int,
        nodes: List<CompiledNode>,
        evaluator: SceneEvaluator
    ): Int = minOf(
        requested,
        nodes.size,
        MAX_SCENE_NODES,
        evaluator.isNodeVisible.size,
        evaluator.worldMatrices.size / 16
    )

    /**
     * Reports a package with more nodes than the scene capacity, once per package.
     *
     * Validation rejects such a package, but a package installed before that rule existed (or loaded
     * on the bundled directory path) is never re-validated on the render path. Silently rendering
     * the first N nodes and dropping the rest is exactly the failure this diagnostic exists to make
     * visible.
     */
    private fun diagnoseNodeCapacity(effect: CompiledEffect, evaluator: SceneEvaluator) {
        val capacity = minOf(MAX_SCENE_NODES, evaluator.isNodeVisible.size)
        if (effect.nodes.size <= capacity) return
        val packageId = effect.packageId
        if (packageId == capacityDiagnosedPackageId) return
        capacityDiagnosedPackageId = packageId
        Log.w(
            TAG,
            "tier node capacity exceeded: ${effect.nodes.size} nodes, capacity $capacity — " +
                "nodes $capacity..${effect.nodes.size - 1} not evaluated"
        )
    }

    private fun renderNode(
        i: Int,
        effect: CompiledEffect,
        faceState: FaceState,
        evaluator: SceneEvaluator,
        tierTexMaxSize: Int
    ) {
        val node = effect.nodes[i]
        val worldOffset = i * 16
        val screenRect = node.captureScreenRect
        if (screenRect != null) {
            screenRect.writeMvp(nodeMvp, viewportWidth, viewportHeight)
        } else {
            Matrix.multiplyMM(nodeMvp, 0, viewProjectionMatrix, 0, evaluator.worldMatrices, worldOffset)
        }
        val mat = ModelRenderer.resolvePrimaryModelMaterial(node, effect.materials)
        val matOpacity = resolveMaterialOpacity(mat, effect)
        val opacity = (if (screenRect != null) node.baseOpacity * matOpacity
            else effect.propertySlots.opacity[i] * effect.propertySlots.visible[i] * matOpacity).coerceIn(0f, 1f)

        val oitActive = activeOitPass in 0 until OitPolicy.MAX_LAYERS
        val renderTimeSec = lastFrameContext.renderTimeSec
        val dynFrame = effect.propertySlots.getDynamicParam(
            "pass:${node.id}.frameIndex",
            effect.propertySlots.getDynamicParam("sprite:${node.id}.frameIndex", Float.NaN)
        )
        val explicitFrameIndex = if (dynFrame.isFinite() && dynFrame >= 0f) {
            kotlin.math.round(dynFrame).toInt()
        } else {
            node.spriteFrameIndex
        }
        when (node.type) {
            "sprite" -> {
                val assetId = node.spriteAssetId ?: mat?.mapAssetId
                val asset = assetId?.let { effect.assets[it] }
                if (asset != null) {
                    drawnSpriteAssetIdsScratch.add(asset.id)
                    if (mat != null) drawnMaterialTemplatesScratch[mat.id] = mat.template
                }
                val texId = asset?.let { textures.getOrLoad(it.localPath, tierTexMaxSize) } ?: 0
                if (screenRect != null && texId == 0) return
                val texEntry = asset?.let {
                    textures.getEntry(it.localPath, tierTexMaxSize) ?: textures.getEntryForPath(it.localPath)
                }
                val screenComp = node.screenComposition
                if (screenComp != null && screenRect == null) {
                    // SS-P2 unified screen-space composition path (POST_POST / PRE_POST / DISPLAY_ONLY
                    // sprites without legacy captureScreenRect). Reuses existing unlit shader + quad VAO.
                    SpriteRenderer.applyGlBlendMode(mat?.blend)
                    GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                    GLES30.glDepthMask(false)
                    val intrinsicW = asset?.width?.takeIf { it > 0 } ?: (texEntry?.width ?: viewportWidth)
                    val intrinsicH = asset?.height?.takeIf { it > 0 } ?: (texEntry?.height ?: viewportHeight)
                    val posBase = i * 3
                    val extraTx = if (posBase + 1 < effect.propertySlots.position.size) effect.propertySlots.position[posBase] else 0f
                    val extraTy = if (posBase + 1 < effect.propertySlots.position.size) effect.propertySlots.position[posBase + 1] else 0f
                    val extraSx = if (posBase + 1 < effect.propertySlots.scale.size) effect.propertySlots.scale[posBase] else 1f
                    val extraSy = if (posBase + 1 < effect.propertySlots.scale.size) effect.propertySlots.scale[posBase + 1] else 1f
                    val extraRotDeg = if (posBase + 2 < effect.propertySlots.rotation.size) effect.propertySlots.rotation[posBase + 2] else 0f
                    sprites.renderScreenSpace(
                        node = node,
                        composition = screenComp,
                        textureId = texId,
                        opacity = (node.baseOpacity * effect.propertySlots.opacity[i] *
                            effect.propertySlots.visible[i] * matOpacity).coerceIn(0f, 1f),
                        program = materials.programUnlit,
                        viewportWidth = viewportWidth,
                        viewportHeight = viewportHeight,
                        assetWidth = intrinsicW,
                        assetHeight = intrinsicH,
                        isFrontCamera = faceState.isFrontCamera,
                        renderTimeSec = renderTimeSec,
                        colorTint = mat?.color,
                        explicitFrameIndex = explicitFrameIndex,
                        extraOffsetX = extraTx,
                        extraOffsetY = extraTy,
                        extraScaleX = extraSx,
                        extraScaleY = extraSy,
                        extraRotZRad = Math.toRadians(extraRotDeg.toDouble()).toFloat()
                    )
                    return
                }
                SpriteRenderer.applyGlBlendMode(mat?.blend)
                // R7: a peel layer holds one straight-alpha fragment per pixel; the layer is
                // composited afterwards with the `over` operator.
                if (oitActive) GLES30.glDisable(GLES30.GL_BLEND)
                if (oitActive || mat?.depthTest != false) {
                    GLES30.glEnable(GLES30.GL_DEPTH_TEST)
                } else {
                    GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                }
                GLES30.glDepthMask(if (oitActive) true else (mat?.depthWrite ?: false))

                val unlitProgram = if (oitActive && materials.programUnlitOit != 0) {
                    materials.programUnlitOit
                } else if (activeLogDepthEnabled && materials.programUnlitLog != 0) {
                    materials.programUnlitLog
                } else {
                    materials.programUnlit
                }
                val spriteTransfer = mat?.facialTransfer
                val spriteTransferStrength = (spriteTransfer?.strength ?: 0f).coerceIn(0f, 1f)
                val spriteContourPlan = spriteTransfer?.contourPlan
                val screenTrackingOk = screenRect == null ||
                    (faceState.isVisible && faceState.fadeWeight >= 0.001f)
                var rawTransferFrame: FloatArray? = null
                var spriteContourFrame: FacialTransferContourFrame? = null
                if (screenTrackingOk && spriteTransferStrength > 0f) {
                    if (spriteContourPlan != null) {
                        // W4.6 opt-in contour mode: deformable geometry, no bounding-box frame.
                        spriteContourFrame = resolveContourTransfer(
                            mat, spriteContourPlan, faceState, spriteTransferStrength, screenRect != null
                        )
                    } else {
                        rawTransferFrame = resolveCharacterTransferFrame(
                            mat, faceState, spriteTransferStrength, screenRect != null
                        )
                    }
                }
                // A fixed canvas has no mirrored head transform. Preserve camera-copy orientation.
                val spriteTransferFrame = if (screenRect != null && rawTransferFrame != null) {
                    rawTransferFrame.copyInto(captureScreenTransferScratch)
                    captureScreenTransferScratch[2] = kotlin.math.abs(captureScreenTransferScratch[2])
                    captureScreenTransferScratch
                } else rawTransferFrame
                // Authored crop is already part of the canvas: omit it when tracking is unavailable.
                if (screenRect != null && spriteTransfer != null &&
                    spriteTransferFrame == null && spriteContourFrame == null) return
                sprites.render(
                    node = node,
                    mvpMatrix = nodeMvp,
                    textureId = texId,
                    opacity = opacity,
                    program = unlitProgram,
                    frontFacing = faceState.isFrontCamera && screenRect == null,
                    renderTimeSec = renderTimeSec,
                    colorTint = mat?.color,
                    explicitFrameIndex = explicitFrameIndex,
                    texWidth = texEntry?.width ?: 0,
                    texHeight = texEntry?.height ?: 0,
                    // Stretch modes must use the same intrinsic aspect as SceneEvaluator; the
                    // uploaded texture may be tier-capped.
                    layoutTexWidth = asset?.width?.takeIf { it > 0 } ?: (texEntry?.width ?: 0),
                    layoutTexHeight = asset?.height?.takeIf { it > 0 } ?: (texEntry?.height ?: 0),
                    logDepthEnabled = activeLogDepthEnabled,
                    logDepthFarScale = activeLogDepthFarScale,
                    oitEnabled = oitActive,
                    oitPass = activeOitPass,
                    oitPrevDepthTexId = activeOitPrevDepthTexId,
                    oitInvViewportX = activeOitInvW,
                    oitInvViewportY = activeOitInvH,
                    cameraTextureId = activeCameraColorTextureId,
                    transferFrame = spriteTransferFrame,
                    transferStrength = if (spriteTransferFrame != null || spriteContourFrame != null)
                        spriteTransferStrength * (if (screenRect != null) faceState.fadeWeight.coerceIn(0f, 1f) else 1f)
                        else 0f,
                    transferFeather = spriteTransfer?.feather ?: 0.15f,
                    transferContour = spriteContourFrame
                )
            }
            "overlay" -> {
                val assetId = node.spriteAssetId ?: mat?.mapAssetId
                val asset = assetId?.let { effect.assets[it] }
                if (asset != null) drawnOverlayAssetIdsScratch.add(asset.id)
                if (mat != null) drawnMaterialTemplatesScratch[mat.id] = mat.template
                val texId = asset?.let { textures.getOrLoad(it.localPath, tierTexMaxSize) } ?: 0
                val texEntry = asset?.let {
                    textures.getEntry(it.localPath, tierTexMaxSize) ?: textures.getEntryForPath(it.localPath)
                }
                SpriteRenderer.applyGlBlendMode(mat?.blend)
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glDepthMask(false)

                // SS-08: prefer compile-time intrinsic asset dimensions over uploaded texture dims
                // so tier texture downsampling never shifts screen-space aspect ratios.
                val intrinsicW = asset?.width?.takeIf { it > 0 } ?: (texEntry?.width ?: viewportWidth)
                val intrinsicH = asset?.height?.takeIf { it > 0 } ?: (texEntry?.height ?: viewportHeight)
                sprites.renderOverlay(
                    node = node,
                    textureId = texId,
                    opacity = opacity,
                    program = materials.programUnlit,
                    viewportWidth = viewportWidth,
                    viewportHeight = viewportHeight,
                    assetWidth = intrinsicW,
                    assetHeight = intrinsicH,
                    renderTimeSec = renderTimeSec,
                    colorTint = mat?.color,
                    explicitFrameIndex = explicitFrameIndex
                )
            }
            "faceMesh" -> {
                val aspect = viewportWidth.toFloat() / viewportHeight.toFloat().coerceAtLeast(1f)
                // Category 10 W4 (P-W4.1): facial transfer uses the faceTransfer@1 variant and a
                // feathered landmark mask of the complete declared region. Falls back to the
                // authored texture when the independent camera source is unavailable.
                val transfer = mat?.facialTransfer
                val effectiveTransferStrength = (transfer?.strength ?: 0f).coerceIn(0f, 1f)
                val transferActive = transfer != null &&
                    activeCameraColorTextureId != 0 &&
                    effectiveTransferStrength > 0f
                var transferMaskId = 0
                var transferStrength = 0f
                var transferFeather = 0.15f
                if (transferActive && transfer != null) {
                    val regionMaskId = when (transfer.source) {
                        "left_eye" -> "left_eye"
                        "right_eye" -> "right_eye"
                        else -> "mouth_region"
                    }
                    val baseExpr = effect.maskDefs[regionMaskId]
                        ?: RegionMaskPass.BUILTIN_MASKS[regionMaskId]
                        ?: RegionMaskPass.MaskExpr.LandmarkLoop(regionMaskId, 0.008f)
                    val maskExpr = RegionMaskPass.MaskExpr.Feather(baseExpr, transfer.feather)
                    // P-W4.3: per-face mask key so two faces never share a cached mask target;
                    // the dynamic weight still resolves through the canonical region mask id.
                    val canonicalTransferMaskKey = "transfer_$regionMaskId"
                    val transferMaskKey = FacialTransferFrame.maskIdFor(regionMaskId, faceState.faceIndex)
                    val transferRt = regionMask.evaluateMaskToRtPool(
                        maskId = transferMaskKey,
                        expr = maskExpr,
                        faceState = faceState,
                        viewportWidth = viewportWidth,
                        viewportHeight = viewportHeight,
                        rtPool = rtPool,
                        propertySlots = effect.propertySlots,
                        scaleFactor = RtPool.RtScale.HALF.factor,
                        resourceOwner = resourceOwner,
                        weightKeyId = canonicalTransferMaskKey
                    )
                    if (transferRt.texId != 0) {
                        transferMaskId = transferRt.texId
                        transferStrength = effectiveTransferStrength
                        transferFeather = transfer.feather
                    }
                }
                val faceProgram = if (transferMaskId != 0) {
                    if (activeLogDepthEnabled && materials.programFaceTextureTransferLog != 0) {
                        materials.programFaceTextureTransferLog
                    } else if (materials.programFaceTextureTransfer != 0) {
                        materials.programFaceTextureTransfer
                    } else if (activeLogDepthEnabled && materials.programFaceTextureLog != 0) {
                        materials.programFaceTextureLog
                    } else {
                        materials.programFaceTexture
                    }
                } else if (activeLogDepthEnabled && materials.programFaceTextureLog != 0) {
                    materials.programFaceTextureLog
                } else {
                    materials.programFaceTexture
                }
                faceMesh.updateVertices(
                    faceState = faceState,
                    viewportAspect = aspect
                )

                val mapAsset = mat?.mapAssetId?.let { effect.assets[it] }
                val maskAsset = mat?.maskAssetId?.let { effect.assets[it] }
                val texId = mapAsset?.let { textures.getOrLoad(it.localPath, tierTexMaxSize) } ?: 0
                val maskId = maskAsset?.let { textures.getOrLoad(it.localPath, tierTexMaxSize) }
                val effectiveOpacity = opacity.coerceIn(0f, 1f)

                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                if (mat?.depthTest != false) {
                    GLES30.glEnable(GLES30.GL_DEPTH_TEST)
                } else {
                    GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                }
                GLES30.glDepthMask(mat?.depthWrite ?: false)

                // Phase 4: an external glTF mesh (468 vertices) replaces the canonical surface.
                var externalMesh: GlbLoader.GlbMesh? = null
                var externalMeshKey: String? = null
                val extAssetId = node.faceMeshExternalAssetId
                if (extAssetId != null) {
                    val extAsset = effect.assets[extAssetId]
                    if (extAsset != null) {
                        val extFile = File(extAsset.localPath)
                        val extModel = modelCache.getOrLoad(extFile)
                        externalMesh = extModel?.meshes?.firstOrNull {
                            it.cpuPositions.size / 3 == com.example.engine.pkg.UvRegistry.VERTEX_COUNT
                        }
                        // A02: the faceMesh external-surface cache is keyed by physical identity.
                        externalMeshKey = GlbModelCache.keyFor(extFile)?.toString()
                    }
                }

                if (externalMesh != null &&
                    faceMesh.configureExternalMesh(
                        assetKey = externalMeshKey ?: extAssetId!!,
                        mesh = externalMesh,
                        uvSet = node.faceMeshExternalUvSet,
                        resourceOwner = resourceOwner
                    )
                ) {
                    faceMesh.renderExternal(
                        viewProjectionMatrix = viewProjectionMatrix,
                        textureId = texId,
                        maskId = maskId,
                        opacity = effectiveOpacity,
                        program = faceProgram,
                        tintColor = mat?.color,
                        protectEyes = mat?.protectEyes ?: true,
                        protectLips = mat?.protectLips ?: true,
                        protectMouthInterior = mat?.protectMouthInterior ?: true,
                        frontFacing = faceState.isFrontCamera,
                        faceState = faceState,
                        blendMode = mat?.blend ?: "alpha",
                        cull = mat?.cull ?: false,
                        scale = node.faceMeshExternalScale,
                        expressionMultiplier = node.faceMeshExpressionMultiplier,
                        viewportAspect = aspect,
                        logDepthEnabled = activeLogDepthEnabled,
                        logDepthFarScale = activeLogDepthFarScale,
                        cameraTextureId = activeCameraColorTextureId,
                        transferMaskId = transferMaskId,
                        transferStrength = transferStrength,
                        transferFeather = transferFeather
                    )
                } else {
                    faceMesh.render(
                        viewProjectionMatrix = viewProjectionMatrix,
                        textureId = texId,
                        maskId = maskId,
                        opacity = effectiveOpacity,
                        program = faceProgram,
                        tintColor = mat?.color,
                        protectEyes = mat?.protectEyes ?: true,
                        protectLips = mat?.protectLips ?: true,
                        protectMouthInterior = mat?.protectMouthInterior ?: true,
                        frontFacing = faceState.isFrontCamera,
                        faceState = faceState,
                        blendMode = mat?.blend ?: "alpha",
                        cull = mat?.cull ?: false,
                        partsMask = node.faceMeshPartsMask,
                        logDepthEnabled = activeLogDepthEnabled,
                        logDepthFarScale = activeLogDepthFarScale,
                        cameraTextureId = activeCameraColorTextureId,
                        transferMaskId = transferMaskId,
                        transferStrength = transferStrength,
                        transferFeather = transferFeather
                    )
                }
            }
            "eyeColor", "recolor" -> {
                val rawMaskId = (node.faceMeshRegion ?: "iris").removePrefix("\$mask:").trim()
                val maskIdStr = rawMaskId.lowercase().replace('-', '_')
                val maskExpr = effect.maskDefs[maskIdStr]
                    ?: effect.maskDefs[rawMaskId]
                    ?: RegionMaskPass.BUILTIN_MASKS[maskIdStr]
                    ?: com.example.engine.pkg.FaceRegions.getRegionLoop(maskIdStr)?.let {
                        RegionMaskPass.MaskExpr.LandmarkLoop(maskIdStr)
                    }
                    ?: RegionMaskPass.BUILTIN_IRIS_MASK
                val maskRt = regionMask.evaluateMaskToRtPool(
                    maskId = maskIdStr,
                    expr = maskExpr,
                    faceState = faceState,
                    viewportWidth = viewportWidth,
                    viewportHeight = viewportHeight,
                    rtPool = rtPool,
                    propertySlots = effect.propertySlots,
                    scaleFactor = RtPool.RtScale.HALF.factor,
                    resourceOwner = resourceOwner
                )
                GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
                recolor.renderNode(
                    node = node,
                    effect = effect,
                    faceState = faceState,
                    opacity = opacity,
                    viewportWidth = viewportWidth,
                    viewportHeight = viewportHeight,
                    maskTextureId = maskRt?.texId ?: 0
                )
            }
            "model" -> {
                val asset = node.modelAssetId?.let { effect.assets[it] }
                // A02: physical-identity lookup; a failed/empty model is skipped, never drawn.
                val glbModel = asset?.let { modelCache.getOrLoad(File(it.localPath)) }
                if (asset != null && glbModel != null) {
                    drawnModelAssetIdsScratch.add(asset.id)
                    if (mat != null) drawnMaterialTemplatesScratch[mat.id] = mat.template
                    System.arraycopy(evaluator.worldMatrices, worldOffset, scratchNodeMat, 0, 16)
                    val matMapAsset = mat?.mapAssetId?.let { effect.assets[it] }
                    val matTexId = matMapAsset?.let { textures.getOrLoad(it.localPath, tierTexMaxSize) } ?: 0
                    val normalMapAsset = mat?.normalMapAssetId?.let { effect.assets[it] }
                    val normalMapTexId = normalMapAsset?.let { textures.getOrLoad(it.localPath, tierTexMaxSize) } ?: 0
                    val mrMapAsset = mat?.metallicRoughnessMapAssetId?.let { effect.assets[it] }
                    val mrMapTexId = mrMapAsset?.let { textures.getOrLoad(it.localPath, tierTexMaxSize) } ?: 0
                    val occMapAsset = mat?.occlusionMapAssetId?.let { effect.assets[it] }
                    val occMapTexId = occMapAsset?.let { textures.getOrLoad(it.localPath, tierTexMaxSize) } ?: 0
                    val emMapAsset = mat?.emissiveMapAssetId?.let { effect.assets[it] }
                    val emMapTexId = emMapAsset?.let { textures.getOrLoad(it.localPath, tierTexMaxSize) } ?: 0

                    val poseState = poseStateFor(effect, faceState.faceIndex, i, glbModel)
                    val modelTransfer = mat?.facialTransfer
                    val modelTransferStrength = (modelTransfer?.strength ?: 0f).coerceIn(0f, 1f)
                    val modelContourPlan = modelTransfer?.contourPlan
                    val modelContourFrame = if (modelContourPlan != null) {
                        resolveContourTransfer(mat, modelContourPlan, faceState, modelTransferStrength, false)
                    } else null
                    val modelTransferFrame = if (modelContourPlan == null) {
                        resolveCharacterTransferFrame(mat, faceState, modelTransferStrength)
                    } else null
                    modelRenderer.render(
                        model = glbModel,
                        node = node,
                        worldMatrix = scratchNodeMat,
                        viewProjectionMatrix = viewProjectionMatrix,
                        material = mat,
                        lighting = effect.lighting,
                        opacity = opacity,
                        programs = materials,
                        textureId = matTexId,
                        clips = effect.behaviorRunner.clips,
                        frontFacing = faceState.isFrontCamera,
                        normalMapTexId = normalMapTexId,
                        metallicRoughnessMapTexId = mrMapTexId,
                        occlusionMapTexId = occMapTexId,
                        emissiveMapTexId = emMapTexId,
                        allMaterials = effect.materials,
                        signalSlots = effect.signalBus.slotValues,
                        logDepthEnabled = activeLogDepthEnabled,
                        logDepthFarScale = activeLogDepthFarScale,
                        oitEnabled = oitActive,
                        oitPass = activeOitPass,
                        oitPrevDepthTexId = activeOitPrevDepthTexId,
                        oitInvViewportX = activeOitInvW,
                        oitInvViewportY = activeOitInvH,
                        poseState = poseState,
                        cameraTextureId = activeCameraColorTextureId,
                        transferFrame = modelTransferFrame,
                        transferStrength = if (modelTransferFrame != null || modelContourFrame != null) modelTransferStrength else 0f,
                        transferFeather = modelTransfer?.feather ?: 0.15f,
                        transferContour = modelContourFrame
                    )
                }
            }
        }
    }
}
