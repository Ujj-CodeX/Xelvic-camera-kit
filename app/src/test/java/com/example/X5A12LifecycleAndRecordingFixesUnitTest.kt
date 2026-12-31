package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capture.CameraInputSurface
import com.example.engine.capture.SurfaceTextureCameraInputSurface
import com.example.engine.render.TransparentOverlayCompositionSurface
import com.example.engine.render.XelvicGlSurfaceView
import com.example.engine.signal.FaceState
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * Focused regressions for the device-reported lifecycle and recording black-frame defects:
 * - GLSurfaceView can call onSurfaceChanged(0, 0) when recreating the EGLSurface on resume with a
 *   preserved context; the view must keep its previous valid viewport/render-target size.
 * - GL resource restoration must notify owners (preloader active-plan readiness) on every restore
 *   path, not only the still-marked-allocated context-loss path.
 * - Geometry option updates (capture-size switch / resume) must not discard an unconsumed
 *   SurfaceTexture frame-available signal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5A12LifecycleAndRecordingFixesUnitTest {

    @Test
    fun zeroSizeOnSurfaceChangedOnResumePreservesValidViewportAndRenderTarget() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = XelvicGlSurfaceView(context)
        view.onSurfaceChanged(null, 1080, 2400)
        assertEquals(1080, view.compositionSurface.surfaceWidth)
        assertEquals(2400, view.compositionSurface.surfaceHeight)

        // Android GLSurfaceView passes w=h=0 when it recreates the EGLSurface after pause/resume
        // without a size change (preserveEGLContextOnPause=true).
        view.onSurfaceChanged(null, 0, 0)
        assertEquals(1080, view.compositionSurface.surfaceWidth)
        assertEquals(2400, view.compositionSurface.surfaceHeight)

        // A later real size callback still updates normally.
        view.onSurfaceChanged(null, 720, 1280)
        assertEquals(720, view.compositionSurface.surfaceWidth)
        assertEquals(1280, view.compositionSurface.surfaceHeight)
    }

    @Test
    fun glResourceRestorationFiresOwnerReadinessCallback() {
        val surface = TransparentOverlayCompositionSurface()
        val restored = AtomicInteger(0)
        surface.onGlResourcesRestored = { restored.incrementAndGet() }
        surface.onSurfaceCreated(1080, 1920)
        assertEquals(1, restored.get())

        surface.onStop()
        surface.onStart()
        surface.onResume()
        surface.renderFrame(FaceState.EMPTY, dtSec = 0.016f)
        assertEquals(2, restored.get())

        surface.onContextLostAndRecreated()
        assertEquals(3, restored.get())
    }

    @Test
    fun geometryUpdatePreservesPendingFrameAvailability() {
        val input = SurfaceTextureCameraInputSurface(
            initialOptions = CameraInputSurface.InputOptions(
                viewportWidth = 1080,
                viewportHeight = 1920
            )
        )
        val field = SurfaceTextureCameraInputSurface::class.java.getDeclaredField("pendingAvailableFrames")
        field.isAccessible = true
        val pending = field.get(input) as AtomicInteger
        pending.set(1)

        input.updateOptions(
            input.options.copy(viewportWidth = 720, viewportHeight = 1280)
        )
        assertEquals(
            "Viewport change must not swallow an unconsumed frame-available signal",
            1,
            pending.get()
        )
    }
}
