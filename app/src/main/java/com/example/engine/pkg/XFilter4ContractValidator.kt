package com.example.engine.pkg

import com.example.engine.contract.ApprovedCertificationEvidence
import com.example.engine.contract.CapabilityOperator
import com.example.engine.contract.CapabilityRequirement
import com.example.engine.contract.CapabilityType
import com.example.engine.contract.CertificationEvidenceRegistry
import com.example.engine.contract.CertificationMetadata
import com.example.engine.contract.CompiledVariant
import com.example.engine.contract.CompiledVisualContract
import com.example.engine.contract.PreservedSemantics
import com.example.engine.contract.RequiredEffect
import com.example.engine.contract.RuntimeControlDeclaration
import com.example.engine.contract.RuntimeControlKind
import com.example.engine.contract.VariantStatus
import com.example.engine.contract.XFilter4CapabilityKeys
import com.example.engine.render.PostRenderer
import org.json.JSONArray
import org.json.JSONObject

/**
 * Strict parser/validator for the opt-in xfilter/4 visual contract and variants.
 *
 * It validates structure and references only. It never decides which variant a device should run
 * (that is X4) and never treats package-declared certification as trusted: a certified variant
 * must match an engine-side [CertificationEvidenceRegistry] entry.
 */
object XFilter4ContractValidator {

    data class Result(
        val contract: CompiledVisualContract?,
        val errorReason: String? = null,
        val warnings: List<String> = emptyList()
    ) {
        val isValid: Boolean get() = errorReason == null
    }

    private val VISUAL_CONTRACT_FIELDS = setOf("requiredEffects", "preserve", "runtimeControls")
    private val REQUIRED_EFFECT_FIELDS = setOf("id", "nodes", "passes", "materials", "assets", "parameters")
    private val RUNTIME_CONTROL_FIELDS = setOf("id", "kind", "nodes", "scale", "certification")
    private val SUPPORTED_RUNTIME_CONTROL_SCALES = setOf(0.25f, 0.5f)
    private val PRESERVE_FIELDS = setOf(
        "conditionalVisibility", "animations", "triggers", "faceLifecycle", "userParameters", "multiFace"
    )
    private val VARIANT_FIELDS = setOf(
        "id", "status", "assets", "execution", "capabilityRequirements", "certification"
    )
    private val CAPABILITY_REQUIREMENT_FIELDS = setOf("key", "type", "op", "value")
    private val CERTIFICATION_FIELDS = setOf(
        "evidenceId", "evidenceHash", "engineVersion", "approvedBy", "approvedAt", "referenceFixtures"
    )
    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")
    private val DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")

