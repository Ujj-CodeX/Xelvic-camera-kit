package com.example.engine.render

import android.opengl.GLES30

/**
 * Phase 3: the one depth-buffer format shared by the live surface, the render-target pool and the
 * offscreen photo FBO. Unity here matters because an occluder rendered into a 16-bit depth buffer
 * and then composited against a 24-bit target sees a different depth precision/rounding than the
 * live path. D24 covers the head-scale depth range with ample precision and is available in GLES 3.
 */
object GlDepthFormat {
    /** GL internal format used by every depth renderbuffer. */
    val INTERNAL_FORMAT: Int = GLES30.GL_DEPTH_COMPONENT24

    /** R4: combined depth/stencil renderbuffer/texture format. */
    val STENCIL_INTERNAL_FORMAT: Int = GLES30.GL_DEPTH24_STENCIL8

    /** D24 occupies 4 bytes per pixel for memory budgeting. */
    const val BYTES_PER_PIXEL: Int = 4

    /** D24S8 is packed into 4 bytes per pixel. */
    const val STENCIL_BYTES_PER_PIXEL: Int = 4
}
