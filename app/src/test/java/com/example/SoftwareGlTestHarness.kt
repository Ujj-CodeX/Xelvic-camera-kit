package com.example

import android.opengl.GLES20
import android.opengl.GLES30
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * BUG-05 test harness: a small software GLES 2/3 implementation that records every draw's
 * destination FBO, viewport, program and VAO and rasterizes the fullscreen post quad honoring
 * GL viewport/clip semantics. This reproduces the P4.1 defect (full-res viewport against a
 * reduced-resolution FBO crops and stretches the quad) in pixels, not only in plan assertions.
 *
 * Only the GL subset used by `PostRenderer`, `RtPool`, `RegionMaskPass` (CPU mask upload) and
 * `GlFramebufferInvalidator` is implemented. Unsupported calls are recorded/no-op.
 */
object SoftwareGl {
    class Texture(
        var width: Int,
        var height: Int,
        var internalFormat: Int,
        var r: FloatArray,
        var g: FloatArray,
        var b: FloatArray,
        var a: FloatArray
    )

    class Program(val id: Int) {
        var kind: Kind = Kind.OTHER
        val shaders = ArrayList<Int>()
        val uniformLocByName = HashMap<String, Int>()
        val uniformNameByLoc = HashMap<Int, String>()
        val uniforms = HashMap<String, FloatArray>()
        var nextLoc = 1
    }

    enum class Kind { POST, COMPOSITE, BASE_PHOTO, OTHER }

    data class DrawRecord(
        val kind: Kind,
        val program: Int,
        val fbo: Int,
        val fboWidth: Int,
        val fboHeight: Int,
        val viewport: IntArray,
        val vao: Int,
        val boundTextures: IntArray
    )

    /** Category 10 W4 (P-W4.5): one `glCompileShader` call seen by the harness. */
    data class ShaderCompileRecord(val type: Int, val source: String)

    /** Category 10 W4 (P-W4.5): one `glDrawElements` draw with its program, bindings and uniforms. */
    data class ElementDrawRecord(
        val program: Int,
        val boundTextures: Map<Int, Int>,
        val uniforms: Map<String, List<Float>>
    )

    var nextTex = 1
    var nextFbo = 1
    var nextRbo = 1
    var nextBuffer = 1
    var nextVao = 1
    var nextProgram = 1
    var nextShader = 1

    val textures = HashMap<Int, Texture>()
    val framebuffers = HashMap<Int, Int>()
    val renderbuffers = HashMap<Int, Int>()
    val programs = HashMap<Int, Program>()
    val shaderSource = HashMap<Int, String>()
    val shaderType = HashMap<Int, Int>()
    val buffers = HashMap<Int, FloatArray>()
    val drawRecords = ArrayList<DrawRecord>()
    val shaderCompileRecords = ArrayList<ShaderCompileRecord>()
    val elementDrawRecords = ArrayList<ElementDrawRecord>()
    val invalidated = ArrayList<Int>()

    var currentProgram = 0
    var drawFbo = 0
    var readFbo = 0
    var readBuffer = 0
    var currentRbo = 0
    var currentVao = 0
    var activeUnit = 0
    val boundTextures = HashMap<Int, Int>()
    var viewport = intArrayOf(0, 0, 0, 0)
    var clearColor = floatArrayOf(0f, 0f, 0f, 0f)

    fun reset() {
        nextTex = 1; nextFbo = 1; nextRbo = 1; nextBuffer = 1; nextVao = 1
        nextProgram = 1; nextShader = 1
        textures.clear(); framebuffers.clear(); renderbuffers.clear(); programs.clear()
        shaderSource.clear(); shaderType.clear(); buffers.clear()
        drawRecords.clear(); shaderCompileRecords.clear(); elementDrawRecords.clear()
        invalidated.clear()
        currentProgram = 0; drawFbo = 0; readFbo = 0; readBuffer = 0; currentRbo = 0
        currentVao = 0; activeUnit = 0; boundTextures.clear()
        viewport = intArrayOf(0, 0, 0, 0); clearColor = floatArrayOf(0f, 0f, 0f, 0f)
    }

    fun createTexture(width: Int, height: Int, internalFormat: Int = GLES30.GL_RGBA8): Int {
        val id = nextTex++
        val n = width * height
        textures[id] = Texture(width, height, internalFormat, FloatArray(n), FloatArray(n), FloatArray(n), FloatArray(n))
        return id
    }

    fun uploadRgbaBytes(texId: Int, bytes: ByteArray) {
        val t = textures[texId] ?: return
        val n = t.width * t.height
        for (i in 0 until n) {
            t.r[i] = (bytes[i * 4].toInt() and 0xFF) / 255f
            t.g[i] = (bytes[i * 4 + 1].toInt() and 0xFF) / 255f
            t.b[i] = (bytes[i * 4 + 2].toInt() and 0xFF) / 255f
            t.a[i] = (bytes[i * 4 + 3].toInt() and 0xFF) / 255f
        }
    }