    fun validate(
        manifestJson: JSONObject,
        certificationEvidence: CertificationEvidenceRegistry = CertificationEvidenceRegistry.EMPTY
    ): Result {
        val warnings = ArrayList<String>()

        val budgets = manifestJson.optJSONObject("budgets")
        if (budgets == null || !budgets.keys().hasNext()) {
            return Result(null, "xaca.contract: xfilter/4 requires a non-empty typed 'budgets' object")
        }

        // Legacy tier profiles are not xfilter/4 visual variants, including the nested spelling.
        if (manifestJson.optJSONObject("requires")?.has("minTier") == true) {
            return Result(
                null,
                "xaca.contract: xfilter/4 does not accept requires.minTier; " +
                    "legacy tier profiles are not xfilter/4 visual variants"
            )
        }

        val declared = DeclaredIds.collect(manifestJson)
        val requiredEffects = ArrayList<RequiredEffect>()
        val visualContract = manifestJson.optJSONObject("visualContract")
            ?: return Result(null, "xaca.contract: missing required 'visualContract' object")
        unknownKey(visualContract, VISUAL_CONTRACT_FIELDS)?.let {
            return Result(null, "xaca.contract: unknown visualContract field '$it' (fails closed)")
        }
        val requiredEffectsJson = visualContract.optJSONArray("requiredEffects")
            ?: return Result(null, "xaca.contract: visualContract.requiredEffects must be a non-empty array")
        if (requiredEffectsJson.length() == 0) {
            return Result(null, "xaca.contract: visualContract.requiredEffects must not be empty")
        }
        val effectIds = HashSet<String>()
        val requiredEffectNodes = HashSet<String>()
        for (i in 0 until requiredEffectsJson.length()) {
            val effectObj = requiredEffectsJson.optJSONObject(i)
                ?: return Result(null, "xaca.contract: visualContract.requiredEffects[$i] must be an object")
            val parsed = parseRequiredEffect(effectObj, declared, effectIds)
            if (parsed.errorReason != null) return Result(null, parsed.errorReason)
            requiredEffects += parsed.effect!!
            requiredEffectNodes += parsed.effect.nodes
        }

        val preserveObj = visualContract.optJSONObject("preserve")
            ?: return Result(null, "xaca.contract: visualContract.preserve must be an object")
        unknownKey(preserveObj, PRESERVE_FIELDS)?.let {
            return Result(null, "xaca.contract: unknown visualContract.preserve field '$it' (fails closed)")
        }
        val preserve = PreservedSemantics(
            conditionalVisibility = boolOrError(preserveObj, "conditionalVisibility")
                ?: return Result(null, "xaca.contract: visualContract.preserve.conditionalVisibility must be true"),
            animations = boolOrError(preserveObj, "animations")
                ?: return Result(null, "xaca.contract: visualContract.preserve.animations must be true"),
            triggers = boolOrError(preserveObj, "triggers")
                ?: return Result(null, "xaca.contract: visualContract.preserve.triggers must be true"),
            faceLifecycle = boolOrError(preserveObj, "faceLifecycle")
                ?: return Result(null, "xaca.contract: visualContract.preserve.faceLifecycle must be true"),
            userParameters = boolOrError(preserveObj, "userParameters")
                ?: return Result(null, "xaca.contract: visualContract.preserve.userParameters must be true"),
            multiFace = boolOrError(preserveObj, "multiFace")
                ?: return Result(null, "xaca.contract: visualContract.preserve.multiFace must be true")
        )

        // X5.4: optional certified appearance-preserving runtime controls. Unknown/legacy spellings
        // fail closed; every control requires matching engine-approved evidence.
        val runtimeControls = ArrayList<RuntimeControlDeclaration>()
        if (visualContract.has("runtimeControls")) {
            val controlsJson = visualContract.optJSONArray("runtimeControls")
                ?: return Result(null, "xaca.contract: visualContract.runtimeControls must be an array of objects")
            val controlIds = HashSet<String>()
            for (i in 0 until controlsJson.length()) {
                val controlObj = controlsJson.optJSONObject(i)
                    ?: return Result(null, "xaca.contract: runtimeControls[$i] must be an object")
                val parsed = parseRuntimeControl(
                    obj = controlObj,
                    index = i,
                    declared = declared,
                    requiredEffectNodes = requiredEffectNodes,
                    certificationEvidence = certificationEvidence
                )
                if (parsed.errorReason != null) return Result(null, parsed.errorReason)
                val control = parsed.control!!
                if (!controlIds.add(control.id)) {
                    return Result(null, "xaca.contract: duplicate runtimeControl id '${control.id}'")
                }
                runtimeControls += control
            }
        }

        val topCapabilitiesJson = manifestJson.optJSONArray("capabilityRequirements")
            ?: return Result(null, "xaca.contract: missing required 'capabilityRequirements' array")
        val topCapabilities = parseCapabilityRequirements(topCapabilitiesJson, "capabilityRequirements")
        if (topCapabilities.errorReason != null) return Result(null, topCapabilities.errorReason)

        val variantsJson = manifestJson.optJSONArray("variants")
            ?: return Result(null, "xaca.contract: missing required 'variants' array")
        if (variantsJson.length() == 0) {
            return Result(null, "xaca.contract: variants must not be empty")
        }
        val variants = ArrayList<CompiledVariant>()
        val variantIds = HashSet<String>()
        for (i in 0 until variantsJson.length()) {
            val variantObj = variantsJson.optJSONObject(i)
                ?: return Result(null, "xaca.contract: variants[$i] must be an object")
            val parsed = parseVariant(
                variantObj = variantObj,
                index = i,
                declared = declared,
                requiredEffectIds = effectIds,
                certificationEvidence = certificationEvidence,
                warnings = warnings
            )
            if (parsed.errorReason != null) return Result(null, parsed.errorReason)
            val variant = parsed.variant!!
            if (!variantIds.add(variant.id)) {
                return Result(null, "xaca.contract: duplicate variant id '${variant.id}'")
            }
            variants += variant
        }
        if (variants.firstOrNull()?.id != "universal") {
            return Result(null, "xaca.contract: variants[0] must be the 'universal' variant")
        }
        val universal = variants.first()
        val universalExecution = universal.execution.keys
        for (effectId in effectIds) {
            if (effectId !in universalExecution) {
                return Result(
                    null,
                    "xaca.contract: universal variant must provide execution for required effect '$effectId'"
                )
            }
        }

        com.example.engine.scene.ScreenSpaceManifestContract.validationError(manifestJson)?.let {
            return Result(null, "xaca.contract: $it")
        }

        return Result(
            contract = CompiledVisualContract(
                requiredEffects = requiredEffects,
                preserve = preserve,
                variants = variants,
                capabilityRequirements = topCapabilities.requirements,
                runtimeControls = runtimeControls
            ),
            warnings = warnings
        )
    }

