package com.example

import com.example.engine.render.CartoonWarp
import com.example.engine.render.PostRenderer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CartoonMouthV3UnitTest {
    private val p = mapOf("cartoonStrength" to 1f, "eyeScaleX" to 2.15f,
        "eyeScaleY" to 2.4f, "mouthScaleX" to 2.15f, "lipScaleY" to 1.85f,
        "upperLipVolume" to .35f, "lowerLipVolume" to .50f, "smileCornerLift" to .65f)
    private fun points(open: Boolean = false) = mapOf(
        33 to floatArrayOf(.29f,.40f), 133 to floatArrayOf(.43f,.40f),
        263 to floatArrayOf(.71f,.40f), 362 to floatArrayOf(.57f,.40f),
        152 to floatArrayOf(.50f,.71f), 10 to floatArrayOf(.50f,.20f),
        234 to floatArrayOf(.19f,.47f), 454 to floatArrayOf(.81f,.47f),
        4 to floatArrayOf(.50f,.49f), 6 to floatArrayOf(.50f,.43f),
        61 to floatArrayOf(.38f,.59f), 291 to floatArrayOf(.62f,.59f),
        50 to floatArrayOf(.33f,.50f), 280 to floatArrayOf(.67f,.50f),
        0 to floatArrayOf(.50f,.57f), 13 to floatArrayOf(.50f,.585f),
        14 to floatArrayOf(.50f,if (open) .625f else .595f),
        17 to floatArrayOf(.50f,if (open) .64f else .61f)
    )

    @Test fun volumeAndSmileHaveIndependentDirections() {
        val w=CartoonWarp()
        val lm=points()
        assertTrue(w.prepare(.65f,p){lm[it]})
        assertEquals(1f,w.mouthGeometry[3],0f)
        val top=w.mouthGeometry[1]; val bottom=w.mouthGeometry[2]
        val r=w.regions[19]
        fun sample(x: Float,y: Float)=w.mouthSourceY(x,y,x,.4f,r,1f,1f)
        assertTrue(sample(0f,top-.03f)>top-.03f)
        assertTrue(sample(0f,bottom+.03f)<bottom+.03f)
        assertEquals((top+bottom)*.5f,sample(0f,(top+bottom)*.5f),1e-6f)
        val corner=w.mouthGeometry[0]
        assertTrue(sample(corner,0f)>0f)
        assertEquals(sample(-corner,0f),sample(corner,0f),1e-6f)
        assertEquals(.06f,sample(.4f,.06f),1e-6f)
    }

    @Test fun oldProfilesAndMissingLipPointsNeverReuseNewState() {
        val lm=points(); val w=CartoonWarp()
        assertTrue(w.prepare(.65f,p){lm[it]})
        assertEquals(1f,w.mouthGeometry[3],0f)
        val old=p.filterKeys{it !in setOf("upperLipVolume","lowerLipVolume","smileCornerLift")}
        val a=FloatArray(2);val b=FloatArray(2)
        assertTrue(w.prepare(.65f,old){lm[it]})
        assertEquals(0f,w.mouthGeometry[3],0f)
        w.sample(.55f,.60f,1f,a)
        assertTrue(w.prepare(.65f,p){if (it == 13) null else lm[it]})
        assertEquals(0f,w.mouthGeometry[3],0f)
        w.sample(.55f,.60f,1f,b)
        assertArrayEquals(a,b,1e-6f)
    }

    @Test fun openMouthAndMirrorRemainFinite() {
        val lm=points(true);val a=CartoonWarp();val b=CartoonWarp()
        assertTrue(a.prepare(.65f,p){lm[it]})
        assertTrue(b.prepare(.65f,p){lm[it]?.let{v->floatArrayOf(1f-v[0],v[1])}})
        assertEquals(1f,a.mouthGeometry[3],0f)
        val x=FloatArray(2);val y=FloatArray(2)
        for(i in 0..40) for(j in 0..40){
            a.sample(i/40f,j/40f,1f,x)
            b.sample(1f-i/40f,j/40f,1f,y)
            assertTrue(x.all{it.isFinite()})
            assertEquals(1f-x[0],y[0],1e-5f)
            assertEquals(x[1],y[1],1e-5f)
        }
    }

    @Test fun capabilityAndOptInValidation() {
        assertTrue("post.warp@3" in PostRenderer.getCapabilities())
        val node=JSONObject().apply {put("id","smile")
        put("type","post")
        put("effect","warp") }
        node.put("params",JSONObject().apply {put("smileCornerLift",.65) })
        assertFalse(PostRenderer.validatePostNode(node,null).isValid)
        node.put("params",JSONObject().apply {put("cartoonStrength",1.0)
        put("smileCornerLift",.65) })
        assertTrue(PostRenderer.validatePostNode(node,null).isValid)
        node.put("params",JSONObject().apply {put("cartoonStrength",1.0)
        put("smileCornerLift",1.1) })
        assertFalse(PostRenderer.validatePostNode(node,null).isValid)
    }
}
