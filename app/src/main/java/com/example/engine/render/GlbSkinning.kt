package com.example.engine.render

import android.opengl.Matrix

/**
 * Phase 5: glTF skinning helpers shared by the GL and CPU paths.
 *
 * The palette stores `jointRootRelative * inverseBindMatrix` per joint, where
 * [GlbLoader.GlbNode.rootRelativeMatrix] is the joint's transform relative to the glb model root
 * (the compiled node world transform is applied later by `uMVP`). Joints are capped at
 * [GlbLoader.MAX_JOINTS].
 */
object GlbSkinning {

    /** Fills [out] (at least MAX_JOINTS*16 floats) and returns the usable joint count. */
    fun computePalette(
        skin: GlbLoader.GlbSkin,
        nodes: List<GlbLoader.GlbNode>,
        out: FloatArray
    ): Int {
        val count = minOf(skin.jointNodeIndices.size, GlbLoader.MAX_JOINTS)
        for (j in 0 until count) {
            val node = skin.jointNodeIndices[j].let { if (it in nodes.indices) nodes[it] else null }
            if (node == null) {
                setIdentity(out, j * 16)
                continue
            }
            Matrix.multiplyMM(
                out,
                j * 16,
                node.rootRelativeMatrix,
                0,
                skin.inverseBindMatrices,
                j * 16
            )
        }
        return count
    }

    /**
     * Category 10 W2 (P-W2.5): palette from a per-face [GlbPoseState] (no shared GlbNode read).
     */
    fun computePalette(
        skin: GlbLoader.GlbSkin,
        state: GlbPoseState,
        out: FloatArray
    ): Int {
        val count = minOf(skin.jointNodeIndices.size, GlbLoader.MAX_JOINTS)
        for (j in 0 until count) {
            val nodeIndex = skin.jointNodeIndices[j]
            if (nodeIndex !in 0 until state.nodeCount) {
                setIdentity(out, j * 16)
                continue
            }
            Matrix.multiplyMM(
                out,
                j * 16,
                state.rootRelativeMatrix,
                nodeIndex * 16,
                skin.inverseBindMatrices,
                j * 16
            )
        }
        return count
    }

    /** Skins one position with up to four joint/weight pairs. */
    fun skinPosition(
        position: FloatArray,
        posOffset: Int,
        joints: IntArray,
        jointOffset: Int,
        weights: FloatArray,
        weightOffset: Int,
        palette: FloatArray,
        paletteJointCount: Int,
        out: FloatArray,
        outOffset: Int
    ) {
        val px = position[posOffset]
        val py = position[posOffset + 1]
        val pz = position[posOffset + 2]
        var x = 0f
        var y = 0f
        var z = 0f
        var totalWeight = 0f
        for (c in 0 until 4) {
            val w = weights[weightOffset + c]
            if (w <= 0f) continue
            val j = joints[jointOffset + c]
            if (j < 0 || j >= paletteJointCount) continue
            val o = j * 16
            x += w * (palette[o] * px + palette[o + 4] * py + palette[o + 8] * pz + palette[o + 12])
            y += w * (palette[o + 1] * px + palette[o + 5] * py + palette[o + 9] * pz + palette[o + 13])
            z += w * (palette[o + 2] * px + palette[o + 6] * py + palette[o + 10] * pz + palette[o + 14])
            totalWeight += w
        }
        if (totalWeight <= 0f) {
            out[outOffset] = px
            out[outOffset + 1] = py
            out[outOffset + 2] = pz
        } else {
            val inv = 1f / totalWeight
            out[outOffset] = x * inv
            out[outOffset + 1] = y * inv
            out[outOffset + 2] = z * inv
        }
    }

    /** Skins a normal by the blended 3x3 joint transform (normalized). */
    fun skinNormal(
        normal: FloatArray,
        normalOffset: Int,
        joints: IntArray,
        jointOffset: Int,
        weights: FloatArray,
        weightOffset: Int,
        palette: FloatArray,
        paletteJointCount: Int,
        out: FloatArray,
        outOffset: Int
    ) {
        val nx = normal[normalOffset]
        val ny = normal[normalOffset + 1]
        val nz = normal[normalOffset + 2]
        var x = 0f
        var y = 0f
        var z = 0f
        for (c in 0 until 4) {
            val w = weights[weightOffset + c]
            if (w <= 0f) continue
            val j = joints[jointOffset + c]
            if (j < 0 || j >= paletteJointCount) continue
            val o = j * 16
            x += w * (palette[o] * nx + palette[o + 4] * ny + palette[o + 8] * nz)
            y += w * (palette[o + 1] * nx + palette[o + 5] * ny + palette[o + 9] * nz)
            z += w * (palette[o + 2] * nx + palette[o + 6] * ny + palette[o + 10] * nz)
        }
        val len = kotlin.math.sqrt(x * x + y * y + z * z)
        if (len <= 1e-6f) {
            out[outOffset] = nx
            out[outOffset + 1] = ny
            out[outOffset + 2] = nz
        } else {
            out[outOffset] = x / len
            out[outOffset + 1] = y / len
            out[outOffset + 2] = z / len
        }
    }

    private fun setIdentity(out: FloatArray, offset: Int) {
        java.util.Arrays.fill(out, offset, offset + 16, 0f)
        out[offset] = 1f
        out[offset + 5] = 1f
        out[offset + 10] = 1f
        out[offset + 15] = 1f
    }
}
