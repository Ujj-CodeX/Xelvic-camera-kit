package com.example.engine.pkg

import com.example.engine.render.AntiAliasingMode
import com.example.engine.render.AntiAliasingQuality
import com.example.engine.render.CameraType
import com.example.engine.render.ClearColorMode
import com.example.engine.render.CompiledCamera
import com.example.engine.render.CompiledRenderResources
import com.example.engine.render.CompiledRenderTarget
import com.example.engine.render.CompiledSceneTargets
import com.example.engine.render.DepthBufferMode
import com.example.engine.render.DepthMode
import com.example.engine.render.DeviceProperty
import com.example.engine.render.MsaaStrategy
import com.example.engine.render.RenderGraphContract
import com.example.engine.render.RenderTargetFormat
import org.json.JSONArray
import org.json.JSONObject

/**
 * Compiles the optional top-level `renderGraph` block into [CompiledRenderResources].
 *
 * Absence of the block returns [CompiledRenderResources.defaultImplicit], which is the pre-R1
 * contract. Parsing is strict about shapes; semantic support is enforced by [PackageValidator]
 * rather than silently dropped here, so [Compiler] can still build the model for inspection/tests.
 */
object RenderResourcesCompiler {

    fun compile(manifest: JSONObject): CompiledRenderResources {
        val root = manifest.optJSONObject("renderGraph")
            ?: return CompiledRenderResources.defaultImplicit()

        val layers = compileLayers(root)
        val renderTargets = compileRenderTargets(root)
        val cameras = compileCameras(root, layers)
        val sceneTargets = compileSceneTargets(root)

        return CompiledRenderResources(
            layers = layers,
            renderTargets = renderTargets,
            cameras = cameras.sortedBy { it.renderOrder },
            sceneTargets = sceneTargets,
            isImplicitDefault = false
        )
    }

    private fun compileLayers(root: JSONObject): LinkedHashMap<String, Int> {
        val layers = linkedMapOf(CompiledRenderResources.DEFAULT_LAYER to 0)
        val arr = root.optJSONArray("layers") ?: return layers
        for (i in 0 until arr.length()) {
            val raw = arr.opt(i)
            val name = (raw as? String)?.trim()
                ?: throw IllegalArgumentException("renderGraph.layers[$i] must be a string")
            if (name.isEmpty()) {
                throw IllegalArgumentException("renderGraph.layers[$i] must not be empty")
            }
            if (name !in layers) {
                layers[name] = layers.size
            }
        }
        return layers
    }

