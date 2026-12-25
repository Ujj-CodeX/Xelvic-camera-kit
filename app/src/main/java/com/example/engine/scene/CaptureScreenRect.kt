package com.example.engine.scene

import org.json.JSONObject
import kotlin.math.max

/**
 * Fixed composition-space sprite rectangle, normalized to an authored canvas (top-left origin).
 * Capture sprites render in the scene, unlike display-only overlays. All rectangles share the
 * same center-cover transform; the camera face is a texture source only.
 */
data class CaptureScreenRect(
    val x: Float, val y: Float, val width: Float, val height: Float, val aspect: Float
) {
    init {
        require(listOf(x, y, width, height, aspect).all { it.isFinite() })
        require(x >= 0f && y >= 0f && width > 0f && height > 0f &&
            x + width <= 1.000001f && y + height <= 1.000001f && aspect in 0.1f..10f)
    }

    fun writeMvp(out: FloatArray, viewportWidth: Int, viewportHeight: Int) {
        val viewAspect = viewportWidth.coerceAtLeast(1).toFloat() / viewportHeight.coerceAtLeast(1)
        val sx = max(1f, aspect / viewAspect)
        val sy = max(1f, viewAspect / aspect)
        out.fill(0f)
        out[0] = 2f * width * sx
        out[5] = 2f * height * sy
        out[10] = 1f
        out[12] = (2f * (x + width * 0.5f) - 1f) * sx
        out[13] = (1f - 2f * (y + height * 0.5f)) * sy
        out[15] = 1f
    }

    companion object {
        const val CAPABILITY = "sprite.captureScreen@1"

        fun parse(node: JSONObject): CaptureScreenRect? {
            if (!node.has("captureScreenRect")) return null
            val o = node.optJSONObject("captureScreenRect")
                ?: throw IllegalArgumentException("captureScreenRect must be an object")
            fun number(key: String): Float = (o.opt(key) as? Number)?.toFloat()
                ?: throw IllegalArgumentException("captureScreenRect.$key must be numeric")
            return CaptureScreenRect(number("x"), number("y"), number("width"),
                number("height"), number("aspect"))
        }

        /** Deliberately narrow initial contract: static single-face, canonical 2D capture canvas. */
        fun validationError(manifest: JSONObject): String? {
            val nodes = manifest.optJSONArray("nodes") ?: return null
            if ((0 until nodes.length()).none { nodes.optJSONObject(it)?.has("captureScreenRect") == true })
                return null
            val requires = manifest.optJSONObject("requires")
            val features = requires?.optJSONArray("features")
            if (features == null || (0 until features.length()).none { features.optString(it) == CAPABILITY })
                return "captureScreenRect requires $CAPABILITY"
            if ((requires?.optInt("faces", 1) ?: 1) != 1 ||
                (manifest.optJSONObject("compatibility")?.optInt("maxFaces", 1) ?: 1) != 1)
                return "captureScreenRect requires one face"
            if ((manifest.optJSONArray("passes")?.length() ?: 0) > 0 ||
                manifest.has("renderGraph") || (manifest.optJSONArray("behaviors")?.length() ?: 0) > 0)
                return "captureScreenRect requires a static canonical graph"
            var aspect: Float? = null
            val orders = HashSet<Int>()
            for (i in 0 until nodes.length()) {
                val n = nodes.optJSONObject(i) ?: return "Invalid capture sprite"
                val r = try { parse(n) } catch (e: IllegalArgumentException) {
                    return "Invalid captureScreenRect for ${n.optString("id")}: ${e.message}"
                } ?: return "Capture canvas cannot mix anchored nodes"
                if (aspect != null && aspect != r.aspect) return "Capture sprites require one canvas aspect"
                aspect = r.aspect
                if (!orders.add(n.optInt("renderOrder", i))) return "Capture sprites need unique renderOrder"
                if (n.optString("type") != "sprite" ||
                    n.optString("anchor").isNotBlank() || n.optString("parent").isNotBlank())
                    return "captureScreenRect requires root sprite nodes"
                for (key in listOf("transform", "size", "stretch", "stretchMode", "flip", "flipH",
                    "flipV", "flipHorizontal", "flipVertical", "flipbook", "particles", "attachment",
                    "alignToCamera", "pivotPreset")) {
                    if (n.has(key)) return "captureScreenRect cannot combine with $key"
                }
                val m = manifest.optJSONObject("materials")?.optJSONObject(n.optString("material"))
                    ?: return "captureScreenRect requires a material"
                if (m.optString("template") != "unlit@1" || m.optString("blend") != "alpha" ||
                    m.optBoolean("depthTest", true) || m.optBoolean("depthWrite", true))
                    return "captureScreenRect requires unlit alpha material with depth disabled"
            }
            return null
        }
    }
}
