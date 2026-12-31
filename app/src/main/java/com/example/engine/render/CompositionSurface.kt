package com.example.engine.render

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLUtils
import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.ExecutionPlanBinder
import com.example.engine.capability.ExecutionPlanBindingResult
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.capture.CameraInputSurface
import com.example.engine.capture.FrameClock
import com.example.engine.capture.FrameRing
import com.example.engine.runtime.RuntimeControlConfigApplier
import com.example.engine.runtime.RuntimeControlState
import com.example.engine.runtime.RuntimeVisualConfig
import com.example.engine.debug.FrameTraceSections
import com.example.engine.debug.FrameTracing
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.photo.OffscreenRenderer
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.FaceRenderInstance
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * CompositionMode (README Section 11.5 & 21 Step 7):
 * - TRANSPARENT_OVERLAY: Initial architecture (`CameraX PreviewView + Transparent GL Surface`).
 *   PreviewView renders the camera feed; the transparent GL surface renders effects over PreviewView.
 * - SINGLE_SCENE_GL: Single-scene composition path in which GL imports the camera texture and
 *   renders camera background (Pass 1) and effects (Passes 2–9) together. Used when post effects,
 *   camera-pixel blend modes, eye recolor, or video recording require reading the camera frame in GL,
 *   or when selected by the user/offset test.
 */
enum class CompositionMode {
    TRANSPARENT_OVERLAY,
    SINGLE_SCENE_GL
}

/**
 * Measurement status for the Mandatory Preview-to-Overlay Offset Test (README Section 11.5 & 21 Step 7).
 * Never invents measurements when physical device recording has not been performed.
 */
enum class OffsetMeasurementStatus {
    NOT_MEASURED,
    MEASURED_ALIGNED,
    MEASURED_DETACHED
}

/**
 * CompositionSurface separation interface (README Section 11.5 & 21 Step 7).
 *
 * Separates scene evaluation and render graph execution from the output composition surface
 * so that `CompiledEffect`, scene model, package format, and rendering semantics remain
 * 100% identical whether rendering to `CameraX PreviewView + Transparent GL Surface` or
 * `Single-Scene GL Composition`.
 */
interface CompositionSurface {
    val mode: CompositionMode
    val renderGraph: RenderGraph
    val sceneEvaluator: SceneEvaluator
    val isSurfaceReady: Boolean
    val surfaceWidth: Int
    val surfaceHeight: Int
    val displayRotationDegrees: Int
    val isFrontCamera: Boolean
    /** BUG-09: authoritative active-camera bind generation (default -1 when unknown). */
    val cameraGeneration: Long
        get() = -1L
    val contextLossRecoveryCount: Int
    val areGlResourcesAllocated: Boolean
    val glCreateCount: Int
    val glReleaseCount: Int

    var activeEffect: CompiledEffect?

    /** X5.1: immutable package/effect/plan snapshot consumed once per frame. */
    var activeRuntimeSnapshot: RuntimeExecutionSnapshot?

    /**
     * X5.4: optional pinned certified-control state (for example a recording-pinned snapshot).
     * Null lets the surface read the governor's current state for the frame's plan.
     */
    var activeRuntimeControlState: RuntimeControlState?

    /**
     * R2: true when this surface renders overlay nodes into a separate display-only target and
     * excludes them from the Capture/Live scene target. Path B (SingleScene) is true; Path A's
     * transparent overlay presents directly to FBO 0 and keeps the combined pass.
     */
    val separatesOverlayTarget: Boolean
        get() = false

    /**
     * Called on the GL thread when the surface/EGL context is created or recreated after context loss.
     */
    fun onSurfaceCreated(width: Int = 0, height: Int = 0)

    /**
     * Called on the GL thread when surface dimensions or display rotation change.
     */
    fun onSurfaceChanged(width: Int, height: Int, rotationDegrees: Int = displayRotationDegrees)

    /**
     * Called when the surface is destroyed.
     */
    fun onSurfaceDestroyed()

    /**
     * Explicitly notifies the composition surface of an EGL/OpenGL context loss and restores
     * all GPU resources (shaders, VBOs/IBOs, textures, GLB models) on the GL thread.
     */
    fun onContextLostAndRecreated()

    /**
     * Lifecycle hooks:
     * - `onPause()`: stops frame processing only (no GL teardown on short pause).
     * - `onStop()`: releases GL resources on the GL thread (guarded against double-free).
     * - `onStart()` / `onResume()`: resumes frame processing and resets active effect behavior state;
     *   GL resources are restored once via the single idempotent entry point (`onSurfaceCreated` or
     *   lazy first draw in `renderFrame`).
     */
    fun onPause()
    fun onStop()
    fun onStart()
    fun onResume()

    /**
     * Updates camera orientation and lens configuration and re-derives transforms via FacePoseAdapter.
     */
    fun onCameraConfigChanged(
        isFrontCamera: Boolean,
        rotationDegrees: Int,
        cameraGeneration: Long = -1L
    )

    /**
     * Executes Pass 1 (composition surface clear or camera background draw) followed by
     * SignalBus, BehaviorRunner, SceneEvaluator, and Passes 2–9 in `RenderGraph` using
     * the identical `CompiledEffect` and `FaceState`.
     */
    fun renderFrame(
        faceState: FaceState,
        dtSec: Float,
        renderTimeSec: Float = 0f,
        nowMs: Long = 0L,
        governor: PerformanceGovernor? = null
    )

    /**
     * Shared-effect multi-face: the same compiled effect is evaluated once per face. Slot 0 is the
     * primary instance; additional states get their own runtime (signals/slots/behaviors) and
     * `SceneEvaluator` while camera-frame and post stages still execute once.
     */
    fun renderFrameMulti(
        faceStates: List<FaceState>,
        dtSec: Float,
        renderTimeSec: Float = 0f,
        nowMs: Long = 0L,
        governor: PerformanceGovernor? = null
    ) {
        renderFrame(
            faceState = faceStates.firstOrNull() ?: FaceState.EMPTY,
            dtSec = dtSec,
            renderTimeSec = renderTimeSec,
            nowMs = nowMs,
            governor = governor
        )
    }

    /**
     * Category 9 Phase 3: owner-scoped estimate for the scene MSAA attachments. `0` is a valid
     * estimate (no MSAA target is allocated), distinct from "accounting unavailable".
     */
    val estimatedMsaaBytes: Long
        get() = 0L

    /**
     * Releases the scene MSAA attachments only when they are not in use. Must run on the GL thread;
     * the generation guard makes a queued trim a no-op after an EGL context loss.
     *
     * @return the estimated bytes released.
     */
    fun trimIdleMsaa(expectedContextGeneration: Int): Long = 0L

    /**
     * Releases all GL resources owned by this composition surface on the GL thread.
     */
    fun release()
}

/**
 * Abstract base implementation sharing lifecycle, context recovery, and FacePoseAdapter transform
 * derivation across both `TransparentOverlayCompositionSurface` and `SingleSceneCompositionSurface`.
 */
