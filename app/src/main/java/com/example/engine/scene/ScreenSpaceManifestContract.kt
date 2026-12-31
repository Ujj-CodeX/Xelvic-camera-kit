package com.example.engine.scene

import org.json.JSONArray
import org.json.JSONObject

/**
 * SS-P3 fail-closed manifest validator and parser for:
 * - `"compose.screenSpace@1"` (`space: "screen"` on `type: "sprite"` in `xfilter/4`), and
 * - `"lifecycle.faceIndependent@1"` (`photo.noFacePolicy: "renderFaceIndependent"`).
 *
 * Mirrored 1:1 by `screen_space_composition_error` in `tools/validate_package.py`.
 */
object ScreenSpaceManifestContract {

    const val CAPABILITY_SCREEN_SPACE = "compose.screenSpace@1"
    const val CAPABILITY_FACE_INDEPENDENT = "lifecycle.faceIndependent@1"

    const val NO_FACE_POLICY_SKIP = "skipAllAndRetake"
    const val NO_FACE_POLICY_RENDER_FACE_INDEPENDENT = "renderFaceIndependent"

    private val ALLOWED_NO_FACE_POLICIES = setOf(
        NO_FACE_POLICY_SKIP,
        NO_FACE_POLICY_RENDER_FACE_INDEPENDENT
    )
    private val ALLOWED_NODE_SPACES = setOf("face", "screen")
    private val ALLOWED_COMPOSITION_KEYS = setOf("target", "stage", "lifecycleScope", "mirrorPolicy")
    private val ALLOWED_LAYOUT_KEYS = setOf(
        "mode", "rect", "canvasAspect", "anchor", "size", "offset",
        "safeArea", "safeMargins", "flipH", "flipV"
    )
    private val ALLOWED_RECT_KEYS = setOf("x", "y", "width", "height")
    private val ALLOWED_SIZE_KEYS = setOf("width", "height", "units", "preserveAspect")
    private val ALLOWED_SAFE_MARGIN_KEYS = setOf("left", "top", "right", "bottom")
    private val FORBIDDEN_SCREEN_NODE_KEYS = listOf(
        "captureScreenRect", "anchor", "parent", "attachment", "alignToCamera", "pivotPreset"
    )

    private val ANCHOR_MAP = mapOf(
        "top_left" to ScreenAnchorPreset.TOP_LEFT,
        "top_center" to ScreenAnchorPreset.TOP_CENTER,
        "top_right" to ScreenAnchorPreset.TOP_RIGHT,
        "center_left" to ScreenAnchorPreset.CENTER_LEFT,
        "center" to ScreenAnchorPreset.CENTER,
        "center_right" to ScreenAnchorPreset.CENTER_RIGHT,
        "bottom_left" to ScreenAnchorPreset.BOTTOM_LEFT,
        "bottom_center" to ScreenAnchorPreset.BOTTOM_CENTER,
        "bottom_right" to ScreenAnchorPreset.BOTTOM_RIGHT
    )

    private val UNITS_MAP = mapOf(
        "viewportMin" to ScreenSizeUnits.VIEWPORT_MIN,
        "viewportMax" to ScreenSizeUnits.VIEWPORT_MAX,
        "viewportWidth" to ScreenSizeUnits.VIEWPORT_WIDTH,
        "viewportHeight" to ScreenSizeUnits.VIEWPORT_HEIGHT,
        "safeMin" to ScreenSizeUnits.SAFE_MIN,
        "safeWidth" to ScreenSizeUnits.SAFE_WIDTH,
        "safeHeight" to ScreenSizeUnits.SAFE_HEIGHT
    )

