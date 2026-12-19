package com.example.engine.render

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Opt-in, compact-support inverse sampling for exaggerated facial expressions.
 * No textures, no passes, no allocation in the pixel loop. Coordinates are
 * face-width units in a roll-aware, aspect-correct face basis.
 */
internal class CartoonWarp {
    companion object {
        const val REGION_COUNT = 7
        fun strength(params: Map<String, Float>): Float =
            (params["cartoonStrength"] ?: 0f).takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f

        // f(t)=t+c*t*(1-smoothstep(0,1,t)); identity and unit derivative at support edge.
        // For 0.45 <= scale <= 2.5 its derivative is strictly positive.
        fun axisSource(d: Float, radius: Float, scale: Float): Float {
            val t = abs(d) / radius
            if (t >= 1f) return d
            return d * (1f + (1f / scale - 1f) * taper(t))
        }

        private fun taper(t: Float): Float {
            val q = t.coerceIn(0f, 1f)
            return 1f - q * q * (3f - 2f * q)
        }
    }

    val frame = FloatArray(4) // origin UV, aspect, physical face width
    val axes = FloatArray(4) // orthonormal X and Y axes in aspect-correct units
    val oval = FloatArray(4) // local cx, cy, rx, ry
    val regions = FloatArray(REGION_COUNT * 4)
    val scales = FloatArray(REGION_COUNT * 2)
    // Mouth-local distance and seam geometry; opt-in, reset every prepare.
    val mouthGeometry = FloatArray(4) // half-width, inner upper Y, inner lower Y, enabled
    val mouthProfile = FloatArray(4) // upper volume, lower volume, corner lift, reserved
    var ready = false
        private set

