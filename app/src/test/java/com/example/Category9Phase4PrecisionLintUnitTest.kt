package com.example

import com.example.engine.render.ShaderPrecisionLint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * P4.4 — shader precision lint gate.
 *
 * Current tree passes; a synthetic `highp` default precision or `highp` colour/UV declaration
 * fails. Depth/screen-space/TAA/PBR declarations are explicitly allow-listed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase4PrecisionLintUnitTest {

    @Test
    fun theCurrentEngineShaderSourcesPassTheLint() {
        val engineDir = listOf(
            File("app/src/main/java/com/example/engine"),
            File("src/main/java/com/example/engine")
        ).firstOrNull { it.exists() && it.isDirectory }
        assertNotNull("engine source directory must exist", engineDir)

        val violations = engineDir!!.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                ShaderPrecisionLint.lintKotlinSource(file.name, file.readText())
            }
            .toList()

        assertTrue("Unexpected highp violations: $violations", violations.isEmpty())
    }

    @Test
    fun aSyntheticHighpDefaultOrColourDeclarationFails() {
        val badDefault =
            """
            private const val FS_BAD = ""${'"'}#version 300 es
            precision highp float;
            ""${'"'}
            """.trimIndent()
        val defaultViolations = ShaderPrecisionLint.lintKotlinSource("PostRenderer.kt", badDefault)
        assertEquals(1, defaultViolations.size)
        assertTrue(defaultViolations.single().reason.contains("default precision highp"))

        val badColour =
            """
            private const val FS_COLOR = ""${'"'}#version 300 es
            highp vec4 sampleColor;
            ""${'"'}
            """.trimIndent()
        val colourViolations = ShaderPrecisionLint.lintKotlinSource("TaaRenderer.kt", badColour)
        assertEquals(1, colourViolations.size)
        assertTrue(colourViolations.single().reason.contains("colour/UV"))

        val badUv =
            """
            private const val FS_UV = ""${'"'}#version 300 es
            in highp vec2 vTexCoord;
            ""${'"'}
            """.trimIndent()
        assertTrue(ShaderPrecisionLint.lintKotlinSource("PostRenderer.kt", badUv).isNotEmpty())
    }

    @Test
    fun depthScreenAndAllowListedShadersAreAccepted() {
        val depth =
            """
            private const val FS_DEPTH = ""${'"'}#version 300 es
            highp float logViewDepth;
            ""${'"'}
            """.trimIndent()
        assertTrue(ShaderPrecisionLint.lintKotlinSource("MaterialRegistry.kt", depth).isEmpty())

        val taa =
            """
            private const val FS_TAA = ""${'"'}#version 300 es
            precision highp float;
            ""${'"'}
            """.trimIndent()
        assertTrue(ShaderPrecisionLint.lintKotlinSource("TaaRenderer.kt", taa).isEmpty())

        val pbr =
            """
            private const val FS_PBR = ""${'"'}#version 300 es
            precision highp float;
            ""${'"'}
            """.trimIndent()
        assertTrue(ShaderPrecisionLint.lintKotlinSource("MaterialRegistry.kt", pbr).isEmpty())

        val unrelated =
            """
            private const val FS_OTHER = ""${'"'}#version 300 es
            precision highp float;
            ""${'"'}
            """.trimIndent()
        assertTrue(ShaderPrecisionLint.lintKotlinSource("PostRenderer.kt", unrelated).isNotEmpty())
    }
}