    private data class RuntimeControlResult(
        val control: RuntimeControlDeclaration? = null,
        val errorReason: String? = null
    )

    private fun parseRuntimeControl(
        obj: JSONObject,
        index: Int,
        declared: DeclaredIds,
        requiredEffectNodes: Set<String>,
        certificationEvidence: CertificationEvidenceRegistry
    ): RuntimeControlResult {
        unknownKey(obj, RUNTIME_CONTROL_FIELDS)?.let {
            return RuntimeControlResult(
                errorReason = "xaca.contract: unknown runtimeControls[$index] field '$it' (fails closed)"
            )
        }
        val id = obj.optString("id", "").trim()
        if (id.isEmpty()) {
            return RuntimeControlResult(errorReason = "xaca.contract: runtimeControls[$index].id must be non-empty")
        }
        val kindRaw = obj.optString("kind", "").trim()
        val kind = when (kindRaw) {
            "postScale" -> RuntimeControlKind.POST_SCALE
            else -> return RuntimeControlResult(
                errorReason = "xaca.contract: runtimeControl '$id' kind must be 'postScale' " +
                    "(unsupported control kinds fail closed)"
            )
        }
        val nodes = stringArray(obj, "nodes", "runtimeControl '$id'")
        if (nodes.errorReason != null) return RuntimeControlResult(errorReason = nodes.errorReason)
        if (nodes.values.isEmpty()) {
            return RuntimeControlResult(
                errorReason = "xaca.contract: runtimeControl '$id' must declare at least one node"
            )
        }
        for (nodeId in nodes.values) {
            if (nodeId !in declared.nodes) {
                return RuntimeControlResult(
                    errorReason = "xaca.contract: runtimeControl '$id' references unknown node '$nodeId'"
                )
            }
            if (nodeId !in requiredEffectNodes) {
                return RuntimeControlResult(
                    errorReason = "xaca.contract: runtimeControl '$id' node '$nodeId' is not part of any requiredEffect"
                )
            }
            val effectName = declared.postNodeEffects[nodeId]
                ?: return RuntimeControlResult(
                    errorReason = "xaca.contract: runtimeControl '$id' node '$nodeId' must be a post node"
                )
            if (!PostRenderer.isScalablePostEffect(effectName)) {
                return RuntimeControlResult(
                    errorReason = "xaca.contract: runtimeControl '$id' node '$nodeId' effect " +
                        "'$effectName' is not a supported scalable post effect"
                )
            }
        }
        val scaleRaw = if (!obj.has("scale") || obj.isNull("scale")) null else obj.opt("scale") as? Number
        val scale = scaleRaw?.toFloat()
        if (scale == null || !scale.isFinite() || scale !in SUPPORTED_RUNTIME_CONTROL_SCALES) {
            return RuntimeControlResult(
                errorReason = "xaca.contract: runtimeControl '$id' scale must be 0.25 or 0.5"
            )
        }
        val certificationObj = obj.optJSONObject("certification")
            ?: return RuntimeControlResult(
                errorReason = "xaca.contract: runtimeControl '$id' requires certification metadata"
            )
        val parsedCert = parseCertification(certificationObj, "runtimeControl '$id'")
        if (parsedCert.errorReason != null) return RuntimeControlResult(errorReason = parsedCert.errorReason)
        val certification = parsedCert.metadata!!
        if (certification.referenceFixtures.isEmpty()) {
            return RuntimeControlResult(
                errorReason = "xaca.contract: runtimeControl '$id' certification must name at least one reference fixture"
            )
        }
        if (!certificationEvidence.approves(certification)) {
            return RuntimeControlResult(
                errorReason = "xaca.contract: runtimeControl '$id' claims certified status without approved engine evidence"
            )
        }
        return RuntimeControlResult(
            control = RuntimeControlDeclaration(
                id = id,
                kind = kind,
                nodeIds = nodes.values,
                scale = scale,
                certification = certification,
                evidenceApproved = true,
                productionCompatible = true
            )
        )
    }