    fun prepare(aspect: Float, params: Map<String, Float>, landmark: (Int) -> FloatArray?): Boolean {
        ready = false
        mouthGeometry.fill(0f)
        mouthProfile.fill(0f)
        if (!aspect.isFinite() || aspect <= 0f || strength(params) <= 0f) return false
        fun point(id: Int): FloatArray? = landmark(id)?.takeIf {
            it.size >= 2 && it[0].isFinite() && it[1].isFinite()
        }
        fun mid(a: FloatArray, b: FloatArray) = floatArrayOf((a[0]+b[0])*0.5f, (a[1]+b[1])*0.5f)
        val l = mid(point(33) ?: return false, point(133) ?: return false)
        val r = mid(point(263) ?: return false, point(362) ?: return false)
        val chin = point(152) ?: return false
        val brow = point(10) ?: return false
        val cheekL = point(234) ?: return false
        val cheekR = point(454) ?: return false
        val nose = mid(point(4) ?: return false, point(6) ?: return false)
        val mouthLeft = point(61) ?: return false
        val mouthRight = point(291) ?: return false
        val mouth = mid(mouthLeft, mouthRight)
        val cheekArtL = point(50) ?: return false
        val cheekArtR = point(280) ?: return false
        val origin = mid(l,r)
        val dx = (r[0]-l[0])*aspect
        val dy = r[1]-l[1]
        val eyeDist = hypot(dx,dy)
        if (eyeDist < 0.008f) return false
        val ex = dx / eyeDist
        val ey = dy / eyeDist
        var yx = -ey
        var yy = ex
        if ((chin[0]-origin[0])*aspect*yx + (chin[1]-origin[1])*yy < 0f) {
            yx = -yx; yy = -yy
        }
        val width = abs((cheekR[0]-cheekL[0])*aspect*ex + (cheekR[1]-cheekL[1])*ey)
        if (width < 0.035f || eyeDist/width !in 0.16f..0.8f) return false
        frame[0]=origin[0]; frame[1]=origin[1]; frame[2]=aspect; frame[3]=width
        axes[0]=ex; axes[1]=ey; axes[2]=yx; axes[3]=yy
        fun local(p: FloatArray): FloatArray {
            val x=(p[0]-origin[0])*aspect/width
            val y=(p[1]-origin[1])/width
            return floatArrayOf(x*ex+y*ey,x*yx+y*yy)
        }
        val pL = local(cheekL); val pR = local(cheekR)
        val top = local(brow); val bottom = local(chin)
        val height = bottom[1]-top[1]
        if (height !in 0.5f..2.5f) return false
        oval[0]=(pL[0]+pR[0])*0.5f
        oval[1]=(top[1]+bottom[1])*0.5f
        oval[2]=0.54f
        oval[3]=height*0.54f
        fun scale(name: String): Float =
            (params[name] ?: 1f).takeIf { it.isFinite() }?.coerceIn(0.45f,2.5f) ?: 1f
        fun region(index:Int, p:FloatArray, rx:Float, ry:Float, sx:Float, sy:Float) {
            regions[index*4]=p[0]; regions[index*4+1]=p[1]
            regions[index*4+2]=rx; regions[index*4+3]=ry
            scales[index*2]=sx; scales[index*2+1]=sy
        }
        val m=local(mouth)
        val no=local(nose)
        val le=local(l); val re=local(r)
        val cl=local(cheekArtL); val cr=local(cheekArtR)
        // Apply broad features before the smaller details; support is finite.
        region(0, mid(m,bottom), 0.40f, min(0.38f,height*0.29f), 1f,scale("lowerFaceScale"))
        region(1, cl, 0.25f,0.23f,scale("cheekScale"),scale("cheekScale"))
        region(2, cr, 0.25f,0.23f,scale("cheekScale"),scale("cheekScale"))
        region(3, no, 0.19f,0.23f,scale("noseScaleX"),scale("noseScaleY"))
        region(4, m, 0.40f,0.17f,scale("mouthScaleX"),scale("lipScaleY"))
        fun profile(key: String): Float = (params[key] ?: 0f)
            .takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val upperVolume = profile("upperLipVolume")
        val lowerVolume = profile("lowerLipVolume")
        val smileLift = profile("smileCornerLift")
        if (upperVolume > 0f || lowerVolume > 0f || smileLift > 0f) {
            // Outer and inner lip centres, in the same roll-aware coordinate space.
            val outerTop = point(0)?.let { local(it)[1] - m[1] }
            val innerTop = point(13)?.let { local(it)[1] - m[1] }
            val innerBottom = point(14)?.let { local(it)[1] - m[1] }
            val outerBottom = point(17)?.let { local(it)[1] - m[1] }
            val half = abs(local(mouthRight)[0] - local(mouthLeft)[0]) * 0.5f
            // Missing/unreliable lip geometry disables only the extra shaping.
            if (outerTop != null && innerTop != null && innerBottom != null && outerBottom != null &&
                outerTop <= min(innerTop, innerBottom) + 0.015f &&
                innerTop <= innerBottom + 0.015f && max(innerTop, innerBottom) <= outerBottom + 0.015f &&
                half in 0.06f..0.30f && innerTop > -0.15f && innerBottom < 0.15f &&
                outerBottom - outerTop in 0.015f..0.32f) {
                // Expand support for an open mouth, but keep away from the eye region.
                regions[4*4+3] = max(0.17f, max(abs(outerTop), abs(outerBottom))*1.5f)
                    .coerceAtMost(0.24f)
                mouthGeometry[0] = half
                val seam = (innerTop + innerBottom)*0.5f
                // Tiny tracker crossings on closed lips collapse to the seam instead of toggling.
                mouthGeometry[1] = min(innerTop, seam)
                mouthGeometry[2] = max(innerBottom, seam)
                mouthGeometry[3] = 1f
                mouthProfile[0] = upperVolume
                mouthProfile[1] = lowerVolume
                mouthProfile[2] = smileLift
            }
        }
        val eyeRx=(eyeDist/width*0.59f).coerceIn(0.15f,0.27f)
        region(5, le, eyeRx,0.20f,scale("eyeScaleX"),scale("eyeScaleY"))
        region(6, re, eyeRx,0.20f,scale("eyeScaleX"),scale("eyeScaleY"))
        ready = true
        return true
    }

