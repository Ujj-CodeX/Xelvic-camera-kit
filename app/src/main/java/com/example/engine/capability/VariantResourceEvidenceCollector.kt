package com.example.engine.capability

import com.example.engine.scene.CompiledEffect
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * XACA A04 — provenanced per-variant resource evidence collector.
 *
 * Combines:
 * 1. Deterministic static census from the compiled effect and on-disk selected variant assets
 *    (`packageBytes`, `textureDim`, `nodes`, `behaviors`, `targets`).
 * 2. Measured runtime telemetry (`frameMsP95`, `activationMs`, `renderTargetBytes`) recorded from
 *    real [TransientWorkloadEvidence] / `Phase0Telemetry` epochs and keyed by
 *    `(packageId, contractHash, variantId, compatibilityKeys)` so OS, GPU driver, engine, or
 *    visual-contract changes automatically invalidate stale readings.
 *
 * Invariants:
 * - Unmeasured metrics stay explicitly [CapabilityReading.unavailable]; never fabricated as `0`.
 * - Zero package-specific or device-model-specific branching.
 */
class VariantResourceEvidenceCollector(
    private val minMeasuredFrames: Long = DEFAULT_MIN_MEASURED_FRAMES,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_MIN_MEASURED_FRAMES: Long = 30L
        private val IMAGE_LIKE_ASSET_TYPES = setOf("image", "texture", "mask", "lut")
    }

    private data class EvidenceKey(
        val packageId: String,
        val contractHash: String,
        val variantId: String,
        val compatibilityKeys: CapabilityCompatibilityKeys
    )

    private data class MeasuredRuntimeSample(
        val frameMsP95: CapabilityReading<Float>,
        val activationMs: CapabilityReading<Float>,
        val renderTargetBytes: CapabilityReading<Long>,
        val sampleCount: Long,
        val observedAtMs: Long
    )

    private val measuredByKey = ConcurrentHashMap<EvidenceKey, MeasuredRuntimeSample>()

    /**
     * Records real measured runtime telemetry for a specific executed variant under its exact
     * compatibility keys and contract hash. Readings with insufficient samples (`< minMeasuredFrames`)
     * or non-finite/non-positive values are ignored rather than stored as synthetic zeros.
     */
    fun recordObservedTelemetry(
        packageId: String,
        contractHash: String,
        variantId: String,
        compatibilityKeys: CapabilityCompatibilityKeys,
        frameMsP95: CapabilityReading<Float>? = null,
        activationMs: CapabilityReading<Float>? = null,
        renderTargetBytes: CapabilityReading<Long>? = null,
        sampleCount: Long = minMeasuredFrames,
        nowMs: Long = clock()
    ) {
        if (packageId.isBlank() || contractHash.isBlank() || variantId.isBlank()) return
        val key = EvidenceKey(packageId, contractHash, variantId, compatibilityKeys)
        val existing = measuredByKey[key]

        val validFrame = frameMsP95?.takeIf {
            val v = it.valueOrNull
            sampleCount >= minMeasuredFrames &&
                it.isAvailable &&
                v != null &&
                v.isFinite() &&
                v > 0f
        } ?: existing?.frameMsP95
            ?: CapabilityReading.unavailable("no measured frameMsP95 for variant '$variantId'", nowMs)

        val validActivation = activationMs?.takeIf {
            val v = it.valueOrNull
            it.isAvailable &&
                v != null &&
                v.isFinite() &&
                v > 0f
        } ?: existing?.activationMs
            ?: CapabilityReading.unavailable("no measured activationMs for variant '$variantId'", nowMs)

        val validRtBytes = renderTargetBytes?.takeIf {
            val v = it.valueOrNull
            it.isAvailable &&
                v != null &&
                v > 0L
        } ?: existing?.renderTargetBytes
            ?: CapabilityReading.unavailable("no measured renderTargetBytes for variant '$variantId'", nowMs)

        if (!validFrame.isAvailable && !validActivation.isAvailable && !validRtBytes.isAvailable) {
            return
        }
        measuredByKey[key] = MeasuredRuntimeSample(
            frameMsP95 = validFrame,
            activationMs = validActivation,
            renderTargetBytes = validRtBytes,
            sampleCount = maxOf(sampleCount, existing?.sampleCount ?: 0L),
            observedAtMs = nowMs
        )
    }

    /**
     * Bridges [DeviceIntelligence.captureTransient] directly into measured per-variant evidence
     * for the currently executing [ExecutionPlan].
     */
    fun recordFromTransientEvidence(
        plan: ExecutionPlan,
        transient: TransientWorkloadEvidence,
        frameCount: Long,
        activationMs: Float? = null,
        renderTargetBytes: Long? = null,
        nowMs: Long = transient.observedAtMs
    ) {
        if (transient.packageId != null && transient.packageId != plan.packageId) return
        val activationReading = activationMs
            ?.takeIf { it.isFinite() && it > 0f }
            ?.let { CapabilityReading.measured(it, "ActivationTimer.activationMs", nowMs) }
        val rtReading = renderTargetBytes
            ?.takeIf { it > 0L }
            ?.let { CapabilityReading.estimated(it, "RtPool.totalAllocatedBytes", nowMs) }
        recordObservedTelemetry(
            packageId = plan.packageId,
            contractHash = plan.contractHash,
            variantId = plan.variantId,
            compatibilityKeys = plan.compatibilityKeys,
            frameMsP95 = transient.frameTimeP95Ms,
            activationMs = activationReading,
            renderTargetBytes = rtReading,
            sampleCount = frameCount,
            nowMs = nowMs
        )
    }

    fun clear() {
        measuredByKey.clear()
    }

    fun recordedVariantCount(): Int = measuredByKey.size

    /**
     * Builds provenanced [VariantResourceEvidence] for every variant declared in [effect]'s
     * compiled visual contract under [compatibilityKeys]. Unknown or unmeasured dimensions stay
     * explicitly [CapabilityReading.unavailable].
     */
    fun collect(
        effect: CompiledEffect,
        compatibilityKeys: CapabilityCompatibilityKeys,
        nowMs: Long = clock()
    ): List<VariantResourceEvidence> {
        val contract = effect.visualContract ?: return emptyList()
        val contractHash = ExecutionPlanResolver.contractHash(contract)
        val nodeCountReading = CapabilityReading.measured(
            effect.nodes.size,
            "CompiledEffect.nodes.size",
            nowMs
        )
        val behaviorCount = effect.behaviorRunner.clips.size +
            effect.behaviorRunner.maps.size +
            effect.behaviorRunner.triggers.size +
            effect.behaviorRunner.springs.size
        val behaviorCountReading = CapabilityReading.measured(
            behaviorCount,
            "CompiledEffect.behaviorRunner.count",
            nowMs
        )
        val targetCountReading = CapabilityReading.measured(
            effect.renderResources.renderTargets.size,
            "CompiledEffect.renderResources.renderTargets.size",
            nowMs
        )

        return contract.variants.map { variant ->
            val selectedIds = LinkedHashSet<String>(variant.assets)
            // Compute static byte size & max texture dimension strictly over the variant's selected assets.
            var totalBytes = 0L
            var allSizesKnown = selectedIds.isNotEmpty()
            var maxTexDim = 0
            for (assetId in selectedIds) {
                val asset = effect.assets[assetId]
                if (asset == null) {
                    allSizesKnown = false
                    continue
                }
                val file = File(asset.localPath)
                val sizeBytes = when {
                    file.exists() && file.isFile -> file.length()
                    asset.bytes > 0L -> asset.bytes
                    else -> -1L
                }
                if (sizeBytes < 0L) {
                    allSizesKnown = false
                } else {
                    totalBytes += sizeBytes
                }
                if (asset.type.lowercase() in IMAGE_LIKE_ASSET_TYPES) {
                    val dim = maxOf(asset.width, asset.height)
                    if (dim > maxTexDim) maxTexDim = dim
                }
            }

            val packageBytesReading = if (allSizesKnown) {
                CapabilityReading.measured(totalBytes, "VariantAssetCensus.packageBytes", nowMs)
            } else {
                CapabilityReading.unavailable("selected variant asset size unknown", nowMs)
            }
            val textureDimReading = if (maxTexDim > 0) {
                CapabilityReading.measured(maxTexDim, "VariantAssetCensus.maxTextureDim", nowMs)
            } else {
                CapabilityReading.unavailable("no declared texture dimensions in variant", nowMs)
            }

            val measured = measuredByKey[
                EvidenceKey(effect.packageId, contractHash, variant.id, compatibilityKeys)
            ]

            VariantResourceEvidence(
                variantId = variant.id,
                frameMsP95 = measured?.frameMsP95
                    ?: CapabilityReading.unavailable("no measured frameMsP95 for variant '${variant.id}'", nowMs),
                activationMs = measured?.activationMs
                    ?: CapabilityReading.unavailable("no measured activationMs for variant '${variant.id}'", nowMs),
                packageBytes = packageBytesReading,
                textureDim = textureDimReading,
                triangles = CapabilityReading.unavailable("triangle census not measured", nowMs),
                skinnedTriangles = CapabilityReading.unavailable("skinned triangle census not measured", nowMs),
                drawCalls = CapabilityReading.unavailable("draw call count not measured", nowMs),
                targets = targetCountReading,
                renderTargetBytes = measured?.renderTargetBytes
                    ?: CapabilityReading.unavailable("no measured renderTargetBytes for variant '${variant.id}'", nowMs),
                nodes = nodeCountReading,
                behaviors = behaviorCountReading
            )
        }
    }
}
