package com.example.engine.render

import com.example.engine.pkg.FaceRegions
import com.example.engine.pkg.UvRegistry
import com.example.engine.scene.CompiledNode

/**
 * Phase 4: deterministic partition of the pinned 898-triangle face mesh into
 * Face / Eye / Eye Corner / Mouth parts, derived from the anatomical loops in [FaceRegions].
 *
 * The partition is disjoint: every triangle belongs to exactly one part. The first
 * `triangles.size` indices in [Partition.orderedIndices] preserve the original order (used for the
 * historical `FACE_MESH_PARTS_ALL` draw); the grouped part ranges follow.
 *
 * Classification (priority order):
 * 1. **Eye** — at least two vertices on the left/right eye contour loops.
 * 2. **Mouth** — at least two vertices on the outer/inner lip loops.
 * 3. **Eye Corner** — exactly one vertex on an eye contour (skin triangles touching the eye ring).
 * 4. **Face** — everything else.
 */
object FaceMeshParts {

    const val PART_FACE = CompiledNode.FACE_MESH_PART_FACE
    const val PART_EYE = CompiledNode.FACE_MESH_PART_EYE
    const val PART_EYE_CORNER = CompiledNode.FACE_MESH_PART_EYE_CORNER
    const val PART_MOUTH = CompiledNode.FACE_MESH_PART_MOUTH
    const val ALL = CompiledNode.FACE_MESH_PARTS_ALL
    const val SNAP_DEFAULT = CompiledNode.FACE_MESH_PARTS_SNAP_DEFAULT

    /** Part ordinal -> bit. Ordinal order is Face, Eye, Eye Corner, Mouth. */
    fun bitForOrdinal(ordinal: Int): Int = 1 shl ordinal

    class Partition(
        /** Disjoint part bit per triangle. */
        val trianglePartMasks: IntArray,
        /** Index-unit offset of each part's grouped range in [orderedIndices]. */
        val partOffsets: IntArray,
        /** Index count of each part's grouped range (triangles × 3). */
        val partCounts: IntArray,
        /** Full index array: original triangles first, then grouped part ranges. */
        val orderedIndices: ShortArray,
        /** `triangles.size`: the historical full-mesh range [0, fullIndexCount). */
        val fullIndexCount: Int,
        /** Grouped position -> original triangle index (for verification/telemetry). */
        val groupedSource: IntArray
    )

    val defaultPartition: Partition by lazy { build(UvRegistry.CANONICAL_TRIANGLES) }

    private val defaultEyeTable: BooleanArray by lazy { eyeVertexTable() }
    private val defaultMouthTable: BooleanArray by lazy { mouthVertexTable() }

    /** Pure classification of one triangle into its part bit (cached anatomical tables). */
    fun partMaskForTriangle(i0: Int, i1: Int, i2: Int): Int =
        partMaskForTriangle(i0, i1, i2, defaultEyeTable, defaultMouthTable)

    /** Pure classification of one triangle into its part bit, using caller-supplied tables. */
    fun partMaskForTriangle(
        i0: Int,
        i1: Int,
        i2: Int,
        inEye: BooleanArray,
        inMouth: BooleanArray
    ): Int {
        val eyeCount = countIn(inEye, i0) + countIn(inEye, i1) + countIn(inEye, i2)
        if (eyeCount >= 2) return PART_EYE
        val mouthCount = countIn(inMouth, i0) + countIn(inMouth, i1) + countIn(inMouth, i2)
        if (mouthCount >= 2) return PART_MOUTH
        if (eyeCount == 1) return PART_EYE_CORNER
        return PART_FACE
    }

    fun build(triangles: ShortArray): Partition {
        val triangleCount = triangles.size / 3
        val inEye = eyeVertexTable()
        val inMouth = mouthVertexTable()

        val partMasks = IntArray(triangleCount)
        val partCounts = IntArray(4)
        for (t in 0 until triangleCount) {
            val i0 = triangles[t * 3].toInt() and 0xFFFF
            val i1 = triangles[t * 3 + 1].toInt() and 0xFFFF
            val i2 = triangles[t * 3 + 2].toInt() and 0xFFFF
            val mask = partMaskForTriangle(i0, i1, i2, inEye, inMouth)
            partMasks[t] = mask
            partCounts[ordinalForMask(mask)] += 3
        }

        // Full original copy first, then the four grouped ranges.
        val ordered = ShortArray(triangles.size * 2)
        System.arraycopy(triangles, 0, ordered, 0, triangles.size)

        val partOffsets = IntArray(4)
        var cursor = triangles.size
        for (p in 0 until 4) {
            partOffsets[p] = cursor
            cursor += partCounts[p]
        }
        val writeCursor = partOffsets.copyOf()
        val groupedSource = IntArray(triangleCount)
        for (t in 0 until triangleCount) {
            val p = ordinalForMask(partMasks[t])
            val base = writeCursor[p]
            ordered[base] = triangles[t * 3]
            ordered[base + 1] = triangles[t * 3 + 1]
            ordered[base + 2] = triangles[t * 3 + 2]
            // Grouped sequence position (0 = first triangle after the full original copy).
            groupedSource[(base - triangles.size) / 3] = t
            writeCursor[p] = base + 3
        }

        return Partition(
            trianglePartMasks = partMasks,
            partOffsets = partOffsets,
            partCounts = partCounts,
            orderedIndices = ordered,
            fullIndexCount = triangles.size,
            groupedSource = groupedSource
        )
    }

    /** Number of `glDrawElements` calls a mask produces (1 for the historical full-mesh mask). */
    fun countDrawCalls(mask: Int, partition: Partition = defaultPartition): Int {
        if (mask == ALL) return if (partition.fullIndexCount > 0) 1 else 0
        var calls = 0
        for (p in 0 until 4) {
            if ((mask and bitForOrdinal(p)) != 0 && partition.partCounts[p] > 0) calls++
        }
        return calls
    }

    /** Total indices drawn by a mask (used by tests/telemetry). */
    fun drawnIndexCount(mask: Int, partition: Partition = defaultPartition): Int {
        if (mask == ALL) return partition.fullIndexCount
        var total = 0
        for (p in 0 until 4) {
            if ((mask and bitForOrdinal(p)) != 0) total += partition.partCounts[p]
        }
        return total
    }

    /** Triangles belonging to [mask] from a disjoint partition. */
    fun triangleEnabled(triangleIndex: Int, mask: Int, partition: Partition = defaultPartition): Boolean {
        val part = partition.trianglePartMasks[triangleIndex]
        return (mask and part) != 0
    }

    private fun ordinalForMask(mask: Int): Int = when (mask) {
        PART_EYE -> 1
        PART_EYE_CORNER -> 2
        PART_MOUTH -> 3
        else -> 0
    }

    private fun countIn(table: BooleanArray, index: Int): Int =
        if (index in table.indices && table[index]) 1 else 0

    private fun eyeVertexTable(): BooleanArray {
        val table = BooleanArray(UvRegistry.VERTEX_COUNT)
        for (id in FaceRegions.RIGHT_EYE_CONTOUR) if (id in table.indices) table[id] = true
        for (id in FaceRegions.LEFT_EYE_CONTOUR) if (id in table.indices) table[id] = true
        return table
    }

    private fun mouthVertexTable(): BooleanArray {
        val table = BooleanArray(UvRegistry.VERTEX_COUNT)
        for (id in FaceRegions.LIPS_OUTER) if (id in table.indices) table[id] = true
        for (id in FaceRegions.MOUTH_INNER) if (id in table.indices) table[id] = true
        return table
    }
}
