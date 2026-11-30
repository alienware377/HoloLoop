package com.alienware377.hololoop.kiosk

import com.alienware377.hololoop.model.DepthCurve
import com.alienware377.hololoop.model.Look
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthCurvePrefsTest {
    @Test fun aLookWithoutTheCurveIsTheStraightLineSwitchedOff() {
        // settings saved before the depth curve existed
        val old = """{"depthiness":0.4,"focus":0.6,"fit":"fill","zoom":1.2,"iterations":24,"edgeFix":3,"outline":5,"followPerson":50}"""
        val l = LoopPrefs.lookFrom(old)
        assertEquals(Look(depthiness = 0.4f, focus = 0.6f, fill = true, zoom = 1.2f, iterations = 24, edgeFix = 3, outline = 5, followPerson = 50), l)
        assertFalse(l.depthCurveOn)
        assertEquals(DepthCurve.IDENTITY, l.depthCurve)
        assertEquals(Look(), LoopPrefs.lookFrom(null))
        assertEquals(Look(), LoopPrefs.lookFrom("not json"))
    }

    @Test fun theCurveSurvivesStoringAndReading() {
        val pts = DepthCurve.PRESETS[3].points
        val l = Look(depthCurveOn = true, depthCurve = pts)
        val back = LoopPrefs.lookFrom(LoopPrefs.lookJson(l))
        assertEquals(l, back)
        assertTrue(back.depthCurveOn)
        assertEquals(pts, back.depthCurve)
        // switched off keeps the dots
        val off = LoopPrefs.lookFrom(LoopPrefs.lookJson(l.copy(depthCurveOn = false)))
        assertFalse(off.depthCurveOn)
        assertEquals(pts, off.depthCurve)
    }

    @Test fun theCurveFromThePcIsRead() {
        val s = """{"depthiness":0.32,"depthCurve":{"on":true,"pts":[250,285,330,395,490,620,750,875,1000]}}"""
        val l = LoopPrefs.lookFrom(s)
        assertTrue(l.depthCurveOn)
        assertEquals(DepthCurve.PRESETS[1].points, l.depthCurve)
    }

    @Test fun aBrokenCurveFallsBackToTheStraightLine() {
        for (bad in listOf(
            """{"depthCurve":{"on":true,"pts":[1,2,3]}}""",
            """{"depthCurve":{"on":true}}""",
            """{"depthCurve":"x"}""",
            """{"depthCurve":{"on":true,"pts":["a",1,2,3,4,5,6,7,8]}}""",
        )) {
            val l = LoopPrefs.lookFrom(bad)
            assertEquals(bad, DepthCurve.IDENTITY, l.depthCurve)
        }
    }

    @Test fun dotsOutOfOrderOrRangeAreTidied() {
        val l = LoopPrefs.lookFrom("""{"depthCurve":{"on":true,"pts":[-20,500,400,300,2000,600,700,800,900]}}""")
        assertEquals(listOf(0, 500, 500, 500, 1000, 1000, 1000, 1000, 1000), l.depthCurve)
        // whole numbers only
        assertEquals(listOf(0, 125, 250, 375, 501, 625, 750, 875, 1000),
            LoopPrefs.lookFrom("""{"depthCurve":{"pts":[0,125,250,375,500.6,625,750,875,1000]}}""").depthCurve)
    }

    @Test fun anOldPhoneIgnoresTheField() {
        // what an older app does: reads only the keys it knows, so the extra one is harmless to the other settings
        val j = JSONObject(LoopPrefs.lookJson(Look(depthCurveOn = true, depthCurve = DepthCurve.PRESETS[2].points)))
        assertEquals(0.32, j.getDouble("depthiness"), 1e-6)
        assertTrue(j.has("depthCurve"))
        assertEquals(DepthCurve.N, j.getJSONObject("depthCurve").getJSONArray("pts").length())
    }
}
