package com.alienware377.hololoop.kiosk

import android.content.Context
import com.alienware377.hololoop.model.DepthCurve
import com.alienware377.hololoop.model.Look
import org.json.JSONArray
import org.json.JSONObject

/** Everything HoloLoop remembers on the phone. */
class LoopPrefs(context: Context) {
    private val p = context.getSharedPreferences("hololoop", Context.MODE_PRIVATE)

    var pcBase: String
        get() = p.getString("pcBase", "") ?: ""
        set(v) = p.edit().putString("pcBase", v.trim().trimEnd('/')).apply()
    var token: String
        get() = p.getString("token", "") ?: ""
        set(v) = p.edit().putString("token", v).apply()
    var muted: Boolean
        get() = p.getBoolean("muted", false)
        set(v) = p.edit().putBoolean("muted", v).apply()
    var volume: Float
        get() = p.getFloat("volume", 0.8f)
        set(v) = p.edit().putFloat("volume", v).apply()
    var shuffle: Boolean
        get() = p.getBoolean("shuffle", false)
        set(v) = p.edit().putBoolean("shuffle", v).apply()
    var useLocalLook: Boolean
        get() = p.getBoolean("useLocalLook", false)
        set(v) = p.edit().putBoolean("useLocalLook", v).apply()
    /** While asleep, switch the Go's screen and backlight fully off (not just black). */
    var sleepScreenOff: Boolean
        get() = p.getBoolean("sleepScreenOff", true)
        set(v) = p.edit().putBoolean("sleepScreenOff", v).apply()
    var autoStart: Boolean
        get() = p.getBoolean("autoStart", false)
        set(v) = p.edit().putBoolean("autoStart", v).apply()
    /** Keep the phone cool: hold back downloads, and slow the Go down, while the phone is warm (see [HeatGuard]). */
    var keepCool: Boolean
        get() = p.getBoolean("keepCool", true)
        set(v) = p.edit().putBoolean("keepCool", v).apply()
    /** The depth curve's options (graph, ready-made curves, reset) are unfolded in the 3D look section. */
    var depthCurveOpen: Boolean
        get() = p.getBoolean("depthCurveOpen", false)
        set(v) = p.edit().putBoolean("depthCurveOpen", v).apply()
    /** The notification permission was asked once (Android 13 and newer); not asked again. */
    var askedNotifications: Boolean
        get() = p.getBoolean("askedNotifications", false)
        set(v) = p.edit().putBoolean("askedNotifications", v).apply()
    /** Cool mode: show at most [coolFps] video frames a second, so the phone runs cooler. */
    var coolMode: Boolean
        get() = p.getBoolean("coolMode", false)
        set(v) = p.edit().putBoolean("coolMode", v).apply()
    var coolFps: Int
        get() = p.getInt("coolFps", 30)
        set(v) = p.edit().putInt("coolFps", v.coerceIn(12, 45)).apply()
    /** How much of the 3D shows through the Go menu's background, in percent (0..90). */
    var menuSeeThrough: Int
        get() = p.getInt("menuSeeThrough", 10)
        set(v) = p.edit().putInt("menuSeeThrough", v.coerceIn(0, 90)).apply()
    /** Lens correction: alignment in hundredths of a percent of the lens pitch (-100..100). */
    var lensAlign: Int
        get() = p.getInt("lensAlign", 0)
        set(v) = p.edit().putInt("lensAlign", v.coerceIn(-100, 100)).apply()
    /** Lens correction: 3D strength multiplier in percent (100..400). */
    var lensBoost: Int
        get() = p.getInt("lensBoost", 100)
        set(v) = p.edit().putInt("lensBoost", v.coerceIn(100, 400)).apply()
    /** Lens correction: reverse the view order (seen from past the lens's focal point). */
    var lensFlip: Boolean
        get() = p.getBoolean("lensFlip", false)
        set(v) = p.edit().putBoolean("lensFlip", v).apply()
    /** Root of the flash drive the videos live on (its /storage path), or "" for the phone. */
    var storageRoot: String
        get() = p.getString("storageRoot", "") ?: ""
        set(v) = p.edit().putString("storageRoot", v).apply()
    var currentKey: String
        get() = p.getString("currentKey", "") ?: ""
        set(v) = p.edit().putString("currentKey", v).apply()

    /** Video filters, as FxState JSON. */
    var fxJson: String
        get() = p.getString("fx", "") ?: ""
        set(v) = p.edit().putString("fx", v).apply()

    var pcLook: Look
        get() = lookFrom(p.getString("pcLook", null))
        set(v) = p.edit().putString("pcLook", lookJson(v)).apply()
    var localLook: Look
        get() = lookFrom(p.getString("localLook", null))
        set(v) = p.edit().putString("localLook", lookJson(v)).apply()
    val look: Look get() = if (useLocalLook) localLook else pcLook

    /** One-time: the view order fix made the manual "Flip 3D" unnecessary, so clear it. */
    fun migrate() {
        if (p.getInt("migration", 0) < 1) {
            localLook = localLook.copy(depthInvert = false)
            pcLook = pcLook.copy(depthInvert = false)
            p.edit().putInt("migration", 1).apply()
        }
    }

    var sleep: SleepSchedule.Settings
        get() = SleepSchedule.Settings.fromJson(p.getString("sleep", null))
        set(v) = p.edit().putString("sleep", v.toJson()).apply()