    private data class RequiredEffectResult(
        val effect: RequiredEffect? = null,
        val errorReason: String? = null
    )

    private fun parseRequiredEffect(
        obj: JSONObject,
        declared: DeclaredIds,
        seenIds: MutableSet<String>
    ): RequiredEffectResult {
        unknownKey(obj, REQUIRED_EFFECT_FIELDS)?.let {
            return RequiredEffectResult(errorReason = "xaca.contract: unknown requiredEffects field '$it' (fails closed)")
        }
        val id = obj.optString("id", "").trim()
        if (id.isEmpty()) return RequiredEffectResult(errorReason = "xaca.contract: requiredEffects[].id must be non-empty")
        if (!seenIds.add(id)) return RequiredEffectResult(errorReason = "xaca.contract: duplicate required effect id '$id'")

        val nodes = stringArray(obj, "nodes", "required effect '$id'")
        if (nodes.errorReason != null) return RequiredEffectResult(errorReason = nodes.errorReason)
        val passes = stringArray(obj, "passes", "required effect '$id'")
        if (passes.errorReason != null) return RequiredEffectResult(errorReason = passes.errorReason)
        val materials = stringArray(obj, "materials", "required effect '$id'")
        if (materials.errorReason != null) return RequiredEffectResult(errorReason = materials.errorReason)
        val assets = stringArray(obj, "assets", "required effect '$id'")
        if (assets.errorReason != null) return RequiredEffectResult(errorReason = assets.errorReason)
        val parameters = stringArray(obj, "parameters", "required effect '$id'")
        if (parameters.errorReason != null) return RequiredEffectResult(errorReason = parameters.errorReason)

        if (nodes.values.isEmpty() && passes.values.isEmpty() &&
            materials.values.isEmpty() && assets.values.isEmpty()
        ) {
            return RequiredEffectResult(
                errorReason = "xaca.contract: required effect '$id' must reference at least one node, pass, material or asset"
            )
        }
        checkRefs(nodes.values, declared.nodes, "node", id)?.let { return RequiredEffectResult(errorReason = it) }
        checkRefs(passes.values, declared.passes, "pass", id)?.let { return RequiredEffectResult(errorReason = it) }
        checkRefs(materials.values, declared.materials, "material", id)?.let { return RequiredEffectResult(errorReason = it) }
        checkRefs(assets.values, declared.assets, "asset", id)?.let { return RequiredEffectResult(errorReason = it) }
        checkRefs(parameters.values, declared.params, "parameter", id)?.let { return RequiredEffectResult(errorReason = it) }

        return RequiredEffectResult(
            effect = RequiredEffect(
                id = id,
                nodes = nodes.values,
                passes = passes.values,
                materials = materials.values,
                assets = assets.values,
                parameters = parameters.values
            )
        )
    }

