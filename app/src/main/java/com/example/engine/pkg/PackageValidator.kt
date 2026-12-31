package com.example.engine.pkg

import com.example.engine.contract.CertificationEvidenceRegistry
import com.example.engine.scene.AnchorResolver
import com.example.engine.scene.BehaviorRegistry
import com.example.engine.scene.CompiledBudgets
import com.example.engine.scene.CompiledNode
import com.example.engine.scene.ExpressionFunctionRegistry
import com.example.engine.scene.ExpressionVM
import com.example.engine.render.CompiledRenderResources
import com.example.engine.render.MsaaPolicy
import com.example.engine.render.NodeRendererRegistry
import com.example.engine.render.OitPolicy
import com.example.engine.render.RenderGraphContract
import com.example.engine.render.RtMemoryBudget
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * PackageValidator: Strict validation for xfilter/3 packages and legacy packages (README Section 5, 6, 21 Step 3).
 * Enforces:
 * - Strict manifest schema (unknown fields fail closed)
 * - Required feature negotiation against CapabilityRegistry
 * - Asset hashes (SHA-256), byte counts, file signatures (PNG, JPEG, GLB)
 * - GLB structural validation (version 2.0, attributes, uint16 indices)
 * - Pinned topology and UV validation
 * - Expression grammar, allow-listed functions, cycle detection
 * - Node, material, behavior, and selector contracts
 * - Budget measurements against declared and global caps
 */
object PackageValidator {

    /**
     * Result of a validation step.
     *
     * [warnings] carries conditions that are worth reporting but do not reject the package: an
     * unknown `budgets` key on a legacy schema, content above a cap that is new in this release,
     * and an advisory draw-call estimate. It is intentionally defaulted so `success()` and
     * `fail(reason)` keep their existing signatures and the 200-odd call sites are untouched; only
     * callers that actually produce warnings use `success(warnings)`.
     *
     * A failure drops its warnings: the package is rejected, and the reason is what the operator
     * needs, not the advice that would have followed an acceptance.
     */
    data class ValidationResult(
        val isValid: Boolean,
        val errorReason: String? = null,
        val warnings: List<String> = emptyList()
    ) {
        companion object {
            fun success(warnings: List<String> = emptyList()) = ValidationResult(true, null, warnings)
            fun fail(reason: String) = ValidationResult(false, reason)
        }
    }

    // Engine global caps (README Section 5.15)
    const val MAX_PACKAGE_BYTES = 50 * 1024 * 1024L // 50 MB — archive safety guard, not a budget
    /**
     * Scene-node cap. Referenced from the evaluator rather than repeated: the renderer must never
     * iterate further than the evaluator produced data for (Category 9 F2).
     */
    const val MAX_NODES = com.example.engine.scene.SceneEvaluator.DEFAULT_CAPACITY
    const val MAX_BEHAVIORS = 64
    const val MAX_SIGNALS = 64
    const val MAX_EXPRESSION_LENGTH = 512
    /**
     * Intrinsic texture edge cap. **New in Category 9 Phase 2**, so content that exceeds it warns
     * rather than fails until a release's worth of corpus evidence exists (the cap-maturity axis).
     */
    const val MAX_TEXTURE_DIMENSION = 2048
    /**
     * Distinct-mesh-asset triangle caps. **New in Category 9 Phase 2**, first-release WARN.
     *
     * Values are the reference figures the audit records (`category9_snap7_performance_audit.md`
     * P29, cited to "Performance and Optimization for Lenses" p.008): 100,000 triangles total, or
     * 60,000 for meshes that carry skinning joints. They are not invented here — that is why they
     * are cited rather than chosen.
     */
    const val MAX_TRIANGLES = 100_000
    const val MAX_SKINNED_TRIANGLES = 60_000

    /** `stage`/`kind` spellings that map to the canonical post stage or a post template. */
    private val POST_STAGE_TOKENS = setOf("post", "post_nodes", "postnodes")

    /** Post templates that run through `PostRenderer.renderPass` (budget: ping-pong + temps). */
    private val POST_TEMPLATE_TOKENS = setOf(
        "chain", "grain", "lut", "sharpen", "softfocus", "skinsoften", "bilateral",
        "bloom", "vignette", "colorgrade", "depthfade"
    )

    /** `stage`/`kind` spellings that map to `PassStageKind.CUSTOM_PASS`. */
    private val CUSTOM_STAGE_TOKENS = setOf("custom", "custom_pass", "custompass")

    // Normative top-level fields for xfilter/3
    private val NORMATIVE_XFILTER3_FIELDS = setOf(
        "schema", "id", "name", "version", "description", "preview",
        "requires", "assets", "params", "anchors", "materials", "lighting",
        "nodes", "passes", "masks", "signals", "behaviors", "lifecycle", "tiers", "minTier", "photo", "budgets",
        "compatibility", "renderGraph"
    )

    // xfilter/4: opt-in visual contract; legacy tier profiles are not xfilter/4 visual variants.
    private val NORMATIVE_XFILTER4_FIELDS = (
        NORMATIVE_XFILTER3_FIELDS - setOf("tiers", "minTier")
        ) + setOf("visualContract", "variants", "capabilityRequirements")

    private fun isModernSchema(schema: String): Boolean =
        schema == "xfilter/3" || schema == "xfilter/4"

    // Legacy allowed top-level fields for backward compatibility adapters
    private val LEGACY_ALLOWED_FIELDS = setOf(
        "schemaVersion", "engineContract", "units", "faceAxes", "calibration",
        "model", "layer", "occlusion", "type", "texture", "layers",
        "features", "compatibility", "stats", "verification", "editingRules", "integrity",
        "packageFormat", "minimumRuntimeVersion", "status", "coordinateSpace", "renderPlan", "performance",
        "authoringNotes"
    )