    /** The last manual sleep (true) or wake (false) and when it runs out (null = at the next button press). */
    var sleepOverride: Pair<Boolean, Long?>?
        get() = if (!p.contains("sleepOverride")) null
            else p.getBoolean("sleepOverride", false) to p.getLong("sleepOverrideUntil", 0L).takeIf { it > 0 }
        set(v) = p.edit().apply {
            if (v == null) { remove("sleepOverride"); remove("sleepOverrideUntil") }
            else {
                putBoolean("sleepOverride", v.first)
                v.second?.let { putLong("sleepOverrideUntil", it) } ?: remove("sleepOverrideUntil")
            }
        }.apply()

    /** This phone's framing for one video (auto, fit, turnfit, fill, rotate, rotatebig), null: as on the PC. */
    fun frameFor(key: String): String? = p.getString("frame_$key", null)
    fun setFrameFor(key: String, v: String?) = p.edit().apply { if (v == null) remove("frame_$key") else putString("frame_$key", v) }.apply()
    /** This phone's turn level for one video (0 Normal, 1 More, 2 Most), -1: as for all videos. */
    fun turnFor(key: String): Int = p.getInt("turn_$key", -1)
    fun setTurnFor(key: String, v: Int) = p.edit().apply { if (v < 0) remove("turn_$key") else putInt("turn_$key", v.coerceIn(0, 2)) }.apply()
    /** The turn level for all videos on this phone, -1: as on the PC. */
    var turnAll: Int
        get() = p.getInt("turnAll", -1)
        set(v) = p.edit().putInt("turnAll", v.coerceIn(-1, 2)).apply()

    /** Where long videos were, so a restart continues mid-film. key -> ms */
    fun resumeAt(key: String): Long = p.getLong("resume_$key", 0)
    fun setResume(key: String, ms: Long) { p.edit().putLong("resume_$key", ms).apply() }

    /** Where the video on now was, for every video: a restart puts it back there. "" = none. */
    var spotKey: String
        get() = p.getString("spotKey", "") ?: ""
        set(v) = p.edit().putString("spotKey", v).apply()
    var spotMs: Long
        get() = p.getLong("spotMs", 0)
        set(v) = p.edit().putLong("spotMs", v).apply()
    fun setSpot(key: String, ms: Long) { p.edit().putString("spotKey", key).putLong("spotMs", ms).apply() }

    /** The playlist as last synced (JSON array of LoopItem). */
    var playlistJson: String
        get() = p.getString("playlist", "[]") ?: "[]"
        set(v) = p.edit().putString("playlist", v).apply()

    companion object {
        fun lookJson(l: Look) = JSONObject().apply {
            put("depthiness", l.depthiness.toDouble()); put("focus", l.focus.toDouble())
            put("fit", if (l.fill) "fill" else "fit"); put("zoom", l.zoom.toDouble())
            put("iterations", l.iterations); put("depthInvert", l.depthInvert); put("filterEdge", l.filterEdge)
            put("edgeFix", l.edgeFix); put("steady", l.steady); put("steadyMove", l.steadyMove)
            put("smoothSurfaces", l.smoothSurfaces); put("outline", l.outline); put("followPerson", l.followPerson)
            put("depthCurve", JSONObject().put("on", l.depthCurveOn).put("pts", JSONArray(DepthCurve.clean(l.depthCurve))))
        }.toString()

        fun lookFrom(s: String?): Look {
            if (s.isNullOrBlank()) return Look()
            return runCatching { lookFrom(JSONObject(s)) }.getOrDefault(Look())
        }

        fun lookFrom(o: JSONObject): Look = Look(
            depthiness = o.optDouble("depthiness", 0.32).toFloat(),
            focus = o.optDouble("focus", 0.5).toFloat(),
            fill = o.optString("fit", "fit") == "fill",
            zoom = o.optDouble("zoom", 1.0).toFloat(),
            iterations = o.optInt("iterations", 14),
            depthInvert = o.optBoolean("depthInvert", false),
            filterEdge = o.optBoolean("filterEdge", true),
            edgeFix = o.optInt("edgeFix", 2).takeIf { it in Look.EDGE_MODES.indices } ?: 2,
            steady = o.optInt("steady", 1).takeIf { it in Look.STEADY_MODES.indices } ?: 1,
            steadyMove = o.optInt("steadyMove", 1).takeIf { it in Look.MOVE_MODES.indices } ?: 1,
            smoothSurfaces = o.optBoolean("smoothSurfaces", false),
            outline = o.optInt("outline", 0).coerceIn(0, 8),
            followPerson = o.optInt("followPerson", 100).coerceIn(0, 100),
            depthCurveOn = o.optJSONObject("depthCurve")?.optBoolean("on", false) ?: false,
            depthCurve = curveFrom(o.optJSONObject("depthCurve")?.optJSONArray("pts")),
        )

        /** The depth curve's dots from the settings JSON: nine numbers, else the identity. */
        private fun curveFrom(a: JSONArray?): List<Int> {
            if (a == null || a.length() != DepthCurve.N) return DepthCurve.IDENTITY
            val v = List(DepthCurve.N) { a.optDouble(it, Double.NaN) }
            if (v.any { it.isNaN() }) return DepthCurve.IDENTITY
            return DepthCurve.clean(v.map { Math.round(it.coerceIn(0.0, DepthCurve.TOP.toDouble())).toInt() })
        }
    }
}
