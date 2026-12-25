package com.example

import com.example.engine.scene.CaptureScreenRect
import org.junit.Assert.*
import org.junit.Test

class Category10CaptureScreenSpriteUnitTest {
    @Test fun sharedCanvasCoverKeepsSubrectsAlignedAcrossViewportRatios() {
        val aspect = 941f / 1672f
        val base = CaptureScreenRect(0f, 0f, 1f, 1f, aspect)
        val island = CaptureScreenRect(0.3f, 0.2f, 0.15f, 0.08f, aspect)
        val b = FloatArray(16)
        val r = FloatArray(16)
        for ((w, h) in listOf(1080 to 1920, 1080 to 2460, 1920 to 1080, 3000 to 4000)) {
            base.writeMvp(b, w, h)
            island.writeMvp(r, w, h)
            assertTrue(b[0] >= 2f && b[5] >= 2f)
            assertEquals(b[0] * 0.15f, r[0], 0.0001f)
            assertEquals(b[5] * 0.08f, r[5], 0.0001f)
            assertEquals(b[0] * (0.375f - 0.5f), r[12], 0.0001f)
            assertEquals(b[5] * (0.5f - 0.24f), r[13], 0.0001f)
            assertEquals(1f, r[15], 0f)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun outOfCanvasRectangleIsRejected() {
        CaptureScreenRect(0.9f, 0f, 0.2f, 1f, 0.56f)
    }
}
