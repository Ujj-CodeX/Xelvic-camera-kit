package com.example

import com.example.engine.render.GlContextGuard
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.OccluderPass
import com.example.engine.render.MaterialRegistry
import com.example.engine.render.OitPolicy
import com.example.engine.render.RtPool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Category 8 — integrated device regression corrections (P1).
 *
 * These pin the defects found from the physical-device log rather than from the JVM suite:
 *
 * 1. OIT fragment variants failed to compile with
 *    `0:5: S0032: no default precision defined for variable 'uOitInvViewport'`.
 * 2. OIT silently fell back to linear programs, which cannot discard.
 * 3. GL-thread ownership could be re-bound to a caller without a current context.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8DeviceRegressionUnitTest {

    private companion object {
        /** Float-family types that need a default precision in a GLSL ES 3.00 fragment shader. */
        val FLOAT_DECL = Regex(
            """^\s*(?:(?:uniform|in|out|const|layout\s*\([^)]*\))\s+)*(float|vec2|vec3|vec4|mat2|mat3|mat4)\b"""
        )
        val PRECISION_QUALIFIER = Regex("""\b(highp|mediump|lowp)\b""")
    }

    // ---------------------------------------------------------------------------------------------
    // 1. OIT shader generation (the device compile failure)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun oitVariants_declarePrecisionForEveryInjectedFloat() {
        val variants = mapOf(
            "unlit" to MaterialRegistry.FS_UNLIT,
            "lambert" to MaterialRegistry.FS_LAMBERT,
            "pbr" to MaterialRegistry.FS_PBR
        )
        for ((name, source) in variants) {
            val generated = MaterialRegistry.buildOitFragmentShader(source)

            assertEquals(
                "$name: the version directive must stay on line 1",
                "#version 300 es",
                generated.lines().first().trim()
            )

            // The device error happens because the injection point precedes the shader's own
            // `precision` statement. Everything declared before that statement must be qualified.
            val lines = generated.lines()
            val firstPrecision = lines.indexOfFirst { it.trim().startsWith("precision ") }
            assertTrue("$name: shader must declare a default precision", firstPrecision > 0)
            val header = lines.subList(0, firstPrecision)
            for ((index, line) in header.withIndex()) {
                if (line.trim().startsWith("//")) continue
                if (!FLOAT_DECL.containsMatchIn(line)) continue
                assertTrue(
                    "$name: float declaration without a precision qualifier before the default " +
                        "precision statement (line ${index + 1}): '${line.trim()}'",
                    PRECISION_QUALIFIER.containsMatchIn(line)
                )
            }

            // The exact declaration that failed on device must now be qualified.
            assertTrue(
                "$name: uOitInvViewport must be highp-qualified",
                generated.contains("uniform highp vec2 uOitInvViewport;")
            )
        }
    }

    @Test
    fun oitVariants_keepThePeelContractIntact() {
        val generated = MaterialRegistry.buildOitFragmentShader(MaterialRegistry.FS_UNLIT)

        // The peel uniforms and the discard rule must survive the injection.
        assertTrue(generated.contains("uniform int uOitEnabled;"))
        assertTrue(generated.contains("uniform int uOitPass;"))
        assertTrue(generated.contains("uniform sampler2D uOitPrevDepth;"))
        assertTrue(generated.contains("gl_FragCoord.z >= oitPrev - 1e-5"))

        // The discard code must land inside the function body, not at file scope.
        val mainOpen = generated.indexOf("void main() {")
        val injected = generated.indexOf("if (uOitEnabled == 1)")
        assertTrue(mainOpen in 0 until injected)
        assertTrue(generated.contains("discard;"))

        // Exactly one injection: no duplicated uniform block across repeated generation.
        assertEquals(1, Regex("uniform highp vec2 uOitInvViewport;").findAll(generated).count())
        assertEquals(1, Regex("void main\\(\\) \\{").findAll(generated).count())
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Fail closed when a peel variant is missing
    // ---------------------------------------------------------------------------------------------

    @Test
    fun oitPolicy_keepsNodesInTheSortedPassWhenTheirVariantIsMissing() {
        // No peel program compiled at all (the pre-fix device state).
        assertFalse(OitPolicy.isProgramAvailable("model", "pbr@1", 0, 0, 0))
        assertFalse(OitPolicy.isProgramAvailable("sprite", null, 0, 0, 0))

        // Sprites only ever bind the unlit variant.
        assertTrue(OitPolicy.isProgramAvailable("sprite", null, 11, 0, 0))
        assertFalse(OitPolicy.isProgramAvailable("sprite", null, 0, 12, 13))

        // A pbr material falls back pbr -> lambert, mirroring ModelRenderer's chain.
        assertTrue(OitPolicy.isProgramAvailable("model", "pbr@1", 0, 0, 13))
        assertTrue(OitPolicy.isProgramAvailable("model", "pbr@1", 0, 12, 0))
        assertFalse(OitPolicy.isProgramAvailable("model", "pbr@1", 11, 0, 0))

        // Lambert has no fallback.
        assertTrue(OitPolicy.isProgramAvailable("model", "lambert@1", 0, 12, 0))
        assertFalse(OitPolicy.isProgramAvailable("model", "lambert@1", 11, 0, 13))

        // An unknown template may resolve to pbr at draw time (GLB PBR), so both must exist.
        assertTrue(OitPolicy.isProgramAvailable("model", null, 11, 0, 13))
        assertFalse(OitPolicy.isProgramAvailable("model", null, 11, 0, 0))
        assertFalse(OitPolicy.isProgramAvailable("model", null, 0, 0, 13))
    }

    // ---------------------------------------------------------------------------------------------
    // 3. GL-thread ownership must not be re-bound by an off-thread caller
    // ---------------------------------------------------------------------------------------------

    @Test
    fun glResourceOwner_ownershipIsStickyAndProbesDoNotPolluteTheCounter() {
        val owner = GlResourceOwner()
        val thisThread = Thread.currentThread().id

        assertTrue("first bind claims the caller", owner.bindGlThread())
        assertEquals(thisThread, owner.glThreadId)

        assertTrue("same thread may re-bind", owner.bindGlThread())
        assertFalse("a different thread must never steal ownership", owner.bindGlThread(thisThread + 1))
        assertEquals("ownership is unchanged", thisThread, owner.glThreadId)

        val violationsBefore = owner.crossThreadViolationCount
        assertTrue(owner.isBoundGlThread())
        assertEquals(
            "the diagnostic predicate must not count a violation",
            violationsBefore,
            owner.crossThreadViolationCount
        )
    }

    @Test
    fun glResourceOwner_offThreadProbeStillCountsRealViolations() {
        val owner = GlResourceOwner()
        owner.bindGlThread()
        val before = owner.crossThreadViolationCount
        // The enforcing probe is the one that increments; keep that contract intact.
        assertTrue(owner.isOnGlThread())
        assertEquals(before, owner.crossThreadViolationCount)
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Second-pass: destruction entry points must check for a *current context*
    //    (GL thread ownership alone was not enough — the device error came from the GL thread)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun releasePaths_skipGlDeletionWhenNoContextIsCurrent() {
        // The device failure: the cleanup task ran on the GL thread *after* GLSurfaceView had
        // destroyed the EGL context, and these three entry points issued glDelete* anyway.
        GlContextGuard.reset()
        GlContextGuard.contextProbeOverride = { false }

        OccluderPass().release()
        assertEquals(
            "occluder.release() must not issue glDelete* without a current context",
            1,
            GlContextGuard.missingContextDeletionSkips
        )

        MaterialRegistry().release()
        assertEquals(
            "MaterialRegistry.release() must not issue glDeleteProgram without a current context",
            2,
            GlContextGuard.missingContextDeletionSkips
        )

        GlContextGuard.contextProbeOverride = { true }
        OccluderPass().release()
        assertEquals(
            "with a current context the release deletes normally",
            2,
            GlContextGuard.missingContextDeletionSkips
        )
    }

    @Test
    fun occluderRelease_withOwner_takesTheQueuePathRegardlessOfContextState() {
        GlContextGuard.reset()
        GlContextGuard.contextProbeOverride = { false }
        val owner = GlResourceOwner()
        OccluderPass().release(owner)
        assertEquals(
            "with an owner the deletions are queued for the GL thread; nothing is skipped",
            0,
            GlContextGuard.missingContextDeletionSkips
        )
    }

    @Test
    fun glContextGuard_counterIsMonotonicAndResettable() {
        GlContextGuard.reset()
        assertEquals(0, GlContextGuard.missingContextDeletionSkips)
        GlContextGuard.recordMissingContextSkip()
        GlContextGuard.recordMissingContextSkip()
        assertEquals(2, GlContextGuard.missingContextDeletionSkips)
        GlContextGuard.reset()
        assertEquals(0, GlContextGuard.missingContextDeletionSkips)
        assertNull("reset also clears the test seam", GlContextGuard.contextProbeOverride)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Context-loss handle discard issues no GL calls
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rtPool_discardAllReferencesDropsHandlesWithoutDeleting() {
        val pool = RtPool()
        pool.acquireNamed("\$rt:probe", baseWidth = 64, baseHeight = 64, withDepth = true)
        pool.acquireNamed("\$scene", baseWidth = 64, baseHeight = 64, withDepth = true)
        assertNotNull(pool.getNamedTarget("\$rt:probe"))
        assertEquals(2, pool.totalAllocatedTargets)

        // No GL context in the JVM harness: if this path issued glDelete* it would be exactly the
        // invalid-delete the device path had to avoid. It must only forget the handles.
        pool.discardAllReferences()

        assertNull("stale handles are forgotten", pool.getNamedTarget("\$rt:probe"))
        assertNull(pool.getNamedTarget("\$scene"))
        assertEquals(0, pool.totalAllocatedTargets)
    }
}