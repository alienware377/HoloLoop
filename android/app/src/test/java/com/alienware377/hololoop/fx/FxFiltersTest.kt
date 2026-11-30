package com.alienware377.hololoop.fx

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random

class FxFiltersTest {

    // ------------------------------------------------------------------ curves

    @Test fun identityCurveIsAStraightLine() {
        val ys = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)
        for (i in 0..1000) {
            val x = i / 1000f
            assertEquals(x, FxMath.curveAt(ys, x), 1e-6f)
        }
        val id = intArrayOf(0, 25, 50, 75, 100)
        val lut = FxMath.bakeCurves(id, id, id, id)
        for (i in 0 until 256) for (c in 0..2) assertEquals(i, lut[i * 4 + c].toInt() and 0xFF)
    }

    @Test fun curvePassesThroughItsPoints() {
        val ys = floatArrayOf(0.1f, 0.2f, 0.6f, 0.7f, 0.95f)
        for (i in ys.indices) assertEquals(ys[i], FxMath.curveAt(ys, FxMath.CURVE_X[i]), 1e-6f)
    }

    @Test fun curveNeverOvershootsItsPoints() {
        val rnd = Random(7)
        repeat(2000) {
            val ys = FloatArray(5) { rnd.nextInt(0, 101) / 100f }
            if (it % 3 == 0) ys.sort()   // plenty of rising curves too
            val m = FxMath.curveTangents(ys)
            for (k in 0 until 4) {
                val lo = minOf(ys[k], ys[k + 1]); val hi = maxOf(ys[k], ys[k + 1])
                var prev = FxMath.curveAt(ys, m, FxMath.CURVE_X[k])
                for (s in 1..50) {
                    val x = FxMath.CURVE_X[k] + (FxMath.CURVE_X[k + 1] - FxMath.CURVE_X[k]) * s / 50f
                    val y = FxMath.curveAt(ys, m, x)
                    assertTrue("curve ${ys.toList()} leaves [$lo, $hi] at $x: $y", y >= lo - 1e-5f && y <= hi + 1e-5f)
                    // each piece only goes one way
                    if (ys[k + 1] >= ys[k]) assertTrue(y >= prev - 1e-5f) else assertTrue(y <= prev + 1e-5f)
                    prev = y
                }
            }
        }
    }

    @Test fun steepCurveStaysMonotone() {
        // a near step, the classic case where a plain cubic spline rings
        val ys = floatArrayOf(0f, 0f, 0.05f, 1f, 1f)
        var prev = -1f
        for (i in 0..400) {
            val y = FxMath.curveAt(ys, i / 400f)
            assertTrue(y >= prev - 1e-6f && y in 0f..1f)
            prev = y
        }
    }

    @Test fun masterCurveRunsBeforeTheChannels() {
        val id = intArrayOf(0, 25, 50, 75, 100)
        val dark = intArrayOf(0, 15, 35, 60, 100)
        val lut = FxMath.bakeCurves(dark, id, id, intArrayOf(0, 0, 0, 0, 0))
        val mid = 128
        val want = (FxMath.curveAt(floatArrayOf(0f, .15f, .35f, .6f, 1f), mid / 255f) * 255f + 0.5f).toInt()
        assertEquals(want, lut[mid * 4].toInt() and 0xFF)
        assertEquals(0, lut[mid * 4 + 2].toInt() and 0xFF)
    }

    @Test fun curvePresetsAreFoundAgain() {
        for ((i, p) in FxDefs.CURVE_PRESETS.withIndex()) {
            val s = FxState().withAll(p.values)
            assertEquals(i, FxDefs.curvePresetOf(s))
        }
        assertEquals(0, FxDefs.curvePresetOf(FxState()))
        assertEquals(-1, FxDefs.curvePresetOf(FxState().with("curve_red_50", 60)))
        // "None" leaves nothing stored, so the curves are off
        assertTrue(FxDefs.CURVE_KEYS.none { it in FxState().withAll(FxDefs.CURVE_PRESETS[0].values).active })
    }

    // ------------------------------------------------------------------ HSL

    @Test fun bandWeightsAddUpToOneEverywhere() {
        var h = 0f
        while (h < 360f) {
            var sum = 0f
            for (i in FxMath.BAND_DEG.indices) {
                val w = FxMath.bandWeight(i, h)
                assertTrue(w in 0f..1f)
                sum += w
            }
            assertEquals("at hue $h", 1f, sum, 1e-5f)
            h += 0.25f
        }
    }

    @Test fun bandWeightsAreSmooth() {
        for (i in FxMath.BAND_DEG.indices) {
            assertEquals(1f, FxMath.bandWeight(i, FxMath.BAND_DEG[i]), 1e-6f)
            var h = 0f
            while (h < 360f) {
                // no jumps: a tenth of a degree never moves a weight by more than a little
                assertTrue(abs(FxMath.bandWeight(i, h + 0.1f) - FxMath.bandWeight(i, h)) < 0.01f)
                h += 0.1f
            }
        }
        // each band reaches only as far as its neighbours' centres
        assertEquals(0f, FxMath.bandWeight(0, 60f), 1e-6f)
        assertEquals(0f, FxMath.bandWeight(3, 60f), 1e-6f)
        assertEquals(0f, FxMath.bandWeight(0, 180f), 1e-6f)
    }

    @Test fun hslAtDefaultsChangesNothing() {
        val zero = Array(8) { FloatArray(3) }
        val rnd = Random(3)
        repeat(500) {
            val c = FloatArray(3) { rnd.nextFloat() }
            assertArrayEquals(c, FxMath.applyHsl(c, zero), 0f)
        }
        val s = FxState()
        assertTrue(FxDefs.BAND_KEYS.none { it in s.active })
        assertFalse(s.anySet)
    }

    @Test fun hslLeavesGreysAlone() {
        val all = Array(8) { floatArrayOf(1f, 1f, -1f) }
        for (g in listOf(0f, 0.1f, 0.5f, 0.9f, 1f)) {
            val c = floatArrayOf(g, g, g)
            assertArrayEquals(c, FxMath.applyHsl(c, all), 0f)
        }
    }

    @Test fun hslRedBandMovesRedsOnly() {
        val bands = Array(8) { FloatArray(3) }
        bands[0] = floatArrayOf(1f, 0f, 0f)          // red hue up, towards orange
        val red = FxMath.applyHsl(floatArrayOf(0.9f, 0.1f, 0.1f), bands)
        assertTrue(red[1] > 0.2f)
        val blue = floatArrayOf(0.1f, 0.2f, 0.9f)
        assertArrayEquals(blue, FxMath.applyHsl(blue, bands), 1e-6f)
        bands[0] = floatArrayOf(0f, -1f, 0f)         // no red at all
        val grey = FxMath.applyHsl(floatArrayOf(0.9f, 0.1f, 0.1f), bands)
        assertEquals(grey[0], grey[1], 1e-5f)
    }

    @Test fun hslDesaturatingKeepsTheBrightness() {
        val rnd = Random(7)
        repeat(300) {
            val c = FloatArray(3) { rnd.nextFloat() }
            if (FxMath.rgbToHsv(c)[1] < 0.3f) return@repeat
            val none = Array(8) { floatArrayOf(0f, -1f, 0f) }
            val out = FxMath.applyHsl(c, none)
            assertEquals(FxMath.luma(c), FxMath.luma(out), 0.03f)
        }
        // pure blue goes to a dark grey, not to white
        val blue = Array(8) { FloatArray(3) }.also { it[5] = floatArrayOf(0f, -1f, 0f) }
        val b = FxMath.applyHsl(floatArrayOf(0f, 0f, 1f), blue)
        assertTrue(b[0] < 0.2f && abs(b[0] - b[2]) < 0.01f)
    }

    @Test fun hslLighterKeepsTheColour() {
        val red = Array(8) { FloatArray(3) }.also { it[0] = floatArrayOf(0f, 0f, 1f) }
        val c = floatArrayOf(0.25f, 0.03f, 0.03f)
        val out = FxMath.applyHsl(c, red)
        assertTrue(out[0] > 0.4f)
        assertTrue(FxMath.rgbToHsv(out)[1] > 0.8f)
    }

    @Test fun hslLighterHasNoJumpAtFullColour() {
        // a bright colour nudged a little lighter changes only a little, it does not jump towards white
        for (lum in listOf(0.01f, 0.05f, 0.2f)) {
            val orange = Array(8) { FloatArray(3) }.also { it[1] = floatArrayOf(0f, 0f, lum) }
            val c = floatArrayOf(1f, 0.5f, 0f)
            val out = FxMath.applyHsl(c, orange)
            for (j in 0..2) assertEquals(c[j], out[j], lum * 0.6f + 1e-4f)
        }
        // and the step across the point where it stops fitting is smooth
        val orange = Array(8) { FloatArray(3) }.also { it[1] = floatArrayOf(0f, 0f, 0.5f) }
        val below = FxMath.applyHsl(floatArrayOf(0.75f, 0.375f, 0f), orange)
        val above = FxMath.applyHsl(floatArrayOf(0.77f, 0.385f, 0f), orange)
        for (j in 0..2) assertEquals(below[j], above[j], 0.05f)
    }

    @Test fun hslReachesDarkStrongColours() {
        val red = Array(8) { FloatArray(3) }.also { it[0] = floatArrayOf(0f, -1f, 0f) }
        val out = FxMath.applyHsl(floatArrayOf(0.12f, 0.02f, 0.02f), red)
        assertTrue(FxMath.rgbToHsv(out)[1] < 0.05f)
    }

    // ------------------------------------------------------------------ calibration, toning

    @Test fun calibrationAtRestIsTheIdentity() {
        val m = FxMath.calibMatrix(0f, FloatArray(3), FloatArray(3))
        assertArrayEquals(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), m, 1e-6f)
    }

    @Test fun calibrationKeepsGreysGrey() {
        val rnd = Random(11)
        repeat(200) {
            val m = FxMath.calibMatrix(0f, FloatArray(3) { rnd.nextFloat() * 2 - 1 }, FloatArray(3) { rnd.nextFloat() * 2 - 1 })
            for (row in 0..2) assertEquals(1f, m[row] + m[3 + row] + m[6 + row], 1e-5f)
        }
        // balance tints: warmer below 0, cooler above
        val warm = FxMath.calibMatrix(-1f, FloatArray(3), FloatArray(3))
        assertTrue(warm[0] > 1f && warm[8] < 1f)
        val cool = FxMath.calibMatrix(1f, FloatArray(3), FloatArray(3))
        assertTrue(cool[0] < 1f && cool[8] > 1f)
    }

    @Test fun redHueUpLeansTowardsYellow() {
        val m = FxMath.calibMatrix(0f, floatArrayOf(1f, 0f, 0f), FloatArray(3))
        // the red column gains green
        assertTrue(m[1] > 0.1f)
    }

    @Test fun toningIsOffUntilAColourHasStrength() {
        val s = FxState().with("tone_sh_hue", 100).with("tone_balance", 40)
        assertFalse("tone" in s.active)
        assertTrue("tone" in s.with("tone_hi_sat", 10).active)
        val off = FxMath.toneOffset(30f, 1f)
        assertEquals(0f, off[0] * 0.299f + off[1] * 0.587f + off[2] * 0.114f, 1e-5f)
    }

    // ------------------------------------------------------------------ settings and shader text

    @Test fun oldSavedSettingsLoadUnchanged() {
        val old = """{"on":true,"v":{"contrast":20,"fade":15,"temp":8,"vignette":35,"grain":12,"soft_lo":60,"mono_color":2}}"""
        val s = FxState.fromJson(old)
        assertEquals(20, s["contrast"]); assertEquals(15, s["fade"]); assertEquals(60, s["soft_lo"]); assertEquals(2, s["mono_color"])
        assertEquals(setOf("contrast", "fade", "temp", "vignette", "grain"), s.active)
        // every new setting sits at its default
        for (f in FxDefs.FILTERS) if (f.group in NEW_GROUPS || f.key in NEW_LIGHT) for (fl in f.fields) assertEquals(fl.def, s[fl.id])
        assertEquals(s, FxState.fromJson(s.toJson()))
        val off = FxState.fromJson("""{"on":false,"v":{"sat":-100}}""")
        assertFalse(off.on); assertEquals(-100, off["sat"]); assertTrue(off.active.isEmpty())
    }

    @Test fun newSettingsSurviveARoundTrip() {
        var s = FxState()
        for (p in FxDefs.PRESETS) s = s.withAll(p.values)
        s = s.with("hsl_aqua_lum", -40).with("calib_blue_sat", 33).with("tone_sh_sat", 50).with("dehaze", 25).with("whites", -10)
        val back = FxState.fromJson(s.toJson())
        assertEquals(s, back)
        for (k in listOf("hsl_aqua", "calib", "tone", "dehaze", "whites", "curve_all")) assertTrue(k, k in back.active)
    }

    @Test fun defaultsStoreNothing() {
        var s = FxState().with("hsl_red_hue", 30).with("curve_green_50", 70)
        s = s.with("hsl_red_hue", 0).with("curve_green_50", 50)
        assertEquals(FxState(), s)
        assertEquals(0, org.json.JSONObject(s.toJson()).getJSONObject("v").length())
        assertTrue(s.active.isEmpty())
    }

    @Test fun presetsUseRealSettings() {
        for (p in FxDefs.PRESETS) for ((k, v) in p.values) {
            val f = assertNotNullField(k)
            assertTrue("${p.name}: $k = $v", v in f.min..f.max)
        }
        for (f in FxDefs.FILTERS) assertEquals("ids of ${f.key}", f.fields.size, f.fields.map { it.id }.toSet().size)
        val ids = FxDefs.FILTERS.flatMap { it.fields }.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }

    private fun assertNotNullField(id: String): FxDefs.Field = FxDefs.field(id).also { assertNotNull(id, it) }!!

    @Test fun shaderLeavesOutWhatIsOff() {
        val old = FxShader.frag(setOf("contrast", "vignette"))
        for (d in listOf("#define FX_", "uniform sampler2D uCurve", "uniform mat3 uCalib", "uniform vec3 uToneSh", "f_hsl_")) assertFalse(d, d in old)
        assertTrue("const vec3 f_dehaze = vec3(0.0);" in old)
        val all = FxShader.frag(FxDefs.FILTERS.map { it.key }.toSet())
        for (d in listOf("#define FX_HSL 1", "#define FX_CURVE 1", "#define FX_CALIB 1", "#define FX_TONE 1", "uniform vec3 f_hsl_magenta;")) assertTrue(d, d in all)
        assertFalse("//HSL_TERMS" in all)
        assertEquals(8, Regex("dh \\+= bw").findAll(all).count())
    }

    @Test fun shaderNumbersIgnoreTheLanguage() {
        val was = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val src = FxShader.frag(setOf("hsl_red", "hsl_blue"))
            assertFalse(Regex("\\d,\\d").containsMatchIn(src))
        } finally { Locale.setDefault(was) }
    }

    @Test fun textHasNoLongDashes() {
        val texts = FxDefs.FILTERS.flatMap { f -> listOf(f.name, f.help) + f.fields.map { it.label } } +
            FxDefs.PRESETS.map { it.name } + FxDefs.CURVE_PRESETS.map { it.name }
        for (t in texts) assertFalse(t, t.any { it.code == 0x2014 || it.code == 0x2013 })
    }

    private companion object {
        val NEW_GROUPS = setOf(FxDefs.Group.HSL, FxDefs.Group.CURVES, FxDefs.Group.CALIBRATION, FxDefs.Group.TONING)
        val NEW_LIGHT = setOf("whites", "blacks", "dehaze")
    }
}