    /**
     * Validates `photo.noFacePolicy` and all `space: "screen"` / `composition` / `screenLayout`
     * node declarations in [manifest]. Returns null when valid, or a descriptive fail-closed error.
     */
    fun validationError(manifest: JSONObject): String? {
        val schema = manifest.optString("schema", manifest.optString("engineContract", "")).trim()
        val declaredFeatures = collectDeclaredFeatures(manifest)

        // 1. Validate optional photo.noFacePolicy
        val photoObj = manifest.optJSONObject("photo")
        if (photoObj != null && photoObj.has("noFacePolicy") && !photoObj.isNull("noFacePolicy")) {
            val rawPolicy = photoObj.opt("noFacePolicy") as? String
                ?: return "photo.noFacePolicy must be a string"
            if (rawPolicy !in ALLOWED_NO_FACE_POLICIES) {
                return "photo.noFacePolicy has unsupported value '$rawPolicy' " +
                    "(allowed: ${ALLOWED_NO_FACE_POLICIES.joinToString(", ")})"
            }
            if (rawPolicy == NO_FACE_POLICY_RENDER_FACE_INDEPENDENT &&
                CAPABILITY_FACE_INDEPENDENT !in declaredFeatures
            ) {
                return "photo.noFacePolicy '$rawPolicy' requires feature '$CAPABILITY_FACE_INDEPENDENT'"
            }
        }

        // 2. Inspect nodes for space / composition / screenLayout declarations
        val nodes = manifest.optJSONArray("nodes") ?: return null
        val screenNodeIndices = ArrayList<Int>()
        for (i in 0 until nodes.length()) {
            val n = nodes.optJSONObject(i) ?: continue
            val nId = n.optString("id", "node_$i")
            val hasSpace = n.has("space") && !n.isNull("space")
            val hasComposition = n.has("composition") && !n.isNull("composition")
            val hasLayout = n.has("screenLayout") && !n.isNull("screenLayout")
            if (!hasSpace && !hasComposition && !hasLayout) continue

            val spaceVal = if (hasSpace) {
                (n.opt("space") as? String)?.trim()
                    ?: return "Node '$nId' field 'space' must be a string"
            } else {
                ""
            }
            if (hasSpace && spaceVal !in ALLOWED_NODE_SPACES) {
                return "Node '$nId' has unsupported space '$spaceVal' (allowed: face, screen)"
            }
            if (spaceVal != "screen") {
                if (hasComposition || hasLayout) {
                    return "Node '$nId' declares composition/screenLayout without space='screen'"
                }
                continue
            }
            screenNodeIndices += i
        }

        if (screenNodeIndices.isEmpty()) return null

        // 3. Enforce xfilter/4 schema + versioned capability gate
        if (schema != "xfilter/4") {
            return "space='screen' nodes require schema 'xfilter/4' and capability '$CAPABILITY_SCREEN_SPACE'"
        }
        val executionHasScreenSpace = manifestHasVariantExecutionCapability(manifest, CAPABILITY_SCREEN_SPACE)
        if (CAPABILITY_SCREEN_SPACE !in declaredFeatures && !executionHasScreenSpace) {
            return "space='screen' nodes require '$CAPABILITY_SCREEN_SPACE' in requires.features or variants[].execution"
        }

        // Collect renderGraph cameras for displayOnly non-scene-RT check
        val renderGraphObj = manifest.optJSONObject("renderGraph")
        val camerasArr = renderGraphObj?.optJSONArray("cameras")
        val materialsObj = manifest.optJSONObject("materials")

        for (idx in screenNodeIndices) {
            val n = nodes.getJSONObject(idx)
            val nId = n.optString("id", "node_$idx")
            if (n.optString("type") != "sprite") {
                return "Node '$nId' with space='screen' must have type 'sprite'"
            }
            for (forbidden in FORBIDDEN_SCREEN_NODE_KEYS) {
                if (n.has(forbidden) && !n.isNull(forbidden)) {
                    val v = n.opt(forbidden)
                    if (v !is String || v.isNotBlank()) {
                        return "Node '$nId' with space='screen' cannot combine with '$forbidden'"
                    }
                }
            }

            val parsed = try {
                parseNodeComposition(n)
            } catch (e: IllegalArgumentException) {
                return "Node '$nId': ${e.message}"
            } ?: return "Node '$nId' with space='screen' requires valid composition and screenLayout blocks"

            // Material check
            val matId = n.optString("material", "").trim()
            if (matId.isEmpty()) {
                return "Node '$nId' with space='screen' requires a 'material' referencing an unlit@1 material"
            }
            val matObj = materialsObj?.optJSONObject(matId)
                ?: return "Node '$nId' with space='screen' references unknown material '$matId'"
            val template = matObj.optString("template", "").trim()
            if (template != "unlit@1") {
                return "Node '$nId' with space='screen' requires material template 'unlit@1' (got '$template')"
            }
            if (parsed.target == ScreenCompositionTarget.DISPLAY_ONLY && matObj.has("transfer")) {
                return "Node '$nId' with composition.target='displayOnly' cannot use material facial transfer"
            }

            // Display-only nodes cannot be routed exclusively to a non-scene $rt:* camera
            if (parsed.target == ScreenCompositionTarget.DISPLAY_ONLY && camerasArr != null && camerasArr.length() > 0) {
                val nodeLayer = n.optString("layer", "default").trim().ifEmpty { "default" }
                var onSceneCam = false
                var onNonSceneCam = false
                for (c in 0 until camerasArr.length()) {
                    val cam = camerasArr.optJSONObject(c) ?: continue
                    val target = cam.optString("target", "\$scene").trim()
                    val camLayers = cam.optJSONArray("layers")
                    val selectsLayer = if (camLayers == null || camLayers.length() == 0) {
                        nodeLayer == "default"
                    } else {
                        (0 until camLayers.length()).any { camLayers.optString(it) == nodeLayer }
                    }
                    if (selectsLayer) {
                        if (target == "\$scene") onSceneCam = true else onNonSceneCam = true
                    }
                }
                if (onNonSceneCam && !onSceneCam) {
                    return "Node '$nId' with composition.target='displayOnly' cannot be selected solely by a non-scene camera"
                }
            }
        }

        return null
    }

