package com.example.engine.render

/**
 * Category 8 R1.1 — compiled Camera / Layer / Render-Target model.
 *
 * The render-resource contract lives in a single optional top-level `renderGraph` block:
 *
 * ```json
 * "renderGraph": {
 *   "layers": ["default", "ui"],
 *   "renderTargets": [ { "id": "$scene", "depthBuffer": "forceOn" } ],
 *   "cameras": [ { "id": "main", "layers": ["default"], "target": "$scene" } ],
 *   "scene": { "live": "$scene", "capture": "$scene", "overlay": "$scene" }
 * }
 * ```
 *
 * A manifest without `renderGraph` compiles to [defaultImplicit], which reproduces the pre-R1
 * behaviour exactly: one perspective camera, the `default` layer, and the `$scene` target.
 *
 * **R1.1 execution scope:** layers and one camera's `layers`/`near`/`far` are honoured by
 * `RenderGraph`. Multi-camera execution, camera target binding, Live/Capture/Overlay splits,
 * MSAA/TAA, depth textures and OIT are parsed and validated but are **not** executed yet; the
 * validator fails closed on values that would otherwise be silently ignored. See
 * `docs/category8_r1_render_resources.md`.
 */

/** Projection type of a camera. R1.3 executes both [PERSPECTIVE] and [ORTHOGRAPHIC]. */
enum class CameraType { PERSPECTIVE, ORTHOGRAPHIC }

/**
 * Depth precision mode. R4c executes both [REGULAR] and [LOGARITHMIC]; log mode is accepted only
 * on the `$scene` camera with the canonical pass graph (see `docs/category8_r4c_log_depth_alpha_test.md`).
 */
enum class DepthMode { REGULAR, LOGARITHMIC }

/** Colour format of a render target. R1.1 executes RGBA8/R8 via [RtPool]. */
enum class RenderTargetFormat { RGBA8, R8, RGBA16F, RG16F }

/** Whether a target has a depth attachment. */
enum class DepthBufferMode { AUTO, FORCE_ON, FORCE_OFF }

/** What is drawn before the camera renders. */
enum class ClearColorMode { NONE, BACKGROUND, COLOR, TEXTURE }

/** Target anti-aliasing mode. R1.1 supports only [DISABLED]. */
enum class AntiAliasingMode { DISABLED, MSAA, TAA }

/** Anti-aliasing quality preset. */
enum class AntiAliasingQuality { LOW, MEDIUM, ULTRA }

/** When MSAA is applied to a target. */
enum class MsaaStrategy { ALWAYS, WHEN_REQUIRED }

/** Device-derived camera properties. R1.1 supports only [NONE]. */
enum class DeviceProperty { NONE, PHYSICAL_ASPECT, PHYSICAL_FOV, ALL_PHYSICAL }

/**
 * A compiled render target declaration. Fields are validated by [PackageValidator] and recorded
 * here for R1.2 target binding; R1.1 does not rebind targets.
 */
data class CompiledRenderTarget(
    val id: String,
    val useScreenResolution: Boolean = true,
    val resolutionScale: Float = 1.0f,
    val format: RenderTargetFormat = RenderTargetFormat.RGBA8,
    val depthBuffer: DepthBufferMode = DepthBufferMode.AUTO,
    val clearColor: ClearColorMode = ClearColorMode.BACKGROUND,
    val clearColorValue: FloatArray = floatArrayOf(0f, 0f, 0f, 1f),
    val clearColorTextureAssetId: String? = null,
    val antiAliasing: AntiAliasingMode = AntiAliasingMode.DISABLED,
    val msaaSamples: Int = 4,
    val antiAliasingQuality: AntiAliasingQuality = AntiAliasingQuality.MEDIUM,
    val msaaStrategy: MsaaStrategy = MsaaStrategy.WHEN_REQUIRED,
    val depthTexture: Boolean = false,
    val stencil: Boolean = false,
    val generateMipmaps: Boolean = false,
    val maskTextureAssetId: String? = null
)

/**
 * A compiled camera. R1.1 executed one perspective camera; R1.3 adds [CameraType.ORTHOGRAPHIC]
 * with [orthographicSize] as the vertical world-space extent. [layers] filter scene nodes and
 * [near]/[far] replace the per-face projection range.
 */
data class CompiledCamera(
    val id: String,
    val type: CameraType = CameraType.PERSPECTIVE,
    val layers: Set<String> = setOf(CompiledRenderResources.DEFAULT_LAYER),
    val targetId: String = CompiledRenderResources.SCENE_TARGET,
    val depthTargetId: String? = null,
    val renderOrder: Int = 0,
    val near: Float = 0.1f,
    val far: Float = 10.0f,
    /**
     * R1.3: vertical extent of an orthographic frustum in world units. Horizontal extent is
     * `orthographicSize * aspect`. Ignored (and rejected by the validator) for perspective cameras.
     */
    val orthographicSize: Float = 1.0f,
    val depthMode: DepthMode = DepthMode.REGULAR,
    val clearColor: ClearColorMode = ClearColorMode.BACKGROUND,
    val clearColorValue: FloatArray = floatArrayOf(0f, 0f, 0f, 1f),
    val clearColorTextureAssetId: String? = null,
    val clearDepth: Boolean = true,
    val deviceProperty: DeviceProperty = DeviceProperty.NONE,
    val maskTextureAssetId: String? = null,
    val mipmapLevel: Int = 0,
    val oitLayers: Set<String> = emptySet(),
    val rayTracing: Boolean = false,
    /**
     * True only for the compiler-synthesised camera (no `renderGraph.cameras` entry). Explicit
     * cameras are never identified by their id string, so a package may use any id.
     */
    val isImplicit: Boolean = false
)