abstract class BaseCompositionSurface(
    override val mode: CompositionMode,
    override val renderGraph: RenderGraph,
    override val sceneEvaluator: SceneEvaluator = SceneEvaluator(maxNodes = 64)
) : CompositionSurface {

    @Volatile
    override var isSurfaceReady: Boolean = false
        protected set

    @Volatile
    override var surfaceWidth: Int = 1080
        protected set

    @Volatile
    override var surfaceHeight: Int = 1920
        protected set

    @Volatile
    override var displayRotationDegrees: Int = 0
        protected set

    @Volatile
    override var isFrontCamera: Boolean = true
        protected set

    /**
     * BUG-09: authoritative active-camera bind generation pushed by CameraController. Never derived
     * from a FaceState (which may still describe the previous camera for a frame).
     */
    @Volatile
    override var cameraGeneration: Long = -1L
        protected set

    /**
     * BUG-09: after a lens switch/rebind, filter attachments are suppressed (camera background is
     * still rendered) until a valid tracking FaceState from the new camera arrives.
     */
    @Volatile
    var awaitingFreshCameraTracking: Boolean = false
        protected set

    @Volatile
    override var contextLossRecoveryCount: Int = 0
        protected set

    @Volatile
    override var areGlResourcesAllocated: Boolean = false
        protected set

    @Volatile
    var allocatedContextGeneration: Int = -1
        protected set

    @Volatile
    override var glCreateCount: Int = 0
        protected set

    @Volatile
    override var glReleaseCount: Int = 0
        protected set

    @Volatile
    var isPaused: Boolean = false
        protected set

    @Volatile
    var isStopped: Boolean = false
        protected set

    override var activeEffect: CompiledEffect? = null

    /**
     * X5.1: authoritative preview snapshot (package/effect/immutable plan). Read once at frame start
     * so primary and additional face instances in one frame share the same effect and plan identity.
     */
    @Volatile
    override var activeRuntimeSnapshot: RuntimeExecutionSnapshot? = null

    @Volatile
    override var activeRuntimeControlState: RuntimeControlState? = null

    @Volatile
    var frameExecutionPlan: ExecutionPlan? = null
        private set

    /**
     * XACA A01: immutable visual configuration resolved for the current frame from the pinned
     * [ExecutionPlan] and certified [RuntimeControlState]. Null when no effect is active (Normal).
     */
    @Volatile
    var frameVisualConfig: RuntimeVisualConfig? = null
        private set

    protected var hasInitializedOnce: Boolean = false

    /**
     * Invoked on the GL thread after [ensureGlResourcesOnGlThread] or
     * [onContextLostAndRecreated] completes a genuine GL resource restoration, so owners such as
     * PackagePreloader can re-validate active-plan readiness for the new context generation.
     */
    var onGlResourcesRestored: (() -> Unit)? = null

    /**
     * Single idempotent entry point for GL resource creation/restoration on the GL thread.
     * Invoked from [onSurfaceCreated] and lazily on the first draw in [renderFrame]:
     * - If GL resources already exist for the current `resourceOwner.contextGeneration`, skips immediately
     *   (preventing duplicate creation across `onResume`, `onSurfaceCreated`, and `renderFrame`).
     * - Otherwise creates or restores `renderGraph` and surface GL resources once and records the
     *   current `contextGeneration`.
     */
    fun ensureGlResourcesOnGlThread(): Boolean {
        renderGraph.resourceOwner.bindGlThread()
        val currentGen = renderGraph.resourceOwner.contextGeneration
        if (areGlResourcesAllocated &&
            allocatedContextGeneration == currentGen &&
            renderGraph.areGlResourcesAllocated &&
            renderGraph.allocatedContextGeneration == currentGen
        ) {
            return false
        }

        if (hasInitializedOnce) {
            contextLossRecoveryCount++
            val isActualContextLoss = !renderGraph.areGlResourcesAllocated ||
                renderGraph.allocatedContextGeneration != currentGen
            if (isActualContextLoss) {
                renderGraph.onContextRecreated(activeEffect)
            } else {
                onReleaseSurfaceGlResources()
            }
            onInitSurfaceGlResources(isContextRecovery = true)
        } else {
            renderGraph.init()
            onInitSurfaceGlResources(isContextRecovery = false)
            hasInitializedOnce = true
        }

        val finalGen = renderGraph.resourceOwner.contextGeneration
        areGlResourcesAllocated = true
        allocatedContextGeneration = finalGen
        glCreateCount++
        onGlResourcesRestored?.invoke()
        return true
    }

    /**
     * Idempotent GL resource release on the GL thread (used on `ON_STOP` and `release()`).
     * Guaranteed never to double-free if called multiple times.
     *
     * Fails closed when the caller is not the bound GL thread: releasing GL resources from a thread
     * without a current context is the source of "call to OpenGL ES API with no current context",
     * and the resources would leak anyway. The flags stay set so the GL thread can still release.
     */
    fun releaseGlResourcesOnGlThread(): Boolean {
        if (!renderGraph.resourceOwner.bindGlThread()) {
            return false
        }
        if (!areGlResourcesAllocated && !renderGraph.areGlResourcesAllocated) {
            return false
        }
        onReleaseSurfaceGlResources()
        renderGraph.release()
        areGlResourcesAllocated = false
        allocatedContextGeneration = -1
        glReleaseCount++
        return true
    }

    override fun onSurfaceCreated(width: Int, height: Int) {
        renderGraph.resourceOwner.bindGlThread()
        ensureGlResourcesOnGlThread()
        if (width > 0 && height > 0) {
            surfaceWidth = width
            surfaceHeight = height
            renderGraph.resize(width, height)
        }
        isSurfaceReady = true
    }

    override fun onSurfaceChanged(width: Int, height: Int, rotationDegrees: Int) {
        renderGraph.resourceOwner.bindGlThread()
        surfaceWidth = width.coerceAtLeast(1)
        surfaceHeight = height.coerceAtLeast(1)
        displayRotationDegrees = FacePoseAdapter.normalizeRotationDegrees(rotationDegrees)
        renderGraph.resize(surfaceWidth, surfaceHeight)
        isSurfaceReady = true
    }

    override fun onSurfaceDestroyed() {
        isSurfaceReady = false
        areGlResourcesAllocated = false
        allocatedContextGeneration = -1
        // BUG-01: handles from the destroyed surface/context must never be treated as valid. No
        // GL calls are issued here (there may be no current context); the next create restores once
        // through `onContextRecreated`.
        renderGraph.markSurfaceLost()
    }

    override fun onContextLostAndRecreated() {
        renderGraph.resourceOwner.bindGlThread()
        areGlResourcesAllocated = false
        allocatedContextGeneration = -1
        hasInitializedOnce = true
        contextLossRecoveryCount++
        renderGraph.onContextRecreated(activeEffect)
        onInitSurfaceGlResources(isContextRecovery = true)
        if (surfaceWidth > 0 && surfaceHeight > 0) {
            renderGraph.resize(surfaceWidth, surfaceHeight)
        }
        areGlResourcesAllocated = true
        allocatedContextGeneration = renderGraph.resourceOwner.contextGeneration
        glCreateCount++
        isSurfaceReady = true
        onGlResourcesRestored?.invoke()
    }

    override fun onPause() {
        // Short pause (ON_PAUSE): stop frame processing only; do NOT release GL resources
        isPaused = true
    }

    override fun onStop() {
        // Long/background stop (ON_STOP): release GL resources on the GL thread
        isPaused = true
        isStopped = true
        releaseGlResourcesOnGlThread()
    }

    override fun onStart() {
        isStopped = false
        if (surfaceWidth > 0 && surfaceHeight > 0 && hasInitializedOnce) {
            isSurfaceReady = true
        }
    }

    override fun onResume() {
        val wasPausedOrStopped = isPaused || isStopped
        isStopped = false
        isPaused = false
        if (wasPausedOrStopped) {
            // Reset behavior/clip/trigger/spring state on resume after a pause
            activeEffect?.reset()
            for (runtime in additionalFaceRuntimes) {
                runtime.effect.reset()
            }
            // BUG-04: a resumed session must not replay pre-pause attachment filter state.
            sceneEvaluator.resetAttachmentDamping()
            for (runtime in additionalFaceRuntimes) {
                runtime.evaluator.resetAttachmentDamping()
            }
        }
        if (surfaceWidth > 0 && surfaceHeight > 0 && hasInitializedOnce) {
            isSurfaceReady = true
        }
    }

    override fun onCameraConfigChanged(
        isFrontCamera: Boolean,
        rotationDegrees: Int,
        cameraGeneration: Long
    ) {
        val normalizedRotation = FacePoseAdapter.normalizeRotationDegrees(rotationDegrees)
        val frontChanged = this.isFrontCamera != isFrontCamera
        val generationChanged = cameraGeneration >= 0L && cameraGeneration != this.cameraGeneration
        this.isFrontCamera = isFrontCamera
        this.displayRotationDegrees = normalizedRotation
        if (cameraGeneration >= 0L) this.cameraGeneration = cameraGeneration
        if (frontChanged || generationChanged) {
            // BUG-09: per-camera reset — suppress stale filter attachments and clear rigid
            // attachment damping history until the new camera's tracking state is valid.
            awaitingFreshCameraTracking = true
            sceneEvaluator.resetAttachmentDamping()
            for (runtime in additionalFaceRuntimes) {
                runtime.evaluator.resetAttachmentDamping()
            }
        }
    }

    /**
     * BUG-09: true when a camera switch/rebind is awaiting valid new-camera tracking. A visible
     * TRACKING state clears the gate; otherwise only the camera background is rendered.
     */
    protected fun shouldSuppressAttachmentsForCameraSwitch(faceState: FaceState): Boolean {
        if (!awaitingFreshCameraTracking) return false
        val validFresh = faceState.isVisible && faceState.fadeWeight >= 0.001f
        if (validFresh) {
            awaitingFreshCameraTracking = false
            return false
        }
        return true
    }

    override fun renderFrame(
        faceState: FaceState,
        dtSec: Float,
        renderTimeSec: Float,
        nowMs: Long,
        governor: PerformanceGovernor?
    ) {
        if (isPaused || isStopped || !isSurfaceReady) return
        renderGraph.resourceOwner.bindGlThread()

        // Category 9 Phase 0: composition-submission span. Placed after every early return so the
        // section stays balanced on all paths; RenderGraph's per-pass sections nest inside it.
        val trace = FrameTracing.shared
        trace.begin(FrameTraceSections.RENDER_FRAME)

        // Lazy first draw / post-stop restoration via the single idempotent entry point
        ensureGlResourcesOnGlThread()

        // Preserve per-frame isFrontCamera and projectionParams carried on FaceState so a frame
        // captured before a lens switch never uses the new camera's values (only fall back to
        // surface's isFrontCamera when rendering FaceState.EMPTY).
        val effectiveFaceState = if (faceState === FaceState.EMPTY && faceState.isFrontCamera != isFrontCamera) {
            faceState.copy(isFrontCamera = isFrontCamera)
        } else {
            faceState
        }

        // D4/S1-1: publish the immutable session plan *before* Pass 1. Pass 1 performs the live MSAA
        // allocation decision, and the governor's AA demotion (`governorDisableTaa`/`governorDisableMsaa`)
        // is only observable through this snapshot. Publishing after Pass 1 left the ladder's AA step
        // latched but unapplied on the live preview path (see `frameTierConfig`).
        val runtimeSnapshot = activeRuntimeSnapshot
        val rawEffect = runtimeSnapshot?.effect ?: activeEffect
        val effect = resolveBoundEffectForFrame(rawEffect, runtimeSnapshot?.executionPlan)
        frameExecutionPlan = runtimeSnapshot?.executionPlan
        val visualConfig = if (effect != null) {
            resolveFrameVisualConfig(effect, runtimeSnapshot, governor)
        } else {
            null
        }
        frameVisualConfig = visualConfig

        // Pass 1: Surface-specific background handling (transparent clear vs single-scene camera pass)
        executePass1Background(effectiveFaceState)

        // SS-07: Pure face-independent effects do not wait for face tracking across camera switches.
        if (effect != null && !effect.requiresFaceTracking) {
            awaitingFreshCameraTracking = false
        }

        // BUG-09 + SS-07: after a lens switch/rebind, render the new camera background normally and
        // suppress stale face-dependent attachments until valid new-camera tracking arrives.
        // Face-independent nodes continue rendering across camera switches while face-dependent
        // nodes are held suppressed.
        val suppressFaceForSwitch = shouldSuppressAttachmentsForCameraSwitch(effectiveFaceState)
        if (suppressFaceForSwitch && (effect == null || !effect.effectiveHasFaceIndependentNodes())) {
            additionalFaceRuntimes.clear()
            additionalFaceRuntimesEffect = null
            renderGraph.resourceOwner.drainPendingDeletions()
            renderGraph.textures.stepFrameUploads(maxUploadsPerFrame = 1)
            onAfterRenderGraph(null, effectiveFaceState)
            trace.end()
            return
        }

        // Scene evaluation & Passes 2–9 using identical CompiledEffect and FaceState
        if (effect != null && visualConfig != null) {
            val frameFaceState = if (suppressFaceForSwitch) {
                additionalFaceRuntimes.clear()
                additionalFaceRuntimesEffect = null
                effectiveFaceState.copy(isVisible = false, fadeWeight = 0f)
            } else {
                effectiveFaceState
            }

            // 1. Evaluate SignalBus in topological order into float slots
            effect.signalBus.evaluate(frameFaceState, renderTimeSec)

            // 2. Step Behaviors (triggers -> clips -> maps -> springs -> scoped lifecycle fade)
            effect.behaviorRunner.step(
                dt = dtSec,
                signalBus = effect.signalBus,
                faceState = frameFaceState,
                slots = effect.propertySlots,
                nowMs = nowMs,
                nodeFollowsFaceLifecycle = effect.effectiveNodeFollowsFaceLifecycle()
            )

            // 3. Evaluate Scene Transforms & Anchors
            sceneEvaluator.evaluate(effect, frameFaceState, effect.propertySlots)

            // In TRANSPARENT_OVERLAY mode (Path A), fullscreen post nodes cannot read the underlying
            // PreviewView hardware surface and must be skipped in live preview only.
            if (mode == CompositionMode.TRANSPARENT_OVERLAY) {
                val nodes = effect.nodes
                for (i in nodes.indices) {
                    if (nodes[i].type == "post" && i < sceneEvaluator.isNodeVisible.size) {
                        sceneEvaluator.isNodeVisible[i] = false
                    }
                }
            }

            // 4. Execute multi-pass rendering (Passes 2–9) with DeterministicFrameContext
            val frameCtx = DeterministicFrameContext.forPreview(
                packageId = effect.packageId,
                renderTimeSec = renderTimeSec,
                frameIndex = nowMs,
                explicitSeed = effect.photoPolicy.seed
            )
            renderGraph.render(
                effect = effect,
                faceState = frameFaceState,
                evaluator = sceneEvaluator,
                viewportWidth = sceneRenderWidth(),
                viewportHeight = sceneRenderHeight(),
                governor = governor,
                frameContext = frameCtx,
                visualConfig = visualConfig,
                renderOverlayNodes = !separatesOverlayTarget,
                sceneFboId = sceneFboForPasses(),
                sceneColorTexId = sceneColorTexForPasses(),
                sceneDepthTexId = sceneDepthTexForPasses(),
                cameraColorTextureId = cameraColorTexForPasses(),
                sceneMsaaFboId = sceneMsaaFboForPasses(),
                sceneMsaaSamples = sceneSamplesForPasses()
            )
            onAfterRenderGraph(effect, frameFaceState)
        } else {
            // Even when no effect is active, drain pending GL deletions and staged preloads
            additionalFaceRuntimes.clear()
            additionalFaceRuntimesEffect = null
            renderGraph.resourceOwner.drainPendingDeletions()
            renderGraph.textures.stepFrameUploads(maxUploadsPerFrame = 1)
            onAfterRenderGraph(null, effectiveFaceState)
        }
        trace.end()
    }

    // Additional per-face runtimes. Index 0 is always the primary effect/evaluator above.
    private data class AdditionalFaceRuntime(
        val effect: CompiledEffect,
        val evaluator: SceneEvaluator
    )

    private val additionalFaceRuntimes = ArrayList<AdditionalFaceRuntime>(2)
    private var additionalFaceRuntimesEffect: CompiledEffect? = null

    override fun renderFrameMulti(
        faceStates: List<FaceState>,
        dtSec: Float,
        renderTimeSec: Float,
        nowMs: Long,
        governor: PerformanceGovernor?
    ) {
        if (faceStates.size <= 1) {
            // Second face is fully gone: drop its runtime so a future re-acquisition starts clean.
            if (additionalFaceRuntimes.isNotEmpty()) {
                additionalFaceRuntimes.clear()
                additionalFaceRuntimesEffect = null
            }
            renderFrame(
                faceState = faceStates.firstOrNull() ?: FaceState.EMPTY,
                dtSec = dtSec,
                renderTimeSec = renderTimeSec,
                nowMs = nowMs,
                governor = governor
            )
            return
        }
        if (isPaused || isStopped || !isSurfaceReady) return
        renderGraph.resourceOwner.bindGlThread()
        ensureGlResourcesOnGlThread()

        val effectiveStates = ArrayList<FaceState>(faceStates.size)
        for (state in faceStates) {
            effectiveStates.add(
                if (state === FaceState.EMPTY && state.isFrontCamera != isFrontCamera) {
                    state.copy(isFrontCamera = isFrontCamera)
                } else {
                    state
                }
            )
        }
        val primaryFaceState = effectiveStates[0]

        // D4/S1-1: publish before Pass 1, exactly as `renderFrame` does, so the MSAA allocation
        // reads the same snapshot the rest of the frame consumes.
        val runtimeSnapshot = activeRuntimeSnapshot
        val rawEffect = runtimeSnapshot?.effect ?: activeEffect
        val effect = resolveBoundEffectForFrame(rawEffect, runtimeSnapshot?.executionPlan)
        frameExecutionPlan = runtimeSnapshot?.executionPlan
        val visualConfig = if (effect != null) {
            resolveFrameVisualConfig(effect, runtimeSnapshot, governor)
        } else {
            null
        }
        frameVisualConfig = visualConfig

        executePass1Background(primaryFaceState)

        // SS-07: Pure face-independent effects do not wait for face tracking across camera switches.
        if (effect != null && !effect.requiresFaceTracking) {
            awaitingFreshCameraTracking = false
        }

        val suppressFaceForSwitch = shouldSuppressAttachmentsForCameraSwitch(primaryFaceState)
        if (suppressFaceForSwitch && (effect == null || !effect.effectiveHasFaceIndependentNodes())) {
            additionalFaceRuntimes.clear()
            additionalFaceRuntimesEffect = null
            renderGraph.resourceOwner.drainPendingDeletions()
            renderGraph.textures.stepFrameUploads(maxUploadsPerFrame = 1)
            onAfterRenderGraph(null, primaryFaceState)
            return
        }

        if (effect == null || visualConfig == null) {
            additionalFaceRuntimes.clear()
            additionalFaceRuntimesEffect = null
            renderGraph.resourceOwner.drainPendingDeletions()
            renderGraph.textures.stepFrameUploads(maxUploadsPerFrame = 1)
            onAfterRenderGraph(null, primaryFaceState)
            return
        }

        // Category 9 Phase 0: multi-face composition span (see `renderFrame`).
        val trace = FrameTracing.shared
        trace.begin(FrameTraceSections.RENDER_FRAME)

        if (suppressFaceForSwitch) {
            // SS-07: hybrid effect awaiting fresh new-camera tracking — drop multi-face instances
            // and render face-independent nodes only with face-dependent nodes suppressed.
            additionalFaceRuntimes.clear()
            additionalFaceRuntimesEffect = null
            val suppressedFaceState = primaryFaceState.copy(isVisible = false, fadeWeight = 0f)
            effect.signalBus.evaluate(suppressedFaceState, renderTimeSec)
            effect.behaviorRunner.step(
                dt = dtSec,
                signalBus = effect.signalBus,
                faceState = suppressedFaceState,
                slots = effect.propertySlots,
                nowMs = nowMs,
                nodeFollowsFaceLifecycle = effect.effectiveNodeFollowsFaceLifecycle()
            )
            sceneEvaluator.evaluate(effect, suppressedFaceState, effect.propertySlots)
            if (mode == CompositionMode.TRANSPARENT_OVERLAY) {
                val nodes = effect.nodes
                for (i in nodes.indices) {
                    if (nodes[i].type == "post" && i < sceneEvaluator.isNodeVisible.size) {
                        sceneEvaluator.isNodeVisible[i] = false
                    }
                }
            }
            val frameCtx = DeterministicFrameContext.forPreview(
                packageId = effect.packageId,
                renderTimeSec = renderTimeSec,
                frameIndex = nowMs,
                explicitSeed = effect.photoPolicy.seed
            )
            renderGraph.render(
                effect = effect,
                faceState = suppressedFaceState,
                evaluator = sceneEvaluator,
                viewportWidth = sceneRenderWidth(),
                viewportHeight = sceneRenderHeight(),
                governor = governor,
                frameContext = frameCtx,
                visualConfig = visualConfig,
                renderOverlayNodes = !separatesOverlayTarget,
                sceneFboId = sceneFboForPasses(),
                sceneColorTexId = sceneColorTexForPasses(),
                sceneDepthTexId = sceneDepthTexForPasses(),
                cameraColorTextureId = cameraColorTexForPasses(),
                sceneMsaaFboId = sceneMsaaFboForPasses(),
                sceneMsaaSamples = sceneSamplesForPasses()
            )
            onAfterRenderGraph(effect, suppressedFaceState)
            trace.end()
            return
        }

        ensureAdditionalFaceRuntimes(effect, effectiveStates.size)

        val instances = ArrayList<FaceRenderInstance>(effectiveStates.size)
        instances.add(FaceRenderInstance(effect, primaryFaceState, sceneEvaluator))
        for (index in effectiveStates.indices.drop(1)) {
            val runtime = additionalFaceRuntimes[index - 1]
            instances.add(FaceRenderInstance(runtime.effect, effectiveStates[index], runtime.evaluator))
        }

        for (instance in instances) {
            instance.effect.signalBus.evaluate(instance.faceState, renderTimeSec)
            instance.effect.behaviorRunner.step(
                dt = dtSec,
                signalBus = instance.effect.signalBus,
                faceState = instance.faceState,
                slots = instance.effect.propertySlots,
                nowMs = nowMs,
                nodeFollowsFaceLifecycle = instance.effect.effectiveNodeFollowsFaceLifecycle()
            )
            instance.evaluator.evaluate(
                instance.effect,
                instance.faceState,
                instance.effect.propertySlots
            )
            if (mode == CompositionMode.TRANSPARENT_OVERLAY) {
                val nodes = instance.effect.nodes
                for (i in nodes.indices) {
                    if (nodes[i].type == "post" && i < instance.evaluator.isNodeVisible.size) {
                        instance.evaluator.isNodeVisible[i] = false
                    }
                }
            }
        }

        val frameCtx = DeterministicFrameContext.forPreview(
            packageId = effect.packageId,
            renderTimeSec = renderTimeSec,
            frameIndex = nowMs,
            explicitSeed = effect.photoPolicy.seed
        )
        renderGraph.render(
            effect = effect,
            faceState = primaryFaceState,
            evaluator = sceneEvaluator,
            viewportWidth = sceneRenderWidth(),
            viewportHeight = sceneRenderHeight(),
            governor = governor,
            frameContext = frameCtx,
            visualConfig = visualConfig,
            additionalInstances = instances.drop(1),
            renderOverlayNodes = !separatesOverlayTarget,
            sceneFboId = sceneFboForPasses(),
            sceneColorTexId = sceneColorTexForPasses(),
            sceneDepthTexId = sceneDepthTexForPasses(),
            cameraColorTextureId = cameraColorTexForPasses(),
            sceneMsaaFboId = sceneMsaaFboForPasses(),
            sceneMsaaSamples = sceneSamplesForPasses()
        )
        onAfterRenderGraph(effect, primaryFaceState)
        trace.end()
    }

    /**
     * A01/A03: ensures any xfilter/4 effect rendered on a frame executes its bound [ExecutionPlan]
     * closure. An xfilter/4 effect without a pinned plan or with an invalid binding fails closed.
     */
    private fun resolveBoundEffectForFrame(
        effect: CompiledEffect?,
        plan: ExecutionPlan?
    ): CompiledEffect? {
        if (effect == null) return null
        if (effect.visualContract != null) {
            if (plan == null) {
                android.util.Log.w(
                    "CompositionSurface",
                    "Rejecting xfilter/4 effect '${effect.packageId}' without a pinned ExecutionPlan"
                )
                return null
            }
            if (effect.executionClosure?.planId == plan.planId &&
                effect.executionClosure.variantId == plan.variantId
            ) {
                return effect
            }
            return when (val bound = ExecutionPlanBinder.bind(plan, effect)) {
                is ExecutionPlanBindingResult.Bound -> bound.effect
                is ExecutionPlanBindingResult.Invalid -> {
                    android.util.Log.w(
                        "CompositionSurface",
                        "Rejecting unbound execution plan '${plan.planId}' on render frame: ${bound.reason}"
                    )
                    null
                }
            }
        }
        return effect
    }

    /**
     * A01: resolves the single immutable [RuntimeVisualConfig] for this frame from the pinned
     * [ExecutionPlan] and certified [RuntimeControlState]. Never invokes legacy tier adapters or
     * substitutes a hardcoded Tier A configuration.
     */
    private fun resolveFrameVisualConfig(
        effect: CompiledEffect,
        runtimeSnapshot: RuntimeExecutionSnapshot?,
        governor: PerformanceGovernor?
    ): RuntimeVisualConfig {
        governor?.applyPackageFrameBudget(effect.budgets.maxFrameMsP95)
        val plan = runtimeSnapshot?.executionPlan
        governor?.setRuntimeControlPlan(plan)
        if (plan != null) {
            val controlState = activeRuntimeControlState ?: governor?.runtimeControlStateFor(plan)
            return RuntimeVisualConfig.fromExecutionPlan(plan, controlState)
        }
        return RuntimeVisualConfig(
            planId = null,
            variantId = null,
            textureMaxSize = effect.budgets.maxTextureDim
                ?.takeIf { it >= RuntimeVisualConfig.MIN_TEXTURE_MAX_SIZE }
                ?: RuntimeVisualConfig.DEFAULT_TEXTURE_MAX_SIZE
        )
    }

    private fun ensureAdditionalFaceRuntimes(effect: CompiledEffect, activeFaceCount: Int) {
        val needed = (activeFaceCount - 1).coerceAtLeast(0)
        if (additionalFaceRuntimesEffect !== effect || additionalFaceRuntimes.size != needed) {
            additionalFaceRuntimes.clear()
            repeat(needed) {
                additionalFaceRuntimes.add(
                    AdditionalFaceRuntime(
                        effect = effect.newRuntimeInstance(),
                        evaluator = SceneEvaluator(maxNodes = sceneEvaluator.maxNodes)
                    )
                )
            }
            additionalFaceRuntimesEffect = effect
        }
    }

    override fun release() {
        releaseGlResourcesOnGlThread()
        isSurfaceReady = false
    }

    protected abstract fun onInitSurfaceGlResources(isContextRecovery: Boolean)
    protected abstract fun executePass1Background(faceState: FaceState)
    protected open fun onAfterRenderGraph(effect: CompiledEffect?, faceState: FaceState) {}

    /** R1.2 explicit pass-resource hooks: zero means "not available; declared reads fail closed". */
    protected open fun sceneFboForPasses(): Int = 0
    protected open fun sceneColorTexForPasses(): Int = 0
    protected open fun cameraColorTexForPasses(): Int = 0

    /** R3: multisample scene draw FBO and its sample count (0/1 when MSAA is inactive). */
    protected open fun sceneMsaaFboForPasses(): Int = 0
    protected open fun sceneSamplesForPasses(): Int = 1
    protected open fun sceneDepthTexForPasses(): Int = 0

    /**
     * R2.2: dimensions used to render the scene/Capture target. Path B overrides this to the
     * recorder's capture resolution while recording; the display target stays at surface size.
     */
    protected open fun sceneRenderWidth(): Int = surfaceWidth
    protected open fun sceneRenderHeight(): Int = surfaceHeight
    protected abstract fun onReleaseSurfaceGlResources()
}