    /**
     * Parses a validated `space: "screen"` node into [CompiledScreenComposition].
     * Throws [IllegalArgumentException] on any unknown key, type mismatch, or invalid value.
     */
    fun parseNodeComposition(node: JSONObject): CompiledScreenComposition? {
        val space = node.optString("space", "").trim()
        if (space != "screen") return null

        val compObj = node.optJSONObject("composition")
            ?: throw IllegalArgumentException("missing required 'composition' object")
        unknownKey(compObj, ALLOWED_COMPOSITION_KEYS)?.let {
            throw IllegalArgumentException("unknown composition field '$it'")
        }

        val targetRaw = (compObj.opt("target") as? String)?.trim()
            ?: throw IllegalArgumentException("composition.target must be 'capture' or 'displayOnly'")
        val target = when (targetRaw) {
            "capture" -> ScreenCompositionTarget.CAPTURE
            "displayOnly" -> ScreenCompositionTarget.DISPLAY_ONLY
            else -> throw IllegalArgumentException("unsupported composition.target '$targetRaw'")
        }

        val stageRaw = (compObj.opt("stage") as? String)?.trim()
        val stage = when (target) {
            ScreenCompositionTarget.CAPTURE -> when (stageRaw) {
                "prePost" -> ScreenCompositionStage.PRE_POST
                "postPost" -> ScreenCompositionStage.POST_POST
                else -> throw IllegalArgumentException(
                    "composition.stage for target='capture' must be 'prePost' or 'postPost' (got '${stageRaw ?: ""}')"
                )
            }
            ScreenCompositionTarget.DISPLAY_ONLY -> when (stageRaw) {
                null, "", "displayAfterPresent" -> ScreenCompositionStage.DISPLAY_AFTER_PRESENT
                else -> throw IllegalArgumentException(
                    "composition.stage for target='displayOnly' must be 'displayAfterPresent' (got '$stageRaw')"
                )
            }
        }

        val scopeRaw = if (compObj.has("lifecycleScope") && !compObj.isNull("lifecycleScope")) {
            (compObj.opt("lifecycleScope") as? String)?.trim()
                ?: throw IllegalArgumentException("composition.lifecycleScope must be a string")
        } else {
            "always"
        }
        val lifecycleScope = when (scopeRaw) {
            "always" -> ScreenLifecycleScope.ALWAYS
            "face" -> ScreenLifecycleScope.FACE
            else -> throw IllegalArgumentException("unsupported composition.lifecycleScope '$scopeRaw'")
        }

        val mirrorRaw = if (compObj.has("mirrorPolicy") && !compObj.isNull("mirrorPolicy")) {
            (compObj.opt("mirrorPolicy") as? String)?.trim()
                ?: throw IllegalArgumentException("composition.mirrorPolicy must be a string")
        } else {
            "never"
        }
        val mirrorPolicy = when (mirrorRaw) {
            "never" -> ScreenMirrorPolicy.NEVER
            "matchCamera" -> ScreenMirrorPolicy.MATCH_CAMERA
            "always" -> ScreenMirrorPolicy.ALWAYS
            else -> throw IllegalArgumentException("unsupported composition.mirrorPolicy '$mirrorRaw'")
        }

        val layoutObj = node.optJSONObject("screenLayout")
            ?: throw IllegalArgumentException("missing required 'screenLayout' object")
        val layout = parseLayoutSpec(layoutObj)

        return CompiledScreenComposition(
            target = target,
            stage = stage,
            lifecycleScope = lifecycleScope,
            mirrorPolicy = mirrorPolicy,
            layout = layout
        )
    }