    private fun compileRenderTargets(root: JSONObject): LinkedHashMap<String, CompiledRenderTarget> {
        val targets = linkedMapOf(
            CompiledRenderResources.SCENE_TARGET to CompiledRenderTarget(
                id = CompiledRenderResources.SCENE_TARGET,
                depthBuffer = DepthBufferMode.FORCE_ON
            )
        )
        val arr = root.optJSONArray("renderTargets") ?: return targets
        var explicitSceneTargetSeen = false
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i)
                ?: throw IllegalArgumentException("renderGraph.renderTargets[$i] must be an object")
            val target = compileRenderTarget(obj, i)
            if (target.id == CompiledRenderResources.SCENE_TARGET) {
                if (explicitSceneTargetSeen) {
                    throw IllegalArgumentException("renderGraph.renderTargets[$i] duplicates id '${target.id}'")
                }
                explicitSceneTargetSeen = true
            } else if (target.id in targets) {
                throw IllegalArgumentException("renderGraph.renderTargets[$i] duplicates id '${target.id}'")
            }
            targets[target.id] = target
        }
        return targets
    }

    private fun compileRenderTarget(obj: JSONObject, index: Int): CompiledRenderTarget {
        val fieldPrefix = "renderGraph.renderTargets[$index]"
        val id = obj.optString("id", "").trim()
        if (id.isEmpty()) {
            throw IllegalArgumentException("$fieldPrefix.id is required")
        }
        val scale = optFloat(obj, "resolutionScale", 1.0f).let { value ->
            if (!value.isFinite() || value < RenderGraphContract.MIN_RESOLUTION_SCALE ||
                value > RenderGraphContract.MAX_RESOLUTION_SCALE
            ) {
                throw IllegalArgumentException(
                    "$fieldPrefix.resolutionScale must be in " +
                        "[${RenderGraphContract.MIN_RESOLUTION_SCALE}, ${RenderGraphContract.MAX_RESOLUTION_SCALE}]"
                )
            }
            value
        }
        val samples = obj.optInt("msaaSamples", 4)
        if (samples != 2 && samples != 4) {
            throw IllegalArgumentException("$fieldPrefix.msaaSamples must be 2 or 4")
        }
        return CompiledRenderTarget(
            id = id,
            useScreenResolution = obj.optBoolean("useScreenResolution", true),
            resolutionScale = scale,
            format = parseEnum(obj.optString("format"), "$fieldPrefix.format", RenderTargetFormat.RGBA8),
            depthBuffer = parseEnum(
                obj.optString("depthBuffer"), "$fieldPrefix.depthBuffer", DepthBufferMode.AUTO
            ),
            clearColor = parseEnum(
                obj.optString("clearColor"), "$fieldPrefix.clearColor", ClearColorMode.BACKGROUND
            ),
            clearColorValue = parseColor(obj, "$fieldPrefix.clearColorValue")
                ?: floatArrayOf(0f, 0f, 0f, 1f),
            clearColorTextureAssetId = optNonBlank(obj, "clearColorTexture"),
            antiAliasing = parseEnum(
                obj.optString("antialiasing"), "$fieldPrefix.antialiasing", AntiAliasingMode.DISABLED
            ),
            msaaSamples = samples,
            antiAliasingQuality = parseEnum(
                obj.optString("antialiasingQuality"), "$fieldPrefix.antialiasingQuality",
                AntiAliasingQuality.MEDIUM
            ),
            msaaStrategy = parseEnum(
                obj.optString("msaaStrategy"), "$fieldPrefix.msaaStrategy", MsaaStrategy.WHEN_REQUIRED
            ),
            depthTexture = obj.optBoolean("depthTexture", false),
            stencil = obj.optBoolean("stencil", false),
            generateMipmaps = obj.optBoolean("generateMipmaps", false),
            maskTextureAssetId = optNonBlank(obj, "maskTexture")
        )
    }

    private fun compileCameras(
        root: JSONObject,
        layers: Map<String, Int>
    ): List<CompiledCamera> {
        val arr = root.optJSONArray("cameras") ?: return listOf(implicitCamera(layers))
        if (arr.length() == 0) return listOf(implicitCamera(layers))

        val cameras = ArrayList<CompiledCamera>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i)
                ?: throw IllegalArgumentException("renderGraph.cameras[$i] must be an object")
            cameras.add(compileCamera(obj, i, layers))
        }
        return cameras
    }

    private fun implicitCamera(layers: Map<String, Int>): CompiledCamera {
        val layer = if (CompiledRenderResources.DEFAULT_LAYER in layers) {
            CompiledRenderResources.DEFAULT_LAYER
        } else {
            layers.keys.first()
        }
        return CompiledCamera(
            id = CompiledRenderResources.IMPLICIT_CAMERA_ID,
            layers = setOf(layer),
            isImplicit = true
        )
    }

    private fun compileCamera(obj: JSONObject, index: Int, declaredLayers: Map<String, Int>): CompiledCamera {
        val fieldPrefix = "renderGraph.cameras[$index]"
        val id = obj.optString("id", "").trim()
        if (id.isEmpty()) {
            throw IllegalArgumentException("$fieldPrefix.id is required")
        }
        val layerArr = obj.optJSONArray("layers")
        val cameraLayers = LinkedHashSet<String>()
        if (layerArr == null) {
            cameraLayers.add(CompiledRenderResources.DEFAULT_LAYER)
        } else {
            for (j in 0 until layerArr.length()) {
                val raw = layerArr.opt(j)
                val name = (raw as? String)?.trim()
                    ?: throw IllegalArgumentException("$fieldPrefix.layers[$j] must be a string")
                if (name.isEmpty()) {
                    throw IllegalArgumentException("$fieldPrefix.layers[$j] must not be empty")
                }
                if (name !in declaredLayers) {
                    throw IllegalArgumentException(
                        "$fieldPrefix.layers[$j] references undeclared layer '$name'"
                    )
                }
                cameraLayers.add(name)
            }
        }
        // An explicit empty `layers` array is meaningful: the camera selects nothing (fail closed).
        // Only an absent `layers` field defaults to `default`.

        val near = optFloat(obj, "near", 0.1f)
        val far = optFloat(obj, "far", 10.0f)
        if (!near.isFinite() || near <= 0f) {
            throw IllegalArgumentException("$fieldPrefix.near must be finite and > 0")
        }
        if (!far.isFinite() || far <= near) {
            throw IllegalArgumentException("$fieldPrefix.far must be finite and > near")
        }
        val orthographicSize = optFloat(obj, "orthographicSize", 1.0f)
        if (!orthographicSize.isFinite() || orthographicSize <= 0f) {
            throw IllegalArgumentException("$fieldPrefix.orthographicSize must be finite and > 0")
        }

        val oitArr = obj.optJSONArray("oitLayers")
        val oitLayers = LinkedHashSet<String>()
        if (oitArr != null) {
            for (j in 0 until oitArr.length()) {
                val name = (oitArr.opt(j) as? String)?.trim()
                    ?: throw IllegalArgumentException("$fieldPrefix.oitLayers[$j] must be a string")
                if (name.isNotEmpty()) oitLayers.add(name)
            }
        }

        val targetId = obj.optString("target", CompiledRenderResources.SCENE_TARGET).trim()
            .ifEmpty { CompiledRenderResources.SCENE_TARGET }
        val defaultClearColor = if (targetId == CompiledRenderResources.SCENE_TARGET) {
            ClearColorMode.BACKGROUND
        } else {
            // Non-scene cameras have no camera-background draw; clear their RT to transparent.
            ClearColorMode.NONE
        }

        return CompiledCamera(
            id = id,
            type = parseEnum(obj.optString("type"), "$fieldPrefix.type", CameraType.PERSPECTIVE),
            layers = cameraLayers,
            targetId = targetId,
            depthTargetId = optNonBlank(obj, "depthTarget"),
            renderOrder = obj.optInt("renderOrder", 0),
            near = near,
            far = far,
            orthographicSize = orthographicSize,
            depthMode = parseDepthMode(obj.optString("depthMode"), "$fieldPrefix.depthMode"),
            clearColor = parseEnum(
                obj.optString("clearColor"), "$fieldPrefix.clearColor", defaultClearColor
            ),
            clearColorValue = parseColor(obj, "$fieldPrefix.clearColorValue")
                ?: floatArrayOf(0f, 0f, 0f, 1f),
            clearColorTextureAssetId = optNonBlank(obj, "clearColorTexture"),
            clearDepth = obj.optBoolean("clearDepth", true),
            deviceProperty = parseEnum(
                obj.optString("deviceProperty"), "$fieldPrefix.deviceProperty", DeviceProperty.NONE
            ),
            maskTextureAssetId = optNonBlank(obj, "maskTexture"),
            mipmapLevel = obj.optInt("mipmapLevel", 0),
            oitLayers = oitLayers,
            rayTracing = obj.optBoolean("rayTracing", false)
        )
    }

    private fun compileSceneTargets(root: JSONObject): CompiledSceneTargets {
        val scene = root.optJSONObject("scene") ?: return CompiledSceneTargets()
        return CompiledSceneTargets(
            liveTargetId = scene.optString("live", CompiledRenderResources.SCENE_TARGET)
                .trim().ifEmpty { CompiledRenderResources.SCENE_TARGET },
            captureTargetId = scene.optString("capture", CompiledRenderResources.SCENE_TARGET)
                .trim().ifEmpty { CompiledRenderResources.SCENE_TARGET },
            overlayTargetId = scene.optString("overlay", CompiledRenderResources.SCENE_TARGET)
                .trim().ifEmpty { CompiledRenderResources.SCENE_TARGET }
        )
    }

    /** R4c: accepts both `log` and `logarithmic` spellings for [DepthMode.LOGARITHMIC]. */
    private fun parseDepthMode(raw: String?, field: String): DepthMode {
        if (raw.isNullOrBlank()) return DepthMode.REGULAR
        return when (RenderGraphContract.normalizeEnumToken(raw)) {
            "regular" -> DepthMode.REGULAR
            "log", "logarithmic" -> DepthMode.LOGARITHMIC
            else -> throw IllegalArgumentException(
                "$field has unsupported value '$raw' (allowed: regular, log, logarithmic)"
            )
        }
    }

    private inline fun <reified T : Enum<T>> parseEnum(raw: String?, field: String, default: T): T {
        if (raw.isNullOrBlank()) return default
        val token = RenderGraphContract.normalizeEnumToken(raw)
        return enumValues<T>().firstOrNull {
            RenderGraphContract.normalizeEnumToken(it.name) == token
        } ?: throw IllegalArgumentException(
            "$field has unsupported value '$raw' (allowed: ${RenderGraphContract.enumNames(enumValues<T>())})"
        )
    }

    private fun optFloat(obj: JSONObject, key: String, default: Float): Float {
        if (!obj.has(key) || obj.isNull(key)) return default
        val value = obj.optDouble(key, Double.NaN)
        return if (value.isFinite()) value.toFloat() else Float.NaN
    }

    private fun optNonBlank(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key, "").trim().ifEmpty { null }
    }

    private fun parseColor(obj: JSONObject, field: String): FloatArray? {
        val arr: JSONArray = obj.optJSONArray("clearColorValue") ?: return null
        if (arr.length() != 4) {
            throw IllegalArgumentException("$field must be an array of 4 numbers")
        }
        val out = FloatArray(4)
        for (i in 0 until 4) {
            val value = arr.optDouble(i, Double.NaN)
            if (!value.isFinite()) {
                throw IllegalArgumentException("$field[$i] must be a finite number")
            }
            out[i] = value.toFloat().coerceIn(0f, 1f)
        }
        return out
    }
}