    private data class VariantResult(
        val variant: CompiledVariant? = null,
        val errorReason: String? = null
    )

    private fun parseVariant(
        variantObj: JSONObject,
        index: Int,
        declared: DeclaredIds,
        requiredEffectIds: Set<String>,
        certificationEvidence: CertificationEvidenceRegistry,
        warnings: MutableList<String>
    ): VariantResult {
        unknownKey(variantObj, VARIANT_FIELDS)?.let {
            return VariantResult(errorReason = "xaca.contract: unknown variants[$index] field '$it' (fails closed)")
        }
        val id = variantObj.optString("id", "").trim()
        if (id.isEmpty()) return VariantResult(errorReason = "xaca.contract: variants[$index].id must be non-empty")
        val statusRaw = variantObj.optString("status", "").trim().lowercase()
        val status = when (statusRaw) {
            "certified" -> VariantStatus.CERTIFIED
            "experimental" -> VariantStatus.EXPERIMENTAL
            else -> return VariantResult(
                errorReason = "xaca.contract: variant '$id' status must be 'certified' or 'experimental'"
            )
        }

        val assets = stringArray(variantObj, "assets", "variant '$id'")
        if (assets.errorReason != null) return VariantResult(errorReason = assets.errorReason)
        if (assets.values.isEmpty()) {
            return VariantResult(errorReason = "xaca.contract: variant '$id' must declare at least one asset")
        }
        checkRefs(assets.values, declared.assets, "asset", id)?.let { return VariantResult(errorReason = it) }

        val executionObj = variantObj.optJSONObject("execution")
            ?: return VariantResult(errorReason = "xaca.contract: variant '$id' requires an 'execution' object")
        val execution = LinkedHashMap<String, String>()
        for (effectId in executionObj.keys()) {
            if (effectId !in requiredEffectIds) {
                return VariantResult(
                    errorReason = "xaca.contract: variant '$id' execution references unknown required effect '$effectId'"
                )
            }
            val impl = executionObj.optString(effectId, "").trim()
            if (impl.isEmpty()) {
                return VariantResult(
                    errorReason = "xaca.contract: variant '$id' execution '$effectId' must be non-empty"
                )
            }
            execution[effectId] = impl
        }

        val variantCapabilities = variantObj.optJSONArray("capabilityRequirements")
        val parsedCapabilities = if (variantCapabilities == null) {
            CapabilityResult(emptyList())
        } else {
            parseCapabilityRequirements(variantCapabilities, "variants[$index].capabilityRequirements")
        }
        if (parsedCapabilities.errorReason != null) {
            return VariantResult(errorReason = parsedCapabilities.errorReason)
        }

        val certificationObj = variantObj.optJSONObject("certification")
        val certification = if (certificationObj != null) {
            val parsed = parseCertification(certificationObj, "variant '$id'")
            if (parsed.errorReason != null) return VariantResult(errorReason = parsed.errorReason)
            parsed.metadata
        } else {
            null
        }

        val evidenceApproved = certification?.let { certificationEvidence.approves(it) } ?: false
        if (status == VariantStatus.CERTIFIED) {
            if (certification == null) {
                return VariantResult(
                    errorReason = "xaca.contract: certified variant '$id' requires certification metadata"
                )
            }
            if (certification.referenceFixtures.isEmpty()) {
                return VariantResult(
                    errorReason = "xaca.contract: certified variant '$id' must name at least one reference fixture"
                )
            }
            if (!evidenceApproved) {
                return VariantResult(
                    errorReason = "xaca.contract: variant '$id' claims certified status without approved engine evidence"
                )
            }
        } else {
            warnings += "xaca.variant.experimental: variant '$id' is experimental and not production-compatible"
            if (certification != null && !evidenceApproved) {
                warnings += "xaca.variant.experimental: variant '$id' certification metadata is not approved"
            }
        }

        return VariantResult(
            variant = CompiledVariant(
                id = id,
                status = status,
                assets = assets.values,
                execution = execution,
                capabilityRequirements = parsedCapabilities.requirements,
                certification = certification,
                evidenceApproved = evidenceApproved,
                productionCompatible = status == VariantStatus.CERTIFIED && evidenceApproved
            )
        )
    }