    fun validateManifest(
        manifestJson: JSONObject,
        certificationEvidence: CertificationEvidenceRegistry = CertificationEvidenceRegistry.EMPTY
    ): ValidationResult {
        val schema = manifestJson.optString(
            "schema",
            manifestJson.optString("engineContract", if (manifestJson.has("schemaVersion")) "xfilter-face-3d/1" else "")
        )
        if (schema.isEmpty()) {
            return ValidationResult.fail("Missing required 'schema' or 'engineContract' declaration")
        }

        val id = manifestJson.optString("id", "")
        if (id.isEmpty()) {
            return ValidationResult.fail("Missing required package 'id'")
        }

        // Strict field check for xfilter/3 and xfilter/4
        if (schema == "xfilter/3") {
            for (key in manifestJson.keys()) {
                if (key !in NORMATIVE_XFILTER3_FIELDS) {
                    return ValidationResult.fail("Unknown schema field '$key' in xfilter/3 manifest (fails closed)")
                }
            }
        } else if (schema == "xfilter/4") {
            for (key in manifestJson.keys()) {
                if (key !in NORMATIVE_XFILTER4_FIELDS) {
                    return ValidationResult.fail(
                        "Unknown or legacy field '$key' in xfilter/4 manifest (fails closed; " +
                            "legacy tier profiles are not xfilter/4 visual variants)"
                    )
                }
            }
        } else {
            // Check legacy fields
            for (key in manifestJson.keys()) {
                if (key !in NORMATIVE_XFILTER3_FIELDS && key !in LEGACY_ALLOWED_FIELDS) {
                    return ValidationResult.fail("Unknown legacy manifest field '$key'")
                }
            }
        }

        // Category 9 Phase 2 (P2.1): the optional `budgets` block gets its own nested allow-list,
        // mirroring the top-level field policy just applied — an unknown nested key fails closed on
        // xfilter/3 and warns-and-is-ignored on a legacy schema.
        //
        // This checks the *declaration* only: is it the right type, in range, and within what the
        // engine can honour. Content that needs the files on disk — directory bytes, texture
        // dimensions, geometry triangles — is measured by `PackageBudgets.validateContent`, which
        // the installer, preloader, revalidate and bundled paths all call.
        val budgetResolution = PackageBudgets.resolve(manifestJson, schema)
        val budgetError = budgetResolution.errorReason
        if (budgetError != null) return ValidationResult.fail(budgetError)
        val budgets = budgetResolution.budgets
        // Warnings from sub-checks accumulate here; a failure drops them (see ValidationResult).
        val warnings = ArrayList(budgetResolution.warnings)

        // Validate requires features
        val requires = manifestJson.optJSONObject("requires")
        if (requires != null) {
            val runtime = requires.optInt("runtime", 3)
            if (runtime > 3) {
                return ValidationResult.fail("Unsupported runtime version $runtime (engine supports runtime 3)")
            }
            val features = requires.optJSONArray("features")
            if (features != null) {
                val reqList = ArrayList<String>()
                for (i in 0 until features.length()) {
                    reqList.add(features.getString(i))
                }
                val (isCompatible, missing) = CapabilityRegistry.negotiate(reqList)
                if (!isCompatible) {
                    return ValidationResult.fail("Unsupported required features: ${missing.joinToString(", ")}")
                }
            }
        }

        // XACA X3: opt-in xfilter/4 visual contract and variants. Certified variants require
        // engine-approved evidence; experimental variants are explicitly marked non-production.
        if (schema == "xfilter/4") {
            val contractResult = XFilter4ContractValidator.validate(manifestJson, certificationEvidence)
            if (!contractResult.isValid) {
                return ValidationResult.fail(contractResult.errorReason ?: "Invalid xfilter/4 contract")
            }
            warnings += contractResult.warnings
        }

        // Validate parameters
        val params = manifestJson.optJSONObject("params")
        if (params != null) {
            for (pKey in params.keys()) {
                val p = params.getJSONObject(pKey)
                val type = p.optString("type", "")
                if (type != "float" && type != "vec3") {
                    return ValidationResult.fail("Parameter '$pKey' has invalid type '$type' (expected 'float' or 'vec3')")
                }
                if (!p.has("default")) {
                    return ValidationResult.fail("Parameter '$pKey' missing required 'default' value")
                }
            }
        }

        // Validate anchors (custom landmark anchors)
        val anchors = manifestJson.optJSONObject("anchors")
        if (anchors != null && isModernSchema(schema)) {
            for (aKey in anchors.keys()) {
                val a = anchors.optJSONObject(aKey) ?: continue
                val lms = a.optJSONArray("landmarks")
                if (lms != null) {
                    for (i in 0 until lms.length()) {
                        val lm = lms.getJSONObject(i)
                        val lmId = lm.optInt("id", -1)
                        if (lmId !in 0 until 478) {
                            return ValidationResult.fail("Anchor '$aKey' references invalid landmark ID $lmId (must be 0..477)")
                        }
                    }
                }
                // Phase 2: optional per-anchor Z offset and orientation. Fail closed on bad shapes
                // rather than silently ignoring them.
                val zRaw = if (a.isNull("zOffsetFW")) null else a.opt("zOffsetFW")
                if (zRaw != null) {
                    val z = (zRaw as? Number)?.toFloat()
                        ?: return ValidationResult.fail("Anchor '$aKey' zOffsetFW must be a number (FW units)")
                    if (!z.isFinite()) {
                        return ValidationResult.fail("Anchor '$aKey' zOffsetFW must be finite")
                    }
                }
                val orientationRaw = when {
                    !a.isNull("orientation") -> a.opt("orientation")
                    !a.isNull("rotation") -> a.opt("rotation")
                    else -> null
                }
                if (orientationRaw != null) {
                    val err = orientationValidationError(aKey, orientationRaw)
                    if (err != null) return ValidationResult.fail(err)
                }
            }
        }

        // Names a package may legitimately reference from a node: built-ins plus the object-valued
        // (i.e. actually defined) entries of its own "anchors" block. Metadata keys under "anchors"
        // such as "faceWidthDefinition" are strings, not anchor definitions, and are excluded —
        // matching Compiler, which only registers object-valued entries.
        val declaredAnchorNames = HashSet<String>()
        if (anchors != null) {
            for (aKey in anchors.keys()) {
                if (anchors.optJSONObject(aKey) != null) declaredAnchorNames.add(aKey)
            }
        }

        // Collect declared asset IDs for cross-reference validation in xfilter/3
        val declaredAssetIds = HashSet<String>()
        val declaredAssetTypes = HashMap<String, String>()
        val assetsArr = manifestJson.optJSONArray("assets")
        if (assetsArr != null) {
            for (i in 0 until assetsArr.length()) {
                val aObj = assetsArr.optJSONObject(i) ?: continue
                val aId = aObj.optString("id", "")
                if (aId.isNotEmpty()) {
                    declaredAssetIds.add(aId)
                    declaredAssetTypes[aId] = aObj.optString("type", "image")
                }
            }
        }
        // Duplicate ids pass a HashSet silently and `Compiler` then keeps only the last entry, so the
        // declaration is accepted while losing content. A duplicate *path* is legal (one file backing
        // several ids) and is not a defect; only the id is required to be unique.
        assetIdDuplicateError(manifestJson)?.let { return ValidationResult.fail(it) }

        // Category 8 R1.1: optional Camera / Layer / Render-Target graph. Fail closed on unknown
        // fields, undeclared references and features that the runtime does not execute yet.
        val renderGraphValidation = validateRenderGraph(
            manifestJson = manifestJson,
            schema = schema,
            declaredAssetIds = declaredAssetIds,
            budgets = budgets
        )
        if (!renderGraphValidation.isValid) return renderGraphValidation
        warnings += renderGraphValidation.warnings

        // Validate materials
        val materialsObj = manifestJson.optJSONObject("materials")
        if (materialsObj != null && isModernSchema(schema)) {
            val supportedTemplates = setOf(
                "unlit@1", "lambert@1", "pbr@1", "faceTexture@1", "occluder@1"
            )
            for (mKey in materialsObj.keys()) {
                val m = materialsObj.optJSONObject(mKey)
                    ?: return ValidationResult.fail("Material '$mKey' must be an object")
                val template = m.optString("template", "")
                if (template !in supportedTemplates) {
                    return ValidationResult.fail("Material '$mKey' uses unsupported template '$template'")
                }
                val mParams = m.optJSONObject("params") ?: m
                if (mParams.has("opacity")) {
                    val op = mParams.optDouble("opacity", 1.0)
                    if (op.isNaN() || op < 0.0 || op > 1.0) {
                        return ValidationResult.fail("Material '$mKey' has invalid opacity $op (must be in 0.0..1.0)")
                    }
                }
                if (mParams.has("metallic")) {
                    val met = mParams.optDouble("metallic", 0.0)
                    if (met.isNaN() || met < 0.0 || met > 1.0) {
                        return ValidationResult.fail("Material '$mKey' has invalid metallic $met (must be in 0.0..1.0)")
                    }
                }
                if (mParams.has("roughness")) {
                    val rough = mParams.optDouble("roughness", 0.45)
                    if (rough.isNaN() || rough < 0.0 || rough > 1.0) {
                        return ValidationResult.fail("Material '$mKey' has invalid roughness $rough (must be in 0.0..1.0)")
                    }
                }
                if (template == "faceTexture@1") {
                    val mapId = mParams?.optString("map", "") ?: ""
                    if (mapId.isEmpty()) {
                        return ValidationResult.fail("faceTexture@1 material '$mKey' requires non-empty params.map")
                    }
                    if (declaredAssetIds.isNotEmpty() && mapId !in declaredAssetIds) {
                        return ValidationResult.fail("faceTexture@1 material '$mKey' references unknown map asset '$mapId'")
                    }
                    val maskId = mParams?.optString("mask", "") ?: ""
                    if (maskId.isNotEmpty() && declaredAssetIds.isNotEmpty() && maskId !in declaredAssetIds) {
                        return ValidationResult.fail("faceTexture@1 material '$mKey' references unknown mask asset '$maskId'")
                    }
                    val uvLayout = mParams?.optString("uvLayout", UvRegistry.UV_LAYOUT_ID) ?: UvRegistry.UV_LAYOUT_ID
                    if (!UvRegistry.isSupportedUvLayoutId(uvLayout)) {
                        return ValidationResult.fail("faceTexture@1 material '$mKey' uses unsupported or legacy UV layout '$uvLayout'")
                    }
                }
                // Category 10 W4 (P-W4.0): optional facial texture transfer block.
                if (m.has("transfer") || mParams.has("transfer")) {
                    val transfer = if (m.has("transfer")) m.opt("transfer") else mParams.opt("transfer")
                    val tObj = transfer as? JSONObject
                        ?: return ValidationResult.fail("Material '$mKey' transfer must be an object")
                    val source = tObj.optString("source", "").trim().lowercase()
                    if (source !in com.example.engine.scene.FacialTransfer.ALLOWED_SOURCES) {
                        return ValidationResult.fail(
                            "Material '$mKey' transfer.source '$source' must be one of " +
                                com.example.engine.scene.FacialTransfer.ALLOWED_SOURCES.joinToString(", ")
                        )
                    }
                    if (tObj.has("strength") && tObj.opt("strength") !is Number) {
                        return ValidationResult.fail(
                            "Material '$mKey' transfer.strength must be a number in 0..1"
                        )
                    }
                    if (tObj.has("feather") && tObj.opt("feather") !is Number) {
                        return ValidationResult.fail(
                            "Material '$mKey' transfer.feather must be a number in 0..1"
                        )
                    }
                    val strength = tObj.optDouble("strength", 1.0)
                    if (!strength.isFinite() || strength < 0.0 || strength > 1.0) {
                        return ValidationResult.fail(
                            "Material '$mKey' transfer.strength must be a finite number in 0..1"
                        )
                    }
                    val feather = tObj.optDouble("feather", 0.15)
                    if (!feather.isFinite() || feather < 0.0 || feather > 1.0) {
                        return ValidationResult.fail(
                            "Material '$mKey' transfer.feather must be a finite number in 0..1"
                        )
                    }
                    // Category 10 W4.6: opt-in deformable contour mapping (additive, fail-closed).
                    val mappingRaw = if (tObj.has("mapping")) tObj.opt("mapping") else "frame"
                    val mappingStr = (mappingRaw as? String)?.trim()?.lowercase()
                    if (mappingStr != "frame" && mappingStr != "contour") {
                        return ValidationResult.fail(
                            "Material '$mKey' transfer.mapping must be 'frame' or 'contour'"
                        )
                    }
                    val hasContourFields = tObj.has("contour") || tObj.has("inner") || tObj.has("colorMatch")
                    if (mappingStr == "frame" && hasContourFields) {
                        return ValidationResult.fail(
                            "Material '$mKey' transfer.contour/inner/colorMatch require transfer.mapping 'contour'"
                        )
                    }
                    if (mappingStr == "contour") {
                        val expectedOuter = if (source == "mouth") 20 else 16
                        val contourErr = validateTransferContourField(tObj, "contour", expectedOuter)
                        if (contourErr != null) {
                            return ValidationResult.fail("Material '$mKey' transfer.$contourErr")
                        }
                        if (tObj.has("inner")) {
                            if (source != "mouth") {
                                return ValidationResult.fail(
                                    "Material '$mKey' transfer.inner is only supported for source 'mouth'"
                                )
                            }
                            val innerErr = validateTransferContourField(tObj, "inner", 20)
                            if (innerErr != null) {
                                return ValidationResult.fail("Material '$mKey' transfer.$innerErr")
                            }
                        }
                        if (tObj.has("colorMatch")) {
                            if (tObj.opt("colorMatch") !is Number) {
                                return ValidationResult.fail(
                                    "Material '$mKey' transfer.colorMatch must be a number in 0..1"
                                )
                            }
                            val cm = tObj.optDouble("colorMatch", 0.35)
                            if (!cm.isFinite() || cm < 0.0 || cm > 1.0) {
                                return ValidationResult.fail(
                                    "Material '$mKey' transfer.colorMatch must be a finite number in 0..1"
                                )
                            }
                        }
                    }
                }
            }
        }

        com.example.engine.scene.CaptureScreenRect.validationError(manifestJson)?.let {
            return ValidationResult.fail(it)
        }
        com.example.engine.scene.ScreenSpaceManifestContract.validationError(manifestJson)?.let {
            return ValidationResult.fail(it)
        }

        // Validate nodes
        val nodes = manifestJson.optJSONArray("nodes")
        if (nodes != null) {
            budgets.maxNodes?.let { declared ->
                if (nodes.length() > declared) {
                    return ValidationResult.fail(
                        "budget.maxNodes: manifest declares ${nodes.length()} nodes (limit $declared)"
                    )
                }
            }
            if (nodes.length() > MAX_NODES) {
                return ValidationResult.fail(
                    "Node count (${nodes.length()}) exceeds global cap of $MAX_NODES " +
                        "(the scene evaluator's capacity)"
                )
            }
            val supportedRegions = setOf("full", "face_oval", "cheeks", "forehead", "eyes_and_lips_protected")
            for (i in 0 until nodes.length()) {
                val n = nodes.getJSONObject(i)
                val nId = n.optString("id", "node_$i")
                val nType = n.optString("type", "")
                if (nType.isNotEmpty() && !NodeRendererRegistry.isNodeTypeSupported(nType)) {
                    return ValidationResult.fail("Node '$nId' has unsupported type '$nType'")
                }
                // Anchor names must resolve (Phase 0 contract lock: fail closed, named error).
                val nAnchor = n.optString("anchor", "")
                if (nAnchor.isNotEmpty() && !isResolvableAnchor(nAnchor, declaredAnchorNames)) {
                    return ValidationResult.fail(
                        "Node '$nId' references unknown anchor '$nAnchor' " +
                            "(not a built-in anchor and not declared in 'anchors')"
                    )
                }
                // rotationFollow must be a value the scene layer implements; unknown values used to
                // fall through to "full" silently.
                val rotFollow = n.optJSONObject("transform")?.optString("rotationFollow", "")
                if (!rotFollow.isNullOrEmpty() && rotFollow !in CompiledNode.ALLOWED_ROTATION_FOLLOW_VALUES) {
                    return ValidationResult.fail(
                        "Node '$nId' has unsupported rotationFollow '$rotFollow' " +
                            "(allowed: ${CompiledNode.ALLOWED_ROTATION_FOLLOW_VALUES.joinToString(", ")})"
                    )
                }
                // Phase 1 Face Image controls: fail closed on unknown enum names.
                val nodeSize = n.optJSONObject("size")
                val stretchRaw = n.optString(
                    "stretchMode",
                    nodeSize?.optString("stretchMode", "") ?: ""
                ).ifBlank { n.optString("stretch", "") }.trim().lowercase()
                if (stretchRaw.isNotEmpty() &&
                    stretchRaw != "fill" &&
                    stretchRaw !in CompiledNode.ALLOWED_STRETCH_MODES
                ) {
                    return ValidationResult.fail(
                        "Node '$nId' has unsupported stretchMode '$stretchRaw' " +
                            "(allowed: ${CompiledNode.ALLOWED_STRETCH_MODES.joinToString(", ")})"
                    )
                }
                val pivotPreset = n.optString(
                    "pivotPreset",
                    nodeSize?.optString("pivotPreset", "") ?: ""
                ).trim()
                if (pivotPreset.isNotEmpty() && CompiledNode.pivotForPreset(pivotPreset) == null) {
                    return ValidationResult.fail(
                        "Node '$nId' has unknown pivotPreset '$pivotPreset' " +
                            "(known: ${CompiledNode.PIVOT_PRESETS.keys.joinToString(", ")})"
                    )
                }
                val alignRaw = if (n.isNull("alignToCamera")) null else n.opt("alignToCamera")
                if (alignRaw != null && alignRaw !is Boolean) {
                    val align = alignRaw.toString().trim().lowercase()
                    val valid = align in setOf(
                        "", "off", "none", "false", "full", "true", "billboard", "spherical",
                        "yaxis", "y_axis", "y-axis", "y", "cylinder", "cylindrical"
                    )
                    if (!valid) {
                        return ValidationResult.fail(
                            "Node '$nId' has unsupported alignToCamera '$alignRaw' " +
                                "(allowed: off, full, yAxis, or boolean)"
                        )
                    }
                }
                // BUG-04: opt-in rigid-attachment damping. Fail closed on any malformed or
                // unsupported attachment block; a node without one is untouched.
                if (n.has("attachment") && !n.isNull("attachment")) {
                    val attachmentObj = n.optJSONObject("attachment")
                        ?: return ValidationResult.fail("Node '$nId' attachment must be an object")
                    val attachmentParent = n.optString("parent", "").takeIf { it.isNotBlank() }
                    val attachmentError = com.example.engine.scene.RigidAttachment.validationError(
                        nId, nType, attachmentParent, attachmentObj
                    )
                    if (attachmentError != null) return ValidationResult.fail(attachmentError)
                }
                // Phase 3: occluder shapes and their contracts. A missing shape keeps the
                // historical ellipsoid default; a present but unknown shape fails closed.
                if (nType == "occluder") {
                    val shape = n.optString("shape", "")
                    if (shape.isNotEmpty()) {
                        if (shape !in CompiledNode.ALLOWED_OCCLUDER_SHAPES) {
                            return ValidationResult.fail(
                                "Occluder node '$nId' has unsupported shape '$shape' " +
                                    "(allowed: ${CompiledNode.ALLOWED_OCCLUDER_SHAPES.joinToString(", ")})"
                            )
                        }
                        when (shape) {
                        CompiledNode.OCCLUDER_NOSE_BRIDGE -> {
                            if (nAnchor != "nose_bridge") {
                                return ValidationResult.fail(
                                    "Occluder node '$nId' shape 'noseBridge' requires anchor 'nose_bridge' " +
                                        "(was '$nAnchor')"
                                )
                            }
                        }
                        CompiledNode.OCCLUDER_CUSTOM_MESH -> {
                            val assetId = n.optString("asset", "")
                            if (assetId.isEmpty()) {
                                return ValidationResult.fail(
                                    "Occluder node '$nId' shape 'customMesh' requires an 'asset' glTF reference"
                                )
                            }
                            if (assetId !in declaredAssetIds) {
                                return ValidationResult.fail(
                                    "Occluder node '$nId' references unknown asset '$assetId'"
                                )
                            }
                            val assetType = declaredAssetTypes[assetId] ?: "image"
                            if (!assetType.equals("model", ignoreCase = true)) {
                                return ValidationResult.fail(
                                    "Occluder node '$nId' asset '$assetId' must be a model/glTF asset " +
                                        "(was '$assetType')"
                                )
                            }
                            val matId = n.optString("material", "")
                            if (matId.isEmpty()) {
                                return ValidationResult.fail(
                                    "Occluder node '$nId' shape 'customMesh' requires an occluder@1 material"
                                )
                            }
                            val matDef = materialsObj?.optJSONObject(matId)
                                ?: return ValidationResult.fail(
                                    "Occluder node '$nId' references unknown material '$matId'"
                                )
                            val template = matDef.optString("template", "")
                            if (template != "occluder@1") {
                                return ValidationResult.fail(
                                    "Occluder node '$nId' requires an 'occluder@1' material, got '$template'"
                                )
                            }
                        }
                    }
                }
                }
                if (nType == "faceMesh" && isModernSchema(schema)) {
                    val matId = n.optString("material", "")
                    if (matId.isEmpty()) {
                        return ValidationResult.fail("faceMesh node '$nId' requires a 'material' binding")
                    }
                    val matDef = materialsObj?.optJSONObject(matId)
                        ?: return ValidationResult.fail("faceMesh node '$nId' references unknown material '$matId'")
                    val matTemplate = matDef.optString("template", "")
                    if (matTemplate != "faceTexture@1") {
                        return ValidationResult.fail("faceMesh node '$nId' requires a 'faceTexture@1' material, got '$matTemplate'")
                    }
                    val region = n.optString("region", "")
                    if (region.isNotEmpty() && region !in supportedRegions && region !in declaredAssetIds) {
                        return ValidationResult.fail("faceMesh node '$nId' specifies unsupported region '$region'")
                    }

                    // Phase 4: geometry part toggles and external mesh contract.
                    if (n.has("parts") && n.optJSONObject("parts") == null) {
                        return ValidationResult.fail("faceMesh node '$nId' 'parts' must be an object")
                    }
                    if (n.has("geometry") && n.optJSONObject("geometry") == null) {
                        return ValidationResult.fail("faceMesh node '$nId' 'geometry' must be an object")
                    }
                    val partsObj = n.optJSONObject("parts") ?: n.optJSONObject("geometry")
                    if (partsObj != null) {
                        for (key in partsObj.keys()) {
                            val norm = key.trim().lowercase().replace('-', '_')
                            when (norm) {
                                "face", "eye", "eyecorner", "eye_corner", "mouth" -> Unit
                                "skull", "ear" -> if (partsObj.optBoolean(key, false)) {
                                    return ValidationResult.fail(
                                        "faceMesh node '$nId' enables the '$norm' part, which requires the " +
                                            "extended 468+skull+ears topology. That geometry asset is not bundled " +
                                            "(Phase 4 data prerequisite)."
                                    )
                                }
                                else -> return ValidationResult.fail(
                                    "faceMesh node '$nId' has unknown geometry part '$key' " +
                                        "(allowed: ${CompiledNode.FACE_MESH_PART_KEYS.keys.joinToString(", ")}, skull, ear)"
                                )
                            }
                        }
                    }

                    if (n.has("externalMesh") && n.optJSONObject("externalMesh") == null) {
                        return ValidationResult.fail("faceMesh node '$nId' 'externalMesh' must be an object")
                    }
                    val extObj = n.optJSONObject("externalMesh")
                    if (extObj != null) {
                        val extAssetId = extObj.optString("asset", "")
                        if (extAssetId.isEmpty()) {
                            return ValidationResult.fail(
                                "faceMesh node '$nId' externalMesh requires an 'asset' glTF reference"
                            )
                        }
                        if (extAssetId !in declaredAssetIds) {
                            return ValidationResult.fail(
                                "faceMesh node '$nId' externalMesh references unknown asset '$extAssetId'"
                            )
                        }
                        val extType = declaredAssetTypes[extAssetId] ?: "image"
                        if (!extType.equals("model", ignoreCase = true)) {
                            return ValidationResult.fail(
                                "faceMesh node '$nId' externalMesh asset '$extAssetId' must be a model/glTF asset"
                            )
                        }
                        val scale = extObj.optDouble("scale", 1.0)
                        if (!scale.isFinite() || scale <= 0.0) {
                            return ValidationResult.fail(
                                "faceMesh node '$nId' externalMesh scale must be finite and > 0"
                            )
                        }
                        val uvSet = extObj.optInt("uvSet", 0)
                        if (uvSet !in 0..3) {
                            return ValidationResult.fail(
                                "faceMesh node '$nId' externalMesh uvSet must be in 0..3 (Texcoord0-3)"
                            )
                        }
                        val exprMul = extObj.optDouble("expressionMultiplier", 1.0)
                        if (!exprMul.isFinite() || exprMul < 0.0) {
                            return ValidationResult.fail(
                                "faceMesh node '$nId' externalMesh expressionMultiplier must be finite and >= 0"
                            )
                        }
                    }
                }
                // Phase 5: morph-weight bindings. The glb target/joint counts are budget-checked by
                // the loader at runtime; the manifest binding list is validated here.
                if (n.has("morphWeights")) {
                    if (nType != "model") {
                        return ValidationResult.fail(
                            "Node '$nId' declares morphWeights but is not a model node"
                        )
                    }
                    val morphArr = n.optJSONArray("morphWeights")
                        ?: return ValidationResult.fail("Node '$nId' 'morphWeights' must be an array")
                    if (morphArr.length() > CompiledNode.MAX_MORPH_BINDINGS) {
                        return ValidationResult.fail(
                            "Node '$nId' has ${morphArr.length()} morphWeights; budget is " +
                                CompiledNode.MAX_MORPH_BINDINGS
                        )
                    }
                    for (mIdx in 0 until morphArr.length()) {
                        val mObj = morphArr.optJSONObject(mIdx)
                            ?: return ValidationResult.fail(
                                "Node '$nId' morphWeights[$mIdx] must be an object"
                            )
                        val target = mObj.optInt("target", -1)
                        if (target !in 0 until CompiledNode.MAX_MORPH_BINDINGS) {
                            return ValidationResult.fail(
                                "Node '$nId' morphWeights[$mIdx] target must be in 0..${CompiledNode.MAX_MORPH_BINDINGS - 1}"
                            )
                        }
                        if (mObj.optString("signal", "").isBlank()) {
                            return ValidationResult.fail(
                                "Node '$nId' morphWeights[$mIdx] requires a 'signal'"
                            )
                        }
                        val scale = mObj.optDouble("scale", 1.0)
                        val offset = mObj.optDouble("offset", 0.0)
                        if (!scale.isFinite() || !offset.isFinite()) {
                            return ValidationResult.fail(
                                "Node '$nId' morphWeights[$mIdx] scale/offset must be finite"
                            )
                        }
                    }
                }
                // Category 10 W2 (P-W2.2): expression-driven joint bindings (model nodes only).
                if (n.has("jointBindings")) {
                    if (nType != "model") {
                        return ValidationResult.fail(
                            "Node '$nId' declares jointBindings but is not a model node"
                        )
                    }
                    val jbArr = n.optJSONArray("jointBindings")
                        ?: return ValidationResult.fail("Node '$nId' 'jointBindings' must be an array")
                    if (jbArr.length() > CompiledNode.MAX_JOINT_BINDINGS) {
                        return ValidationResult.fail(
                            "Node '$nId' has ${jbArr.length()} jointBindings; budget is " +
                                CompiledNode.MAX_JOINT_BINDINGS
                        )
                    }
                    for (jbIdx in 0 until jbArr.length()) {
                        val jb = jbArr.optJSONObject(jbIdx)
                            ?: return ValidationResult.fail("Node '$nId' jointBindings[$jbIdx] must be an object")
                        if (jb.optString("joint", "").isBlank()) {
                            return ValidationResult.fail(
                                "Node '$nId' jointBindings[$jbIdx] requires a 'joint'"
                            )
                        }
                        val prop = jb.optString("property", "rotation").trim().lowercase()
                        if (prop !in CompiledNode.ALLOWED_JOINT_BINDING_PROPERTIES) {
                            return ValidationResult.fail(
                                "Node '$nId' jointBindings[$jbIdx] property '$prop' must be one of " +
                                    CompiledNode.ALLOWED_JOINT_BINDING_PROPERTIES.joinToString(", ")
                            )
                        }
                        if (jb.optString("signal", "").isBlank()) {
                            return ValidationResult.fail(
                                "Node '$nId' jointBindings[$jbIdx] requires a 'signal'"
                            )
                        }
                        val scale = jb.optDouble("scale", 1.0)
                        val offset = jb.optDouble("offset", 0.0)
                        val angleDeg = jb.optDouble("angleDeg", 30.0)
                        if (!scale.isFinite() || !offset.isFinite() || !angleDeg.isFinite()) {
                            return ValidationResult.fail(
                                "Node '$nId' jointBindings[$jbIdx] scale/offset/angleDeg must be finite"
                            )
                        }
                        val axis = jb.optJSONArray("axis")
                        if (axis != null) {
                            if (axis.length() < 3) {
                                return ValidationResult.fail(
                                    "Node '$nId' jointBindings[$jbIdx] axis must have 3 components"
                                )
                            }
                            for (c in 0 until 3) {
                                if (!axis.optDouble(c, 0.0).isFinite()) {
                                    return ValidationResult.fail(
                                        "Node '$nId' jointBindings[$jbIdx] axis must be finite"
                                    )
                                }
                            }
                        }
                    }
                }
                if (nType == "post") {
                    val postValidation = com.example.engine.render.PostRenderer.validatePostNode(n, params)
                    if (!postValidation.isValid) {
                        return postValidation
                    }
                    val nParams = n.optJSONObject("params")
                    val postAssetRef = (n.optString("asset", null)?.takeIf { it.isNotBlank() }
                        ?: n.optString("lut", null)?.takeIf { it.isNotBlank() }
                        ?: n.optString("map", null)?.takeIf { it.isNotBlank() }
                        ?: nParams?.optString("lut", null)?.takeIf { it.isNotBlank() }
                        ?: nParams?.optString("asset", null)?.takeIf { it.isNotBlank() }
                        ?: nParams?.optString("map", null)?.takeIf { it.isNotBlank() })
                    if (postAssetRef != null && postAssetRef !in declaredAssetIds) {
                        return ValidationResult.fail("Post node '$nId' references unknown asset '$postAssetRef'")
                    }
                }
            }
        }

        // Validate custom passes (if present)
        val passesArr = manifestJson.optJSONArray("passes")
        if (passesArr != null) {
            for (i in 0 until passesArr.length()) {
                val pObj = passesArr.optJSONObject(i) ?: continue
                val pId = pObj.optString("id", "pass_$i")
                val pParams = pObj.optJSONObject("params")
                val passAssetRef = (pObj.optString("asset", null)?.takeIf { it.isNotBlank() }
                    ?: pObj.optString("lut", null)?.takeIf { it.isNotBlank() }
                    ?: pObj.optString("map", null)?.takeIf { it.isNotBlank() }
                    ?: pParams?.optString("lut", null)?.takeIf { it.isNotBlank() }
                    ?: pParams?.optString("asset", null)?.takeIf { it.isNotBlank() }
                    ?: pParams?.optString("map", null)?.takeIf { it.isNotBlank() })
                if (passAssetRef != null && declaredAssetIds.isNotEmpty() && passAssetRef !in declaredAssetIds) {
                    return ValidationResult.fail("Pass '$pId' references unknown asset '$passAssetRef'")
                }
            }

            // R6: reject ambiguous producers and cycle/out-of-order `$rt:` dependencies.
            val producers = HashMap<String, Int>()
            for (i in 0 until passesArr.length()) {
                val pObj = passesArr.optJSONObject(i) ?: continue
                val write = pObj.optString("writes", "").trim()
                if (write.startsWith("\$rt:")) {
                    val name = write.removePrefix("\$rt:").trim()
                    if (name.isEmpty()) continue
                    val existing = producers[name]
                    if (existing != null && existing != i) {
                        return ValidationResult.fail(
                            "Pass '${pObj.optString("id", "pass_$i")}' writes '$write' which is " +
                                "already written by pass index $existing"
                        )
                    }
                    producers[name] = i
                }
            }
            for (i in 0 until passesArr.length()) {
                val pObj = passesArr.optJSONObject(i) ?: continue
                val reads = pObj.optJSONArray("reads") ?: continue
                for (j in 0 until reads.length()) {
                    val ref = reads.opt(j) as? String ?: continue
                    if (!ref.trim().startsWith("\$rt:")) continue
                    val name = ref.trim().removePrefix("\$rt:").trim()
                    val producer = producers[name] ?: continue
                    if (producer > i) {
                        return ValidationResult.fail(
                            "Pass '${pObj.optString("id", "pass_$i")}' reads '$ref' before pass " +
                                "index $producer writes it (cycle or out-of-order pass graph)"
                        )
                    }
                }
            }
        }

        // P4.3: WARN-first pass-usage diagnostics. Never a rejection in this release.
        warnings.addAll(PassUsageAnalysis.analyze(manifestJson))

        // Validate behaviors
        val behaviors = manifestJson.optJSONArray("behaviors")
        if (behaviors != null) {
            budgets.maxBehaviors?.let { declared ->
                if (behaviors.length() > declared) {
                    return ValidationResult.fail(
                        "budget.maxBehaviors: manifest declares ${behaviors.length()} behaviors " +
                            "(limit $declared)"
                    )
                }
            }
            if (behaviors.length() > MAX_BEHAVIORS) {
                return ValidationResult.fail("Behavior count (${behaviors.length()}) exceeds global cap of $MAX_BEHAVIORS")
            }
            for (i in 0 until behaviors.length()) {
                val b = behaviors.getJSONObject(i)
                val bType = b.optString("type", "")
                if (bType.isNotEmpty() && !BehaviorRegistry.isBehaviorSupported(bType)) {
                    return ValidationResult.fail("Behavior '${b.optString("id")}' has unsupported type '$bType'")
                }
                // Category 10 W2 (P-W2.4): clip blend weight, optional and finite (0..1).
                if (bType == "clip" && b.has("weight")) {
                    val w = b.optDouble("weight", Double.NaN)
                    if (!w.isFinite() || w < 0.0 || w > 1.0) {
                        return ValidationResult.fail(
                            "Behavior '${b.optString("id")}' weight must be a finite number in 0..1"
                        )
                    }
                }
            }
        }

        // Validate signals & expressions
        val signals = manifestJson.optJSONObject("signals")
        if (signals != null) {
            if (signals.length() > MAX_SIGNALS) {
                return ValidationResult.fail("Signal count (${signals.length()}) exceeds cap of $MAX_SIGNALS")
            }
            val sigMap = HashMap<String, String>()
            val vm = ExpressionVM()
            for (sKey in signals.keys()) {
                val expr = signals.getString(sKey)
                if (expr.length > MAX_EXPRESSION_LENGTH) {
                    return ValidationResult.fail("Expression for signal '$sKey' exceeds maximum length ($MAX_EXPRESSION_LENGTH chars)")
                }
                sigMap[sKey] = expr
                try {
                    // Test compilation syntax
                    vm.compile(expr) { 0 }
                } catch (e: Exception) {
                    return ValidationResult.fail("Syntax error in signal '$sKey': ${e.message}")
                }
            }
            // Cycle detection
            try {
                vm.getTopologicalOrder(sigMap)
            } catch (e: IllegalStateException) {
                return ValidationResult.fail(e.message ?: "Cycle detected in signals")
            }
        }

        // Advisory only: visibility and face instancing are runtime facts, so this is a derivation
        // from the graph, not a measurement. It can only warn, never reject.
        budgets.maxDrawCalls?.let { declared ->
            val estimate = estimateDrawCalls(manifestJson)
            if (estimate > declared) {
                warnings += "budget.maxDrawCalls: derived estimate is $estimate draw calls " +
                    "(declared limit $declared) — advisory, not a measurement"
            }
        }

        return ValidationResult.success(warnings)
    }