/**
 * TransparentOverlayCompositionSurface (README Section 11.5 & 21 Step 7):
 * Initial architecture: `CameraX PreviewView + Transparent GL Surface`.
 * Pass 1 clears the color buffer to transparent `(0, 0, 0, 0)` so the underlying `PreviewView`
 * remains visible while Passes 2–8 composite 3D/2D scene nodes with premultiplied alpha on top.
 */
class TransparentOverlayCompositionSurface(
    renderGraph: RenderGraph = RenderGraph(),
    sceneEvaluator: SceneEvaluator = SceneEvaluator(maxNodes = 64)
) : BaseCompositionSurface(CompositionMode.TRANSPARENT_OVERLAY, renderGraph, sceneEvaluator) {

    override fun onInitSurfaceGlResources(isContextRecovery: Boolean) {
        if (hasActiveGlContext()) {
            GLES30.glClearColor(0f, 0f, 0f, 0f)
        }
    }

    override fun executePass1Background(faceState: FaceState) {
        if (hasActiveGlContext()) {
            GLES30.glColorMask(true, true, true, true)
            GLES30.glClearColor(0f, 0f, 0f, 0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        }
    }

    override fun onReleaseSurfaceGlResources() {
        // No extra camera background textures owned in transparent overlay mode
    }

    private fun hasActiveGlContext(): Boolean {
        return try {
            val ctx = EGL14.eglGetCurrentContext()
            ctx != null && ctx != EGL14.EGL_NO_CONTEXT
        } catch (t: Throwable) {
            false
        }
    }
}

/**
 * SingleSceneCompositionSurface (README Section 11.5 & 21 Step 7/10, Chunk B0):
 * Single-scene composition path (Path B) in which GL imports the camera texture (2D RGBA or EXTERNAL_OES
 * via [CameraInputSurface] and [FrameRing]) and renders:
 * `CAMERA_FRAME -> CAMERA_PIXEL_PASSES -> CLEAR_DEPTH -> OCCLUDERS -> OPAQUE_NODES -> TRANSPARENT_NODES -> POST_NODES -> OVERLAY_NODES -> FINAL_OUTPUT`.
 *
 * Single-Owner Input Policy (Chunk B0):
 * When [cameraInputSurface] is bound, [CameraInputSurface] is the single owner of `mirrorH`, `cropCenter`,
 * and `rotationDegrees` in `uTexMatrix`. Therefore `uMirrorX` in the background shader is `0` so the front
 * camera is never double-mirrored.
 */
class SingleSceneCompositionSurface(
    renderGraph: RenderGraph = RenderGraph(),
    sceneEvaluator: SceneEvaluator = SceneEvaluator(maxNodes = 64)
) : BaseCompositionSurface(CompositionMode.SINGLE_SCENE_GL, renderGraph, sceneEvaluator) {

    companion object {
        /**
         * SS-10: computes a column-major 4x4 texture UV transform (`FILL_CENTER`) when presenting
         * `sceneColorTex` (`srcWidth x srcHeight`, e.g. encoder-aligned recording dimensions) onto
         * FBO 0 (`dstWidth x dstHeight`), eliminating non-uniform preview stretch whenever aligned
         * capture aspect differs from surface aspect by > 1e-3.
         */
        internal fun computeFillCenterTexMatrix(
            srcWidth: Int,
            srcHeight: Int,
            dstWidth: Int,
            dstHeight: Int,
            out16: FloatArray
        ) {
            out16.fill(0f)
            out16[10] = 1f
            out16[15] = 1f
            val sw = srcWidth.coerceAtLeast(1).toFloat()
            val sh = srcHeight.coerceAtLeast(1).toFloat()
            val dw = dstWidth.coerceAtLeast(1).toFloat()
            val dh = dstHeight.coerceAtLeast(1).toFloat()
            val srcAspect = sw / sh
            val dstAspect = dw / dh
            if (kotlin.math.abs(srcAspect - dstAspect) <= 1e-3f) {
                out16[0] = 1f
                out16[5] = 1f
                return
            }
            if (srcAspect > dstAspect) {
                val uScale = (dstAspect / srcAspect).coerceIn(1e-5f, 1f)
                out16[0] = uScale
                out16[5] = 1f
                out16[12] = (1f - uScale) * 0.5f
            } else {
                val vScale = (srcAspect / dstAspect).coerceIn(1e-5f, 1f)
                out16[0] = 1f
                out16[5] = vScale
                out16[13] = (1f - vScale) * 0.5f
            }
        }

        private const val VS_CAMERA_BG = """#version 300 es
            layout(location = 0) in vec2 aPosition;
            layout(location = 1) in vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            uniform int uMirrorX;
            uniform int uIsExternalOes;
            out vec2 vTexCoord;
            void main() {
                vec2 uv = aTexCoord;
                if (uIsExternalOes == 0) {
                    uv.y = 1.0 - uv.y;
                }
                if (uMirrorX == 1) {
                    uv.x = 1.0 - uv.x;
                }
                vTexCoord = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
                gl_Position = vec4(aPosition, 0.0, 1.0);
            }
        """

        private const val FS_CAMERA_BG_2D = """#version 300 es
            precision mediump float;
            in vec2 vTexCoord;
            uniform sampler2D uCameraTex;
            out vec4 fragColor;
            void main() {
                fragColor = texture(uCameraTex, vTexCoord);
            }
        """

        private const val FS_CAMERA_BG_OES = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            in vec2 vTexCoord;
            uniform samplerExternalOES uCameraTex;
            out vec4 fragColor;
            void main() {
                fragColor = texture(uCameraTex, vTexCoord);
            }
        """
    }

    var cameraTextureId: Int = 0
        private set
    var isExternalOesTexture: Boolean = false
        private set
    var pass1ExecutionCount: Int = 0
        private set

    var cameraInputSurface: CameraInputSurface? = null
        private set

    private var ownedUploadedCameraTexId: Int = 0
    private var ownedOesCameraTexId: Int = 0
    private var cameraFrameBitmap: Bitmap? = null
    private var cameraFrameAlreadyMirrored: Boolean = true

    private var sceneFbo: Int = 0
    private var sceneColorTex: Int = 0
    private var sceneDepthRbo: Int = 0
    private var sceneDepthTex: Int = 0
    private var sceneWithDepth: Boolean = true
    private var sceneFboWidth: Int = 0
    private var sceneFboHeight: Int = 0

    // R2: display-only Overlay target. Survives for the surface lifetime, cleared every frame,
    // never fed to VideoRecorderPipeline and never used as the Capture target.
    private var overlayFbo: Int = 0
    private var overlayColorTex: Int = 0
    private var overlayFboWidth: Int = 0
    private var overlayFboHeight: Int = 0

    // R1.2: 2D camera sample target for `$camera` custom-pass reads. The live input is usually an
    // OES texture, which cannot bind to the allow-listed post shader's sampler2D.
    private var cameraCopyFbo: Int = 0
    private var cameraCopyTex: Int = 0
    private var cameraCopyFboWidth: Int = 0
    private var cameraCopyFboHeight: Int = 0

    // R3: multisample scene draw target. The pool-owned `$scene` target remains the single-sample
    // resolve destination used by post, presentation and recording.
    private var msaaSceneFbo: Int = 0
    private var msaaColorRbo: Int = 0
    private var msaaDepthRbo: Int = 0
    private var msaaSceneWidth: Int = 0
    private var msaaSceneHeight: Int = 0
    private var msaaSceneSamples: Int = 1

    val currentSceneSampleCount: Int
        get() = if (msaaSceneFbo != 0) msaaSceneSamples else 1

    /**
     * D4/S1-1: the sample count [resolveSceneMsaaSamples] selected for the current frame, recorded
     * before the GL-context guard so the live-path AA wiring stays verifiable without an EGL context
     * (`currentSceneSampleCount` reports the *allocated* target, which needs a real context).
     */
    var lastResolvedSceneSamples: Int = 1
        private set

    override val separatesOverlayTarget: Boolean = true

    override fun sceneFboForPasses(): Int = sceneFbo
    override fun sceneColorTexForPasses(): Int = sceneColorTex
    override fun cameraColorTexForPasses(): Int = cameraCopyTex
    override fun sceneMsaaFboForPasses(): Int = msaaSceneFbo
    override fun sceneSamplesForPasses(): Int = if (msaaSceneFbo != 0) msaaSceneSamples else 1

    override val estimatedMsaaBytes: Long
        get() = if (msaaSceneFbo != 0) {
            RtMemoryBudget.msaaTargetBytes(msaaSceneWidth, msaaSceneHeight, msaaSceneSamples)
        } else {
            0L
        }

    /**
     * An allocated MSAA target is the active `$scene` attachment, so it is never "idle": the plan's
     * own `ensureSceneMsaa(requested <= 1)` path releases it when the governor sheds MSAA. This
     * method therefore only returns a release for the already-unused state (0 bytes), which keeps
     * the memory-pressure path uniform without freeing a live attachment.
     */
    override fun trimIdleMsaa(expectedContextGeneration: Int): Long {
        if (renderGraph.resourceOwner.contextGeneration != expectedContextGeneration) return 0L
        if (msaaSceneFbo == 0) return 0L
        return 0L
    }
    override fun sceneDepthTexForPasses(): Int = sceneDepthTex

    override fun sceneRenderWidth(): Int = captureRenderWidth()
    override fun sceneRenderHeight(): Int = captureRenderHeight()

    /** R2.2 public diagnostics: the dimensions the scene/Capture target will render at next frame. */
    val currentSceneRenderWidth: Int
        get() = sceneRenderWidth()

    val currentSceneRenderHeight: Int
        get() = sceneRenderHeight()

    private fun captureRenderWidth(): Int {
        val recorder = videoRecorder
        return if (recorder != null &&
            recorder.state == com.example.engine.capture.VideoRecorderPipeline.State.RECORDING
        ) {
            recorder.captureWidth.coerceAtLeast(1)
        } else {
            surfaceWidth.coerceAtLeast(1)
        }
    }

    private fun captureRenderHeight(): Int {
        val recorder = videoRecorder
        return if (recorder != null &&
            recorder.state == com.example.engine.capture.VideoRecorderPipeline.State.RECORDING
        ) {
            recorder.captureHeight.coerceAtLeast(1)
        } else {
            surfaceHeight.coerceAtLeast(1)
        }
    }

    val currentCameraCopyTexId: Int
        get() = cameraCopyTex

    val currentOverlayFboId: Int
        get() = overlayFbo

    val currentOverlayColorTexId: Int
        get() = overlayColorTex

    val currentOverlayFboWidth: Int
        get() = overlayFboWidth

    val currentOverlayFboHeight: Int
        get() = overlayFboHeight

    val currentSceneFboId: Int
        get() = sceneFbo

    val currentSceneColorTexId: Int
        get() = sceneColorTex

    val currentSceneFboWidth: Int
        get() = sceneFboWidth

    val currentSceneFboHeight: Int
        get() = sceneFboHeight

    /** R4: sampleable `$scene` depth texture handle, or 0 when depth is a renderbuffer/absent. */
    val currentSceneDepthTextureId: Int
        get() = sceneDepthTex

    var videoRecorder: com.example.engine.capture.VideoRecorderPipeline? = null

    private val identityMatrix16 = FloatArray(16).apply {
        this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f
    }

    /** SS-10: scratch 4x4 UV matrix for aspect-preserving FILL_CENTER presentation of sceneColorTex. */
    private val presentTexMatrixScratch = FloatArray(16).apply {
        this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f
    }

    /** SS-P4 (SS-11): true when the most recent Pass 1 allocated/drew the 2D camera copy target. */
    @Volatile
    var lastFrameUsedCameraCopy: Boolean = false
        private set

    /** SS-P4 (SS-12): true when the most recent frame rendered display-only overlays directly onto FBO 0. */
    @Volatile
    var lastFrameOverlayRenderedDirectToFbo0: Boolean = false
        private set

    /** SS-P4 (SS-11): live estimated byte footprint of the lazy `cameraCopyFbo` (0 when unallocated). */
    val estimatedCameraCopyBytes: Long
        get() = if (cameraCopyFbo != 0 && cameraCopyFboWidth > 0 && cameraCopyFboHeight > 0) {
            cameraCopyFboWidth.toLong() * cameraCopyFboHeight.toLong() * 4L
        } else {
            0L
        }

    /** SS-P4 (SS-12): live estimated byte footprint of `overlayFbo` (0 when drawing direct to FBO 0). */
    val estimatedOverlayFboBytes: Long
        get() = if (overlayFbo != 0 && overlayFboWidth > 0 && overlayFboHeight > 0) {
            overlayFboWidth.toLong() * overlayFboHeight.toLong() * 4L
        } else {
            0L
        }

    /**
     * Last uniform `uMirrorX` value (`0` or `1`) applied in `executePass1Background` (exposed for unit tests).
     */
    var lastShaderMirrorXUniform: Int = 0
        private set

    /**
     * Last camera frame slot read from [CameraInputSurface] / [FrameRing] during Pass 1.
     */
    var lastReadCameraFrameEntry: FrameRing.FrameSlot? = null
        private set

    val hasCameraSceneInput: Boolean
        get() = cameraTextureId != 0 ||
            cameraFrameBitmap != null ||
            (cameraInputSurface != null && (cameraInputSurface!!.hasValidFrame || cameraInputSurface!!.isAttachedToGl))

    val isCameraTextureOk: Boolean
        get() = (cameraInputSurface != null && cameraInputSurface!!.hasValidFrame) ||
            cameraTextureId != 0 ||
            cameraFrameBitmap != null

    val latestCameraSensorTimestampNs: Long
        get() = cameraInputSurface?.lastSensorTimestampNs ?: 0L

    var lastComposedSceneBitmap: Bitmap? = null
        private set

    private val cpuSceneCompositor by lazy { OffscreenRenderer() }

    private var bgProgram2D: Int = 0
    private var bgProgramOes: Int = 0
    private var bgQuadVao: Int = 0
    private var bgQuadVbo: Int = 0
    private val texMatrix = FloatArray(16).apply {
        this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f
    }

    fun getCurrentTexMatrix(): FloatArray = texMatrix.clone()

    /**
     * Binds a [CameraInputSurface] (Path B single-owner camera input with [FrameRing]).
     */
    fun bindCameraInputSurface(inputSurface: CameraInputSurface?) {
        this.cameraInputSurface = inputSurface
        if (inputSurface != null) {
            // CameraInputSurface is the single owner of mirrorH, cropCenter, and rotationDegrees
            cameraFrameAlreadyMirrored = true
            inputSurface.updateOptions(
                inputSurface.options.copy(
                    mirrorH = isFrontCamera,
                    viewportWidth = surfaceWidth,
                    viewportHeight = surfaceHeight
                )
            )
            if (inputSurface.boundTextureId != 0) {
                cameraTextureId = inputSurface.boundTextureId
                isExternalOesTexture = true
            } else if (hasActiveGlContext()) {
                ensureOesCameraTextureAttachedOnGlThread(inputSurface)
            }
        }
    }

    fun bindCameraTexture(textureId: Int, isExternalOes: Boolean = false, transformMatrix: FloatArray? = null) {
        cameraTextureId = textureId
        isExternalOesTexture = isExternalOes
        if (transformMatrix != null && transformMatrix.size == 16) {
            System.arraycopy(transformMatrix, 0, texMatrix, 0, 16)
        }
    }

    /**
     * Imports a camera frame Bitmap into the single-scene composition surface.
     * On an active GL context, uploads to a `GL_TEXTURE_2D` camera texture for Pass 1;
     * also updates `lastComposedSceneBitmap` combining Pass 1 camera + Passes 2–8 scene & post nodes.
     */
    fun bindCameraFrameBitmap(bitmap: Bitmap?, alreadyMirroredForFrontCamera: Boolean = true) {
        cameraFrameBitmap = bitmap
        cameraFrameAlreadyMirrored = alreadyMirroredForFrontCamera
        if (bitmap != null && hasActiveGlContext()) {
            renderGraph.resourceOwner.bindGlThread()
            if (ownedUploadedCameraTexId == 0) {
                val texs = IntArray(1)
                GLES30.glGenTextures(1, texs, 0)
                ownedUploadedCameraTexId = texs[0]
                if (ownedUploadedCameraTexId != 0) {
                    renderGraph.resourceOwner.trackTexture(ownedUploadedCameraTexId)
                }
            }
            if (ownedUploadedCameraTexId != 0) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ownedUploadedCameraTexId)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
                cameraTextureId = ownedUploadedCameraTexId
                isExternalOesTexture = false
            }
        }
    }

    override fun onSurfaceChanged(width: Int, height: Int, rotationDegrees: Int) {
        super.onSurfaceChanged(width, height, rotationDegrees)
        cameraInputSurface?.let { input ->
            input.updateOptions(
                input.options.copy(
                    mirrorH = isFrontCamera,
                    viewportWidth = surfaceWidth,
                    viewportHeight = surfaceHeight
                )
            )
        }
    }

    override fun onCameraConfigChanged(
        isFrontCamera: Boolean,
        rotationDegrees: Int,
        cameraGeneration: Long
    ) {
        super.onCameraConfigChanged(isFrontCamera, rotationDegrees, cameraGeneration)
        cameraInputSurface?.let { input ->
            input.updateOptions(
                input.options.copy(
                    mirrorH = isFrontCamera,
                    viewportWidth = surfaceWidth,
                    viewportHeight = surfaceHeight
                )
            )
        }
    }

    override fun onPause() {
        super.onPause()
        cameraInputSurface?.let { input ->
            if (input.options.pausable) {
                input.setPaused(true)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        cameraInputSurface?.setPaused(false)
    }

    private fun ensureOesCameraTextureAttachedOnGlThread(inputSurface: CameraInputSurface) {
        if (!hasActiveGlContext()) return
        renderGraph.resourceOwner.bindGlThread()
        if (ownedOesCameraTexId == 0) {
            val texs = IntArray(1)
            GLES30.glGenTextures(1, texs, 0)
            ownedOesCameraTexId = texs[0]
            if (ownedOesCameraTexId != 0) {
                renderGraph.resourceOwner.trackTexture(ownedOesCameraTexId)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ownedOesCameraTexId)
                GLES30.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES30.GL_TEXTURE_MIN_FILTER,
                    GLES30.GL_LINEAR
                )
                GLES30.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES30.GL_TEXTURE_MAG_FILTER,
                    GLES30.GL_LINEAR
                )
                GLES30.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES30.GL_TEXTURE_WRAP_S,
                    GLES30.GL_CLAMP_TO_EDGE
                )
                GLES30.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES30.GL_TEXTURE_WRAP_T,
                    GLES30.GL_CLAMP_TO_EDGE
                )
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
            }
        }
        if (ownedOesCameraTexId != 0 && (!inputSurface.isAttachedToGl || inputSurface.boundTextureId != ownedOesCameraTexId)) {
            inputSurface.attachToGlContext(ownedOesCameraTexId)
        }
        if (ownedOesCameraTexId != 0) {
            cameraTextureId = ownedOesCameraTexId
            isExternalOesTexture = true
        }
    }

    /**
     * R1.2: the scene target is pool-owned (`$scene`, RGBA8 + D24 renderbuffer) rather than a
     * surface-local FBO. `RtPool` reuses it across frames and reallocates on resize/context loss.
     */
    private fun ensureSceneFbo(width: Int, height: Int) {
        if (!hasActiveGlContext()) return
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val declared = activeEffect?.renderResources?.renderTargets?.get("\$scene")
        val wantDepth = declared?.depthBuffer != DepthBufferMode.FORCE_OFF
        val wantDepthTexture = wantDepth && declared?.depthTexture == true
        val wantStencil = wantDepth && declared?.stencil == true
        val pooled = renderGraph.rtPool.getNamedTarget("\$scene")
        if (sceneFbo != 0 && sceneColorTex != 0 &&
            sceneFboWidth == w && sceneFboHeight == h &&
            sceneWithDepth == wantDepth &&
            ((pooled?.depthTexId ?: 0) != 0) == wantDepthTexture &&
            pooled?.stencil == wantStencil &&
            pooled?.fboId == sceneFbo && pooled.texId == sceneColorTex
        ) {
            return
        }
        releaseSceneFbo()
        try {
            val target = renderGraph.rtPool.acquireNamed(
                name = "\$scene",
                baseWidth = w,
                baseHeight = h,
                format = RtPool.RtFormat.RGBA8,
                scaleFactor = 1.0f,
                withDepth = wantDepth,
                depthTexture = wantDepthTexture,
                stencil = wantStencil,
                resourceOwner = renderGraph.resourceOwner
            )
            if (target.fboId == 0 || target.texId == 0) {
                releaseSceneFbo()
                return
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fboId)
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                renderGraph.rtPool.releaseNamed("\$scene", renderGraph.resourceOwner)
                sceneFbo = 0
                sceneColorTex = 0
                sceneDepthRbo = 0
                sceneDepthTex = 0
                sceneWithDepth = true
                sceneFboWidth = 0
                sceneFboHeight = 0
                return
            }
            sceneFbo = target.fboId
            sceneColorTex = target.texId
            sceneDepthRbo = target.depthRboId
            sceneDepthTex = target.depthTexId
            sceneWithDepth = target.withDepth
            sceneFboWidth = target.width
            sceneFboHeight = target.height
        } catch (_: Throwable) {
            releaseSceneFbo()
        }
    }

    private fun releaseSceneFbo() {
        if (sceneFbo != 0 || sceneColorTex != 0) {
            renderGraph.rtPool.releaseNamed("\$scene", renderGraph.resourceOwner)
        }
        sceneFbo = 0
        sceneColorTex = 0
        sceneDepthRbo = 0
        sceneDepthTex = 0
        sceneWithDepth = true
        sceneFboWidth = 0
        sceneFboHeight = 0
    }

    /**
     * R2: creates the display-only Overlay target at the surface (native display) resolution.
     * It has colour only; overlay nodes are screen-space and do not participate in depth.
     */
    private fun ensureOverlayFbo(width: Int, height: Int) {
        if (!hasActiveGlContext()) return
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        if (overlayFbo != 0 && overlayColorTex != 0 &&
            overlayFboWidth == w && overlayFboHeight == h
        ) {
            return
        }
        releaseOverlayFbo()
        try {
            val fbos = IntArray(1)
            val texs = IntArray(1)
            GLES30.glGenFramebuffers(1, fbos, 0)
            GLES30.glGenTextures(1, texs, 0)
            overlayFbo = fbos[0]
            overlayColorTex = texs[0]
            if (overlayFbo == 0 || overlayColorTex == 0) {
                releaseOverlayFbo()
                return
            }
            renderGraph.resourceOwner.trackFramebuffer(overlayFbo)
            renderGraph.resourceOwner.trackTexture(overlayColorTex)

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, overlayColorTex)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, overlayFbo)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                overlayColorTex,
                0
            )
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                releaseOverlayFbo()
                return
            }
            overlayFboWidth = w
            overlayFboHeight = h
        } catch (_: Throwable) {
            releaseOverlayFbo()
        }
    }

    private fun releaseOverlayFbo() {
        if (overlayFbo != 0) {
            renderGraph.resourceOwner.queueDeleteFramebuffer(overlayFbo)
            overlayFbo = 0
        }
        if (overlayColorTex != 0) {
            renderGraph.resourceOwner.queueDeleteTexture(overlayColorTex)
            overlayColorTex = 0
        }
        overlayFboWidth = 0
        overlayFboHeight = 0
    }

    /** R1.2: 2D copy of the live camera frame, exposed to custom passes as `$camera`. */
    private fun ensureCameraCopyFbo(width: Int, height: Int) {
        if (!hasActiveGlContext()) return
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        if (cameraCopyFbo != 0 && cameraCopyTex != 0 &&
            cameraCopyFboWidth == w && cameraCopyFboHeight == h
        ) {
            return
        }
        releaseCameraCopyFbo()
        try {
            val fbos = IntArray(1)
            val texs = IntArray(1)
            GLES30.glGenFramebuffers(1, fbos, 0)
            GLES30.glGenTextures(1, texs, 0)
            cameraCopyFbo = fbos[0]
            cameraCopyTex = texs[0]
            if (cameraCopyFbo == 0 || cameraCopyTex == 0) {
                releaseCameraCopyFbo()
                return
            }
            renderGraph.resourceOwner.trackFramebuffer(cameraCopyFbo)
            renderGraph.resourceOwner.trackTexture(cameraCopyTex)

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cameraCopyTex)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, cameraCopyFbo)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                cameraCopyTex,
                0
            )
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                releaseCameraCopyFbo()
                return
            }
            cameraCopyFboWidth = w
            cameraCopyFboHeight = h
        } catch (_: Throwable) {
            releaseCameraCopyFbo()
        }
    }

    private fun releaseCameraCopyFbo() {
        if (cameraCopyFbo != 0) {
            renderGraph.resourceOwner.queueDeleteFramebuffer(cameraCopyFbo)
            cameraCopyFbo = 0
        }
        if (cameraCopyTex != 0) {
            renderGraph.resourceOwner.queueDeleteTexture(cameraCopyTex)
            cameraCopyTex = 0
        }
        cameraCopyFboWidth = 0
        cameraCopyFboHeight = 0
    }

    /**
     * R3: creates the multisample scene draw target when the `$scene` target requests MSAA and the
     * policy allows it. The pool-owned single-sample `$scene` target is the resolve destination.
     *
     * [requested] is resolved by [resolveSceneMsaaSamples] from the published frame plan; this method
     * only owns the GL allocation, so the decision stays testable without an EGL context.
     */
    private fun ensureSceneMsaa(requested: Int, width: Int, height: Int) {
        if (requested <= 1) {
            releaseSceneMsaa()
            return
        }
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)

        val maxSamples = try {
            val out = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_SAMPLES, out, 0)
            out[0]
        } catch (_: Throwable) {
            0
        }
        val samples = requested.coerceAtMost(maxSamples)
        if (samples < MsaaPolicy.MIN_SAMPLES) {
            releaseSceneMsaa()
            return
        }
        if (msaaSceneFbo != 0 && msaaSceneSamples == samples &&
            msaaSceneWidth == w && msaaSceneHeight == h
        ) {
            return
        }
        releaseSceneMsaa()
        try {
            val fbos = IntArray(1)
            val rbos = IntArray(2)
            GLES30.glGenFramebuffers(1, fbos, 0)
            GLES30.glGenRenderbuffers(2, rbos, 0)
            msaaSceneFbo = fbos[0]
            msaaColorRbo = rbos[0]
            msaaDepthRbo = rbos[1]
            if (msaaSceneFbo == 0 || msaaColorRbo == 0) {
                releaseSceneMsaa()
                return
            }
            renderGraph.resourceOwner.trackFramebuffer(msaaSceneFbo)
            renderGraph.resourceOwner.trackRenderbuffer(msaaColorRbo)
            if (msaaDepthRbo != 0) renderGraph.resourceOwner.trackRenderbuffer(msaaDepthRbo)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, msaaSceneFbo)
            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, msaaColorRbo)
            GLES30.glRenderbufferStorageMultisample(
                GLES30.GL_RENDERBUFFER, samples, GLES30.GL_RGBA8, w, h
            )
            GLES30.glFramebufferRenderbuffer(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_RENDERBUFFER, msaaColorRbo
            )
            if (msaaDepthRbo != 0) {
                GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, msaaDepthRbo)
                GLES30.glRenderbufferStorageMultisample(
                    GLES30.GL_RENDERBUFFER, samples, GlDepthFormat.INTERNAL_FORMAT, w, h
                )
                GLES30.glFramebufferRenderbuffer(
                    GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
                    GLES30.GL_RENDERBUFFER, msaaDepthRbo
                )
            }
            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, 0)
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                releaseSceneMsaa()
                return
            }
            msaaSceneWidth = w
            msaaSceneHeight = h
            msaaSceneSamples = samples
        } catch (_: Throwable) {
            releaseSceneMsaa()
        }
    }

    /**
     * D4/S1-1: the sample count the live `$scene` target must use this frame.
     *
     * Resolved from [frameTierConfig] — the plan published by the enclosing [renderFrame] /
     * [renderFrameMulti] — never by re-resolving the static tier. `TierPolicy.resolveEffectiveTier`
     * alone cannot see the governor's AA overlays, so re-resolving here would leave the ladder's
     * `governorDisableMsaa`/`governorDisableTaa` step latched but unapplied on the live path.
     *
     * The fallback only runs when no frame plan has been published (direct Pass-1 invocation, e.g.
     * from a test); it preserves the pre-S1-1 behaviour exactly.
     */
    private fun resolveSceneMsaaSamples(effect: CompiledEffect?): Int {
        if (effect == null) return 1
        return MsaaPolicy.resolveSamples(
            effect,
            tierDisablesMsaa = false,
            taaActive = TaaPolicy.isActive(effect, tierDisablesTaa = false)
        )
    }

    private fun releaseSceneMsaa() {
        if (msaaSceneFbo != 0) {
            renderGraph.resourceOwner.queueDeleteFramebuffer(msaaSceneFbo)
            msaaSceneFbo = 0
        }
        if (msaaColorRbo != 0) {
            renderGraph.resourceOwner.untrackRenderbuffer(msaaColorRbo)
            if (hasActiveGlContext()) {
                try {
                    GLES30.glDeleteRenderbuffers(1, intArrayOf(msaaColorRbo), 0)
                } catch (_: Throwable) {
                }
            }
            msaaColorRbo = 0
        }
        if (msaaDepthRbo != 0) {
            renderGraph.resourceOwner.untrackRenderbuffer(msaaDepthRbo)
            if (hasActiveGlContext()) {
                try {
                    GLES30.glDeleteRenderbuffers(1, intArrayOf(msaaDepthRbo), 0)
                } catch (_: Throwable) {
                }
            }
            msaaDepthRbo = 0
        }
        msaaSceneWidth = 0
        msaaSceneHeight = 0
        msaaSceneSamples = 1
    }

    override fun onInitSurfaceGlResources(isContextRecovery: Boolean) {
        if (isContextRecovery) {
            if (cameraTextureId == ownedOesCameraTexId || cameraTextureId == ownedUploadedCameraTexId) {
                cameraTextureId = 0
            }
            sceneFbo = 0
            sceneColorTex = 0
            sceneDepthRbo = 0
            sceneDepthTex = 0
            sceneWithDepth = true
            sceneFboWidth = 0
            sceneFboHeight = 0
            overlayFbo = 0
            overlayColorTex = 0
            overlayFboWidth = 0
            overlayFboHeight = 0
            cameraCopyFbo = 0
            cameraCopyTex = 0
            cameraCopyFboWidth = 0
            cameraCopyFboHeight = 0
            msaaSceneFbo = 0
            msaaColorRbo = 0
            msaaDepthRbo = 0
            msaaSceneWidth = 0
            msaaSceneHeight = 0
            msaaSceneSamples = 1
            bgProgram2D = 0
            bgProgramOes = 0
            bgQuadVao = 0
            bgQuadVbo = 0
            ownedOesCameraTexId = 0
            ownedUploadedCameraTexId = 0
            cameraInputSurface?.detachFromGlContext()
        }
        if (!hasActiveGlContext()) return
        buildCameraBackgroundResources()
        cameraInputSurface?.let { input ->
            ensureOesCameraTextureAttachedOnGlThread(input)
        }
        cameraFrameBitmap?.let { bmp ->
            bindCameraFrameBitmap(bmp, cameraFrameAlreadyMirrored)
        }
    }

    override fun executePass1Background(faceState: FaceState) {
        pass1ExecutionCount++
        val renderW = sceneRenderWidth()
        val renderH = sceneRenderHeight()
        // BUG-09: background mirroring follows the authoritative active-camera configuration, not
        // a FaceState that may still describe the previous camera.
        val activeIsFrontCamera = isFrontCamera
        val inputSurface = cameraInputSurface
        if (inputSurface != null) {
            if (!inputSurface.isAttachedToGl && hasActiveGlContext()) {
                ensureOesCameraTextureAttachedOnGlThread(inputSurface)
            }
            if (surfaceWidth > 0 && surfaceHeight > 0 &&
                (inputSurface.options.viewportWidth != renderW ||
                    inputSurface.options.viewportHeight != renderH ||
                    inputSurface.options.mirrorH != activeIsFrontCamera)
            ) {
                inputSurface.updateOptions(
                    inputSurface.options.copy(
                        mirrorH = activeIsFrontCamera,
                        viewportWidth = renderW,
                        viewportHeight = renderH
                    )
                )
            }
            val targetTrackerTsNs = if (inputSurface is com.example.engine.capture.SurfaceTextureCameraInputSurface &&
                inputSurface.syncFrameRingToTrackerTimestamp &&
                faceState.poseTimestampNs > 0L
            ) {
                faceState.poseTimestampNs
            } else {
                0L
            }
            val entry = inputSurface.readFrame(
                outTexMatrix = texMatrix,
                targetTimestampNs = targetTrackerTsNs,
                useAlignedClock = true
            )
            lastReadCameraFrameEntry = entry
            if (entry != null && entry.textureId != 0) {
                cameraTextureId = entry.textureId
                isExternalOesTexture = entry.isExternalOes
                // CameraInputSurface is the single owner of mirrorH, cropCenter, and rotation
                cameraFrameAlreadyMirrored = true
            }
        }

        val shouldMirrorInShader = if (inputSurface != null) {
            false
        } else {
            activeIsFrontCamera && !cameraFrameAlreadyMirrored
        }
        lastShaderMirrorXUniform = if (shouldMirrorInShader) 1 else 0

        // D4/S1-1: resolve the scene AA decision from the plan published for this frame before the
        // GL guard. The decision is CPU-side and independent of GL, so making it once here keeps it
        // observable without an EGL context — this is what proves the ladder's AA step reaches the
        // live path, which `currentSceneSampleCount` (the *allocated* target) cannot do off-device.
        val effectiveFrameEffect = activeRuntimeSnapshot?.effect ?: activeEffect
        val requestedSamples = resolveSceneMsaaSamples(effectiveFrameEffect)
        lastResolvedSceneSamples = requestedSamples

        // SS-P4 (SS-11): only allocate and populate `cameraCopyFbo` when the active effect actually
        // reads `$camera`, uses `facialTransfer`, or uses camera-blended `faceTexture@1`.
        val needCameraCopy = effectiveFrameEffect?.effectiveRequiresCameraCopy() == true
        lastFrameUsedCameraCopy = needCameraCopy

        if (!hasActiveGlContext()) {
            releaseSceneMsaa()
            if (!needCameraCopy) releaseCameraCopyFbo()
            return
        }
        ensureSceneFbo(renderW, renderH)
        if (needCameraCopy) {
            ensureCameraCopyFbo(renderW, renderH)
        } else if (cameraCopyFbo != 0 || cameraCopyTex != 0) {
            releaseCameraCopyFbo()
        }
        ensureSceneMsaa(requestedSamples, renderW, renderH)
        val sceneDrawFbo = if (msaaSceneFbo != 0) msaaSceneFbo else sceneFbo

        if (needCameraCopy && cameraCopyFbo != 0) {
            // R1.2: render the camera into a sampleable 2D copy first for `$camera` / facialTransfer
            // readers, then copy 1:1 into `sceneDrawFbo`.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, cameraCopyFbo)
            GLES30.glViewport(0, 0, renderW, renderH)
            GLES30.glColorMask(true, true, true, true)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            renderCameraBackgroundToCurrentFbo()
        }

        if (sceneDrawFbo != 0) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sceneDrawFbo)
            GLES30.glViewport(0, 0, renderW, renderH)
            GLES30.glColorMask(true, true, true, true)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            if (needCameraCopy && cameraCopyTex != 0) {
                drawCameraCopyToCurrentFbo()
            } else {
                // SS-11 fast path: single fullscreen draw directly from OES camera into sceneDrawFbo.
                renderCameraBackgroundToCurrentFbo()
            }
        }
    }

    /** R1.2: copies the 2D camera sample target into the currently bound scene target. */
    private fun drawCameraCopyToCurrentFbo() {
        if (!hasActiveGlContext() || cameraCopyTex == 0 ||
            bgProgram2D == 0 || bgQuadVao == 0
        ) {
            return
        }
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glUseProgram(bgProgram2D)
        GLES30.glUniformMatrix4fv(
            GLES30.glGetUniformLocation(bgProgram2D, "uTexMatrix"), 1, false, identityMatrix16, 0
        )
        GLES30.glUniform1i(GLES30.glGetUniformLocation(bgProgram2D, "uMirrorX"), 0)
        // FBO textures have bottom-left origin; no Y flip.
        GLES30.glUniform1i(GLES30.glGetUniformLocation(bgProgram2D, "uIsExternalOes"), 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cameraCopyTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(bgProgram2D, "uCameraTex"), 0)
        GLES30.glBindVertexArray(bgQuadVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6)
        GLES30.glBindVertexArray(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    /**
     * Draws the active camera texture quad into the currently bound framebuffer using
     * the latest `texMatrix` and `lastShaderMirrorXUniform`.
     */
    fun renderCameraBackgroundToCurrentFbo() {
        if (!hasActiveGlContext()) return
        val activeProgram = if (isExternalOesTexture) bgProgramOes else bgProgram2D
        if (cameraTextureId != 0 && activeProgram != 0 && bgQuadVao != 0) {
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthMask(false)
            GLES30.glDisable(GLES30.GL_BLEND)

            GLES30.glUseProgram(activeProgram)
            val uTexMatLoc = GLES30.glGetUniformLocation(activeProgram, "uTexMatrix")
            val uMirrorLoc = GLES30.glGetUniformLocation(activeProgram, "uMirrorX")
            val uIsOesLoc = GLES30.glGetUniformLocation(activeProgram, "uIsExternalOes")
            val uCamTexLoc = GLES30.glGetUniformLocation(activeProgram, "uCameraTex")

            GLES30.glUniformMatrix4fv(uTexMatLoc, 1, false, texMatrix, 0)
            GLES30.glUniform1i(uMirrorLoc, lastShaderMirrorXUniform)
            GLES30.glUniform1i(uIsOesLoc, if (isExternalOesTexture) 1 else 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            val target = if (isExternalOesTexture) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES30.GL_TEXTURE_2D
            GLES30.glBindTexture(target, cameraTextureId)
            GLES30.glUniform1i(uCamTexLoc, 0)

            GLES30.glBindVertexArray(bgQuadVao)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6)
            GLES30.glBindVertexArray(0)
            GLES30.glBindTexture(target, 0)
        }
    }

    /**
     * A09/R2: renders display-only overlay nodes using the exact immutable visual configuration
     * (`frameTierConfig`) and bound `ExecutionPlan` (`frameExecutionPlan`) resolved for the current
     * frame, never falling back to legacy mutable `activeTier` for XACA frames.
     */
    internal fun renderDisplayOnlyOverlayPass(effect: CompiledEffect, faceState: FaceState): Int =
        renderGraph.renderOverlayOnly(
            effect = effect,
            faceState = faceState,
            evaluator = sceneEvaluator,
            viewportWidth = surfaceWidth,
            viewportHeight = surfaceHeight,
            visualConfig = frameVisualConfig,
            executionPlan = frameExecutionPlan
        )

    override fun onAfterRenderGraph(effect: CompiledEffect?, faceState: FaceState) {
        // R3: ensure the multisample scene is resolved before presentation/recording even if the
        // post stage was skipped by tier policy.
        if (hasActiveGlContext()) {
            renderGraph.resolveSceneMsaaIfNeeded()
        }
        // R2/A09/SS-P4 (SS-12): display-only overlay/screen nodes are rendered directly onto FBO 0
        // after presenting `sceneColorTex`, avoiding a separate full-res `overlayFbo` (~8.3 MB),
        // clear, and fullscreen alpha-composite pass while keeping `$scene` / VideoRecorderPipeline
        // completely free of display-only pixels.
        lastFrameOverlayRenderedDirectToFbo0 = false
        val hasDisplayOnlyScreenNodes = effect != null && effect.nodes.any {
            it.type == "overlay" ||
                it.screenComposition?.target == com.example.engine.scene.ScreenCompositionTarget.DISPLAY_ONLY
        }
        if (hasActiveGlContext() && (overlayFbo != 0 || overlayColorTex != 0)) {
            releaseOverlayFbo()
        }

        if (hasActiveGlContext() && sceneFbo != 0 && sceneColorTex != 0 && bgProgram2D != 0 && bgQuadVao != 0) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, surfaceWidth.coerceAtLeast(1), surfaceHeight.coerceAtLeast(1))
            GLES30.glColorMask(true, true, true, true)
            val waitingForFirstOesFrame =
                cameraInputSurface != null && !cameraInputSurface!!.hasValidFrame && cameraFrameBitmap == null
            if (waitingForFirstOesFrame) {
                // Keep FBO 0 transparent until the first OES frame arrives so PreviewView underneath stays visible
                GLES30.glClearColor(0f, 0f, 0f, 0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            } else {
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glDepthMask(false)
                GLES30.glDisable(GLES30.GL_BLEND)

                GLES30.glUseProgram(bgProgram2D)
                val uTexMatLoc = GLES30.glGetUniformLocation(bgProgram2D, "uTexMatrix")
                val uMirrorLoc = GLES30.glGetUniformLocation(bgProgram2D, "uMirrorX")
                val uIsOesLoc = GLES30.glGetUniformLocation(bgProgram2D, "uIsExternalOes")
                val uCamTexLoc = GLES30.glGetUniformLocation(bgProgram2D, "uCameraTex")

                val srcW = if (sceneFboWidth > 0) sceneFboWidth else surfaceWidth.coerceAtLeast(1)
                val srcH = if (sceneFboHeight > 0) sceneFboHeight else surfaceHeight.coerceAtLeast(1)
                computeFillCenterTexMatrix(
                    srcWidth = srcW,
                    srcHeight = srcH,
                    dstWidth = surfaceWidth.coerceAtLeast(1),
                    dstHeight = surfaceHeight.coerceAtLeast(1),
                    out16 = presentTexMatrixScratch
                )
                GLES30.glUniformMatrix4fv(uTexMatLoc, 1, false, presentTexMatrixScratch, 0)
                GLES30.glUniform1i(uMirrorLoc, 0)
                // sceneColorTex is an OpenGL FBO texture with bottom-left origin (no Y-flip needed)
                GLES30.glUniform1i(uIsOesLoc, 1)

                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sceneColorTex)
                GLES30.glUniform1i(uCamTexLoc, 0)

                GLES30.glBindVertexArray(bgQuadVao)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6)
                GLES30.glBindVertexArray(0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

                if (hasDisplayOnlyScreenNodes && effect != null) {
                    renderDisplayOnlyOverlayPass(effect, faceState)
                    lastFrameOverlayRenderedDirectToFbo0 = true
                }
            }
        }

        val camBmp = cameraFrameBitmap
        if (camBmp != null) {
            if (effect != null && faceState.isVisible && faceState.fadeWeight >= 0.001f) {
                val out = cpuSceneCompositor.renderCpuFallback(
                    baseBitmap = camBmp,
                    effect = effect,
                    faceState = faceState,
                    evaluator = sceneEvaluator,
                    tierMaxTexSize = frameVisualConfig?.textureMaxSize ?: 1024,
                    visualConfig = frameVisualConfig
                )
                lastComposedSceneBitmap = out.bitmap
            } else {
                lastComposedSceneBitmap = camBmp.copy(Bitmap.Config.ARGB_8888, true)
            }
        }

        val recorder = videoRecorder
        if (recorder != null && recorder.state == com.example.engine.capture.VideoRecorderPipeline.State.RECORDING) {
            // Single monotonic clock for the video track: the frame's capture timestamp calibrated to
            // `FrameClock.elapsedRealtimeNs()`, which is the same base the audio track uses. Never mix
            // raw SurfaceTexture time with the FaceState clock here — that produced discontinuous
            // container timestamps.
            val sensorTsNs = lastReadCameraFrameEntry?.alignedElapsedRealtimeNs?.takeIf { it > 0L }
                ?: FrameClock.elapsedRealtimeNs()
            val fboW = if (sceneFboWidth > 0) sceneFboWidth else surfaceWidth.coerceAtLeast(1)
            val fboH = if (sceneFboHeight > 0) sceneFboHeight else surfaceHeight.coerceAtLeast(1)
            recorder.recordGlSceneFboFrame(
                sceneFboId = sceneFbo,
                sceneColorTexId = sceneColorTex,
                srcWidth = fboW,
                srcHeight = fboH,
                sensorTimestampNs = sensorTsNs,
                cameraFrameCount = cameraInputSurface?.frameRing?.recordedFrameCount ?: -1L
            )
        }
    }

    /**
     * R2: composites the premultiplied Overlay target over the already-presented scene on FBO 0.
     * The scene/Capture target never receives these pixels.
     */
    private fun drawOverlayTextureToCurrentFbo() {
        if (!hasActiveGlContext() || bgProgram2D == 0 || bgQuadVao == 0 || overlayColorTex == 0) return
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(bgProgram2D)
        GLES30.glUniformMatrix4fv(
            GLES30.glGetUniformLocation(bgProgram2D, "uTexMatrix"), 1, false, identityMatrix16, 0
        )
        GLES30.glUniform1i(GLES30.glGetUniformLocation(bgProgram2D, "uMirrorX"), 0)
        // Overlay FBO textures use bottom-left origin, so no Y flip.
        GLES30.glUniform1i(GLES30.glGetUniformLocation(bgProgram2D, "uIsExternalOes"), 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, overlayColorTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(bgProgram2D, "uCameraTex"), 0)
        GLES30.glBindVertexArray(bgQuadVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6)
        GLES30.glBindVertexArray(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    override fun onReleaseSurfaceGlResources() {
        cameraInputSurface?.detachFromGlContext()
        releaseSceneFbo()
        releaseOverlayFbo()
        releaseCameraCopyFbo()
        releaseSceneMsaa()
        if (bgQuadVao != 0) {
            renderGraph.resourceOwner.queueDeleteVao(bgQuadVao)
            bgQuadVao = 0
        }
        if (bgQuadVbo != 0) {
            renderGraph.resourceOwner.queueDeleteBuffer(bgQuadVbo)
            bgQuadVbo = 0
        }
        if (bgProgram2D != 0) {
            renderGraph.resourceOwner.queueDeleteProgram(bgProgram2D)
            bgProgram2D = 0
        }
        if (bgProgramOes != 0) {
            renderGraph.resourceOwner.queueDeleteProgram(bgProgramOes)
            bgProgramOes = 0
        }
        if (ownedUploadedCameraTexId != 0) {
            renderGraph.resourceOwner.queueDeleteTexture(ownedUploadedCameraTexId)
            ownedUploadedCameraTexId = 0
        }
        if (ownedOesCameraTexId != 0) {
            renderGraph.resourceOwner.queueDeleteTexture(ownedOesCameraTexId)
            ownedOesCameraTexId = 0
        }
        if (renderGraph.resourceOwner.isOnGlThread()) {
            renderGraph.resourceOwner.drainPendingDeletions()
        }
    }

    private fun buildCameraBackgroundResources() {
        // Standard OpenGL bottom-left UV coordinates: (-1, -1) -> (0, 0), (+1, +1) -> (1, 1)
        val quad = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
             1f,  1f, 1f, 1f,
            -1f, -1f, 0f, 0f,
             1f,  1f, 1f, 1f,
            -1f,  1f, 0f, 1f
        )
        val vaos = IntArray(1); GLES30.glGenVertexArrays(1, vaos, 0)
        val vbos = IntArray(1); GLES30.glGenBuffers(1, vbos, 0)
        bgQuadVao = vaos[0]
        bgQuadVbo = vbos[0]

        renderGraph.resourceOwner.trackVao(bgQuadVao)
        renderGraph.resourceOwner.trackBuffer(bgQuadVbo)

        GLES30.glBindVertexArray(bgQuadVao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, bgQuadVbo)
        val fb = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        fb.put(quad).position(0)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.size * 4, fb, GLES30.GL_STATIC_DRAW)

        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 4 * 4, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 4 * 4, 2 * 4)
        GLES30.glBindVertexArray(0)

        bgProgram2D = compileProgram(VS_CAMERA_BG, FS_CAMERA_BG_2D)
        if (bgProgram2D != 0) {
            renderGraph.resourceOwner.trackProgram(bgProgram2D)
        }
        bgProgramOes = compileProgram(VS_CAMERA_BG, FS_CAMERA_BG_OES)
        if (bgProgramOes != 0) {
            renderGraph.resourceOwner.trackProgram(bgProgramOes)
        }
    }

    private fun compileProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSource)
        if (vs == 0 || fs == 0) return 0
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linked, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linked[0] == 0) {
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            GLES30.glDeleteShader(s)
            return 0
        }
        return s
    }

    private fun hasActiveGlContext(): Boolean {
        return try {
            val ctx = EGL14.eglGetCurrentContext()
            ctx != null && ctx != EGL14.EGL_NO_CONTEXT
        } catch (t: Throwable) {
            false
        }
    }
}

/**
 * Mandatory Preview-to-Overlay Offset Test Harness & Surface Selector (README Section 11.5 & 21 Step 7).
 *
 * Implements:
 * 1. Face-attached calibration marker projection (`projectFaceMarkerNormalized`) so a marker attached to
 *    the tracked face can be rendered on the GL overlay during fast head movement.
 * 2. Simultaneous timestamp & screen-space alignment sample recording (`recordSample`).
 * 3. Evaluation of visible detachment and lag (`evaluate`), producing an explicit `CompositionDecision`
 *    without inventing measurements when physical-device recording has not yet been executed.
 * 4. Policy-based `CompositionSurface` selection (`selectCompositionMode`) that preserves
 *    `CameraX PreviewView + Transparent GL Surface` unless post effects, video recording, or a
 *    measured offset test requires migrating to `SINGLE_SCENE_GL`.
 */
class OffsetTestHarness {

    data class OffsetSample(
        val frameTimestampNs: Long,
        val overlayRenderTimestampNs: Long,
        val previewMarkerXNorm: Float,
        val previewMarkerYNorm: Float,
        val overlayMarkerXNorm: Float,
        val overlayMarkerYNorm: Float,
        val headSpeedNormalizedPerSec: Float
    ) {
        val lagMs: Float
            get() = ((overlayRenderTimestampNs - frameTimestampNs).coerceAtLeast(0L)) / 1_000_000f

        val spatialOffsetNorm: Float
            get() {
                val dx = overlayMarkerXNorm - previewMarkerXNorm
                val dy = overlayMarkerYNorm - previewMarkerYNorm
                return sqrt(dx * dx + dy * dy)
            }
    }

    data class CompositionDecision(
        val status: OffsetMeasurementStatus,
        val sampleCount: Int,
        val meanLagMs: Float?,
        val p95LagMs: Float?,
        val maxSpatialOffsetNorm: Float?,
        val visibleDetachmentDetected: Boolean,
        val recommendedMode: CompositionMode,
        val rationale: String
    )

    @Volatile
    var isMarkerEnabled: Boolean = false

    private val samples = CopyOnWriteArrayList<OffsetSample>()

    @Volatile
    var lastDecision: CompositionDecision = CompositionDecision(
        status = OffsetMeasurementStatus.NOT_MEASURED,
        sampleCount = 0,
        meanLagMs = null,
        p95LagMs = null,
        maxSpatialOffsetNorm = null,
        visibleDetachmentDetected = false,
        recommendedMode = CompositionMode.TRANSPARENT_OVERLAY,
        rationale = "NOT MEASURED on physical device: preserving default CameraX PreviewView + Transparent GL Surface per README Section 11.5."
    )
        private set

    fun clearSamples() {
        samples.clear()
        lastDecision = CompositionDecision(
            status = OffsetMeasurementStatus.NOT_MEASURED,
            sampleCount = 0,
            meanLagMs = null,
            p95LagMs = null,
            maxSpatialOffsetNorm = null,
            visibleDetachmentDetected = false,
            recommendedMode = CompositionMode.TRANSPARENT_OVERLAY,
            rationale = "NOT MEASURED on physical device: preserving default CameraX PreviewView + Transparent GL Surface per README Section 11.5."
        )
    }

    fun getSampleCount(): Int = samples.size

    /**
     * Projects a marker attached to the tracked face (`nose_tip` or `head_center`) into normalized
     * screen coordinates `[0..1, 0..1]` using `FacePoseAdapter` so both Preview and GL Overlay
     * alignment can be compared directly.
     */
    fun projectFaceMarkerNormalized(
        faceState: FaceState,
        viewportAspect: Float,
        localOffsetFwX: Float = 0f,
        localOffsetFwY: Float = 0f,
        localOffsetFwZ: Float = 0.35f
    ): FloatArray {
        val camPos = FacePoseAdapter.faceLocalToCamera(
            localX = localOffsetFwX,
            localY = localOffsetFwY,
            localZ = localOffsetFwZ,
            matrix = faceState.poseMatrix,
            fw = faceState.faceWidth
        )
        val viewAspect = viewportAspect.coerceAtLeast(0.1f)
        val fovYViewDeg = faceState.projectionParams.visibleViewFovYDeg(viewAspect)
        val proj = FacePoseAdapter.createCameraProjection(
            fovYDeg = fovYViewDeg,
            aspectRatio = viewAspect,
            near = faceState.projectionParams.near,
            far = faceState.projectionParams.far,
            frontFacing = faceState.isFrontCamera
        )
        val clipX = proj[0] * camPos[0] + proj[4] * camPos[1] + proj[8] * camPos[2] + proj[12]
        val clipY = proj[1] * camPos[0] + proj[5] * camPos[1] + proj[9] * camPos[2] + proj[13]
        val clipW = (proj[3] * camPos[0] + proj[7] * camPos[1] + proj[11] * camPos[2] + proj[15]).let {
            if (abs(it) < 1e-5f) 1f else it
        }
        val ndcX = (clipX / clipW).coerceIn(-1f, 1f)
        val ndcY = (clipY / clipW).coerceIn(-1f, 1f)
        val normX = (ndcX + 1f) * 0.5f
        val normY = (1f - ndcY) * 0.5f
        return floatArrayOf(normX, normY)
    }

    /**
     * Records a measured alignment sample from simultaneous preview and GL overlay tracking.
     */
    fun recordSample(sample: OffsetSample) {
        samples.add(sample)
    }

    /**
     * Evaluates recorded samples without inventing thresholds when no samples exist.
     * Caller provides explicit detachment criteria when evaluating measured recordings.
     */
    fun evaluate(detachmentSpatialThresholdNorm: Float, detachmentLagThresholdMs: Float): CompositionDecision {
        val snapshot = samples.toList()
        if (snapshot.isEmpty()) {
            val unmeasured = CompositionDecision(
                status = OffsetMeasurementStatus.NOT_MEASURED,
                sampleCount = 0,
                meanLagMs = null,
                p95LagMs = null,
                maxSpatialOffsetNorm = null,
                visibleDetachmentDetected = false,
                recommendedMode = CompositionMode.TRANSPARENT_OVERLAY,
                rationale = "NOT MEASURED: 0 physical device recording samples available; preserving CameraX PreviewView + Transparent GL Surface."
            )
            lastDecision = unmeasured
            return unmeasured
        }

        val lags = snapshot.map { it.lagMs }.sorted()
        val meanLag = lags.average().toFloat()
        val p95Index = ((lags.size - 1) * 0.95f).toInt().coerceIn(0, lags.size - 1)
        val p95Lag = lags[p95Index]
        val maxOffset = snapshot.maxOf { it.spatialOffsetNorm }

        val detached = maxOffset > detachmentSpatialThresholdNorm || p95Lag > detachmentLagThresholdMs
        val status = if (detached) {
            OffsetMeasurementStatus.MEASURED_DETACHED
        } else {
            OffsetMeasurementStatus.MEASURED_ALIGNED
        }
        val recommended = if (detached) {
            CompositionMode.SINGLE_SCENE_GL
        } else {
            CompositionMode.TRANSPARENT_OVERLAY
        }
        val decision = CompositionDecision(
            status = status,
            sampleCount = snapshot.size,
            meanLagMs = meanLag,
            p95LagMs = p95Lag,
            maxSpatialOffsetNorm = maxOffset,
            visibleDetachmentDetected = detached,
            recommendedMode = recommended,
            rationale = if (detached) {
                "Measured visible detachment (maxOffset=$maxOffset, p95LagMs=$p95Lag): migrate to SINGLE_SCENE_GL."
            } else {
                "Measured alignment within tolerance (maxOffset=$maxOffset, p95LagMs=$p95Lag): keep TRANSPARENT_OVERLAY."
            }
        )
        lastDecision = decision
        return decision
    }

    companion object {
        /**
         * Determines the active CompositionMode per README Section 11.5 & 21 Step 7:
         * - Preserves `TRANSPARENT_OVERLAY` (`CameraX PreviewView + Transparent GL Surface`) by default,
         *   and whenever `hasCameraSceneInput == false` (Path B camera texture not wired to live preview).
         * - Moves to `SINGLE_SCENE_GL` when `hasCameraSceneInput == true` and post effects, video
         *   recording, or the measured offset test decision specifies migration.
         */
        @JvmOverloads
        fun selectCompositionMode(
            effect: CompiledEffect?,
            requiresVideoRecording: Boolean = false,
            offsetDecision: CompositionDecision? = null,
            hasCameraSceneInput: Boolean = true
        ): CompositionMode {
            if (!hasCameraSceneInput) {
                return CompositionMode.TRANSPARENT_OVERLAY
            }
            if (requiresVideoRecording) {
                return CompositionMode.SINGLE_SCENE_GL
            }
            if (effect != null && effect.nodes.any { it.type == "post" || it.type == "recolor" || it.type == "eyeColor" }) {
                return CompositionMode.SINGLE_SCENE_GL
            }
            if (offsetDecision != null &&
                offsetDecision.status == OffsetMeasurementStatus.MEASURED_DETACHED &&
                offsetDecision.visibleDetachmentDetected
            ) {
                return CompositionMode.SINGLE_SCENE_GL
            }
            return CompositionMode.TRANSPARENT_OVERLAY
        }
    }
}