    private fun parseLayoutSpec(obj: JSONObject): ScreenLayoutSpec {
        unknownKey(obj, ALLOWED_LAYOUT_KEYS)?.let {
            throw IllegalArgumentException("unknown screenLayout field '$it'")
        }
        val modeRaw = (obj.opt("mode") as? String)?.trim()
            ?: throw IllegalArgumentException("screenLayout.mode must be cover, contain, stretch, or anchor")
        val mode = when (modeRaw) {
            "cover" -> ScreenLayoutMode.COVER
            "contain" -> ScreenLayoutMode.CONTAIN
            "stretch" -> ScreenLayoutMode.STRETCH
            "anchor" -> ScreenLayoutMode.ANCHOR
            else -> throw IllegalArgumentException("unsupported screenLayout.mode '$modeRaw'")
        }

        var rectX = 0f
        var rectY = 0f
        var rectW = 1f
        var rectH = 1f
        if (obj.has("rect") && !obj.isNull("rect")) {
            if (mode == ScreenLayoutMode.ANCHOR) {
                throw IllegalArgumentException("screenLayout.rect is not allowed when mode='anchor'")
            }
            val rectObj = obj.optJSONObject("rect")
                ?: throw IllegalArgumentException("screenLayout.rect must be an object")
            unknownKey(rectObj, ALLOWED_RECT_KEYS)?.let {
                throw IllegalArgumentException("unknown screenLayout.rect field '$it'")
            }
            rectX = finiteFloat(rectObj, "x", "screenLayout.rect")
            rectY = finiteFloat(rectObj, "y", "screenLayout.rect")
            rectW = finiteFloat(rectObj, "width", "screenLayout.rect")
            rectH = finiteFloat(rectObj, "height", "screenLayout.rect")
            if (rectW <= 0f || rectH <= 0f) {
                throw IllegalArgumentException("screenLayout.rect width/height must be > 0")
            }
        } else if (mode == ScreenLayoutMode.STRETCH) {
            throw IllegalArgumentException("screenLayout.mode='stretch' requires 'rect'")
        }

        var canvasAspect: Float? = null
        if (obj.has("canvasAspect") && !obj.isNull("canvasAspect")) {
            if (mode != ScreenLayoutMode.COVER && mode != ScreenLayoutMode.CONTAIN) {
                throw IllegalArgumentException("screenLayout.canvasAspect is only valid for mode='cover' or 'contain'")
            }
            val ca = finiteFloat(obj, "canvasAspect", "screenLayout")
            if (ca !in 0.05f..20f) {
                throw IllegalArgumentException("screenLayout.canvasAspect must be in [0.05, 20.0]")
            }
            canvasAspect = ca
        }

        var anchor = ScreenAnchorPreset.CENTER
        var sizeW = 1f
        var sizeH = 1f
        var sizeUnits = ScreenSizeUnits.VIEWPORT_MIN
        var preserveAspect = true
        var offsetX = 0f
        var offsetY = 0f

        if (mode == ScreenLayoutMode.ANCHOR) {
            val anchorRaw = (obj.opt("anchor") as? String)?.trim()
                ?: throw IllegalArgumentException("screenLayout.mode='anchor' requires 'anchor'")
            anchor = ANCHOR_MAP[anchorRaw]
                ?: throw IllegalArgumentException("unsupported screenLayout.anchor '$anchorRaw'")

            val sizeObj = obj.optJSONObject("size")
                ?: throw IllegalArgumentException("screenLayout.mode='anchor' requires 'size' object")
            unknownKey(sizeObj, ALLOWED_SIZE_KEYS)?.let {
                throw IllegalArgumentException("unknown screenLayout.size field '$it'")
            }
            sizeW = finiteFloat(sizeObj, "width", "screenLayout.size")
            sizeH = finiteFloat(sizeObj, "height", "screenLayout.size")
            if (sizeW <= 0f || sizeH <= 0f) {
                throw IllegalArgumentException("screenLayout.size width/height must be > 0")
            }
            if (sizeObj.has("units") && !sizeObj.isNull("units")) {
                val uRaw = (sizeObj.opt("units") as? String)?.trim()
                    ?: throw IllegalArgumentException("screenLayout.size.units must be a string")
                sizeUnits = UNITS_MAP[uRaw]
                    ?: throw IllegalArgumentException("unsupported screenLayout.size.units '$uRaw'")
            }
            if (sizeObj.has("preserveAspect") && !sizeObj.isNull("preserveAspect")) {
                preserveAspect = (sizeObj.opt("preserveAspect") as? Boolean)
                    ?: throw IllegalArgumentException("screenLayout.size.preserveAspect must be a boolean")
            }
            if (obj.has("offset") && !obj.isNull("offset")) {
                val arr = obj.optJSONArray("offset")
                    ?: throw IllegalArgumentException("screenLayout.offset must be a 2-element number array")
                if (arr.length() != 2) {
                    throw IllegalArgumentException("screenLayout.offset must have exactly 2 elements")
                }
                val dx = (arr.opt(0) as? Number)?.toFloat()
                    ?: throw IllegalArgumentException("screenLayout.offset[0] must be numeric")
                val dy = (arr.opt(1) as? Number)?.toFloat()
                    ?: throw IllegalArgumentException("screenLayout.offset[1] must be numeric")
                if (!dx.isFinite() || !dy.isFinite()) {
                    throw IllegalArgumentException("screenLayout.offset values must be finite")
                }
                offsetX = dx
                offsetY = dy
            }
        } else {
            if (obj.has("anchor") || obj.has("size") || obj.has("offset")) {
                throw IllegalArgumentException("screenLayout anchor/size/offset are only valid when mode='anchor'")
            }
        }

        var safeArea = false
        if (obj.has("safeArea") && !obj.isNull("safeArea")) {
            safeArea = when (val raw = obj.opt("safeArea")) {
                is Boolean -> raw
                is String -> when (raw.trim()) {
                    "none" -> false
                    "inset" -> true
                    else -> throw IllegalArgumentException("unsupported screenLayout.safeArea '$raw' (allowed: none, inset, true, false)")
                }
                else -> throw IllegalArgumentException("screenLayout.safeArea must be boolean or 'none'/'inset'")
            }
        }

        var safeMargins: SafeMargins? = null
        if (obj.has("safeMargins") && !obj.isNull("safeMargins")) {
            val mObj = obj.optJSONObject("safeMargins")
                ?: throw IllegalArgumentException("screenLayout.safeMargins must be an object")
            unknownKey(mObj, ALLOWED_SAFE_MARGIN_KEYS)?.let {
                throw IllegalArgumentException("unknown screenLayout.safeMargins field '$it'")
            }
            val l = if (mObj.has("left")) finiteFloat(mObj, "left", "screenLayout.safeMargins") else 0f
            val t = if (mObj.has("top")) finiteFloat(mObj, "top", "screenLayout.safeMargins") else 0f
            val r = if (mObj.has("right")) finiteFloat(mObj, "right", "screenLayout.safeMargins") else 0f
            val b = if (mObj.has("bottom")) finiteFloat(mObj, "bottom", "screenLayout.safeMargins") else 0f
            safeMargins = SafeMargins(l, t, r, b)
        }

        val flipH = if (obj.has("flipH") && !obj.isNull("flipH")) {
            (obj.opt("flipH") as? Boolean)
                ?: throw IllegalArgumentException("screenLayout.flipH must be a boolean")
        } else {
            false
        }
        val flipV = if (obj.has("flipV") && !obj.isNull("flipV")) {
            (obj.opt("flipV") as? Boolean)
                ?: throw IllegalArgumentException("screenLayout.flipV must be a boolean")
        } else {
            false
        }

        return ScreenLayoutSpec(
            mode = mode,
            rectX = rectX,
            rectY = rectY,
            rectWidth = rectW,
            rectHeight = rectH,
            canvasAspect = canvasAspect,
            anchor = anchor,
            sizeWidth = sizeW,
            sizeHeight = sizeH,
            sizeUnits = sizeUnits,
            preserveAspect = preserveAspect,
            offsetX = offsetX,
            offsetY = offsetY,
            safeArea = safeArea,
            safeMargins = safeMargins,
            flipH = flipH,
            flipV = flipV
        )
    }