    /**
     * Two assets declaring the same `id`, which a `HashSet` cannot detect and `Compiler` resolves by
     * silently keeping the last one. Duplicate **paths** are legal (one image backing several ids)
     * and are not reported here.
     */
    fun assetIdDuplicateError(manifestJson: JSONObject): String? {
        val assets = manifestJson.optJSONArray("assets") ?: return null
        val seen = HashSet<String>()
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val id = asset.optString("id", "")
            if (id.isEmpty()) continue
            if (!seen.add(id)) {
                var occurrences = 0
                for (j in 0 until assets.length()) {
                    if (assets.optJSONObject(j)?.optString("id", "") == id) occurrences++
                }
                return "budget.assetIdDuplicate: id '$id' declared $occurrences times"
            }
        }
        return null
    }

    /**
     * A conservative per-frame draw-call estimate, used only against a declared `maxDrawCalls`.
     *
     * Stage nodes (sprites, models, face-mesh passes, occluders) draw once per visible face, so they
     * are multiplied by the declared `compatibility.maxFaces`; screen-space post and overlay nodes
     * are per-frame passes and are counted once. It deliberately ignores tier visibility and frustum
     * culling, because neither is knowable at install — which is why the result is advisory.
     */
    private fun estimateDrawCalls(manifestJson: JSONObject): Int {
        val nodes = manifestJson.optJSONArray("nodes") ?: return 0
        val faces = manifestJson.optJSONObject("compatibility")
            ?.optInt("maxFaces", 1)?.coerceAtLeast(1) ?: 1
        var stageNodes = 0
        var screenNodes = 0
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            when (node.optString("type", "")) {
                "post", "overlay" -> screenNodes++
                "group" -> Unit
                else -> stageNodes++
            }
        }
        return stageNodes * faces + screenNodes
    }

    /**
     * Category 10 W4.6: validates `transfer.contour` / `transfer.inner` as an exact-length array
     * of finite `[u, v]` points in 0..1. Returns an error string without the `transfer.` prefix,
     * or null when valid.
     */
    private fun validateTransferContourField(tObj: JSONObject, key: String, expected: Int): String? {
        val raw = tObj.opt(key)
        if (raw == null || raw == JSONObject.NULL) return "$key is required for mapping 'contour'"
        val arr = raw as? JSONArray ?: return "$key must be an array of [u, v] points"
        if (arr.length() != expected) {
            return "$key must contain exactly $expected [u, v] points"
        }
        for (i in 0 until expected) {
            val pt = arr.opt(i) as? JSONArray ?: return "$key[$i] must be a [u, v] pair"
            if (pt.length() != 2) return "$key[$i] must be a [u, v] pair"
            val u = (pt.opt(0) as? Number)?.toDouble()
            val v = (pt.opt(1) as? Number)?.toDouble()
            if (u == null || v == null || !u.isFinite() || !v.isFinite() ||
                u < 0.0 || u > 1.0 || v < 0.0 || v > 1.0) {
                return "$key[$i] coordinates must be finite numbers in 0..1"
            }
        }
        return null
    }

    /**
     * Category 8 R1.1 validation for the optional `renderGraph` block.
     *
     * Fails closed on unknown fields, undeclared layer/target references, and any declared
     * capability the current runtime does not execute (TAA, per-camera post/overlay, Live/Capture/
     * Overlay splits). R1.3 executes perspective and orthographic cameras, layer selection,
     * per-camera targets, near/far and `orthographicSize`.
     */
    private fun validateRenderGraph(
        manifestJson: JSONObject,
        schema: String,
        declaredAssetIds: Set<String>,
        budgets: CompiledBudgets
    ): ValidationResult {
        val hasRenderGraph = manifestJson.has("renderGraph") && !manifestJson.isNull("renderGraph")
        if (hasRenderGraph && manifestJson.opt("renderGraph") !is JSONObject) {
            return ValidationResult.fail("renderGraph must be an object")
        }
        val root = manifestJson.optJSONObject("renderGraph")
        val nodes = manifestJson.optJSONArray("nodes")

        if (root == null) {
            if (isModernSchema(schema) && nodes != null) {
                for (i in 0 until nodes.length()) {
                    val node = nodes.optJSONObject(i) ?: continue
                    val layerRaw = node.opt("layer")
                    if (layerRaw != null && layerRaw !is String) {
                        return ValidationResult.fail("Node '${node.optString("id", "node_$i")}' layer must be a string")
                    }
                    val layer = node.optString("layer", "").trim()
                    if (layer.isNotEmpty() && layer != CompiledRenderResources.DEFAULT_LAYER) {
                        return ValidationResult.fail(
                            "Node '${node.optString("id", "node_$i")}' uses layer '$layer' but the package declares no renderGraph.layers"
                        )
                    }
                }
            }
            // A package with no `renderGraph` still allocates the implicit `$scene` target, so a
            // declared render-target byte ceiling applies here too.
            rtByteBudgetError(null, manifestJson, budgets)?.let { return ValidationResult.fail(it) }
            return ValidationResult.success()
        }

        if (!isModernSchema(schema)) {
            return ValidationResult.fail("renderGraph is only supported by schema xfilter/3 or xfilter/4")
        }

        for (key in root.keys()) {
            if (key !in RenderGraphContract.ROOT_FIELDS) {
                return ValidationResult.fail("Unknown renderGraph field '$key'")
            }
        }

        // ---- Layers -------------------------------------------------------------------------
        val declaredLayers = linkedSetOf(CompiledRenderResources.DEFAULT_LAYER)
        var explicitDefaultLayerSeen = false
        if (root.has("layers") && !root.isNull("layers")) {
            val layersArr = root.optJSONArray("layers")
                ?: return ValidationResult.fail("renderGraph.layers must be an array of strings")
            if (layersArr.length() > RenderGraphContract.MAX_LAYERS) {
                return ValidationResult.fail(
                    "renderGraph.layers count (${layersArr.length()}) exceeds cap of ${RenderGraphContract.MAX_LAYERS}"
                )
            }
            for (i in 0 until layersArr.length()) {
                val raw = layersArr.opt(i)
                if (raw !is String) {
                    return ValidationResult.fail("renderGraph.layers[$i] must be a string")
                }
                val name = raw.trim()
                if (name.isEmpty()) {
                    return ValidationResult.fail("renderGraph.layers[$i] must not be empty")
                }
                if (name == CompiledRenderResources.DEFAULT_LAYER) {
                    if (explicitDefaultLayerSeen) {
                        return ValidationResult.fail("renderGraph.layers[$i] duplicates layer '$name'")
                    }
                    explicitDefaultLayerSeen = true
                    continue
                }
                if (!declaredLayers.add(name)) {
                    return ValidationResult.fail("renderGraph.layers[$i] duplicates layer '$name'")
                }
            }
        }

        // ---- Render targets -----------------------------------------------------------------
        var taaSceneRequested = false
        var sceneDepthTextureRequested = false
        val targetIds = linkedSetOf(CompiledRenderResources.SCENE_TARGET)
        val targetFormats = HashMap<String, String>()
        targetFormats[CompiledRenderResources.SCENE_TARGET] = "rgba8"
        var explicitSceneTargetSeen = false
        if (root.has("renderTargets") && !root.isNull("renderTargets")) {
            val rtArr = root.optJSONArray("renderTargets")
                ?: return ValidationResult.fail("renderGraph.renderTargets must be an array of objects")
            budgets.maxTargets?.let { declared ->
                if (rtArr.length() > declared) {
                    return ValidationResult.fail(
                        "budget.maxTargets: manifest declares ${rtArr.length()} render targets " +
                            "(limit $declared)"
                    )
                }
            }
            if (rtArr.length() > RenderGraphContract.MAX_RENDER_TARGETS) {
                return ValidationResult.fail(
                    "renderGraph.renderTargets count (${rtArr.length()}) exceeds cap of ${RenderGraphContract.MAX_RENDER_TARGETS}"
                )
            }
            for (i in 0 until rtArr.length()) {
                val rt = rtArr.optJSONObject(i)
                    ?: return ValidationResult.fail("renderGraph.renderTargets[$i] must be an object")
                val prefix = "renderGraph.renderTargets[$i]"
                for (key in rt.keys()) {
                    if (key !in RenderGraphContract.RENDER_TARGET_FIELDS) {
                        return ValidationResult.fail("$prefix has unknown field '$key'")
                    }
                }
                val id = rt.optString("id", "").trim()
                if (id.isEmpty()) return ValidationResult.fail("$prefix.id is required")
                if (id == CompiledRenderResources.SCENE_TARGET) {
                    if (explicitSceneTargetSeen) {
                        return ValidationResult.fail("$prefix.id duplicates render target '$id'")
                    }
                    explicitSceneTargetSeen = true
                } else if (!targetIds.add(id)) {
                    return ValidationResult.fail("$prefix.id duplicates render target '$id'")
                }
                if (!targetFormats.containsKey(id)) targetFormats[id] = "rgba8"

                if (rt.has("resolutionScale") && !rt.isNull("resolutionScale")) {
                    val raw = rt.opt("resolutionScale") as? Number
                        ?: return ValidationResult.fail("$prefix.resolutionScale must be a number")
                    val scale = raw.toDouble()
                    if (!scale.isFinite() || scale < RenderGraphContract.MIN_RESOLUTION_SCALE ||
                        scale > RenderGraphContract.MAX_RESOLUTION_SCALE
                    ) {
                        return ValidationResult.fail(
                            "$prefix.resolutionScale must be in " +
                                "[${RenderGraphContract.MIN_RESOLUTION_SCALE}, ${RenderGraphContract.MAX_RESOLUTION_SCALE}]"
                        )
                    }
                }
                if (rt.has("format") && !rt.isNull("format")) {
                    val format = rt.optString("format", "").trim()
                    when {
                        isEnumToken(format, "rgba8", "r8") -> {
                            targetFormats[id] = RenderGraphContract.normalizeEnumToken(format)
                        }
                        isEnumToken(format, "rgba16f") -> {
                            if (id == CompiledRenderResources.SCENE_TARGET) {
                                return ValidationResult.fail(
                                    "$prefix.format 'rgba16f' is only supported on named render " +
                                        "targets in R6; the scene target stays rgba8"
                                )
                            }
                            targetFormats[id] = "rgba16f"
                        }
                        isEnumToken(format, "rg16f") -> return ValidationResult.fail(
                            "$prefix.format 'rg16f' is not available for post chains in R6; " +
                                "use 'rgba16f'"
                        )
                        else -> return ValidationResult.fail(
                            "$prefix.format has unsupported value '$format' (allowed: rgba8, r8)"
                        )
                    }
                }
                if (rt.has("depthBuffer") && !rt.isNull("depthBuffer")) {
                    val mode = rt.optString("depthBuffer", "").trim()
                    if (!isEnumToken(mode, "auto", "forceOn", "forceOff")) {
                        return ValidationResult.fail(
                            "$prefix.depthBuffer has unsupported value '$mode' (allowed: auto, forceOn, forceOff)"
                        )
                    }
                }
                if (rt.has("clearColor") && !rt.isNull("clearColor")) {
                    val mode = rt.optString("clearColor", "").trim()
                    if (!isEnumToken(mode, "none", "background", "color", "texture")) {
                        return ValidationResult.fail(
                            "$prefix.clearColor has unsupported value '$mode' (allowed: none, background, color, texture)"
                        )
                    }
                }
                colorValueError(rt, "clearColorValue", "$prefix.clearColorValue")?.let {
                    return ValidationResult.fail(it)
                }
                assetReferenceError(rt, "clearColorTexture", "$prefix.clearColorTexture", declaredAssetIds)?.let {
                    return ValidationResult.fail(it)
                }
                assetReferenceError(rt, "maskTexture", "$prefix.maskTexture", declaredAssetIds)?.let {
                    return ValidationResult.fail(it)
                }
                if (rt.has("antialiasing") && !rt.isNull("antialiasing")) {
                    val aa = rt.optString("antialiasing", "").trim()
                    when {
                        isEnumToken(aa, "disabled") -> Unit
                        isEnumToken(aa, "msaa") -> {
                            if (id != CompiledRenderResources.SCENE_TARGET) {
                                return ValidationResult.fail(
                                    "$prefix.antialiasing MSAA is only supported on the " +
                                        "'${CompiledRenderResources.SCENE_TARGET}' target in R3"
                                )
                            }
                            if (targetFormats[id] == "r8") {
                                return ValidationResult.fail(
                                    "$prefix.antialiasing MSAA requires an rgba8 colour target"
                                )
                            }
                            val passesArr = manifestJson.optJSONArray("passes")
                            if (passesArr != null && passesArr.length() > 0) {
                                return ValidationResult.fail(
                                    "$prefix.antialiasing MSAA is only supported with the canonical " +
                                        "pass graph; custom 'passes' are not supported in R3"
                                )
                            }
                        }
                        isEnumToken(aa, "taa") -> {
                            if (id != CompiledRenderResources.SCENE_TARGET) {
                                return ValidationResult.fail(
                                    "$prefix.antialiasing TAA is only supported on the " +
                                        "'${CompiledRenderResources.SCENE_TARGET}' target in R5"
                                )
                            }
                            if (targetFormats[id] == "r8") {
                                return ValidationResult.fail(
                                    "$prefix.antialiasing TAA requires an rgba8 colour target"
                                )
                            }
                            val passesArr = manifestJson.optJSONArray("passes")
                            if (passesArr != null && passesArr.length() > 0) {
                                return ValidationResult.fail(
                                    "$prefix.antialiasing TAA is only supported with the canonical " +
                                        "pass graph; custom 'passes' are not supported in R5"
                                )
                            }
                            if (!rt.optBoolean("depthTexture", false)) {
                                return ValidationResult.fail(
                                    "$prefix.antialiasing TAA requires depthTexture: true on the " +
                                        "'${CompiledRenderResources.SCENE_TARGET}' target"
                                )
                            }
                            val depthBuffer = rt.optString("depthBuffer", "").trim()
                            if (isEnumToken(depthBuffer, "forceOff")) {
                                return ValidationResult.fail(
                                    "$prefix.antialiasing TAA requires a depth buffer"
                                )
                            }
                            taaSceneRequested = true
                        }
                        else -> return ValidationResult.fail(
                            "$prefix.antialiasing has unsupported value '$aa' " +
                                "(allowed: disabled, msaa, taa)"
                        )
                    }
                }
                if (rt.has("msaaSamples") && !rt.isNull("msaaSamples")) {
                    val samples = (rt.opt("msaaSamples") as? Number)?.toInt()
                        ?: return ValidationResult.fail("$prefix.msaaSamples must be 2 or 4")
                    if (samples != 2 && samples != 4) {
                        return ValidationResult.fail("$prefix.msaaSamples must be 2 or 4")
                    }
                }
                if (rt.has("antialiasingQuality") && !rt.isNull("antialiasingQuality")) {
                    val quality = rt.optString("antialiasingQuality", "").trim()
                    if (!isEnumToken(quality, "low", "medium", "ultra")) {
                        return ValidationResult.fail(
                            "$prefix.antialiasingQuality has unsupported value '$quality' (allowed: low, medium, ultra)"
                        )
                    }
                }
                if (rt.has("msaaStrategy") && !rt.isNull("msaaStrategy")) {
                    val strategy = rt.optString("msaaStrategy", "").trim()
                    if (!isEnumToken(strategy, "always", "whenRequired")) {
                        return ValidationResult.fail(
                            "$prefix.msaaStrategy has unsupported value '$strategy' (allowed: always, whenRequired)"
                        )
                    }
                }
                if (rt.optBoolean("depthTexture", false)) {
                    if (id != CompiledRenderResources.SCENE_TARGET) {
                        return ValidationResult.fail(
                            "$prefix.depthTexture is only supported on the " +
                                "'${CompiledRenderResources.SCENE_TARGET}' target in R4"
                        )
                    }
                    sceneDepthTextureRequested = true
                    if (isEnumToken(rt.optString("antialiasing", ""), "msaa")) {
                        return ValidationResult.fail(
                            "$prefix.depthTexture cannot be combined with MSAA in R4"
                        )
                    }
                }
                if (rt.optBoolean("stencil", false)) {
                    if (id != CompiledRenderResources.SCENE_TARGET) {
                        return ValidationResult.fail(
                            "$prefix.stencil is only supported on the " +
                                "'${CompiledRenderResources.SCENE_TARGET}' target in R4"
                        )
                    }
                }
                if (rt.optBoolean("generateMipmaps", false)) {
                    return ValidationResult.fail("$prefix.generateMipmaps is not available in this runtime")
                }

                // The declared-target term is computed by `RtMemoryBudget` after the cameras and
                // passes are validated, because the MSAA, TAA, OIT, post and mask terms depend on
                // them. (R6 estimated declared targets only, which under-counted MSAA and every
                // internal buffer; see `category8_r6_hardening.md`.)
            }
        }

        if (taaSceneRequested && !root.has("cameras")) {
            return ValidationResult.fail(
                "renderGraph.renderTargets TAA requires an explicit " +
                    "'${CompiledRenderResources.SCENE_TARGET}' scene camera"
            )
        }

        // ---- Cameras ------------------------------------------------------------------------
        if (root.has("cameras") && !root.isNull("cameras")) {
            val camArr = root.optJSONArray("cameras")
                ?: return ValidationResult.fail("renderGraph.cameras must be an array of objects")
            if (camArr.length() > RenderGraphContract.MAX_CAMERAS) {
                return ValidationResult.fail(
                    "renderGraph.cameras count (${camArr.length()}) exceeds the R1.2b limit of " +
                        "${RenderGraphContract.MAX_CAMERAS}"
                )
            }
            var sceneCameraCount = 0
            val cameraIds = HashSet<String>()
            for (i in 0 until camArr.length()) {
                val cam = camArr.optJSONObject(i)
                    ?: return ValidationResult.fail("renderGraph.cameras[$i] must be an object")
                val prefix = "renderGraph.cameras[$i]"
                for (key in cam.keys()) {
                    if (key !in RenderGraphContract.CAMERA_FIELDS) {
                        return ValidationResult.fail("$prefix has unknown field '$key'")
                    }
                }
                val id = cam.optString("id", "").trim()
                if (id.isEmpty()) return ValidationResult.fail("$prefix.id is required")
                if (!cameraIds.add(id)) return ValidationResult.fail("$prefix.id duplicates camera '$id'")

                var isOrthographic = false
                if (cam.has("type") && !cam.isNull("type")) {
                    val type = cam.optString("type", "").trim()
                    when {
                        isEnumToken(type, "perspective") -> Unit
                        isEnumToken(type, "orthographic") -> isOrthographic = true
                        else -> return ValidationResult.fail(
                            "$prefix.type has unsupported value '$type' " +
                                "(allowed: perspective, orthographic)"
                        )
                    }
                }
                if (cam.has("layers") && !cam.isNull("layers")) {
                    val layersArr = cam.optJSONArray("layers")
                        ?: return ValidationResult.fail("$prefix.layers must be an array of strings")
                    for (j in 0 until layersArr.length()) {
                        val raw = layersArr.opt(j)
                        if (raw !is String) {
                            return ValidationResult.fail("$prefix.layers[$j] must be a string")
                        }
                        val name = raw.trim()
                        if (name.isEmpty()) {
                            return ValidationResult.fail("$prefix.layers[$j] must not be empty")
                        }
                        if (name !in declaredLayers) {
                            return ValidationResult.fail(
                                "$prefix.layers[$j] references undeclared layer '$name'"
                            )
                        }
                    }
                }
                val target = cam.optString("target", CompiledRenderResources.SCENE_TARGET).trim()
                    .ifEmpty { CompiledRenderResources.SCENE_TARGET }
                val targetKey = if (target == CompiledRenderResources.SCENE_TARGET) {
                    CompiledRenderResources.SCENE_TARGET
                } else {
                    target.removePrefix("\$rt:")
                }
                if (targetKey !in targetIds) {
                    return ValidationResult.fail(
                        "$prefix.target '$target' references an undeclared render target"
                    )
                }
                if (targetFormats[targetKey] == "r8") {
                    return ValidationResult.fail(
                        "$prefix.target '$target' must be an rgba8 colour target, not r8"
                    )
                }
                if (target == CompiledRenderResources.SCENE_TARGET) {
                    sceneCameraCount++
                    if (taaSceneRequested && isOrthographic) {
                        return ValidationResult.fail(
                            "$prefix.type TAA requires a perspective scene camera"
                        )
                    }
                }
                if (cam.optString("depthTarget", "").trim().isNotEmpty()) {
                    return ValidationResult.fail("$prefix.depthTarget is not available in this runtime (R1.2)")
                }

                val nearRaw = if (cam.has("near") && !cam.isNull("near")) cam.opt("near") else null
                val farRaw = if (cam.has("far") && !cam.isNull("far")) cam.opt("far") else null
                val near = when (nearRaw) {
                    null -> 0.1
                    is Number -> nearRaw.toDouble()
                    else -> return ValidationResult.fail("$prefix.near must be a number")
                }
                val far = when (farRaw) {
                    null -> 10.0
                    is Number -> farRaw.toDouble()
                    else -> return ValidationResult.fail("$prefix.far must be a number")
                }
                if (!near.isFinite() || near <= 0.0) {
                    return ValidationResult.fail("$prefix.near must be finite and > 0")
                }
                if (!far.isFinite() || far <= near) {
                    return ValidationResult.fail("$prefix.far must be finite and > near")
                }
                if (cam.has("orthographicSize") && !cam.isNull("orthographicSize")) {
                    val raw = cam.opt("orthographicSize") as? Number
                        ?: return ValidationResult.fail("$prefix.orthographicSize must be a number")
                    val size = raw.toDouble()
                    if (!size.isFinite() || size <= 0.0) {
                        return ValidationResult.fail(
                            "$prefix.orthographicSize must be finite and > 0"
                        )
                    }
                    if (!isOrthographic) {
                        return ValidationResult.fail(
                            "$prefix.orthographicSize is only supported for orthographic cameras"
                        )
                    }
                }

                if (cam.has("depthMode") && !cam.isNull("depthMode")) {
                    val mode = cam.optString("depthMode", "").trim()
                    when {
                        isEnumToken(mode, "regular") -> Unit
                        isEnumToken(mode, "log", "logarithmic") -> {
                            // R4c: log depth is shader-wide, so it is scoped to the scene camera and
                            // the canonical 9-stage graph. Custom pass graphs and named RT cameras
                            // would mix depth encodings.
                            if (target != CompiledRenderResources.SCENE_TARGET) {
                                return ValidationResult.fail(
                                    "$prefix.depthMode '$mode' is only supported on the " +
                                        "'${CompiledRenderResources.SCENE_TARGET}' target"
                                )
                            }
                            if ((manifestJson.optJSONArray("passes")?.length() ?: 0) > 0) {
                                return ValidationResult.fail(
                                    "$prefix.depthMode '$mode' is only supported with the canonical " +
                                        "pass graph; custom 'passes' are not supported in R4c"
                                )
                            }
                            if (isOrthographic) {
                                return ValidationResult.fail(
                                    "$prefix.depthMode '$mode' is not supported for orthographic cameras"
                                )
                            }
                        }
                        else -> return ValidationResult.fail(
                            "$prefix.depthMode has unsupported value '$mode' (allowed: regular, log)"
                        )
                    }
                }
                if (cam.has("clearColor") && !cam.isNull("clearColor")) {
                    val mode = cam.optString("clearColor", "").trim()
                    if (target == CompiledRenderResources.SCENE_TARGET) {
                        if (!isEnumToken(mode, "background")) {
                            return ValidationResult.fail(
                                "$prefix.clearColor '$mode' is not available for the scene camera (R2); " +
                                    "use 'background'"
                            )
                        }
                    } else if (!isEnumToken(mode, "none", "color")) {
                        return ValidationResult.fail(
                            "$prefix.clearColor '$mode' is not available for a non-scene camera; " +
                                "use 'none' or 'color'"
                        )
                    }
                }
                colorValueError(cam, "clearColorValue", "$prefix.clearColorValue")?.let {
                    return ValidationResult.fail(it)
                }
                if (cam.optString("clearColorTexture", "").trim().isNotEmpty()) {
                    return ValidationResult.fail("$prefix.clearColorTexture is not available in this runtime (R2)")
                }
                if (cam.has("clearDepth") && !cam.optBoolean("clearDepth", true)) {
                    return ValidationResult.fail("$prefix.clearDepth=false is not available in this runtime (R2)")
                }
                if (cam.has("deviceProperty") && !cam.isNull("deviceProperty")) {
                    val property = cam.optString("deviceProperty", "").trim()
                    if (!isEnumToken(property, "none")) {
                        return ValidationResult.fail(
                            "$prefix.deviceProperty '$property' is not available in this runtime (R1.2)"
                        )
                    }
                }
                if (cam.optString("maskTexture", "").trim().isNotEmpty()) {
                    return ValidationResult.fail("$prefix.maskTexture is not available in this runtime (R1.2)")
                }
                if (cam.has("mipmapLevel") && cam.optInt("mipmapLevel", 0) != 0) {
                    return ValidationResult.fail("$prefix.mipmapLevel is not available in this runtime")
                }
                if (cam.has("oitLayers") && !cam.isNull("oitLayers")) {
                    val oit = cam.optJSONArray("oitLayers")
                        ?: return ValidationResult.fail("$prefix.oitLayers must be an array of strings")
                    // The camera's own selection: an absent `layers` defaults to `default`, while an
                    // explicit empty array selects nothing.
                    val cameraLayerSelection = LinkedHashSet<String>()
                    val camLayersArr = cam.optJSONArray("layers")
                    if (camLayersArr == null) {
                        cameraLayerSelection.add(CompiledRenderResources.DEFAULT_LAYER)
                    } else {
                        for (j in 0 until camLayersArr.length()) {
                            val sel = (camLayersArr.opt(j) as? String)?.trim()
                            if (!sel.isNullOrEmpty()) cameraLayerSelection.add(sel)
                        }
                    }
                    // R7: four-layer depth-peel OIT. The peel is a scene-camera, canonical-graph
                    // feature: it reads the sampleable scene depth as its first layer and compares
                    // gl_FragCoord.z, so it needs depthTexture and cannot share a pass with the
                    // log-depth variants (those write gl_FragDepth).
                    if (oit.length() > OitPolicy.MAX_LAYERS) {
                        return ValidationResult.fail(
                            "$prefix.oitLayers declares ${oit.length()} layers, above the " +
                                "${OitPolicy.MAX_LAYERS}-layer cap"
                        )
                    }
                    val oitNames = LinkedHashSet<String>()
                    for (j in 0 until oit.length()) {
                        val name = (oit.opt(j) as? String)?.trim()
                        if (name.isNullOrEmpty()) {
                            return ValidationResult.fail(
                                "$prefix.oitLayers[$j] must be a non-empty layer name"
                            )
                        }
                        if (!oitNames.add(name)) {
                            return ValidationResult.fail(
                                "$prefix.oitLayers[$j] duplicates layer '$name'"
                            )
                        }
                        if (name !in declaredLayers) {
                            return ValidationResult.fail(
                                "$prefix.oitLayers[$j] references undeclared layer '$name'"
                            )
                        }
                        if (name !in cameraLayerSelection) {
                            return ValidationResult.fail(
                                "$prefix.oitLayers[$j] selects layer '$name' which the camera " +
                                    "does not render"
                            )
                        }
                    }
                    if (oitNames.isNotEmpty()) {
                        if (target != CompiledRenderResources.SCENE_TARGET) {
                            return ValidationResult.fail(
                                "$prefix.oitLayers is only supported on the " +
                                    "'${CompiledRenderResources.SCENE_TARGET}' target"
                            )
                        }
                        if ((manifestJson.optJSONArray("passes")?.length() ?: 0) > 0) {
                            return ValidationResult.fail(
                                "$prefix.oitLayers is only supported with the canonical pass " +
                                    "graph; custom 'passes' are not supported in R7"
                            )
                        }
                        if (!sceneDepthTextureRequested) {
                            return ValidationResult.fail(
                                "$prefix.oitLayers requires depthTexture: true on the " +
                                    "'${CompiledRenderResources.SCENE_TARGET}' target"
                            )
                        }
                        if (isEnumToken(cam.optString("depthMode", ""), "log", "logarithmic")) {
                            return ValidationResult.fail(
                                "$prefix.oitLayers cannot be combined with depthMode 'log'"
                            )
                        }
                    }
                }
                if (cam.optBoolean("rayTracing", false)) {
                    return ValidationResult.fail("$prefix.rayTracing is out of scope")
                }
            }
            if (camArr.length() > 0 && sceneCameraCount != 1) {
                return ValidationResult.fail(
                    "renderGraph.cameras must contain exactly one camera targeting " +
                        "'${CompiledRenderResources.SCENE_TARGET}' (found $sceneCameraCount)"
                )
            }

        }

        // ---- Overlay node layer selection ---------------------------------------------------
        // R1.3d: an overlay node is rendered by every camera that selects its layer — the scene
        // camera through the canonical OVERLAY_NODES stage (routed to the display-only overlay
        // target when the composition surface supplies one), and a named-RT camera last in its own
        // chain, into that camera's target. It fails closed only when no camera selects its layer,
        // because the node would otherwise be dropped without any signal.
        val cameraSelectedLayers = LinkedHashSet<String>()
        if (root.has("cameras") && !root.isNull("cameras")) {
            val overlayCamArr = root.optJSONArray("cameras")
            if (overlayCamArr != null) {
                for (i in 0 until overlayCamArr.length()) {
                    val cam = overlayCamArr.optJSONObject(i) ?: continue
                    val layersArr = cam.optJSONArray("layers")
                    if (layersArr == null) {
                        cameraSelectedLayers.add(CompiledRenderResources.DEFAULT_LAYER)
                    } else {
                        for (j in 0 until layersArr.length()) {
                            val name = (layersArr.opt(j) as? String)?.trim()
                            if (!name.isNullOrEmpty()) cameraSelectedLayers.add(name)
                        }
                    }
                }
            }
        } else {
            // The implicit scene camera selects `default`.
            cameraSelectedLayers.add(CompiledRenderResources.DEFAULT_LAYER)
        }
        if (nodes != null) {
            for (i in 0 until nodes.length()) {
                val node = nodes.optJSONObject(i) ?: continue
                if (!node.optString("type", "").trim().equals("overlay", ignoreCase = true)) continue
                val nodeLayer = node.optString("layer", CompiledRenderResources.DEFAULT_LAYER)
                    .trim().ifEmpty { CompiledRenderResources.DEFAULT_LAYER }
                if (nodeLayer !in cameraSelectedLayers) {
                    return ValidationResult.fail(
                        "Node '${node.optString("id", "node_$i")}' overlay layer '$nodeLayer' " +
                            "is not selected by any camera"
                    )
                }
            }
        }

        // ---- Scene output roles -------------------------------------------------------------
        if (root.has("scene") && !root.isNull("scene")) {
            val scene = root.optJSONObject("scene")
                ?: return ValidationResult.fail("renderGraph.scene must be an object")
            for (key in scene.keys()) {
                if (key !in RenderGraphContract.SCENE_FIELDS) {
                    return ValidationResult.fail("renderGraph.scene has unknown field '$key'")
                }
            }
            for (key in RenderGraphContract.SCENE_FIELDS) {
                val ref = scene.optString(key, "").trim()
                if (ref.isNotEmpty() && ref != CompiledRenderResources.SCENE_TARGET) {
                    return ValidationResult.fail(
                        "renderGraph.scene.$key '$ref' is not available in this runtime (R2); use " +
                            "'${CompiledRenderResources.SCENE_TARGET}'"
                    )
                }
            }
        }

        // ---- Node layer references ----------------------------------------------------------
        if (nodes != null) {
            for (i in 0 until nodes.length()) {
                val node = nodes.optJSONObject(i) ?: continue
                val layerRaw = node.opt("layer")
                if (layerRaw != null && layerRaw !is String) {
                    return ValidationResult.fail("Node '${node.optString("id", "node_$i")}' layer must be a string")
                }
                val layer = node.optString("layer", "").trim()
                if (layer.isNotEmpty() && layer !in declaredLayers) {
                    return ValidationResult.fail(
                        "Node '${node.optString("id", "node_$i")}' references undeclared layer '$layer'"
                    )
                }
            }
        }

        // The render-target model is evaluated once and used for both judgements: the author's own
        // declared ceiling (their promise) and the established 128 MB engine cap.
        rtByteBudgetError(root, manifestJson, budgets)?.let { return ValidationResult.fail(it) }

        return ValidationResult.success()
    }

    /**
     * Evaluates the render-target model **once** and checks it against the author's declared ceiling
     * and the established engine cap.
     *
     * Shared by both render-graph paths because the implicit model — one `$scene` target, no
     * declared targets — allocates without any `renderGraph` block, so a manifest that declares
     * `maxRenderTargetBytes` is making a promise there too.
     */
    private fun rtByteBudgetError(
        root: JSONObject?,
        manifestJson: JSONObject,
        budgets: CompiledBudgets
    ): String? {
        val breakdown = buildRtBudgetModel(root ?: JSONObject(), manifestJson).estimateAt()
        budgets.maxRenderTargetBytes?.let { declared ->
            if (breakdown.totalBytes > declared) {
                return "budget.maxRenderTargetBytes: estimated ${breakdown.totalBytes} bytes at " +
                    "${RtMemoryBudget.REFERENCE_WIDTH}x${RtMemoryBudget.REFERENCE_HEIGHT} " +
                    "(${breakdown.describe()}) exceeds the declared limit $declared"
            }
        }
        if (breakdown.totalBytes > RenderGraphContract.MAX_RT_BYTES_1080P) {
            return "renderGraph estimated render-target memory " +
                "(${breakdown.totalBytes / (1024 * 1024)} MB at " +
                "${RtMemoryBudget.REFERENCE_WIDTH}x${RtMemoryBudget.REFERENCE_HEIGHT}: " +
                "${breakdown.describe()}) exceeds the " +
                "${RenderGraphContract.MAX_RT_BYTES_1080P / (1024 * 1024)} MB budget"
        }
        return null
    }

    /**
     * Builds the [RtMemoryBudget] model from the manifest — the **one** derivation, used by the
     * install-time check at the reference viewport and (via `CompiledEffect.rtBudgetModel`) by the
     * runtime re-estimate at the live viewport.
     *
     * This returns inputs, not a verdict: the install-time caller evaluates it at 1080x1920 and
     * rejects on [RenderGraphContract.MAX_RT_BYTES_1080P]; the runtime caller evaluates the same model
     * at the surface size and reports, never rejects.
     *
     * Every trigger mirrors a traced allocation path — see `RtMemoryBudget` for the sites. The scene
     * post chain exists because the canonical `POST_NODES` stage calls `PostRenderer.renderPass`
     * unconditionally (which calls `resize`), while a per-camera chain exists only when that camera
     * has a layer-selected post node (R1.3b guards it on `postCount > 0`).
     */
    fun buildRtBudgetModel(root: JSONObject, manifestJson: JSONObject): RtMemoryBudget.Model {
        val declared = ArrayList<RtMemoryBudget.DeclaredTarget>()
        var sceneAa = RtMemoryBudget.SceneAa.OFF
        var sceneMsaaSamples = 1
        var sceneDeclared = false

        val rtArr = if (root.has("renderTargets") && !root.isNull("renderTargets")) {
            root.optJSONArray("renderTargets")
        } else {
            null
        }
        if (rtArr != null) {
            for (i in 0 until rtArr.length()) {
                val rt = rtArr.optJSONObject(i) ?: continue
                val id = rt.optString("id", "").trim()
                if (id.isEmpty()) continue
                declared.add(
                    RtMemoryBudget.DeclaredTarget(
                        id = id,
                        bytesPerPixel = formatBytesPerPixel(rt.optString("format", "rgba8")),
                        scale = (rt.opt("resolutionScale") as? Number)?.toFloat() ?: 1.0f,
                        withDepth = !isEnumToken(rt.optString("depthBuffer", "auto"), "forceOff")
                    )
                )
                if (id == CompiledRenderResources.SCENE_TARGET) {
                    sceneDeclared = true
                    val aa = rt.optString("antialiasing", "disabled")
                    val declaredSamples = rt.opt("msaaSamples") as? Number
                    val samples = declaredSamples?.toInt()
                    sceneAa = when {
                        isEnumToken(aa, "taa") -> RtMemoryBudget.SceneAa.TAA
                        isEnumToken(aa, "msaa") -> RtMemoryBudget.SceneAa.MSAA
                        else -> RtMemoryBudget.SceneAa.OFF
                    }
                    sceneMsaaSamples = when {
                        sceneAa == RtMemoryBudget.SceneAa.OFF -> 1
                        // A TAA target's `msaaSamples` is its demotion fallback; without it declared
                        // there are no MSAA attachments to budget.
                        samples == null -> if (sceneAa == RtMemoryBudget.SceneAa.MSAA) {
                            MsaaPolicy.MAX_SAMPLES
                        } else {
                            1
                        }
                        samples in MsaaPolicy.MIN_SAMPLES..MsaaPolicy.MAX_SAMPLES -> samples
                        else -> MsaaPolicy.MAX_SAMPLES
                    }
                }
            }
        }
        if (!sceneDeclared) {
            declared.add(
                RtMemoryBudget.DeclaredTarget(
                    id = CompiledRenderResources.SCENE_TARGET,
                    bytesPerPixel = 4,
                    scale = 1.0f,
                    withDepth = true
                )
            )
        }

        val camArr = if (root.has("cameras") && !root.isNull("cameras")) {
            root.optJSONArray("cameras")
        } else {
            null
        }
        var oitRequested = false
        val sceneLayers = LinkedHashSet<String>()
        val namedCameras = ArrayList<Pair<JSONObject, LinkedHashSet<String>>>()
        if (camArr == null) {
            sceneLayers.add(CompiledRenderResources.DEFAULT_LAYER)
        } else {
            for (i in 0 until camArr.length()) {
                val cam = camArr.optJSONObject(i) ?: continue
                val layers = LinkedHashSet<String>()
                val layersArr = cam.optJSONArray("layers")
                if (layersArr == null) {
                    layers.add(CompiledRenderResources.DEFAULT_LAYER)
                } else {
                    for (j in 0 until layersArr.length()) {
                        val name = (layersArr.opt(j) as? String)?.trim()
                        if (!name.isNullOrEmpty()) layers.add(name)
                    }
                }
                val oitArr = cam.optJSONArray("oitLayers")
                if (oitArr != null && oitArr.length() > 0) oitRequested = true
                val target = cam.optString("target", CompiledRenderResources.SCENE_TARGET)
                    .trim().ifEmpty { CompiledRenderResources.SCENE_TARGET }
                if (target == CompiledRenderResources.SCENE_TARGET) {
                    sceneLayers.addAll(layers)
                } else {
                    namedCameras.add(cam to layers)
                }
            }
            if (sceneLayers.isEmpty()) sceneLayers.add(CompiledRenderResources.DEFAULT_LAYER)
        }

        val passGraph = effectivePassStages(manifestJson, sceneLayers)
        val chains = ArrayList<RtMemoryBudget.PostChain>()
        if (passGraph.runsScenePost) {
            chains.add(
                RtMemoryBudget.PostChain(
                    label = CompiledRenderResources.SCENE_TARGET,
                    scale = 1.0f,
                    // The scene stage uses `renderPass`'s default RGBA8 ping-pong; only the
                    // per-camera call passes the target's format through (RenderGraph).
                    bytesPerPixel = 4,
                    effects = postNodeEffects(manifestJson, sceneLayers)
                )
            )
        }
        for ((cam, layers) in namedCameras) {
            val effects = postNodeEffects(manifestJson, layers)
            if (effects.isEmpty()) continue
            val key = cam.optString("target", "").removePrefix("\$rt:").trim()
            chains.add(
                RtMemoryBudget.PostChain(
                    label = cam.optString("id", "camera"),
                    scale = rtField(rtArr, key) { it.scale } ?: 1.0f,
                    bytesPerPixel = rtField(rtArr, key) { it.bytesPerPixel } ?: 4,
                    effects = effects
                )
            )
        }
        // A custom pass calls `resize(...)`, so each distinct write target is one more cache key
        // (RGBA8: `renderCustomPass` uses the default ping-pong format).
        for (write in passGraph.customWriteTargets) {
            val key = write.removePrefix("\$rt:").trim()
            if (key.isEmpty() || key == CompiledRenderResources.SCENE_TARGET) {
                if (chains.none { it.label == CompiledRenderResources.SCENE_TARGET }) {
                    chains.add(
                        RtMemoryBudget.PostChain(
                            label = CompiledRenderResources.SCENE_TARGET,
                            scale = 1.0f,
                            bytesPerPixel = 4
                        )
                    )
                }
            } else if (chains.none { it.label == key }) {
                chains.add(RtMemoryBudget.PostChain(label = key, scale = 1.0f, bytesPerPixel = 4))
            }
        }

        val maskIds = LinkedHashSet<String>(passGraph.maskIds)
        maskIds.addAll(declaredMaskIds(manifestJson))
        for ((_, layers) in namedCameras) maskIds.addAll(postNodeMaskRegions(manifestJson, layers))
        maskIds.addAll(postNodeMaskRegions(manifestJson, sceneLayers))

        return RtMemoryBudget.Model(
            declared = declared,
            sceneAa = sceneAa,
            sceneMsaaSamples = sceneMsaaSamples,
            oitRequested = oitRequested,
            postChains = chains,
            maskIds = maskIds,
            cameraCopyRequested = manifestRequiresCameraCopy(manifestJson)
        )
    }

    private fun <T> rtField(
        rtArr: JSONArray?,
        key: String,
        select: (RtMemoryBudget.DeclaredTarget) -> T
    ): T? {
        if (rtArr == null) return null
        for (i in 0 until rtArr.length()) {
            val rt = rtArr.optJSONObject(i) ?: continue
            if (rt.optString("id", "").trim() != key) continue
            return select(
                RtMemoryBudget.DeclaredTarget(
                    id = key,
                    bytesPerPixel = formatBytesPerPixel(rt.optString("format", "rgba8")),
                    scale = (rt.opt("resolutionScale") as? Number)?.toFloat() ?: 1.0f,
                    withDepth = !isEnumToken(rt.optString("depthBuffer", "auto"), "forceOff")
                )
            )
        }
        return null
    }

    private fun formatBytesPerPixel(format: String): Int = when (format.trim().lowercase()) {
        "r8" -> 1
        "rgba16f" -> 8
        else -> 4
    }

    private fun normalizePostEffect(raw: String): String =
        raw.trim().lowercase().removePrefix("post.").removeSuffix("@1")

    /** Post effects of the nodes a camera selects, driving its half/quarter temp leases. */
    private fun postNodeEffects(manifestJson: JSONObject, layers: Set<String>): List<String> {
        val nodes = manifestJson.optJSONArray("nodes") ?: return emptyList()
        val effects = ArrayList<String>()
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            if (node.optString("type", "").trim() != "post") continue
            val layer = node.optString("layer", CompiledRenderResources.DEFAULT_LAYER)
                .trim().ifEmpty { CompiledRenderResources.DEFAULT_LAYER }
            if (layer !in layers) continue
            effects.add(normalizePostEffect(node.optString("effect", "")))
        }
        return effects
    }

    /**
     * Mask ids a material or node references. `Compiler` carries a material `params.mask` and a node
     * `region`/`mask` into the effect, and `RenderGraph` evaluates them into `$mask:<id>` targets, so
     * they cost a target even when no pass mentions them.
     */
    private fun declaredMaskIds(manifestJson: JSONObject): List<String> {
        val ids = ArrayList<String>()
        val materials = manifestJson.optJSONObject("materials")
        if (materials != null) {
            for (key in materials.keys()) {
                val mat = materials.optJSONObject(key) ?: continue
                val mask = mat.optJSONObject("params")?.optString("mask", "")?.trim().orEmpty()
                if (mask.isNotEmpty() && !mask.startsWith("$")) ids.add(maskIdOf(mask))
            }
        }
        val nodes = manifestJson.optJSONArray("nodes")
        if (nodes != null) {
            for (i in 0 until nodes.length()) {
                val node = nodes.optJSONObject(i) ?: continue
                val raw = node.optString("region", node.optString("mask", "")).trim()
                if (raw.isNotEmpty() && !raw.startsWith("$")) ids.add(maskIdOf(raw))
            }
        }
        return ids
    }

    /** Mask ids leased by a post node: `faceMeshRegion`, or `skin` for the bilateral family. */
    private fun postNodeMaskRegions(manifestJson: JSONObject, layers: Set<String>): List<String> {
        val nodes = manifestJson.optJSONArray("nodes") ?: return emptyList()
        val ids = ArrayList<String>()
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            if (node.optString("type", "").trim() != "post") continue
            val layer = node.optString("layer", CompiledRenderResources.DEFAULT_LAYER)
                .trim().ifEmpty { CompiledRenderResources.DEFAULT_LAYER }
            if (layer !in layers) continue
            val region = node.optString("faceMeshRegion", "").trim()
            val effect = normalizePostEffect(node.optString("effect", ""))
            when {
                region.isNotEmpty() -> ids.add(maskIdOf(region))
                effect == "bilateral" || effect == "skinsoften" -> ids.add("skin")
            }
        }
        return ids
    }

    /** Stages and `$mask:` refs of the effective pass graph (canonical when `passes` is absent). */
    private data class PassStages(
        val runsScenePost: Boolean,
        val customWriteTargets: List<String>,
        val maskIds: List<String>
    )

    private fun effectivePassStages(manifestJson: JSONObject, sceneLayers: Set<String>): PassStages {
        val passesArr = manifestJson.optJSONArray("passes")
        if (passesArr == null || passesArr.length() == 0) {
            // SS-P4 (SS-13): canonical 9-stage graph allocates PostRenderer ping-pong only when
            // scene post nodes exist, and `$mask:regions` only when camera-pixel nodes exist.
            val hasScenePost = postNodeEffects(manifestJson, sceneLayers).isNotEmpty()
            val hasCameraPixelNodes = manifestHasCameraPixelNodes(manifestJson)
            return PassStages(
                runsScenePost = hasScenePost,
                customWriteTargets = emptyList(),
                maskIds = if (hasCameraPixelNodes) listOf("regions") else emptyList()
            )
        }
        var post = false
        val writes = ArrayList<String>()
        val masks = ArrayList<String>()
        for (i in 0 until passesArr.length()) {
            val obj = passesArr.optJSONObject(i) ?: continue
            val stage = obj.optString("stage", obj.optString("kind", "")).trim().lowercase()
            val template = obj.optString("template", obj.optString("op", "")).trim()
                .removePrefix("pass.").removePrefix("post.").removeSuffix("@1")
            val isPost = stage in POST_STAGE_TOKENS || template in POST_TEMPLATE_TOKENS
            if (isPost) post = true
            val write = obj.optString(
                "writes",
                obj.optString("write", obj.optString("output", ""))
            ).trim()
            val isCustom = stage in CUSTOM_STAGE_TOKENS || (!isPost && stage.isEmpty() && template.isNotEmpty())
            if (isCustom && write.isNotEmpty()) writes.add(write)
            masks.addAll(passMaskRefs(obj))
        }
        return PassStages(post, writes, masks)
    }

    /** SS-P4 (SS-13): true when the manifest declares any `faceMesh`, `eyeColor`, or `recolor` node. */
    private fun manifestHasCameraPixelNodes(manifestJson: JSONObject): Boolean {
        val nodes = manifestJson.optJSONArray("nodes") ?: return false
        for (i in 0 until nodes.length()) {
            val t = nodes.optJSONObject(i)?.optString("type", "")?.trim() ?: continue
            if (t == "faceMesh" || t == "eyeColor" || t == "recolor") return true
        }
        return false
    }

    /**
     * SS-P4 (SS-11/SS-13): static counterpart to `FaceTrackingDependencyAnalyzer.computeRequiresCameraCopy`
     * so `RtMemoryBudget` charges `cameraCopyFbo` iff the manifest actually reads `$camera`.
     */
    private fun manifestRequiresCameraCopy(manifestJson: JSONObject): Boolean {
        val materials = manifestJson.optJSONObject("materials")
        if (materials != null) {
            for (key in materials.keys()) {
                val mat = materials.optJSONObject(key) ?: continue
                if (mat.has("transfer") && !mat.isNull("transfer")) return true
                val template = mat.optString("template", "").trim()
                if (template == "faceTransfer@1") return true
                if (template == "faceTexture@1") {
                    val blend = mat.optString("blend", "alpha").trim().lowercase()
                    if (blend in setOf("multiply", "mul", "softlight", "soft_light", "soft-light", "screen")) {
                        return true
                    }
                }
            }
        }
        val passesArr = manifestJson.optJSONArray("passes")
        if (passesArr != null) {
            for (i in 0 until passesArr.length()) {
                val p = passesArr.optJSONObject(i) ?: continue
                val readsArr = p.optJSONArray("reads")
                if (readsArr != null) {
                    for (j in 0 until readsArr.length()) {
                        if (readsArr.optString(j, "").trim() == "\$camera") return true
                    }
                }
                if (p.optString("input", "").trim() == "\$camera") return true
            }
        }
        return false
    }

    private fun passMaskRefs(passObj: JSONObject): List<String> {
        val refs = ArrayList<String>(2)
        val reads = passObj.optJSONArray("reads")
        if (reads != null) {
            for (j in 0 until reads.length()) {
                val ref = (reads.opt(j) as? String)?.trim() ?: continue
                if (ref.startsWith("\$mask:")) refs.add(maskIdOf(ref))
            }
        } else {
            val single = passObj.optString("read", passObj.optString("input", "")).trim()
            if (single.startsWith("\$mask:")) refs.add(maskIdOf(single))
        }
        val write = passObj.optString(
            "writes",
            passObj.optString("write", passObj.optString("output", ""))
        ).trim()
        if (write.startsWith("\$mask:")) refs.add(maskIdOf(write))
        return refs
    }

    private fun maskIdOf(ref: String): String =
        ref.removePrefix("\$mask:").trim().lowercase().replace('-', '_')

    private fun isEnumToken(raw: String, vararg allowed: String): Boolean {
        val token = RenderGraphContract.normalizeEnumToken(raw)
        return allowed.any { RenderGraphContract.normalizeEnumToken(it) == token }
    }

    private fun colorValueError(obj: JSONObject, key: String, field: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val arr = obj.optJSONArray(key) ?: return "$field must be an array of 4 numbers"
        if (arr.length() != 4) return "$field must be an array of 4 numbers"
        for (i in 0 until 4) {
            val value = (arr.opt(i) as? Number)?.toDouble()
                ?: return "$field[$i] must be a finite number in 0..1"
            if (!value.isFinite() || value < 0.0 || value > 1.0) {
                return "$field[$i] must be a finite number in 0..1"
            }
        }
        return null
    }

    private fun assetReferenceError(
        obj: JSONObject,
        key: String,
        field: String,
        declaredAssetIds: Set<String>
    ): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val id = obj.optString(key, "").trim()
        if (id.isEmpty()) return null
        if (declaredAssetIds.isNotEmpty() && id !in declaredAssetIds) {
            return "$field references unknown asset '$id'"
        }
        return null
    }

    /**
     * True when [anchorName] can be resolved by [AnchorResolver] for a package that declares
     * [declaredAnchorNames] in its `"anchors"` block: either a built-in anchor or a declared
     * custom anchor. Used to fail closed on typos (Phase 0 contract lock).
     */
    private fun isResolvableAnchor(anchorName: String, declaredAnchorNames: Set<String>): Boolean {
        return anchorName in AnchorResolver.BUILT_IN_ANCHOR_NAMES || anchorName in declaredAnchorNames
    }

    /**
     * Phase 2 per-anchor `orientation` validation. Mirrors the forms accepted by
     * `Compiler.parseRotationValue`: number (Z degrees), `[x,y,z]` Euler degrees,
     * `[x,y,z,w]` quaternion, or an `{x,y,z}` object. Returns a named error or `null`.
     */
    private fun orientationValidationError(anchorKey: String, value: Any): String? {
        when (value) {
            is Number -> {
                if (!value.toDouble().isFinite()) {
                    return "Anchor '$anchorKey' orientation must be finite"
                }
            }
            is JSONArray -> {
                if (value.length() != 3 && value.length() != 4) {
                    return "Anchor '$anchorKey' orientation array must have 3 (Euler degrees) or 4 (quaternion) elements"
                }
                var norm = 0.0
                for (i in 0 until value.length()) {
                    val v = value.optDouble(i, Double.NaN)
                    if (!v.isFinite()) {
                        return "Anchor '$anchorKey' orientation element $i must be finite"
                    }
                    norm += v * v
                }
                if (value.length() == 4 && norm < 1e-12) {
                    return "Anchor '$anchorKey' orientation quaternion is degenerate"
                }
            }
            is JSONObject -> {
                if (!value.has("x") && !value.has("y") && !value.has("z")) {
                    return "Anchor '$anchorKey' orientation object must contain x/y/z degrees"
                }
                for (axis in listOf("x", "y", "z")) {
                    val v = value.optDouble(axis, 0.0)
                    if (!v.isFinite()) {
                        return "Anchor '$anchorKey' orientation $axis must be finite"
                    }
                }
            }
            else -> return "Anchor '$anchorKey' orientation has unsupported type ${value::class.simpleName}"
        }
        return null
    }

    fun validateAssetFile(file: File, declaredSha256: String?, declaredBytes: Long?): ValidationResult {
        if (!file.exists()) {
            return ValidationResult.fail("Asset file missing: ${file.name}")
        }

        if (declaredBytes != null && declaredBytes > 0 && file.length() != declaredBytes) {
            return ValidationResult.fail("Byte count mismatch for ${file.name}: expected $declaredBytes, got ${file.length()}")
        }

        if (!declaredSha256.isNullOrEmpty()) {
            val actualHash = sha256(file)
            if (!actualHash.equals(declaredSha256, ignoreCase = true)) {
                return ValidationResult.fail("SHA-256 hash mismatch for ${file.name}: expected $declaredSha256, got $actualHash")
            }
        }

        // Validate file signature and binary structures
        val ext = file.extension.lowercase()
        return when (ext) {
            "png", "jpg", "jpeg" -> validateImageSignature(file)
            "astc" -> validateAstcStructure(file)
            "glb" -> validateGlbStructure(file)
            else -> ValidationResult.success()
        }
    }

    /**
     * P4.5: raw `.astc` structural validation — magic, block footprint, positive dimensions within
     * the engine cap, and a payload whose size exactly matches the blocks the header describes.
     * A valid container holds one base surface (no mip chain).
     */
    fun validateAstcStructure(file: File): ValidationResult {
        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            return ValidationResult.fail("Could not read ASTC file ${file.name}: ${e.message}")
        }
        val error = com.example.engine.render.AstcSupport.validatePayload(bytes)
        return if (error == null) ValidationResult.success()
        else ValidationResult.fail("ASTC '${file.name}': $error")
    }

    private fun validateImageSignature(file: File): ValidationResult {
        val bytes = ByteArray(8)
        try {
            FileInputStream(file).use { it.read(bytes) }
        } catch (e: Exception) {
            return ValidationResult.fail("Could not read image file ${file.name}: ${e.message}")
        }

        val ext = file.extension.lowercase()
        when (ext) {
            "png" -> {
                // 89 50 4E 47 0D 0A 1A 0A
                if (bytes[0] != 0x89.toByte() || bytes[1] != 0x50.toByte() ||
                    bytes[2] != 0x4E.toByte() || bytes[3] != 0x47.toByte()
                ) {
                    return ValidationResult.fail("Invalid PNG signature in ${file.name}")
                }
            }
            "jpg", "jpeg" -> {
                // FF D8 FF
                if (bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte() || bytes[2] != 0xFF.toByte()) {
                    return ValidationResult.fail("Invalid JPEG signature in ${file.name}")
                }
            }
        }
        return ValidationResult.success()
    }

    /**
     * GLB structural validation:
     * - Header: magic 0x46546C67 ("glTF"), version 2, total length matching file
     * - Chunks: Chunk 0 must be JSON (0x4E4F534A)
     * - Validates JSON parses correctly and contains attributes and nodes
     */
    fun validateGlbStructure(file: File): ValidationResult {
        if (!file.exists()) return ValidationResult.fail("GLB file does not exist: ${file.name}")
        val fileLength = file.length()
        if (fileLength < 20) return ValidationResult.fail("GLB file too small: ${file.name}")

        try {
            FileInputStream(file).use { fis ->
                val header = ByteArray(12)
                if (fis.read(header) != 12) return ValidationResult.fail("Could not read GLB header: ${file.name}")
                val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val magic = bb.int
                val version = bb.int
                val declaredLength = bb.int.toLong() and 0xFFFFFFFFL

                // Magic: 0x46546C67 ("glTF")
                if (magic != 0x46546C67) {
                    return ValidationResult.fail("Invalid GLB magic signature 0x${Integer.toHexString(magic)} in ${file.name}")
                }
                if (version != 2) {
                    return ValidationResult.fail("Unsupported GLB version $version in ${file.name} (must be 2)")
                }
                if (declaredLength != fileLength) {
                    return ValidationResult.fail("GLB declared length ($declaredLength) does not match file size ($fileLength)")
                }

                // Chunk 0 Header: 8 bytes (chunkLength: uint32, chunkType: uint32)
                val chunk0Header = ByteArray(8)
                if (fis.read(chunk0Header) != 8) return ValidationResult.fail("Could not read GLB chunk 0 header")
                val chunkBb = ByteBuffer.wrap(chunk0Header).order(ByteOrder.LITTLE_ENDIAN)
                val chunk0Length = chunkBb.int
                val chunk0Type = chunkBb.int

                // Chunk 0 Type must be 0x4E4F534A ("JSON")
                if (chunk0Type != 0x4E4F534A) {
                    return ValidationResult.fail("GLB chunk 0 type is not JSON (got 0x${Integer.toHexString(chunk0Type)})")
                }
                if (chunk0Length <= 0 || chunk0Length > fileLength - 20) {
                    return ValidationResult.fail("Invalid GLB chunk 0 length ($chunk0Length)")
                }

                val jsonBytes = ByteArray(chunk0Length)
                if (fis.read(jsonBytes) != chunk0Length) {
                    return ValidationResult.fail("Could not read full GLB JSON chunk")
                }
                val jsonStr = String(jsonBytes, Charsets.UTF_8)
                val gltf = JSONObject(jsonStr)

                // Validate glTF contents
                if (!gltf.has("asset")) {
                    return ValidationResult.fail("glTF missing required 'asset' object in ${file.name}")
                }

                // Category 9 Phase 2 (P30): a required extension the loader cannot honour. Rejected
                // by name rather than passed through, because the failure otherwise happens at
                // draw time (nothing rendered) or, worse, silently reads as zero geometry: a Draco
                // primitive's indices are compressed and have no readable accessor.
                val required = gltf.optJSONArray("extensionsRequired")
                if (required != null) {
                    val unsupported = ArrayList<String>()
                    for (i in 0 until required.length()) {
                        val name = required.optString(i, "")
                        if (name.isNotEmpty() && name !in GlbCensus.SUPPORTED_EXTENSIONS) {
                            unsupported.add(name)
                        }
                    }
                    if (unsupported.isNotEmpty()) {
                        return ValidationResult.fail(
                            "GLB ${file.name} requires unsupported extensions: " +
                                "${unsupported.joinToString(", ")} (the loader implements none of " +
                                "them, so the geometry cannot be decoded)"
                        )
                    }
                }
            }
        } catch (e: Exception) {
            return ValidationResult.fail("Error parsing GLB structure in ${file.name}: ${e.message}")
        }

        return ValidationResult.success()
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(8192)
            var read: Int
            while (input.read(buf).also { read = it } != -1) {
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