    private data class CertificationResult(
        val metadata: CertificationMetadata? = null,
        val errorReason: String? = null
    )

    private fun parseCertification(obj: JSONObject, subject: String): CertificationResult {
        unknownKey(obj, CERTIFICATION_FIELDS)?.let {
            return CertificationResult(errorReason = "xaca.contract: unknown certification field '$it' (fails closed)")
        }
        val evidenceId = obj.optString("evidenceId", "").trim()
        if (evidenceId.isEmpty()) {
            return CertificationResult(errorReason = "xaca.contract: $subject certification.evidenceId must be non-empty")
        }
        val evidenceHash = obj.optString("evidenceHash", "").trim()
        if (!HEX_64.matches(evidenceHash)) {
            return CertificationResult(errorReason = "xaca.contract: $subject certification.evidenceHash must be 64 hex characters")
        }
        val engineVersion = obj.optString("engineVersion", "").trim()
        if (engineVersion.isEmpty()) {
            return CertificationResult(errorReason = "xaca.contract: $subject certification.engineVersion must be non-empty")
        }
        val approvedBy = obj.optString("approvedBy", "").trim()
        if (approvedBy.isEmpty()) {
            return CertificationResult(errorReason = "xaca.contract: $subject certification.approvedBy must be non-empty")
        }
        val approvedAt = obj.optString("approvedAt", "").trim()
        if (!DATE.matches(approvedAt)) {
            return CertificationResult(errorReason = "xaca.contract: $subject certification.approvedAt must be YYYY-MM-DD")
        }
        val fixtures = stringArray(obj, "referenceFixtures", "$subject certification")
        if (fixtures.errorReason != null) return CertificationResult(errorReason = fixtures.errorReason)
        return CertificationResult(
            metadata = CertificationMetadata(
                evidenceId = evidenceId,
                evidenceHash = evidenceHash,
                engineVersion = engineVersion,
                approvedBy = approvedBy,
                approvedAt = approvedAt,
                referenceFixtures = fixtures.values
            )
        )
    }

    private data class CapabilityResult(
        val requirements: List<CapabilityRequirement> = emptyList(),
        val errorReason: String? = null
    )

