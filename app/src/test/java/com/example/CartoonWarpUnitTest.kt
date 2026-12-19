package com.example

import com.example.engine.render.CartoonWarp
import com.example.engine.render.PostRenderer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CartoonWarpUnitTest {
    private val params = mapOf(
        "cartoonStrength" to 1f, "eyeScaleX" to 2.15f, "eyeScaleY" to 2.4f,
        "noseScaleX" to 0.66f, "noseScaleY" to 0.74f, "mouthScaleX" to 1.85f,
        "lipScaleY" to 1.45f, "cheekScale" to 1.4f, "lowerFaceScale" to 0.78f
    )

    private fun points() = mapOf(
        33 to floatArrayOf(.29f,.40f), 133 to floatArrayOf(.43f,.40f),
        263 to floatArrayOf(.71f,.40f), 362 to floatArrayOf(.57f,.40f),
        152 to floatArrayOf(.50f,.71f), 10 to floatArrayOf(.50f,.20f),
        234 to floatArrayOf(.19f,.47f), 454 to floatArrayOf(.81f,.47f),
        4 to floatArrayOf(.50f,.49f), 6 to floatArrayOf(.50f,.43f),
        61 to floatArrayOf(.38f,.59f), 291 to floatArrayOf(.62f,.59f),
        50 to floatArrayOf(.33f,.50f), 280 to floatArrayOf(.67f,.50f)
    )
    @Test fun axisIsStrictlyMonotonicAcrossSupportedScales() {
        for (i in 0..41) {
            val scale=.45f+i*.05f
            var prev=-1f
            for(j in 1..2000) {
                val d=-1f+j*.001f
                val actual=CartoonWarp.axisSource(d,1f,scale)
                assertTrue(actual>prev)
                prev=actual
            }
            assertEquals(1f,prev,1e-5f)
        }
    }
    @Test fun missingLandmarksAndZeroStrengthReturnIdentity() {
        val w=CartoonWarp(); val out=FloatArray(2)
        assertFalse(w.prepare(.65f,params){null})
        w.sample(.37f,.42f,1f,out)
        assertArrayEquals(floatArrayOf(.37f,.42f),out,0f)
        val lm=points()
        assertTrue(w.prepare(.65f,params){lm[it]})
        w.sample(.37f,.42f,0f,out)
        assertArrayEquals(floatArrayOf(.37f,.42f),out,0f)
        w.sample(.05f,.05f,1f,out)
        assertArrayEquals(floatArrayOf(.05f,.05f),out,0f)
        assertFalse(w.prepare(.65f,params){null})
        assertFalse(w.ready)
    }
    @Test fun mirrorProducesMirroredSample() {
        val lm=points();val a=CartoonWarp();val b=CartoonWarp()
        assertTrue(a.prepare(.65f,params){lm[it]})
        assertTrue(b.prepare(.65f,params){lm[it]?.let{floatArrayOf(1f-it[0],it[1])}})
        val p=FloatArray(2);val q=FloatArray(2)
        for (x in 0..20) for(y in 0..20){
            val u=x/20f;val v=y/20f
            a.sample(u,v,1f,p);b.sample(1f-u,v,1f,q)
            assertEquals(1f-p[0],q[0],1e-5f)
            assertEquals(p[1],q[1],1e-5f)
        }
    }
    @Test fun allNeutralScalesAreIdentity() {
        val lm=points(); val w=CartoonWarp()
        assertTrue(w.prepare(.65f,mapOf("cartoonStrength" to 1f)){lm[it]})
        val p=FloatArray(2)
        for(x in 0..20) for(y in 0..20) {
            val u=x/20f;val v=y/20f
            w.sample(u,v,1f,p)
            assertTrue(abs(p[0]-u)<1e-5f && abs(p[1]-v)<1e-5f)
        }
    }
    @Test fun legacyDefaultsRemainUnchangedAndOptInIsValidated() {
        assertEquals(setOf("jawSlim","eyeEnlarge","noseSlim","chinVLine","radiusFW","intensity"),
            PostRenderer.getDefaultParamsForEffect("warp").keys)
        assertTrue("post.warp@2" in PostRenderer.getCapabilities())
        val node=JSONObject().apply {put("id","cartoon")
        put("type","post")
        put("effect","warp") }
        node.put("params",JSONObject().apply {put("eyeScaleX",2.15) })
        assertFalse(PostRenderer.validatePostNode(node,null).isValid)
        node.put("params",JSONObject().apply {put("cartoonStrength",1.0)
        put("eyeScaleX",2.15) })
        assertTrue(PostRenderer.validatePostNode(node,null).isValid)
        node.put("mask","\$mask:skin")
        assertFalse(PostRenderer.validatePostNode(node,null).isValid)
    }
}
