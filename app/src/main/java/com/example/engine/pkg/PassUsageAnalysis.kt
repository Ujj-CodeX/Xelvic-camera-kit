package com.example.engine.pkg

import com.example.engine.render.PassGraph
import com.example.engine.render.PassStageKind
import com.example.engine.render.RenderTargetRef
import org.json.JSONObject

/**
 * P4.3 — compile-time pass-usage analysis for custom manifest pass graphs.
 *
 * WARN-first, validation-only:
 * - a structural stage that can draw nothing (empty opaque/transparent/occluder/post/overlay/
 *   camera-pixel stage);
 * - a custom `$rt:`/`$mask:` output with no later reader (named render targets declared by
 *   `renderGraph.renderTargets` are treated as consumed).
 *
 * Canonical 9-stage graphs (no `passes` array) are never analysed: empty canonical stages are legal.
 */
object PassUsageAnalysis {

    private val STRUCTURAL_STAGES = setOf(
        PassStageKind.CAMERA_FRAME,
        PassStageKind.CLEAR_DEPTH,
        PassStageKind.FINAL_OUTPUT
    )

    fun analyze(manifestJson: JSONObject): List<String> {
        val passesArr = manifestJson.optJSONArray("passes") ?: return emptyList()
        if (passesArr.length() == 0) return emptyList()

        val graph = try {
            PassGraph.compileFromJson(passesArr)
        } catch (_: Throwable) {
            return emptyList()
        }
        if (!graph.isCustomManifestGraph) return emptyList()

        val findings = LinkedHashSet<String>()
        val nodeTypes = nodeTypes(manifestJson)
        val hasDrawable = nodeTypes.any { it !in NON_DRAWABLE_NODE_TYPES }
        val hasOccluder = "occluder" in nodeTypes
        val hasPost = "post" in nodeTypes
        val hasOverlay = "overlay" in nodeTypes
        val hasCameraPixel = nodeTypes.any { it in setOf("facemesh", "eyecolor", "recolor") }
        val declaredTargets = declaredRenderTargets(manifestJson)
        val postMaskIds = postMaskIds(manifestJson)

        for (passIndex in graph.passes.indices) {
            val pass = graph.passes[passIndex]
            if (!pass.enabledByDefault) continue
            if (pass.stageKind in STRUCTURAL_STAGES) continue
            val zeroDraw = when (pass.stageKind) {
                PassStageKind.OPAQUE_NODES, PassStageKind.TRANSPARENT_NODES -> !hasDrawable
                PassStageKind.OCCLUDERS -> !hasOccluder
                PassStageKind.POST_NODES -> !hasPost
                PassStageKind.OVERLAY_NODES -> !hasOverlay
                PassStageKind.CAMERA_PIXEL_PASSES ->
                    !hasCameraPixel && !isCameraPixelTemplate(pass.templateId)
                PassStageKind.CUSTOM_PASS -> false
                else -> false
            }
            if (zeroDraw) {
                findings.add("pass.zeroDraw: '${pass.id}' draws nothing")
            }

            val write = pass.parsedWrites
            val consumed = when (write.kind) {
                RenderTargetRef.TargetKind.NAMED_RT ->
                    declaredTargets.contains(write.raw) || laterReads(graph, passIndex, write.raw)
                RenderTargetRef.TargetKind.MASK ->
                    laterReads(graph, passIndex, write.raw) || postMaskIds.contains(write.identifier)
                else -> true
            }
            if (!consumed) {
                findings.add(
                    "pass.unusedOutput: '${pass.id}' writes '${write.raw}' with no later reader"
                )
            }
        }
        return findings.toList()
    }

    private fun laterReads(graph: PassGraph, writerIndex: Int, raw: String): Boolean {
        for (i in writerIndex + 1 until graph.passes.size) {
            if (graph.passes[i].parsedReads.any { it.raw == raw }) return true
        }
        return false
    }

    private fun isCameraPixelTemplate(templateId: String): Boolean {
        val t = templateId.lowercase()
        return t.contains("recolor") || t.contains("eyecolor")
    }

    private fun nodeTypes(manifestJson: JSONObject): Set<String> {
        val result = LinkedHashSet<String>()
        val nodes = manifestJson.optJSONArray("nodes") ?: return result
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            result.add(node.optString("type", "").trim().lowercase())
        }
        return result
    }

    private fun declaredRenderTargets(manifestJson: JSONObject): Set<String> {
        val result = LinkedHashSet<String>()
        val targets = manifestJson.optJSONObject("renderGraph")
            ?.optJSONArray("renderTargets") ?: return result
        for (i in 0 until targets.length()) {
            val id = targets.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
            if (id.isNotEmpty()) result.add("\$rt:$id")
        }
        return result
    }

    private fun postMaskIds(manifestJson: JSONObject): Set<String> {
        val result = LinkedHashSet<String>()
        val nodes = manifestJson.optJSONArray("nodes") ?: return result
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            if (node.optString("type", "") != "post") continue
            for (key in listOf("mask", "region", "faceMeshRegion")) {
                val raw = node.optString(key, "").trim()
                if (raw.startsWith("\$mask:")) {
                    result.add(raw.removePrefix("\$mask:").trim().lowercase().replace('-', '_'))
                }
            }
        }
        return result
    }

    private val NON_DRAWABLE_NODE_TYPES = setOf(
        "group", "occluder", "facemesh", "eyecolor", "recolor", "post", "overlay", "trigger"
    )
}