    private fun parseCapabilityRequirements(array: JSONArray, path: String): CapabilityResult {
        val requirements = ArrayList<CapabilityRequirement>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i)
                ?: return CapabilityResult(errorReason = "xaca.contract: $path[$i] must be an object")
            unknownKey(obj, CAPABILITY_REQUIREMENT_FIELDS)?.let {
                return CapabilityResult(
                    errorReason = "xaca.contract: unknown $path[$i] field '$it' (fails closed)"
                )
            }
            val key = obj.optString("key", "").trim()
            val expectedType = XFilter4CapabilityKeys.expectedTypes[key]
                ?: return CapabilityResult(errorReason = "xaca.contract: $path[$i] unknown capability key '$key'")
            val typeRaw = obj.optString("type", "").trim().lowercase()
            val type = when (typeRaw) {
                "int" -> CapabilityType.INT
                "float" -> CapabilityType.FLOAT
                "boolean" -> CapabilityType.BOOLEAN
                "string" -> CapabilityType.STRING
                else -> return CapabilityResult(
                    errorReason = "xaca.contract: $path[$i] type must be int, float, boolean or string"
                )
            }
            if (type != expectedType) {
                return CapabilityResult(
                    errorReason = "xaca.contract: $path[$i] key '$key' requires type ${expectedType.name.lowercase()}, got $typeRaw"
                )
            }
            val opRaw = obj.optString("op", "").trim()
            val operator = when (opRaw) {
                "==" -> CapabilityOperator.EQ
                "!=" -> CapabilityOperator.NE
                ">=" -> CapabilityOperator.GE
                "<=" -> CapabilityOperator.LE
                ">" -> CapabilityOperator.GT
                "<" -> CapabilityOperator.LT
                "in" -> CapabilityOperator.IN
                else -> return CapabilityResult(
                    errorReason = "xaca.contract: $path[$i] unsupported operator '$opRaw'"
                )
            }
            if ((type == CapabilityType.STRING || type == CapabilityType.BOOLEAN) &&
                operator != CapabilityOperator.EQ && operator != CapabilityOperator.NE &&
                operator != CapabilityOperator.IN
            ) {
                return CapabilityResult(
                    errorReason = "xaca.contract: $path[$i] operator '$opRaw' is not valid for type $typeRaw"
                )
            }
            if (!obj.has("value") || obj.isNull("value")) {
                return CapabilityResult(errorReason = "xaca.contract: $path[$i] requires a 'value'")
            }
            val value = if (operator == CapabilityOperator.IN) {
                val arr = obj.optJSONArray("value")
                    ?: return CapabilityResult(errorReason = "xaca.contract: $path[$i] 'in' requires an array value")
                if (arr.length() == 0) {
                    return CapabilityResult(errorReason = "xaca.contract: $path[$i] 'in' value must not be empty")
                }
                val values = ArrayList<Any>()
                for (j in 0 until arr.length()) {
                    val parsed = parseCapabilityValue(arr.opt(j), type, key)
                    if (parsed.errorReason != null) {
                        return CapabilityResult(errorReason = "xaca.contract: $path[$i].value[$j]: ${parsed.errorReason}")
                    }
                    values += parsed.value!!
                }
                values
            } else {
                val parsed = parseCapabilityValue(obj.opt("value"), type, key)
                if (parsed.errorReason != null) {
                    return CapabilityResult(errorReason = "xaca.contract: $path[$i].value: ${parsed.errorReason}")
                }
                parsed.value
            }
            requirements += CapabilityRequirement(key = key, type = type, operator = operator, value = value)
        }
        return CapabilityResult(requirements)
    }

    private data class ValueResult(val value: Any? = null, val errorReason: String? = null)

    private fun parseCapabilityValue(raw: Any?, type: CapabilityType, key: String): ValueResult {
        val value = when (type) {
            CapabilityType.INT -> {
                val n = raw as? Number ?: return ValueResult(errorReason = "expected an integer")
                val d = n.toDouble()
                if (!d.isFinite() || d != kotlin.math.floor(d)) {
                    return ValueResult(errorReason = "expected an integer")
                }
                n.toLong()
            }
            CapabilityType.FLOAT -> {
                val n = raw as? Number ?: return ValueResult(errorReason = "expected a finite number")
                val f = n.toFloat()
                if (!f.isFinite()) return ValueResult(errorReason = "expected a finite number")
                f
            }
            CapabilityType.BOOLEAN -> raw as? Boolean
                ?: return ValueResult(errorReason = "expected a boolean")
            CapabilityType.STRING -> {
                val s = raw as? String ?: return ValueResult(errorReason = "expected a string")
                if (s.isBlank()) return ValueResult(errorReason = "expected a non-empty string")
                if (key == "gpu.gpuClass" && s !in XFilter4CapabilityKeys.gpuClassValues) {
                    return ValueResult(
                        errorReason = "gpu.gpuClass must be one of ${XFilter4CapabilityKeys.gpuClassValues.sorted().joinToString(", ")}"
                    )
                }
                s
            }
        }
        return ValueResult(value)
    }

    private data class StringArrayResult(
        val values: List<String> = emptyList(),
        val errorReason: String? = null
    )

    private fun stringArray(obj: JSONObject, key: String, label: String): StringArrayResult {
        if (!obj.has(key)) return StringArrayResult(emptyList())
        val array = obj.optJSONArray(key)
            ?: return StringArrayResult(errorReason = "xaca.contract: $label '$key' must be an array of strings")
        val values = ArrayList<String>()
        for (i in 0 until array.length()) {
            val raw = array.opt(i) as? String
                ?: return StringArrayResult(
                    errorReason = "xaca.contract: $label '$key'[$i] must be a non-empty string"
                )
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                return StringArrayResult(
                    errorReason = "xaca.contract: $label '$key'[$i] must be a non-empty string"
                )
            }
            values += trimmed
        }
        return StringArrayResult(values)
    }

    private fun checkRefs(
        values: List<String>,
        declared: Set<String>,
        kind: String,
        label: String
    ): String? {
        for (value in values) {
            if (value !in declared) {
                return "xaca.contract: $label references unknown $kind '$value'"
            }
        }
        return null
    }

    private fun boolOrError(obj: JSONObject, key: String): Boolean? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key)
        return if (raw is Boolean) raw.takeIf { it } else null
    }

    private fun unknownKey(obj: JSONObject, allowed: Set<String>): String? {
        for (key in obj.keys()) {
            if (key !in allowed) return key
        }
        return null
    }

    private class DeclaredIds(
        val nodes: Set<String>,
        val passes: Set<String>,
        val materials: Set<String>,
        val assets: Set<String>,
        val params: Set<String>,
        /** Declared post-node id -> authored post effect name (X5.4 control validation). */
        val postNodeEffects: Map<String, String> = emptyMap()
    ) {
        companion object {
            fun collect(manifestJson: JSONObject): DeclaredIds {
                val nodes = HashSet<String>()
                val postNodeEffects = HashMap<String, String>()
                manifestJson.optJSONArray("nodes")?.let { array ->
                    for (i in 0 until array.length()) {
                        val nodeObj = array.optJSONObject(i) ?: continue
                        val nodeId = nodeObj.optString("id", "")
                        if (nodeId.isNotBlank()) {
                            nodes += nodeId
                            if (nodeObj.optString("type", "") == "post") {
                                postNodeEffects[nodeId] = nodeObj.optString("effect", "")
                            }
                        }
                    }
                }
                val passes = HashSet<String>()
                manifestJson.optJSONArray("passes")?.let { array ->
                    for (i in 0 until array.length()) {
                        array.optJSONObject(i)?.optString("id", "")?.takeIf { it.isNotBlank() }?.let { passes += it }
                    }
                }
                val materials = manifestJson.optJSONObject("materials")?.keys()?.asSequence()?.toSet() ?: emptySet()
                val assets = HashSet<String>()
                manifestJson.optJSONArray("assets")?.let { array ->
                    for (i in 0 until array.length()) {
                        array.optJSONObject(i)?.optString("id", "")?.takeIf { it.isNotBlank() }?.let { assets += it }
                    }
                }
                val params = manifestJson.optJSONObject("params")?.keys()?.asSequence()?.toSet() ?: emptySet()
                return DeclaredIds(nodes, passes, materials, assets, params, postNodeEffects)
            }
        }
    }
}