    fun createFbo(colorTex: Int): Int {
        val id = nextFbo++
        framebuffers[id] = colorTex
        return id
    }

    /** Reads an RGBA8-style texture as 0..255 ints packed ARGB, row 0 = GL bottom. */
    fun readTexturePixels(texId: Int): IntArray {
        val t = textures[texId] ?: return IntArray(0)
        val out = IntArray(t.width * t.height)
        for (i in out.indices) {
            val r = (t.r[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val g = (t.g[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val b = (t.b[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val a = (t.a[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            out[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    fun readTextureFloat(texId: Int): FloatArray {
        val t = textures[texId] ?: return FloatArray(0)
        val out = FloatArray(t.width * t.height * 4)
        for (i in 0 until t.width * t.height) {
            out[i * 4] = t.r[i]; out[i * 4 + 1] = t.g[i]
            out[i * 4 + 2] = t.b[i]; out[i * 4 + 3] = t.a[i]
        }
        return out
    }

    private fun boundTex(unit: Int): Texture? = textures[boundTextures[unit] ?: 0]

    private fun sample(tex: Texture?, u: Float, v: Float): FloatArray {
        val out = FloatArray(4)
        if (tex == null) return out
        val w = tex.width; val h = tex.height
        val x = u * w - 0.5f
        val y = v * h - 0.5f
        val x0 = floor(x).toInt(); val y0 = floor(y).toInt()
        val fx = x - x0; val fy = y - y0
        val xa = x0.coerceIn(0, w - 1); val xb = (x0 + 1).coerceIn(0, w - 1)
        val ya = y0.coerceIn(0, h - 1); val yb = (y0 + 1).coerceIn(0, h - 1)
        val i00 = ya * w + xa; val i10 = ya * w + xb
        val i01 = yb * w + xa; val i11 = yb * w + xb
        val w00 = (1 - fx) * (1 - fy); val w10 = fx * (1 - fy)
        val w01 = (1 - fx) * fy; val w11 = fx * fy
        out[0] = tex.r[i00] * w00 + tex.r[i10] * w10 + tex.r[i01] * w01 + tex.r[i11] * w11
        out[1] = tex.g[i00] * w00 + tex.g[i10] * w10 + tex.g[i01] * w01 + tex.g[i11] * w11
        out[2] = tex.b[i00] * w00 + tex.b[i10] * w10 + tex.b[i01] * w01 + tex.b[i11] * w11
        out[3] = tex.a[i00] * w00 + tex.a[i10] * w10 + tex.a[i01] * w01 + tex.a[i11] * w11
        return out
    }

    private fun luma(c: FloatArray): Float = 0.299f * c[0] + 0.587f * c[1] + 0.114f * c[2]
    private fun clamp01(v: Float): Float = v.coerceIn(0f, 1f)
    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
    private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun uniformF(p: Program, name: String, def: Float): Float =
        p.uniforms[name]?.getOrNull(0) ?: def
    private fun uniformI(p: Program, name: String, def: Int): Int =
        p.uniforms[name]?.getOrNull(0)?.toInt() ?: def
    private fun uniform2(p: Program, name: String): FloatArray =
        p.uniforms[name] ?: floatArrayOf(0f, 0f)

    fun drawFullscreenQuad() {
        val p = programs[currentProgram] ?: return
        val dst = textures[framebuffers[drawFbo] ?: 0] ?: return
        val vp = viewport
        if (vp[2] <= 0 || vp[3] <= 0) return
        drawRecords.add(
            DrawRecord(
                kind = p.kind, program = p.id, fbo = drawFbo,
                fboWidth = dst.width, fboHeight = dst.height,
                viewport = vp.copyOf(), vao = currentVao,
                boundTextures = IntArray(4) { boundTextures[it] ?: 0 }
            )
        )
        when (p.kind) {
            Kind.POST -> evalPost(p, dst, vp)
            Kind.COMPOSITE -> evalComposite(p, dst, vp)
            Kind.BASE_PHOTO -> evalBasePhoto(p, dst, vp)
            Kind.OTHER -> Unit
        }
    }

    private fun evalBasePhoto(p: Program, dst: Texture, vp: IntArray) {
        val src = boundTex(uniformI(p, "uTexture", 0))
        forEachPixel(dst, vp) { x, y, u, v ->
            val s = sample(src, u, v)
            dst.r[y * dst.width + x] = s[0]; dst.g[y * dst.width + x] = s[1]
            dst.b[y * dst.width + x] = s[2]; dst.a[y * dst.width + x] = s[3]
        }
    }

    private fun evalPost(p: Program, dst: Texture, vp: IntArray) {
        val scene = boundTex(uniformI(p, "uSceneTex", 0))
        val mask = boundTex(uniformI(p, "uSkinMaskTex", 1))
        val hasMask = uniformI(p, "uHasSkinMask", 0) == 1
        val effectType = uniformI(p, "uEffectType", 0)
        val texel = uniform2(p, "uTexelSize")
        val radius = uniformF(p, "uRadius", 1.5f)
        val amount = uniformF(p, "uAmount", 0.5f)
        val edgePreserve = uniformF(p, "uEdgePreserve", 0.7f)
        val detailPreserve = uniformF(p, "uDetailPreserve", 0.25f)
        val threshold = uniformF(p, "uThreshold", 0.55f)
        val intensity = uniformF(p, "uIntensity", 1f)
        val warmth = uniformF(p, "uWarmth", 0f)
        val orig = FloatArray(4)
        forEachPixel(dst, vp) { x, y, u, v ->
            val o = sample(scene, u, v)
            System.arraycopy(o, 0, orig, 0, 4)
            val maskW = if (hasMask) clamp01(sample(mask, u, 1f - v)[0]) else 1f
            val res = FloatArray(3) { orig[it] }
            if (effectType == 2) {
                if (maskW > 0.001f) {
                    val sx = texel[0] * max(radius, 1f)
                    val sy = texel[1] * max(radius, 1f)
                    val centerY = luma(orig)
                    val sigma = max(0.05f, (1f - edgePreserve * 0.78f) * 0.38f)
                    val accum = floatArrayOf(orig[0], orig[1], orig[2])
                    var wSum = 1f
                    val tightSum = floatArrayOf(orig[0], orig[1], orig[2])
                    var tightWSum = 1f
                    val ox = floatArrayOf(-sx, sx, 0f, 0f, -sx, sx, -sx, sx, -2f * sx, 2f * sx, 0f, 0f)
                    val oy = floatArrayOf(0f, 0f, -sy, sy, -sy, -sy, sy, sy, 0f, 0f, -2f * sy, 2f * sy)
                    for (i in 0 until 12) {
                        val s = sample(scene, u + ox[i], v + oy[i])
                        val dy = abs(luma(s) - centerY)
                        val w = kotlin.math.exp(-(dy * dy) / (2f * sigma * sigma))
                        accum[0] += s[0] * w; accum[1] += s[1] * w; accum[2] += s[2] * w
                        wSum += w
                        if (i < 8) {
                            val st = sample(scene, u + ox[i] * 0.5f, v + oy[i] * 0.5f)
                            tightSum[0] += st[0]; tightSum[1] += st[1]; tightSum[2] += st[2]
                            tightWSum += 1f
                        }
                    }
                    val effAmount = clamp01(amount * 1.45f)
                    for (c in 0 until 3) {
                        val smoothRgb = accum[c] / wSum
                        val tightAvg = tightSum[c] / tightWSum
                        val hp = orig[c] - tightAvg
                        val detailed = clamp01(smoothRgb + hp * (detailPreserve * 0.22f))
                        res[c] = mix(orig[c], detailed, effAmount)
                    }
                }
            } else if (effectType == 3) {
                val sx = texel[0] * max(radius, 1f)
                val sy = texel[1] * max(radius, 1f)
                val ox = floatArrayOf(-sx, sx, -sx, sx, -2f * sx, 2f * sx, 0f, 0f)
                val oy = floatArrayOf(-sy, -sy, sy, sy, 0f, 0f, -2f * sy, 2f * sy)
                val bloom = FloatArray(3)
                for (i in 0 until 8) {
                    val s = sample(scene, u + ox[i], v + oy[i])
                    val syv = luma(s)
                    val hw = smoothstep(threshold * 0.65f, 1f, syv)
                    val w = 0.25f + 0.75f * hw
                    bloom[0] += s[0] * w; bloom[1] += s[1] * w; bloom[2] += s[2] * w
                }
                for (c in 0 until 3) bloom[c] = clamp01(bloom[c] / 8f)
                bloom[0] = clamp01(bloom[0] + warmth * 0.06f)
                bloom[2] = clamp01(bloom[2] - warmth * 0.06f)
                val darkGuard = smoothstep(0.08f, 0.35f, luma(orig))
                val t = clamp01(amount) * (0.35f + 0.65f * darkGuard)
                for (c in 0 until 3) {
                    val screened = 1f - (1f - orig[c]) * (1f - bloom[c] * 0.65f)
                    res[c] = mix(orig[c], screened, t)
                }
            }
            val effMix = clamp01(intensity * maskW)
            val idx = y * dst.width + x
            dst.r[idx] = mix(orig[0], res[0], effMix)
            dst.g[idx] = mix(orig[1], res[1], effMix)
            dst.b[idx] = mix(orig[2], res[2], effMix)
            dst.a[idx] = orig[3]
        }
    }

    private fun evalComposite(p: Program, dst: Texture, vp: IntArray) {
        val base = boundTex(uniformI(p, "uBaseTex", 0))
        val effect = boundTex(uniformI(p, "uEffectTex", 1))
        val mask = boundTex(uniformI(p, "uMaskTex", 2))
        val hasMask = uniformI(p, "uHasMask", 0) == 1
        forEachPixel(dst, vp) { x, y, u, v ->
            val b = sample(base, u, v)
            val e = sample(effect, u, v)
            val m = if (hasMask) clamp01(sample(mask, u, 1f - v)[0]) else 1f
            val idx = y * dst.width + x
            dst.r[idx] = mix(b[0], e[0], m); dst.g[idx] = mix(b[1], e[1], m)
            dst.b[idx] = mix(b[2], e[2], m); dst.a[idx] = mix(b[3], e[3], m)
        }
    }

    private inline fun forEachPixel(dst: Texture, vp: IntArray, block: (x: Int, y: Int, u: Float, v: Float) -> Unit) {
        val vx = vp[0]; val vy = vp[1]; val vw = vp[2]; val vh = vp[3]
        for (y in 0 until dst.height) {
            val ny = ((y + 0.5f - vy) / vh) * 2f - 1f
            if (ny < -1f || ny > 1f) continue
            val v = (ny + 1f) * 0.5f
            for (x in 0 until dst.width) {
                val nx = ((x + 0.5f - vx) / vw) * 2f - 1f
                if (nx < -1f || nx > 1f) continue
                block(x, y, (nx + 1f) * 0.5f, v)
            }
        }
    }

    fun bindFramebuffer(target: Int, fbo: Int) {
        when (target) {
            GLES30.GL_FRAMEBUFFER -> { drawFbo = fbo; readFbo = fbo }
            GLES30.GL_DRAW_FRAMEBUFFER -> drawFbo = fbo
            GLES30.GL_READ_FRAMEBUFFER -> readFbo = fbo
        }
    }

    fun genTexture(): Int = createTexture(1, 1)

    fun createShader(type: Int): Int {
        val id = nextShader++
        shaderType[id] = type
        shaderSource[id] = ""
        return id
    }

    fun createProgram(): Int {
        val id = nextProgram++
        programs[id] = Program(id)
        return id
    }

    fun linkProgram(id: Int) {
        val p = programs[id] ?: return
        val fs = p.shaders.filter { shaderType[it] == GLES30.GL_FRAGMENT_SHADER }.joinToString("\n") { shaderSource[it] ?: "" }
        p.kind = when {
            fs.contains("uEffectTex") -> Kind.COMPOSITE
            fs.contains("uEffectType") -> Kind.POST
            fs.contains("uTexture") -> Kind.BASE_PHOTO
            else -> Kind.OTHER
        }
    }

    fun uniformLocation(program: Int, name: String): Int {
        val p = programs[program] ?: return -1
        p.uniformLocByName[name]?.let { return it }
        val loc = p.nextLoc++
        p.uniformLocByName[name] = loc
        p.uniformNameByLoc[loc] = name
        return loc
    }

    fun setUniform(loc: Int, values: FloatArray) {
        val p = programs[currentProgram] ?: return
        val name = p.uniformNameByLoc[loc] ?: return
        p.uniforms[name] = values
    }

    /** Records a vec2 array uniform upload by its name (first count pairs). */
    fun setUniform2Array(loc: Int, count: Int, values: FloatArray, offset: Int) {
        val p = programs[currentProgram] ?: return
        val name = p.uniformNameByLoc[loc] ?: return
        val n = (count * 2).coerceAtMost(values.size - offset).coerceAtLeast(0)
        p.uniforms[name] = values.copyOfRange(offset, offset + n)
    }

    /** Captures the current program, texture bindings and uniform values at an indexed draw. */
    fun recordElementDraw() {
        val p = programs[currentProgram]
        val uniforms = HashMap<String, List<Float>>()
        if (p != null) {
            for ((k, v) in p.uniforms) uniforms[k] = v.toList()
        }
        elementDrawRecords.add(
            ElementDrawRecord(
                program = currentProgram,
                boundTextures = HashMap(boundTextures),
                uniforms = uniforms
            )
        )
    }

    fun bindTexture(target: Int, tex: Int) {
        boundTextures[activeUnit] = tex
    }

    fun texImage2D(internalFormat: Int, width: Int, height: Int, pixels: Buffer?) {
        val texId = boundTextures[activeUnit] ?: 0
        val t = textures[texId]
        if (t == null) {
            val n = max(1, width * height)
            textures[texId] = Texture(width, height, internalFormat, FloatArray(n), FloatArray(n), FloatArray(n), FloatArray(n))
            return
        }
        val n = max(1, width * height)
        t.width = width; t.height = height; t.internalFormat = internalFormat
        t.r = FloatArray(n); t.g = FloatArray(n); t.b = FloatArray(n); t.a = FloatArray(n)
        if (pixels != null) uploadPixels(t, 0, 0, width, height, internalFormat, pixels, 0, 0)
    }

    private fun uploadPixels(
        t: Texture, xoff: Int, yoff: Int, width: Int, height: Int,
        formatOrInternal: Int, pixels: Buffer, rowFormat: Int, rowType: Int
    ) {
        val isRed = rowFormat == GLES30.GL_RED || formatOrInternal == GLES30.GL_R8
        val isFloat = rowType == GLES30.GL_FLOAT || rowType == GLES30.GL_HALF_FLOAT
        when (pixels) {
            is ByteBuffer -> {
                val dup = pixels.duplicate()
                val n = width * height
                if (isRed) {
                    for (i in 0 until n) {
                        if (!dup.hasRemaining()) break
                        val b = dup.get().toInt() and 0xFF
                        val x = xoff + (i % width); val y = yoff + (i / width)
                        if (x in 0 until t.width && y in 0 until t.height) {
                            val idx = y * t.width + x
                            t.r[idx] = b / 255f; t.g[idx] = 0f; t.b[idx] = 0f; t.a[idx] = 1f
                        }
                    }
                } else {
                    for (i in 0 until n) {
                        if (dup.remaining() < 4) break
                        val r = dup.get().toInt() and 0xFF
                        val g = dup.get().toInt() and 0xFF
                        val b = dup.get().toInt() and 0xFF
                        val a = dup.get().toInt() and 0xFF
                        val x = xoff + (i % width); val y = yoff + (i / width)
                        if (x in 0 until t.width && y in 0 until t.height) {
                            val idx = y * t.width + x
                            t.r[idx] = r / 255f; t.g[idx] = g / 255f; t.b[idx] = b / 255f; t.a[idx] = a / 255f
                        }
                    }
                }
            }
            is FloatBuffer -> {
                val dup = pixels.duplicate()
                val n = width * height
                val comps = if (isRed) 1 else 4
                for (i in 0 until n) {
                    if (dup.remaining() < comps) break
                    val x = xoff + (i % width); val y = yoff + (i / width)
                    if (x in 0 until t.width && y in 0 until t.height) {
                        val idx = y * t.width + x
                        if (isRed) {
                            t.r[idx] = dup.get(); t.g[idx] = 0f; t.b[idx] = 0f; t.a[idx] = 1f
                        } else {
                            t.r[idx] = dup.get(); t.g[idx] = dup.get(); t.b[idx] = dup.get(); t.a[idx] = dup.get()
                        }
                    } else if (isFloat) {
                        for (c in 0 until comps) if (dup.hasRemaining()) dup.get()
                    }
                }
            }
            else -> Unit
        }
    }

    fun texSubImage2D(xoff: Int, yoff: Int, width: Int, height: Int, format: Int, type: Int, pixels: Buffer?) {
        val texId = boundTextures[activeUnit] ?: 0
        val t = textures[texId] ?: return
        if (pixels == null) return
        uploadPixels(t, xoff, yoff, width, height, 0, pixels, format, type)
    }

    fun copyTexSubImage2D(xoff: Int, yoff: Int, sx: Int, sy: Int, width: Int, height: Int) {
        val src = textures[framebuffers[readFbo] ?: 0] ?: return
        val dstId = boundTextures[activeUnit] ?: 0
        val dst = textures[dstId] ?: return
        for (y in 0 until height) for (x in 0 until width) {
            val sxi = sx + x; val syi = sy + y
            if (sxi !in 0 until src.width || syi !in 0 until src.height) continue
            val dxi = xoff + x; val dyi = yoff + y
            if (dxi !in 0 until dst.width || dyi !in 0 until dst.height) continue
            val si = syi * src.width + sxi; val di = dyi * dst.width + dxi
            dst.r[di] = src.r[si]; dst.g[di] = src.g[si]; dst.b[di] = src.b[si]; dst.a[di] = src.a[si]
        }
    }

    fun blit(sx0: Int, sy0: Int, sx1: Int, sy1: Int, dx0: Int, dy0: Int, dx1: Int, dy1: Int) {
        val src = textures[framebuffers[readFbo] ?: 0] ?: return
        val dst = textures[framebuffers[drawFbo] ?: 0] ?: return
        val sw = (sx1 - sx0).coerceAtLeast(1); val sh = (sy1 - sy0).coerceAtLeast(1)
        val dw = (dx1 - dx0).coerceAtLeast(1); val dh = (dy1 - dy0).coerceAtLeast(1)
        for (y in 0 until dh) for (x in 0 until dw) {
            val sxi = (sx0 + ((x + 0.5f) * sw / dw).toInt()).coerceIn(0, src.width - 1)
            val syi = (sy0 + ((y + 0.5f) * sh / dh).toInt()).coerceIn(0, src.height - 1)
            val dxi = dx0 + x; val dyi = dy0 + y
            if (dxi !in 0 until dst.width || dyi !in 0 until dst.height) continue
            val si = syi * src.width + sxi; val di = dyi * dst.width + dxi
            dst.r[di] = src.r[si]; dst.g[di] = src.g[si]; dst.b[di] = src.b[si]; dst.a[di] = src.a[si]
        }
    }
}

@Implements(GLES20::class)
class SoftwareGles20Shadow() {
    companion object {
        @JvmStatic @Implementation fun glActiveTexture(texture: Int) { SoftwareGl.activeUnit = texture - GLES30.GL_TEXTURE0 }
        @JvmStatic @Implementation fun glAttachShader(program: Int, shader: Int) { SoftwareGl.programs[program]?.shaders?.add(shader) }
        @JvmStatic @Implementation fun glBindBuffer(target: Int, buffer: Int) { if (target == GLES30.GL_ARRAY_BUFFER) SoftwareGl.readBuffer = buffer }
        @JvmStatic @Implementation fun glBindFramebuffer(target: Int, framebuffer: Int) { SoftwareGl.bindFramebuffer(target, framebuffer) }
        @JvmStatic @Implementation fun glBindRenderbuffer(target: Int, rb: Int) { SoftwareGl.currentRbo = rb }
        @JvmStatic @Implementation fun glBindTexture(target: Int, texture: Int) { SoftwareGl.bindTexture(target, texture) }
        @JvmStatic @Implementation fun glBlendEquation(mode: Int) {}
        @JvmStatic @Implementation fun glBlendFunc(sfactor: Int, dfactor: Int) {}
        @JvmStatic @Implementation fun glBufferData(target: Int, size: Int, data: Buffer?, usage: Int) {
            if (data is FloatBuffer) {
                val dup = data.duplicate()
                val arr = FloatArray(dup.remaining()); dup.get(arr)
                SoftwareGl.buffers[SoftwareGl.readBuffer] = arr
            }
        }
        @JvmStatic @Implementation fun glBufferSubData(target: Int, offset: Int, size: Int, data: Buffer?) {}
        @JvmStatic @Implementation fun glCheckFramebufferStatus(target: Int): Int = GLES30.GL_FRAMEBUFFER_COMPLETE
        @JvmStatic @Implementation fun glClear(mask: Int) {
            if ((mask and GLES30.GL_COLOR_BUFFER_BIT) != 0) {
                val t = SoftwareGl.textures[SoftwareGl.framebuffers[SoftwareGl.drawFbo] ?: 0] ?: return
                val c = SoftwareGl.clearColor
                for (i in 0 until t.width * t.height) { t.r[i] = c[0]; t.g[i] = c[1]; t.b[i] = c[2]; t.a[i] = c[3] }
            }
        }
        @JvmStatic @Implementation fun glClearColor(r: Float, g: Float, b: Float, a: Float) { SoftwareGl.clearColor = floatArrayOf(r, g, b, a) }
        @JvmStatic @Implementation fun glColorMask(r: Boolean, g: Boolean, b: Boolean, a: Boolean) {}
        @JvmStatic @Implementation fun glCompileShader(shader: Int) {
            SoftwareGl.shaderCompileRecords.add(
                SoftwareGl.ShaderCompileRecord(
                    type = SoftwareGl.shaderType[shader] ?: 0,
                    source = SoftwareGl.shaderSource[shader] ?: ""
                )
            )
        }
        @JvmStatic @Implementation fun glCopyTexSubImage2D(target: Int, level: Int, xoff: Int, yoff: Int, x: Int, y: Int, width: Int, height: Int) {
            SoftwareGl.copyTexSubImage2D(xoff, yoff, x, y, width, height)
        }
        @JvmStatic @Implementation fun glCreateProgram(): Int = SoftwareGl.createProgram()
        @JvmStatic @Implementation fun glCreateShader(type: Int): Int = SoftwareGl.createShader(type)
        @JvmStatic @Implementation fun glDeleteBuffers(n: Int, buffers: IntArray, offset: Int) { for (i in 0 until n) SoftwareGl.buffers.remove(buffers[offset + i]) }
        @JvmStatic @Implementation fun glDeleteFramebuffers(n: Int, fbos: IntArray, offset: Int) { for (i in 0 until n) SoftwareGl.framebuffers.remove(fbos[offset + i]) }
        @JvmStatic @Implementation fun glDeleteProgram(program: Int) { SoftwareGl.programs.remove(program) }
        @JvmStatic @Implementation fun glDeleteRenderbuffers(n: Int, rbos: IntArray, offset: Int) { for (i in 0 until n) SoftwareGl.renderbuffers.remove(rbos[offset + i]) }
        @JvmStatic @Implementation fun glDeleteShader(shader: Int) { SoftwareGl.shaderSource.remove(shader) }
        @JvmStatic @Implementation fun glDeleteTextures(n: Int, texs: IntArray, offset: Int) { for (i in 0 until n) SoftwareGl.textures.remove(texs[offset + i]) }
        @JvmStatic @Implementation fun glDepthMask(flag: Boolean) {}
        @JvmStatic @Implementation fun glDisable(cap: Int) {}
        @JvmStatic @Implementation fun glDrawArrays(mode: Int, first: Int, count: Int) {
            if (mode == GLES30.GL_TRIANGLES && count >= 6) SoftwareGl.drawFullscreenQuad()
        }
        @JvmStatic @Implementation fun glDrawElements(mode: Int, count: Int, type: Int, offset: Int) {
            SoftwareGl.recordElementDraw()
        }
        @JvmStatic @Implementation fun glEnable(cap: Int) {}
        @JvmStatic @Implementation fun glEnableVertexAttribArray(index: Int) {}
        @JvmStatic @Implementation fun glFinish() {}
        @JvmStatic @Implementation fun glFramebufferRenderbuffer(target: Int, attachment: Int, rbtarget: Int, rb: Int) {}
        @JvmStatic @Implementation fun glFramebufferTexture2D(target: Int, attachment: Int, textarget: Int, texture: Int, level: Int) {
            if (target == GLES30.GL_FRAMEBUFFER || target == GLES30.GL_DRAW_FRAMEBUFFER) {
                SoftwareGl.framebuffers[SoftwareGl.drawFbo] = texture
            }
        }
        @JvmStatic @Implementation fun glGenBuffers(n: Int, buffers: IntArray, offset: Int) { for (i in 0 until n) buffers[offset + i] = SoftwareGl.nextBuffer++ }
        @JvmStatic @Implementation fun glGenFramebuffers(n: Int, fbos: IntArray, offset: Int) { for (i in 0 until n) fbos[offset + i] = SoftwareGl.nextFbo++ }
        @JvmStatic @Implementation fun glGenRenderbuffers(n: Int, rbos: IntArray, offset: Int) { for (i in 0 until n) rbos[offset + i] = SoftwareGl.nextRbo++ }
        @JvmStatic @Implementation fun glGenTextures(n: Int, texs: IntArray, offset: Int) { for (i in 0 until n) texs[offset + i] = SoftwareGl.nextTex++ }
        @JvmStatic @Implementation fun glGetFramebufferAttachmentParameteriv(target: Int, attachment: Int, pname: Int, params: IntArray, offset: Int) {
            params[offset] = if (pname == GLES30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME) {
                val fbo = if (target == GLES30.GL_READ_FRAMEBUFFER) SoftwareGl.readFbo else SoftwareGl.drawFbo
                SoftwareGl.framebuffers[fbo] ?: 0
            } else 0
        }
        @JvmStatic @Implementation fun glGetIntegerv(pname: Int, params: IntArray, offset: Int) {
            when (pname) {
                GLES30.GL_DRAW_FRAMEBUFFER_BINDING -> params[offset] = SoftwareGl.drawFbo
                GLES30.GL_READ_FRAMEBUFFER_BINDING -> params[offset] = SoftwareGl.readFbo
                GLES30.GL_VIEWPORT -> { params[offset] = SoftwareGl.viewport[0]; params[offset + 1] = SoftwareGl.viewport[1]; params[offset + 2] = SoftwareGl.viewport[2]; params[offset + 3] = SoftwareGl.viewport[3] }
                GLES30.GL_TEXTURE_BINDING_2D -> params[offset] = SoftwareGl.boundTextures[SoftwareGl.activeUnit] ?: 0
                GLES30.GL_ARRAY_BUFFER_BINDING -> params[offset] = SoftwareGl.readBuffer
                GLES30.GL_RENDERBUFFER_BINDING -> params[offset] = SoftwareGl.currentRbo
                GLES30.GL_UNPACK_ALIGNMENT -> params[offset] = 4
                GLES30.GL_MAX_SAMPLES -> params[offset] = 4
                GLES30.GL_DEPTH_FUNC -> params[offset] = GLES30.GL_LEQUAL
                GLES30.GL_FRONT_FACE -> params[offset] = GLES30.GL_CCW
                GLES30.GL_CULL_FACE_MODE -> params[offset] = GLES30.GL_BACK
                else -> params[offset] = 0
            }
        }
        @JvmStatic @Implementation fun glGetProgramiv(program: Int, pname: Int, params: IntArray, offset: Int) {
            if (pname == GLES30.GL_LINK_STATUS) params[offset] = 1
        }
        @JvmStatic @Implementation fun glGetShaderiv(shader: Int, pname: Int, params: IntArray, offset: Int) {
            if (pname == GLES30.GL_COMPILE_STATUS) params[offset] = 1
        }
        @JvmStatic @Implementation fun glGetUniformLocation(program: Int, name: String): Int = SoftwareGl.uniformLocation(program, name)
        @JvmStatic @Implementation fun glLinkProgram(program: Int) { SoftwareGl.linkProgram(program) }
        @JvmStatic @Implementation fun glPixelStorei(pname: Int, param: Int) {}
        @JvmStatic @Implementation fun glRenderbufferStorage(target: Int, internalformat: Int, width: Int, height: Int) {
            SoftwareGl.renderbuffers[SoftwareGl.currentRbo] = width * height
        }
        @JvmStatic @Implementation fun glShaderSource(shader: Int, source: String) { SoftwareGl.shaderSource[shader] = source }
        @JvmStatic @Implementation fun glTexImage2D(target: Int, level: Int, internalformat: Int, width: Int, height: Int, border: Int, format: Int, type: Int, pixels: Buffer?) {
            SoftwareGl.texImage2D(internalformat, width, height, pixels)
        }
        @JvmStatic @Implementation fun glTexParameteri(target: Int, pname: Int, param: Int) {}
        @JvmStatic @Implementation fun glTexSubImage2D(target: Int, level: Int, xoffset: Int, yoffset: Int, width: Int, height: Int, format: Int, type: Int, pixels: Buffer?) {
            SoftwareGl.texSubImage2D(xoffset, yoffset, width, height, format, type, pixels)
        }
        @JvmStatic @Implementation fun glUniform1f(location: Int, v0: Float) { SoftwareGl.setUniform(location, floatArrayOf(v0)) }
        @JvmStatic @Implementation fun glUniform1i(location: Int, v0: Int) { SoftwareGl.setUniform(location, floatArrayOf(v0.toFloat())) }
        @JvmStatic @Implementation fun glUniform2f(location: Int, v0: Float, v1: Float) { SoftwareGl.setUniform(location, floatArrayOf(v0, v1)) }
        @JvmStatic @Implementation fun glUniform2fv(location: Int, count: Int, value: FloatArray, offset: Int) { SoftwareGl.setUniform2Array(location, count, value, offset) }
        @JvmStatic @Implementation fun glUniform4f(location: Int, v0: Float, v1: Float, v2: Float, v3: Float) { SoftwareGl.setUniform(location, floatArrayOf(v0, v1, v2, v3)) }
        @JvmStatic @Implementation fun glUniformMatrix4fv(location: Int, count: Int, transpose: Boolean, value: FloatArray, offset: Int) {}
        @JvmStatic @Implementation fun glUniform3f(location: Int, v0: Float, v1: Float, v2: Float) {}
        @JvmStatic @Implementation fun glUniform3fv(location: Int, count: Int, value: FloatArray, offset: Int) {}
        @JvmStatic @Implementation fun glUniform1fv(location: Int, count: Int, value: FloatArray, offset: Int) {}
        @JvmStatic @Implementation fun glUniform4fv(location: Int, count: Int, value: FloatArray, offset: Int) {}
        @JvmStatic @Implementation fun glFrontFace(mode: Int) {}
        @JvmStatic @Implementation fun glCullFace(mode: Int) {}
        @JvmStatic @Implementation fun glUseProgram(program: Int) { SoftwareGl.currentProgram = program }
        @JvmStatic @Implementation fun glVertexAttribPointer(index: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int) {}
        @JvmStatic @Implementation fun glViewport(x: Int, y: Int, width: Int, height: Int) { SoftwareGl.viewport = intArrayOf(x, y, width, height) }
    }
}

@Implements(GLES30::class)
class SoftwareGles30Shadow() {
    companion object {
        @JvmStatic @Implementation fun glBindVertexArray(array: Int) { SoftwareGl.currentVao = array }
        @JvmStatic @Implementation fun glDeleteVertexArrays(n: Int, arrays: IntArray, offset: Int) {}
        @JvmStatic @Implementation fun glGenVertexArrays(n: Int, arrays: IntArray, offset: Int) { for (i in 0 until n) arrays[offset + i] = SoftwareGl.nextVao++ }
        @JvmStatic @Implementation fun glBlitFramebuffer(sx0: Int, sy0: Int, sx1: Int, sy1: Int, dx0: Int, dy0: Int, dx1: Int, dy1: Int, mask: Int, filter: Int) {
            SoftwareGl.blit(sx0, sy0, sx1, sy1, dx0, dy0, dx1, dy1)
        }
        @JvmStatic @Implementation fun glInvalidateFramebuffer(target: Int, numAttachments: Int, attachments: IntArray, offset: Int) {
            SoftwareGl.invalidated.add(SoftwareGl.drawFbo)
        }
    }
}