/** Scene-level output roles. R1.1 requires all three to resolve to `$scene`. */
data class CompiledSceneTargets(
    val liveTargetId: String = CompiledRenderResources.SCENE_TARGET,
    val captureTargetId: String = CompiledRenderResources.SCENE_TARGET,
    val overlayTargetId: String = CompiledRenderResources.SCENE_TARGET
)

/**
 * The complete compiled render-resource graph. `cameras` is sorted by `renderOrder`; R1.1 uses the
 * first as the primary camera.
 */
data class CompiledRenderResources(
    val layers: Map<String, Int>,
    val renderTargets: Map<String, CompiledRenderTarget>,
    val cameras: List<CompiledCamera>,
    val sceneTargets: CompiledSceneTargets,
    val isImplicitDefault: Boolean
) {
    /** The camera used by R1.1 execution (lowest `renderOrder`; the implicit camera by default). */
    val primaryCamera: CompiledCamera
        get() = cameras.firstOrNull() ?: CompiledRenderResources.defaultImplicit().primaryCamera

    /** The camera used for the main scene/post/overlay pass: the one targeting `$scene`. */
    val sceneCamera: CompiledCamera
        get() = cameras.firstOrNull { it.targetId == SCENE_TARGET } ?: primaryCamera

    /** Cameras that render their layer content into named render targets before the scene pass. */
    val nonSceneCameras: List<CompiledCamera>
        get() = cameras.filter { it.targetId != SCENE_TARGET }

    fun isLayerDeclared(layer: String): Boolean = layers.containsKey(layer)

    companion object {
        const val DEFAULT_LAYER = "default"
        const val SCENE_TARGET = "\$scene"
        const val IMPLICIT_CAMERA_ID = "__implicit_camera"

        /** The pre-R1 contract: one perspective camera, `default` layer, `$scene` target. */
        fun defaultImplicit(): CompiledRenderResources {
            val sceneTarget = CompiledRenderTarget(
                id = SCENE_TARGET,
                depthBuffer = DepthBufferMode.FORCE_ON
            )
            return CompiledRenderResources(
                layers = linkedMapOf(DEFAULT_LAYER to 0),
                renderTargets = linkedMapOf(SCENE_TARGET to sceneTarget),
                cameras = listOf(
                    CompiledCamera(
                        id = IMPLICIT_CAMERA_ID,
                        layers = setOf(DEFAULT_LAYER),
                        targetId = SCENE_TARGET,
                        isImplicit = true
                    )
                ),
                sceneTargets = CompiledSceneTargets(),
                isImplicitDefault = true
            )
        }
    }
}

/**
 * Shared field names and limits for the optional `renderGraph` block, used by both the compiler
 * and the validator so the accepted surface has one definition.
 */
object RenderGraphContract {
    const val MAX_LAYERS = 32
    const val MAX_RENDER_TARGETS = 8

    /** R6: budget reference resolution and byte cap for declared render targets. */
    const val REFERENCE_RT_WIDTH = 1080
    const val REFERENCE_RT_HEIGHT = 1920
    const val MAX_RT_BYTES_1080P = 128L * 1024L * 1024L

    /** R1.1 executed a single camera; R1.2b executes up to four cameras (one scene + named RTs). */
    const val MAX_CAMERAS = 4

    const val MIN_RESOLUTION_SCALE = 0.125f
    const val MAX_RESOLUTION_SCALE = 1.0f

    val ROOT_FIELDS: Set<String> = setOf("layers", "renderTargets", "cameras", "scene")

    val RENDER_TARGET_FIELDS: Set<String> = setOf(
        "id", "useScreenResolution", "resolutionScale", "format", "depthBuffer",
        "clearColor", "clearColorValue", "clearColorTexture",
        "antialiasing", "msaaSamples", "antialiasingQuality", "msaaStrategy",
        "depthTexture", "stencil", "generateMipmaps", "maskTexture"
    )

    val CAMERA_FIELDS: Set<String> = setOf(
        "id", "type", "layers", "target", "depthTarget", "renderOrder", "near", "far",
        "orthographicSize", "depthMode", "clearColor", "clearColorValue", "clearColorTexture",
        "clearDepth", "deviceProperty", "maskTexture", "mipmapLevel", "oitLayers", "rayTracing"
    )

    val SCENE_FIELDS: Set<String> = setOf("live", "capture", "overlay")

    /** Normalizes enum spellings such as `forceOn`, `force_on`, `FORCE-ON`. */
    fun normalizeEnumToken(raw: String): String =
        raw.trim().lowercase().replace("_", "").replace("-", "").replace(" ", "")

    fun <T : Enum<T>> enumNames(values: Array<T>): String =
        values.joinToString(", ") { it.name.lowercase() }
}
