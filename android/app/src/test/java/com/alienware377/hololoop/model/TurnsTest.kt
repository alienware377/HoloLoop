package com.alienware377.hololoop.model

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** The phone turns the same as the PC: cases made with main/turns.js. */
class TurnsTest {
    private fun keys(a: JSONArray) = List(a.length()) {
        val k = a.getJSONArray(it); Turns.Key(k.getDouble(0), k.getDouble(1), k.getDouble(2), k.optInt(3, 0) == 1)
    }

    @Test fun sameAsThePc() {
        val text = javaClass.classLoader!!.getResource("turns_cases.json").readText()
        val cases = JSONArray(text)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val got = Turns.reshape(keys(c.getJSONArray("track")), keys(c.getJSONArray("crop")), c.getDouble("minW"), false,
                c.getInt("usual"), c.getInt("level"), c.getDouble("duration"))
            val want = keys(c.getJSONArray("out"))
            assertEquals("case $i keys", want.size, got.size)
            for (j in want.indices) {
                assertEquals("case $i key $j time", want[j].t, got[j].t, 1e-6)
                assertEquals("case $i key $j turn", want[j].a, got[j].a, 0.0)
                assertEquals("case $i key $j centre", want[j].b, got[j].b, 2e-4)
                assertEquals("case $i key $j cut", want[j].cut, got[j].cut)
            }
        }
    }

    @Test fun normalLeavesItAlone() {
        val t = listOf(Turns.Key(0.0, 0.0, 0.5, true), Turns.Key(10.0, 90.0, 0.4, false))
        assertSame(t, Turns.reshape(t, emptyList(), 0.4, false, 0, 0, 60.0))
        assertSame(t, Turns.reshape(t, emptyList(), 0.95, false, 0, 2, 60.0))
        assertSame(t, Turns.reshape(t, emptyList(), 0.4, true, 0, 2, 60.0))
    }

    @Test fun moreBridgesAShortUprightBreak() {
        val t = listOf(Turns.Key(0.0, 90.0, 0.4, true), Turns.Key(10.0, 0.0, 0.5, false), Turns.Key(20.0, 90.0, 0.6, false))
        val out = Turns.reshape(t, emptyList(), 0.4, false, 0, 1, 40.0)
        assert(out.all { it.a == 90.0 })
    }
}