    private fun collectDeclaredFeatures(manifest: JSONObject): Set<String> {
        val out = HashSet<String>()
        val fArr = manifest.optJSONObject("requires")?.optJSONArray("features") ?: return out
        for (i in 0 until fArr.length()) {
            val f = fArr.optString(i, "").trim()
            if (f.isNotEmpty()) out += f
        }
        return out
    }

    private fun manifestHasVariantExecutionCapability(manifest: JSONObject, capability: String): Boolean {
        val variants = manifest.optJSONArray("variants") ?: return false
        for (i in 0 until variants.length()) {
            val exec = variants.optJSONObject(i)?.optJSONObject("execution") ?: continue
            val keys = exec.keys()
            while (keys.hasNext()) {
                val raw = exec.optString(keys.next(), "")
                for (part in raw.split('+')) {
                    val token = part.trim().substringBefore(":asset=").trim()
                    if (token == capability) return true
                }
            }
        }
        return false
    }

    private fun finiteFloat(obj: JSONObject, key: String, path: String): Float {
        val num = obj.opt(key) as? Number
            ?: throw IllegalArgumentException("$path.$key must be numeric")
        val f = num.toFloat()
        if (!f.isFinite()) throw IllegalArgumentException("$path.$key must be finite")
        return f
    }

    private fun unknownKey(obj: JSONObject, allowed: Set<String>): String? {
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k !in allowed) return k
        }
        return null
    }
}