    /** Inverse Y mapping: lift corners, then add volume outside the inner-lip opening.
     * All offsets fade to identity at the region boundary. Face-local Y points toward chin.
     */
    internal fun mouthSourceY(dx: Float, dy: Float, ndx: Float, rx: Float, ry: Float,
                             sy: Float, w: Float): Float {
        if (mouthGeometry[3] <= 0f) return axisSource(dy, ry, sy)
        val ratio = abs(ndx) / mouthGeometry[0]
        val side = taper(abs(dx) / rx)
        val corner = (1f - taper(ratio / 0.85f)) * taper((ratio - 1f) / 0.65f)
        // Positive inverse Y displacement means the output corner moves upward.
        val lift = 0.28f * ry * mouthProfile[2] * w * side * corner
        var y = axisSource(dy + lift * taper(abs(dy) / ry), ry, sy)
        val center = taper(ratio / 1.25f) * side * w
        val top = mouthGeometry[1]
        val bottom = mouthGeometry[2]
        if (y < top) {
            y = top + axisSource(y - top, max(0.02f, ry + top),
                1f + mouthProfile[0] * center)
        } else if (y > bottom) {
            y = bottom + axisSource(y - bottom, max(0.02f, ry - bottom),
                1f + mouthProfile[1] * center)
        }
        return y
    }

    /** Inverse sample UV. Strength changes geometry, not a double-exposed RGB blend. */
    fun sample(u: Float,v: Float,strength: Float,out: FloatArray) {
        out[0]=u; out[1]=v
        if (!ready || strength <= 0f) return
        val tx=(u-frame[0])*frame[2]/frame[3]
        val ty=(v-frame[1])/frame[3]
        var x=tx*axes[0]+ty*axes[1]
        var y=tx*axes[2]+ty*axes[3]
        val d=hypot((x-oval[0])/oval[2],(y-oval[1])/oval[3])
        if (d>=1f) return
        val w=strength.coerceIn(0f,1f)*taper((d-0.70f)/0.30f)
        for (i in 0 until REGION_COUNT) {
            val a=i*4
            val k=i*2
            val dx=x-regions[a]; val dy=y-regions[a+1]
            val rx=regions[a+2]; val ry=regions[a+3]
            if (abs(dx)>=rx || abs(dy)>=ry) continue
            val sx=1f+(scales[k]-1f)*w*taper(abs(dy)/ry)
            val ndx=axisSource(dx,rx,sx)
            val sy=1f+(scales[k+1]-1f)*w*taper(abs(ndx)/rx)
            x=regions[a]+ndx
            y=regions[a+1]+if (i == 4) mouthSourceY(dx,dy,ndx,rx,ry,sy,w)
                else axisSource(dy,ry,sy)
        }
        out[0]=(frame[0]+(x*axes[0]+y*axes[2])*frame[3]/frame[2]).coerceIn(0f,1f)
        out[1]=(frame[1]+(x*axes[1]+y*axes[3])*frame[3]).coerceIn(0f,1f)
    }

    /** Axis-aligned conservative screen bounds of the rotated support ellipse. */
    fun bounds(out: FloatArray) {
        val u=frame[0]+(oval[0]*axes[0]+oval[1]*axes[2])*frame[3]/frame[2]
        val v=frame[1]+(oval[0]*axes[1]+oval[1]*axes[3])*frame[3]
        val ru=hypot(oval[2]*axes[0],oval[3]*axes[2])*frame[3]/frame[2]
        val rv=hypot(oval[2]*axes[1],oval[3]*axes[3])*frame[3]
        out[0]=max(0f,u-ru); out[1]=max(0f,v-rv)
        out[2]=min(1f,u+ru); out[3]=min(1f,v+rv)
    }
}
