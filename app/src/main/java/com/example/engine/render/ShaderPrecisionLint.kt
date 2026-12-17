package com.example.engine.render

/**
 * P4.4 — headless shader-precision lint over the engine's embedded GLSL source strings.
 *
 * The reference guidance is "use the lowest adequate precision": `highp` is justified for
 * depth/screen-space conversion, TAA reprojection/history math and the PBR lighting shader, but
 * colour/UV declarations should stay at `mediump`/`lowp` to keep register pressure and bandwidth
 * down on mobile GPUs.
 *
 * The lint reads GLSL string literals only (triple-quoted shader blocks and escaped `"..."` shader
 * fragments), never Kotlin comments. It reports every `highp` declaration not covered by an
 * explicit allow-list with file, 1-based line and the offending declaration. It never runs at
 * runtime.
 */
object ShaderPrecisionLint {

    data class Violation(
        val file: String,
        val line: Int,
        val declaration: String,
        val reason: String
    )

    /** Files whose shaders are wholly allowed to use `highp` (TAA velocity/resolve math). */
    private val WHOLE_FILE_ALLOWED = setOf("TaaRenderer.kt")

    /** Per-file shader constants allowed to declare default `highp` (PBR lighting math). */
    private val ALLOWED_SHADERS = mapOf("MaterialRegistry.kt" to setOf("FS_PBR"))

    /** Identifiers whose purpose is depth or screen-space math. */
    private val DEPTH_SCREEN_TOKENS = listOf(
        "logviewdepth", "logdepth", "logdepthfc", "oitinvviewport",
        "fragcoord", "fragdepth", "screenpos", "screencoord", "screenuv", "viewport"
    )

    /** Colour/UV declarations: always a violation, even inside an allow-listed shader. */
    private val COLOUR_UV_TOKENS = listOf(
        "color", "colour", "albedo", "diffuse", "texcoord", "tex_coord", "basecolor", "samplecolor"
    )

    private val HIGH_PRECISION_DEFAULT = Regex("""\bprecision\s+highp\s+float\s*;""")
    private val RAW_START = Regex("""(?:const\s+)?val\s+(\w+)\s*=\s*\"\"\"""")
    private val STRING_LITERAL = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")
    private val HIGH_P = Regex("""\bhighp\b""")
    private val IDENTIFIER = Regex("""[A-Za-z_]\w*""")

    /**
     * Lints Kotlin source containing embedded GLSL. Triple-quoted shader blocks are tracked across
     * lines; escaped single-line shader fragments are split on `\\n` and inspected as GLSL.
     */
    fun lintKotlinSource(fileName: String, text: String): List<Violation> {
        val violations = ArrayList<Violation>()
        var shaderName: String? = null
        var inRawBlock = false
        var rawStartLine = 0

        text.lineSequence().forEachIndexed { index, line ->
            val lineNo = index + 1
            if (inRawBlock) {
                val end = line.indexOf("\"\"\"")
                val content = if (end >= 0) {
                    inRawBlock = false
                    line.substring(0, end)
                } else {
                    line
                }
                lintGlslLine(content, rawStartLine, fileName, shaderName, violations)
                return@forEachIndexed
            }

            val rawMatch = RAW_START.find(line)
            if (rawMatch != null) {
                shaderName = rawMatch.groupValues[1]
                val after = line.substring(rawMatch.range.last + 1)
                val end = after.indexOf("\"\"\"")
                if (end >= 0) {
                    lintGlslLine(after.substring(0, end), lineNo, fileName, shaderName, violations)
                } else {
                    inRawBlock = true
                    rawStartLine = lineNo
                    lintGlslLine(after, lineNo, fileName, shaderName, violations)
                }
                return@forEachIndexed
            }

            val trimmed = line.trimStart()
            if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                return@forEachIndexed
            }
            for (literal in STRING_LITERAL.findAll(line)) {
                val contents = literal.groupValues[1]
                if (!looksLikeGlsl(contents)) continue
                contents.split("\\n", "\n").forEach { segment ->
                    lintGlslLine(segment, lineNo, fileName, shaderName, violations)
                }
            }
        }
        return violations
    }

    private fun looksLikeGlsl(literalContents: String): Boolean {
        if (!literalContents.contains(";")) return false
        return literalContents.contains("#version") ||
            literalContents.contains("precision ") ||
            literalContents.contains("uniform ") ||
            literalContents.contains("highp ") ||
            literalContents.contains("mediump ") ||
            literalContents.contains("lowp ")
    }

    private fun lintGlslLine(
        rawLine: String,
        lineNo: Int,
        fileName: String,
        shaderName: String?,
        violations: MutableList<Violation>
    ) {
        // Strip GLSL line and block comments before inspecting declarations.
        val trimmed = rawLine.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return
        val line = rawLine.substringBefore("//").substringBefore("/*")

        if (HIGH_PRECISION_DEFAULT.containsMatchIn(line)) {
            if (!isAllowedFile(fileName) && shaderName !in allowedShadersFor(fileName)) {
                violations.add(
                    Violation(
                        fileName,
                        lineNo,
                        line.trim(),
                        "default precision highp outside the depth/screen-space/TAA/PBR allow-list"
                    )
                )
            }
            return
        }

        for (match in HIGH_P.findAll(line)) {
            val identifier = extractIdentifier(line, match.range.last + 1)
            val lower = identifier.lowercase()
            if (isColourOrUv(lower)) {
                violations.add(
                    Violation(
                        fileName,
                        lineNo,
                        line.trim(),
                        "highp on colour/UV declaration '$identifier'"
                    )
                )
                continue
            }
            if (isAllowedFile(fileName) || shaderName in allowedShadersFor(fileName)) continue
            if (DEPTH_SCREEN_TOKENS.any { lower.contains(it) }) continue
            violations.add(
                Violation(
                    fileName,
                    lineNo,
                    line.trim(),
                    "highp declaration '$identifier' is outside the depth/screen-space/TAA/PBR allow-list"
                )
            )
        }
    }

    private fun isAllowedFile(fileName: String): Boolean =
        fileName.substringAfterLast('/').substringAfterLast('\\') in WHOLE_FILE_ALLOWED

    private fun allowedShadersFor(fileName: String): Set<String> =
        ALLOWED_SHADERS[fileName.substringAfterLast('/').substringAfterLast('\\')] ?: emptySet()

    private fun isColourOrUv(lower: String): Boolean {
        if (COLOUR_UV_TOKENS.any { lower.contains(it) }) return true
        return lower == "uv" || lower.startsWith("vuv") || lower.endsWith("uv") ||
            lower.contains("uvcoord") || lower.contains("uv0") || lower.contains("uv1")
    }

    private fun extractIdentifier(segment: String, start: Int): String {
        val terminator = segment.indexOfAny(charArrayOf(';', '=', ',', '{', '}', '(', ')', '['), start)
        val tail = if (terminator >= 0) segment.substring(start, terminator) else segment.substring(start)
        var last = ""
        for (m in IDENTIFIER.findAll(tail)) last = m.value
        return last
    }
}
