package com.example.engine.contract

/**
 * XACA X3 — opt-in xfilter/4 visual contract and variant model.
 *
 * This model is compiled and carried for X4 selection. Nothing in the X3 runtime reads it to
 * change tiers, loading, rendering or tracking. Legacy xfilter/3/legacy manifests have no
 * [CompiledVisualContract] and keep their existing compatibility path.
 */
enum class VariantStatus { CERTIFIED, EXPERIMENTAL }

/**
 * XACA X5.4: supported appearance-preserving runtime control kinds. Only controls whose
 * declaration + engine-approved evidence are present in the plan may change runtime execution.
 * This first release supports only the engine's existing post-node reduced-resolution scale
 * allow-list; it never hides/disables required effects or changes authored parameters.
 */
enum class RuntimeControlKind { POST_SCALE }

enum class CapabilityType { INT, FLOAT, BOOLEAN, STRING }

enum class CapabilityOperator { EQ, NE, GE, LE, GT, LT, IN }

/** One typed, author-declared capability requirement. It is a compatibility constraint, not a score. */
data class CapabilityRequirement(
    val key: String,
    val type: CapabilityType,
    val operator: CapabilityOperator,
    val value: Any?
)

/** A required semantic effect mapped to the package nodes/passes/materials/assets/params it protects. */
data class RequiredEffect(
    val id: String,
    val nodes: List<String>,
    val passes: List<String>,
    val materials: List<String>,
    val assets: List<String>,
    val parameters: List<String>
)

/** Authored semantics that must not be silently removed by later runtime control. */
data class PreservedSemantics(
    val conditionalVisibility: Boolean,
    val animations: Boolean,
    val triggers: Boolean,
    val faceLifecycle: Boolean,
    val userParameters: Boolean,
    val multiFace: Boolean
) {
    val allPreserved: Boolean
        get() = conditionalVisibility && animations && triggers && faceLifecycle &&
            userParameters && multiFace
}

/** Package-declared certification metadata; only registry-approved evidence makes it trusted. */
data class CertificationMetadata(
    val evidenceId: String,
    val evidenceHash: String,
    val engineVersion: String,
    val approvedBy: String,
    val approvedAt: String,
    val referenceFixtures: List<String>
)

data class CompiledVariant(
    val id: String,
    val status: VariantStatus,
    val assets: List<String>,
    val execution: Map<String, String>,
    val capabilityRequirements: List<CapabilityRequirement>,
    val certification: CertificationMetadata?,
    val evidenceApproved: Boolean,
    val productionCompatible: Boolean
)

/**
 * One manifest-declared, engine-approved runtime control. Package-declared metadata alone never
 * approves it; [evidenceApproved] is true only when [CertificationEvidenceRegistry] matches the
 * declaration's certification metadata. Controls are bounded to explicit post nodes and a
 * supported reduced-resolution scale.
 */
data class RuntimeControlDeclaration(
    val id: String,
    val kind: RuntimeControlKind,
    val nodeIds: List<String>,
    val scale: Float,
    val certification: CertificationMetadata,
    val evidenceApproved: Boolean,
    val productionCompatible: Boolean
)

data class CompiledVisualContract(
    val requiredEffects: List<RequiredEffect>,
    val preserve: PreservedSemantics,
    val variants: List<CompiledVariant>,
    val capabilityRequirements: List<CapabilityRequirement>,
    /** X5.4: certified runtime controls declared by the package (empty when none declared). */
    val runtimeControls: List<RuntimeControlDeclaration> = emptyList()
)

data class ApprovedCertificationEvidence(
    val evidenceId: String,
    val evidenceHash: String,
    val engineVersion: String
)

/**
 * Engine-side allow-list of approved certification evidence. Package-declared hashes are never
 * sufficient on their own. The default registry is empty; X8/release tooling supplies approved
 * evidence for a real release. Unit tests inject synthetic fixture evidence explicitly.
 */
class CertificationEvidenceRegistry(
    private val approved: List<ApprovedCertificationEvidence>
) {
    fun approves(certification: CertificationMetadata): Boolean =
        approved.any {
            it.evidenceId == certification.evidenceId &&
                it.evidenceHash.equals(certification.evidenceHash, ignoreCase = true) &&
                it.engineVersion == certification.engineVersion
        }

    companion object {
        val EMPTY = CertificationEvidenceRegistry(emptyList())
    }
}

object XFilter4CapabilityKeys {
    val expectedTypes: Map<String, CapabilityType> = mapOf(
        "gpu.renderer" to CapabilityType.STRING,
        "gpu.vendor" to CapabilityType.STRING,
        "gpu.gpuClass" to CapabilityType.STRING,
        "gpu.requiredGlEsVersion" to CapabilityType.STRING,
        "compute.cpuCoreCount" to CapabilityType.INT,
        "compute.lowRamDevice" to CapabilityType.BOOLEAN,
        "compute.entryDeviceClass" to CapabilityType.BOOLEAN,
        "compute.inferenceDelegate" to CapabilityType.STRING,
        "memory.totalRamBytes" to CapabilityType.INT,
        "memory.memoryClassMb" to CapabilityType.INT,
        "camera.hasCamera" to CapabilityType.BOOLEAN,
        "camera.displayMaxRefreshHz" to CapabilityType.FLOAT,
        "thermal.statusApiSupported" to CapabilityType.BOOLEAN,
        "thermal.headroomApiSupported" to CapabilityType.BOOLEAN
    )

    val gpuClassValues: Set<String> = setOf("HIGH", "MID", "LOW", "ENTRY", "UNKNOWN")
}
