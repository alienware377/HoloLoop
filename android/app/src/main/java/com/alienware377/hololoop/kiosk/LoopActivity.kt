package com.alienware377.hololoop.kiosk

import android.app.KeyguardManager
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.alienware377.hololoop.BuildConfig
import com.alienware377.hololoop.R
import com.alienware377.hololoop.calib.Calibration
import com.alienware377.hololoop.calib.CalibrationStore
import com.alienware377.hololoop.display.ExternalDisplays
import com.alienware377.hololoop.display.HologramPresentation
import com.alienware377.hololoop.fx.FxState
import com.alienware377.hololoop.media.PlaybackEvents
import com.alienware377.hololoop.model.HologramItem
import com.alienware377.hololoop.model.HologramKind
import java.io.File
import kotlin.concurrent.thread

/**
 * HoloLoop's kiosk screen. The phone sits by the Go, plugged in, showing a
 * black screen; the Go loops the PC's 3D videos forever, sleeps on schedule,
 * and new videos arrive over Wi-Fi by themselves. Tap the phone to see controls.
 */
class LoopActivity : AppCompatActivity(), PlaybackEvents, GoMenu.Host, FxPanel.Host {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: LoopPrefs
    private lateinit var pc: PcLink
    private lateinit var thumbs: VideoThumbs

    private var calibration: Calibration? = null
    private var presentation: HologramPresentation? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    private var items: List<LoopItem> = emptyList()      // downloaded, in loop order
    private var current: LoopItem? = null
    private var playing = false
    private var paused = false
    private var asleep = false
    private var posMs = 0L
    private var durMs = 0L
    private var lastResumeSave = 0L
    private val errors = HashMap<String, Int>()
    private val playErrors = PlayRules.Errors()
    private var retryRun: Runnable? = null
    /** Where the video on now is (key, ms), kept for every video so a drop or a sleep can put it back there. */
    private var spot: Pair<String, Long>? = null
    /** When the Go's display last came or went (elapsed realtime); errors right around it are not the video's fault. */
    private var displayEventAt = 0L

    // the Go dropping out (see GoWatch)
    private lateinit var goWatch: GoWatch
    private lateinit var goNotice: GoNotice
    /** The recovery has put the app to sleep for a moment (Sleep now, then Wake up): the schedule and the saved settings stay as they are. */
    private var recoverySleeping = false
    private var goReconcileAt = 0L
    private var shownNotice: GoWatch.Notice? = null
    private var noticeSince = 0L

    // the phone's heat (see HeatGuard)
    private val heat = HeatGuard()
    private lateinit var heatMonitor: HeatMonitor
    /** The sync thread reads this: downloads and other background work wait while the phone cools. */
    @Volatile private var heatHeld = false
    private var syncHeld = false             // a sync was stopped or not started because of the heat
    private var heatPollAt = 0L
    private var heatLogAt = 0L
    private val history = ArrayDeque<String>()      // keys in the order they played (for shuffle and Back)
    private var stillRunnable: Runnable? = null
    private lateinit var goPower: GoPower
    /** The Go's screen was seen switched off during this sleep (so finding it on means its button was pressed). */
    private var goScreenOff = false
    private var goPowerPollAt = 0L

    private var refreshLookUi: () -> Unit = {}     // set in bindViews: redraws the 3D look controls
    private var lookEditor: ((com.alienware377.hololoop.model.Look) -> com.alienware377.hololoop.model.Look) -> Unit = {}
    private lateinit var root: View

    @Volatile private var syncing = false
    private var syncText = ""
    private var lastSyncAt = 0L
    private var syncOkAt = 0L            // last time the PC answered and everything was fetched
    @Volatile private var syncErr: String? = null      // why the last sync failed (null = it worked)
    @Volatile private var syncErrCode = 0
    // short-lived messages: shown for a while, then the normal status takes over again
    private var pcNote = ""
    private var pcNoteUntil = 0L
    private var note = ""
    private var noteUntil = 0L
    private var showPcForm = false       // "Link a different PC" pressed
    private fun notePc(msg: String, ms: Long = 30_000) { pcNote = msg; pcNoteUntil = System.currentTimeMillis() + ms; render() }
    private fun note(msg: String, ms: Long = 60_000) { note = msg; noteUntil = System.currentTimeMillis() + ms; render() }
    private var lastTouch = System.currentTimeMillis()

    // views
    private lateinit var panel: View
    private lateinit var blackout: View
    private lateinit var chips: TextView
    private lateinit var nowLabel: TextView
    private lateinit var nowTitle: TextView
    private lateinit var nowTimes: TextView
    private lateinit var nowProgress: LinearProgressIndicator
    private lateinit var playBtn: MaterialButton
    private lateinit var sleepBtn: MaterialButton
    private lateinit var syncStatus: TextView
    private lateinit var pcStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installRestartOnCrash()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // When the phone locks while the Go is playing, the Go keeps the phone awake and the lock
        // screen's clock would sit on the phone's screen for hours. Show HoloLoop over it instead,
        // so its black screen takes over (the phone stays locked for everything else).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) setShowWhenLocked(true)
        else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        setContentView(R.layout.activity_loop)
        prefs = LoopPrefs(this)
        prefs.migrate()
        pc = PcLink(this, prefs)
        thumbs = VideoThumbs(File(cacheDir, "thumbs"), pc).also { it.hold = { heatHeld } }
        heat.enabled = prefs.keepCool
        fxNow = FxState.fromJson(prefs.fxJson)
        calibration = CalibrationStore.load(this)
        items = LoopItem.listFrom(prefs.playlistJson).filter { pc.isReady(it) }
        bindViews()
        root = findViewById<View>(R.id.root).apply { isFocusableInTouchMode = true; defaultFocusHighlightEnabled = false; requestFocus() }
        goPower = GoPower(this).also { it.onAccess = { ok -> if (ok) syncGoScreen(); goWatch.access = ok; driveGoWatch(); render() } }
        goNotice = GoNotice(this)
        goWatch = GoWatch(SystemClock.elapsedRealtime(), goPower.present, ExternalDisplays.findLookingGlassDisplay(this) != null)
        goWatch.wakeUsesPower = prefs.sleepScreenOff
        registerReceiver(goReceiver, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
        })
        askNotifications()
        // a Go button wake (or Sleep now) must survive an update or crash restart
        SleepSchedule.restore(prefs.sleepOverride)
        val store = prefs
        SleepSchedule.onOverride = { store.sleepOverride = it }
        asleep = SleepSchedule.asleep(prefs.sleep)
        spot = prefs.spotKey.takeIf { it.isNotEmpty() }?.let { it to prefs.spotMs }
        displayListener = ExternalDisplays.registerListener(this) {
            main.post {
                displayEventAt = SystemClock.elapsedRealtime()
                goWatch.display(ExternalDisplays.findLookingGlassDisplay(this) != null, displayEventAt)
                refreshPresentation()
                driveGoWatch()
            }
        }
        refreshPresentation()
        startMediaSession()
        heatMonitor = HeatMonitor(this) { now, t, s -> if (heat.feed(now, t, s)) heatChanged() }.also { it.start() }
        main.post(ticker)
        main.postDelayed({ syncNow() }, 1500)
    }

    /** If the app crashes, open HoloLoop again a few seconds later so the Go keeps playing. */
    private fun installRestartOnCrash() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is RestartHandler) return
        Thread.setDefaultUncaughtExceptionHandler(RestartHandler(applicationContext, previous))
    }

    private class RestartHandler(val ctx: android.content.Context, val previous: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            runCatching {
                val sp = ctx.getSharedPreferences("hololoop_crash", MODE_PRIVATE)
                val now = System.currentTimeMillis()
                val recent = (sp.getString("times", "") ?: "").split(',').mapNotNull { it.toLongOrNull() }.filter { now - it < 10 * 60_000 }
                sp.edit().putString("times", (recent + now).joinToString(",")).putString("last", "${e.javaClass.simpleName}: ${e.message}").commit()
                if (recent.size < 3 && Settings.canDrawOverlays(ctx)) {
                    val pi = android.app.PendingIntent.getBroadcast(ctx, 7, Intent(ctx, RestartReceiver::class.java),
                        android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_CANCEL_CURRENT)
                    (ctx.getSystemService(ALARM_SERVICE) as android.app.AlarmManager)
                        .set(android.app.AlarmManager.RTC, now + 3_000, pi)
                }
            }
            previous?.uncaughtException(t, e)
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        showStorage()
        findViewById<MaterialSwitch>(R.id.autoStartSwitch)?.isChecked = prefs.autoStart && Settings.canDrawOverlays(this)
        refreshChargeUi()          // back from the phone's charging page
        goWatch.locked = phoneLocked(); driveGoWatch()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // the Go's USB chip came back (Android hands the plug-in to the open app)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED && goPower.isGo(usbDeviceOf(intent))) {
            goWatch.usb(true, SystemClock.elapsedRealtime()); driveGoWatch()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()       // back from a dialog, the keyboard or a swiped-in bar
    }

    /**
     * Full screen while HoloLoop is in front: the phone sits on for days, and a status bar that
     * never moves burns into its screen. A swipe from the edge shows the bars for a moment.
     */
    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(driveReceiver) }
        runCatching { unregisterReceiver(goReceiver) }
        goNotice.cancel()
        mediaSession?.release(); mediaSession = null
        goPower.release()
        heatMonitor.stop()
        displayListener?.let { ExternalDisplays.manager(this).unregisterDisplayListener(it) }
        presentation?.dismiss(); presentation = null
        super.onDestroy()
    }

    // The Go's own buttons show up as a little USB media remote
    // ("Looking Glass Go Consumer Control"): next, back, play/pause.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = goKey(event) || super.dispatchKeyEvent(event)

    // Some phones (Samsung) hand media keys straight to the system's media controls, so they
    // never reach the window. A media session of our own makes the system pass them back to us.
    private var mediaSession: MediaSession? = null

    private fun startMediaSession() {
        mediaSession = MediaSession(this, "HoloLoop").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(intent: Intent): Boolean {
                    @Suppress("DEPRECATION") val e = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                    return goKey(e)
                }
            }, main)
            setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build())
            isActive = true
        }
    }

    private fun goKey(e: KeyEvent): Boolean {
        val fromGo = e.device?.name?.contains("Looking Glass", ignoreCase = true) == true
        // 1 next, -1 back, 0 play/pause, 2 play, 3 pause. Plain numbers: function references made
        // by Kotlin 2 never compare equal, so telling ::goNext apart from ::goPrev silently failed.
        val key = when (e.keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> 1
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> -1
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> 0
            KeyEvent.KEYCODE_MEDIA_PLAY -> 2
            KeyEvent.KEYCODE_MEDIA_PAUSE -> 3
            // only from the Go: these are normal keys on the phone itself
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_VOLUME_UP -> if (fromGo) 1 else null
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> if (fromGo) -1 else null
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE -> if (fromGo) 0 else null
            else -> null
        }
        if (fromGo) Log.i(TAG, "Go key ${KeyEvent.keyCodeToString(e.keyCode)} ${if (e.action == KeyEvent.ACTION_DOWN) "down" else "up"} repeat=${e.repeatCount}")
        if (key == null) return false
        if (key == 0) return playKey(e)
        val act: () -> Unit = when (key) {
            1 -> ::goNext
            -1 -> ::goPrev
            2 -> { { if (asleep || !playing || paused) goPlayPause() } }
            else -> { { if (!asleep && playing && !paused) goPlayPause() } }
        }
        val dir = if (key == 1 || key == -1) key else 0
        // the filter menu on the Go has the buttons while it is open; there next moves up the list
        goMenu?.takeIf { it.isOpen && dir != 0 }?.let { if (e.action == KeyEvent.ACTION_DOWN) it.move(-dir, e.repeatCount); return true }
        val video = current?.let { !it.still } == true            // stills and the test pattern have nothing to skip
        if (dir != 0 && (holdDir != 0 || (!asleep && playing && video))) return holdKey(e, dir)
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) main.post(act)
        return true
    }

    // Play: a press plays or pauses; two quick presses open the filter menu on the Go (holding it
    // is no use: Android keeps a held play button for the voice assistant). In the menu a press picks.
    private var lastPlayPress = 0L
    private val playSingle = Runnable { goPlayPause() }

    private fun playKey(e: KeyEvent): Boolean {
        if (e.action != KeyEvent.ACTION_DOWN || e.repeatCount != 0) return true
        val m = goMenu
        if (m?.isOpen == true) { m.ok(); return true }
        val now = SystemClock.uptimeMillis()
        if (m != null && !asleep && now - lastPlayPress < DOUBLE_PRESS_MS) {
            main.removeCallbacks(playSingle); lastPlayPress = 0L
            m.open(); return true
        }
        lastPlayPress = now
        main.removeCallbacks(playSingle)
        // with no Go menu to open there is nothing to wait for
        if (m == null || asleep) main.post(playSingle) else main.postDelayed(playSingle, DOUBLE_PRESS_MS)
        return true
    }

    // ------------------------------------------------------------------ video filters
    private var fxNow = FxState()
    override val fx: FxState get() = fxNow
    private var goMenu: GoMenu? = null
    private var fxPanel: FxPanel? = null
    private lateinit var fxView: android.widget.FrameLayout
    private val fxBack = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = closeFx() }
    private val menuTimeout = Runnable { goMenu?.close() }

    override fun setFx(s: FxState) {
        if (s == fx) { goMenu?.refresh(); return }
        fxNow = s
        prefs.fxJson = s.toJson()
        presentation?.fx = fxFor(s)
        goMenu?.refresh()
        fxPanel?.refresh()
        fxButtonText()
    }

    private fun fxButtonText() {
        findViewById<MaterialButton>(R.id.fxBtn)?.text = getString(R.string.loop_filters) + if (fx.on && fx.active.isNotEmpty()) " (on)" else ""
    }

    // the Go menu's "This video" page: framing and turning picked on this phone, per video
    override val nowPlaying: String? get() = current?.name
    private fun frameOf(it: LoopItem) = prefs.frameFor(it.key) ?: it.frameSet
    private fun turnOf(it: LoopItem) = prefs.turnFor(it.key).takeIf { t -> t >= 0 } ?: prefs.turnAll.takeIf { t -> t >= 0 } ?: it.turn
    override val frameNow get() = current?.takeIf { it.kind != "quilt" }?.let { frameOf(it) }
    override val framePc get() = current?.frameSet
    override val frameOwn get() = current?.let { prefs.frameFor(it.key) != null } == true
    override fun setFrameNow(mode: String?) { val it = current ?: return; prefs.setFrameFor(it.key, mode); applyFraming() }
    override val turnOwn get() = current?.let { prefs.turnFor(it.key) } ?: -1
    override fun setTurnOwn(v: Int) { val it = current ?: return; prefs.setTurnFor(it.key, v); applyFraming() }
    override var turnAll: Int
        get() = prefs.turnAll
        set(v) { prefs.turnAll = v; applyFraming() }
    override val turnPc get() = current?.turn ?: 0

    /** [it]'s framing and the mode to play it with, as this phone has it (the PC's own when nothing differs). */
    private fun framingOf(it: LoopItem): Pair<com.alienware377.hololoop.model.Framing?, String> {
        val f = frameOf(it)
        val turns = f == "rotate" || f == "rotatebig"
        val t = if (turns) turnOf(it) else 0
        val asSent = f == it.frameSet && (!turns || t == it.turn)
        val fr = com.alienware377.hololoop.model.Framing.parse(it.framingJson, if (asSent) "sent" else if (f == "rotatebig") "big" else "plain", t, it.duration)
        return fr to (if (f == "rotatebig") "rotate" else f)
    }

    /** A framing picked in the Go menu shows on the playing video at once. */
    private fun applyFraming() {
        val it = current
        if (it != null) {
            val (fr, mode) = framingOf(it)
            presentation?.setLiveFraming(com.alienware377.hololoop.gl.LenticularRenderer.LiveFraming(it.key, fr, mode))
            Log.i(TAG, "framing for ${it.name}: ${frameOf(it)}, turning ${turnOf(it)}")
        }
        goMenu?.refresh()
    }

    // the Go menu's 3D settings: the same as the phone's own, so a change there makes them this phone's
    override val look get() = prefs.look
    override fun editLook(edit: (com.alienware377.hololoop.model.Look) -> com.alienware377.hololoop.model.Look) { lookEditor(edit); refreshLookUi(); goMenu?.refresh() }
    override val ownLook get() = prefs.useLocalLook

    // the Go menu's lens rows
    override var lensAlign: Int
        get() = prefs.lensAlign
        set(v) { prefs.lensAlign = v; applyLens(); refreshLens() }
    override var lensBoost: Int
        get() = prefs.lensBoost
        set(v) { prefs.lensBoost = v; applyLens(); refreshLens() }
    override var lensFlip: Boolean
        get() = prefs.lensFlip
        set(v) { prefs.lensFlip = v; applyLens(); refreshLens() }

    private var refreshLens: () -> Unit = {}

    // the Go menu's cool mode, playback, menu and sleep rows
    override var coolMode: Boolean
        get() = prefs.coolMode
        set(v) { prefs.coolMode = v; applyCool(); refreshCool() }
    override var coolFps: Int
        get() = prefs.coolFps
        set(v) { prefs.coolFps = v; applyCool(); refreshCool() }
    override var keepCool: Boolean
        get() = prefs.keepCool
        set(v) { prefs.keepCool = v; heat.enabled = v; heatChanged() }
    override val heatLine: String? get() = if (prefs.keepCool) HeatGuard.line(heat.level, heat.tempC10, short = true) else null
    override val coolingFps: Int? get() = if (heat.cooling && (!prefs.coolMode || prefs.coolFps > HEAT_FPS)) HEAT_FPS else null
    override val phoneTemp: String? get() = HeatGuard.degrees(heat.tempC10)
    override var shuffle: Boolean
        get() = prefs.shuffle
        set(v) { prefs.shuffle = v; render() }
    override var soundOn: Boolean
        get() = !prefs.muted
        set(v) { prefs.muted = !v; presentation?.setVolume(if (v) prefs.volume else 0f); refreshSound() }
    override var volume: Int
        get() = (prefs.volume * 100f + 0.5f).toInt()
        set(v) { prefs.volume = v / 100f; if (!prefs.muted) presentation?.setVolume(prefs.volume); refreshSound() }
    override var menuSeeThrough: Int
        get() = prefs.menuSeeThrough
        set(v) { prefs.menuSeeThrough = v }
    override fun sleepNow() {
        goMenu?.close()
        wakeCache = null; SleepSchedule.sleepNow(prefs.sleep); setAsleep(SleepSchedule.asleep(prefs.sleep)); render()
    }

    private var refreshCool: () -> Unit = {}
    private var refreshSound: () -> Unit = {}
    private fun applyCool() { presentation?.fpsCap = fpsNow() }
    /** How often the Go is drawn: the lowest rate while the phone is hot, else what cool mode says (0 = every frame). */
    private fun fpsNow() = if (heat.cooling) HEAT_FPS else if (prefs.coolMode) prefs.coolFps else 0
    /** The saved look, lightened while the phone is hot (the saved one is never touched). */
    private fun lookNow() = if (heat.cooling) prefs.look.lighter() else prefs.look
    private fun fxFor(s: FxState) = if (heat.cooling) s.calmed() else s
    private var refreshHeatUi: () -> Unit = {}
    private var refreshChargeUi: () -> Unit = {}

    /** A pause, by hand or for the heat: the video waits and nothing is drawn by itself until it plays again. */
    private fun applyPause() {
        val still = paused || heat.pausesVideo
        presentation?.setPaused(still)
        presentation?.frozen = still
    }

    /** The heat level changed (or the guard was switched): everything that depends on it follows, and the saved settings stay as they are. */
    private fun heatChanged() {
        heatHeld = heat.holdsWork
        Log.i(TAG, "heat ${heat.level}: battery ${HeatGuard.degrees(heat.tempC10) ?: "?"}, thermal status ${heat.status ?: "?"}" +
            (if (heat.cooling) ", Go at $HEAT_FPS fps with lighter drawing" else "") + (if (heat.pausesVideo) ", video paused" else ""))
        applyCool()
        presentation?.look = lookNow()
        presentation?.fx = fxFor(fx)
        applyPause()
        goMenu?.banner(heatBanner())
        refreshCool(); refreshHeatUi(); goMenu?.refresh()
        if (!heatHeld && ::picker.isInitialized && picker.visibility == View.VISIBLE) pickerAdapter.notifyDataSetChanged()
        render()
    }

    private fun heatBanner() = if (heat.pausesVideo) "The phone is too hot. Paused until it cools." else null
    /** Alignment step: one hundredth of a percent of the lens pitch. */
    private fun lensPitchOf(align: Int) = 1f + align * 0.0001f
    private fun applyLens() {
        presentation?.let { it.lensPitch = lensPitchOf(prefs.lensAlign); it.lensDepth = prefs.lensBoost / 100f; it.lensFlip = prefs.lensFlip }
    }
    override fun setOwnLook(on: Boolean) {
        if (on && !prefs.useLocalLook) prefs.localLook = prefs.pcLook
        prefs.useLocalLook = on; presentation?.look = lookNow(); refreshLookUi(); goMenu?.refresh()
    }

    override fun touched() { main.removeCallbacks(menuTimeout); main.postDelayed(menuTimeout, MENU_TIMEOUT_MS) }
    override fun closed() { main.removeCallbacks(menuTimeout) }

    private fun bindFx() {
        fxView = findViewById(R.id.fxPanel)
        findViewById<MaterialButton>(R.id.fxBtn).setOnClickListener { openFx() }
        onBackPressedDispatcher.addCallback(this, fxBack)
        fxButtonText()
    }

    private fun openFx() {
        if (fxPanel == null) fxPanel = FxPanel(this, this).also { fxView.addView(it.build()) }
        fxPanel?.refresh()
        fxView.visibility = View.VISIBLE; fxBack.isEnabled = true
    }

    override fun closeFx() { fxView.visibility = View.GONE; fxBack.isEnabled = false; root.requestFocus() }

    // Next / Back: a press changes video; held for HOLD_MS they skip through the video instead,
    // 10 s jumps, then 30 s, then 60 s the longer they are held. Letting go just keeps playing.
    private var holdDir = 0
    private var holdSince = 0L
    private var holdItem: String? = null
    private var skipping = false
    private val holdTick = object : Runnable {
        override fun run() {
            if (holdDir == 0) return
            skipping = true
            if (current?.key != holdItem) return             // the video changed under the hold: stop skipping
            val held = System.currentTimeMillis() - holdSince
            presentation?.seekBy(holdDir * when { held < 3000 -> 10_000L; held < 6000 -> 30_000L; else -> 60_000L })
            main.postDelayed(this, 350)
        }
    }

    private fun holdKey(e: KeyEvent, dir: Int): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) main.post {
            holdDir = dir; holdSince = System.currentTimeMillis(); holdItem = current?.key; skipping = false
            main.removeCallbacks(holdTick); main.postDelayed(holdTick, HOLD_MS)
        } else if (e.action == KeyEvent.ACTION_UP) main.post {
            if (holdDir != dir) return@post
            main.removeCallbacks(holdTick)
            val skipped = skipping
            holdDir = 0; skipping = false
            if (!skipped) { if (dir > 0) goNext() else goPrev() }
        }
        return true
    }

    private fun goNext() { if (asleep) wakeNow() else { playNext(); render() } }
    private fun goPrev() { if (asleep) wakeNow() else { playPrev(); render() } }
    private fun goPlayPause() {
        when {
            asleep -> wakeNow()
            !playing -> resumeOrNext()
            else -> { paused = !paused; applyPause() }
        }
        render()
    }
    private fun wakeNow() { recoverySleeping = false; wakeCache = null; SleepSchedule.wakeNow(prefs.sleep); setAsleep(SleepSchedule.asleep(prefs.sleep)) }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.action == MotionEvent.ACTION_DOWN) {
            val wasBlack = blackout.visibility == View.VISIBLE
            lastTouch = System.currentTimeMillis()
            showPanel(true)
            if (wasBlack) return true       // first tap only wakes the screen
        }
        return super.dispatchTouchEvent(ev)
    }

    // ------------------------------------------------------------------ screen
    private fun showPanel(show: Boolean) {
        val was = blackout.visibility != View.VISIBLE
        blackout.visibility = if (show) View.GONE else View.VISIBLE
        if (!show && ::root.isInitialized) root.requestFocus()
        val lp = window.attributes
        lp.screenBrightness = if (show) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else 0.01f
        // the black screen needs no 120 Hz; 60 matches the Go, whose menu animates on the phone's clock
        lp.preferredDisplayModeId = if (show) 0 else blackMode
        window.attributes = lp
        if (show && !was) render()      // the controls are not kept up to date while black
    }

    /** The phone screen's 60 Hz mode at its current size (0 = none found, leave it to the phone). */
    private val blackMode: Int by lazy {
        @Suppress("DEPRECATION") val d = if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay
        val cur = d?.mode ?: return@lazy 0
        d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight && it.refreshRate >= 59f }
            .minByOrNull { it.refreshRate }?.modeId ?: 0
    }

    private val ticker = object : Runnable {
        override fun run() {
            val sl = SleepSchedule.asleep(prefs.sleep)
            if (sl != asleep && !recoverySleeping) setAsleep(sl)
            if (asleep && !recoverySleeping && goScreenOff && SystemClock.elapsedRealtime() > goPowerPollAt) {
                goPowerPollAt = SystemClock.elapsedRealtime() + 15_000
                goPower.get { on -> if (on == true && asleep && goScreenOff) { Log.i(TAG, "Go switched on with its button"); wakeNow(); render() } }
            }
            // what the Go's USB chip and display are doing, checked now and then in case a broadcast was missed
            if (SystemClock.elapsedRealtime() - goReconcileAt > 5_000) {
                goReconcileAt = SystemClock.elapsedRealtime()
                goWatch.usb(goPower.present, goReconcileAt)
                goWatch.display(ExternalDisplays.findLookingGlassDisplay(this@LoopActivity) != null, goReconcileAt)
            }
            driveGoWatch()
            val noticeLit = goWatch.notice != null && SystemClock.elapsedRealtime() - noticeSince < 5 * 60_000
            if (System.currentTimeMillis() - lastTouch > 25_000 && blackout.visibility != View.VISIBLE && !noticeLit) showPanel(false)
            val nowE = SystemClock.elapsedRealtime()
            if (heat.tick(nowE)) heatChanged()
            // the battery broadcast comes when something in it changes; a read now and then keeps the confirmations moving
            if (nowE - heatPollAt > 15_000) { heatPollAt = nowE; heatMonitor.poll(); refreshHeatUi() }
            if (nowE - heatLogAt > 300_000) {
                heatLogAt = nowE
                Log.i(TAG, "heat ${heat.level}: battery ${HeatGuard.degrees(heat.tempC10) ?: "?"}, thermal status ${heat.status ?: "?"}, headroom ${heatMonitor.headroom()?.let { "%.2f".format(it) } ?: "?"}")
            }
            if (!syncing && (System.currentTimeMillis() - lastSyncAt > 10 * 60_000 || (syncHeld && !heatHeld))) syncNow()
            if (!playing && !asleep && presentation != null && items.isNotEmpty()) resumeOrNext()
            render()
            main.postDelayed(this, 1000)
        }
    }

    // ------------------------------------------------------------------ Go display
    private fun refreshPresentation(force: Boolean = false) {
        val display = ExternalDisplays.findLookingGlassDisplay(this)
        val cal = calibration
        if (display == null || cal == null) {
            if (presentation != null) Log.i(TAG, "Go display gone, ${current?.name ?: "nothing"} stays the current video")
            presentation?.dismiss(); presentation = null; goMenu = null; playing = false
            return
        }
        val p = presentation
        if (p != null && p.isShowing && p.display.displayId == display.displayId && !force) return
        p?.dismiss()
        presentation = HologramPresentation(this, display, cal, null).also {
            it.look = lookNow()
            it.fpsCap = fpsNow()
            it.lensPitch = lensPitchOf(prefs.lensAlign); it.lensDepth = prefs.lensBoost / 100f; it.lensFlip = prefs.lensFlip
            it.events = this
            it.keys = ::goKey
            it.fx = fxFor(fx)
            it.frozen = paused || heat.pausesVideo
            val menu = GoMenu(it.context, this)
            it.overlay = menu
            goMenu = menu
            menu.banner(heatBanner())
            it.setOnDismissListener { _ -> if (presentation === it) { presentation = null; goMenu = null; playing = false; main.post { refreshPresentation() } } }
            runCatching { it.show() }.onFailure { e -> Log.w(TAG, "presentation failed", e) }
        }
        playing = false
        Log.i(TAG, "Go display ${display.displayId} ${display.name}")
        if (prefs.sleepScreenOff) { goPower.askAccess(); syncGoScreen() }
    }

    // ------------------------------------------------------------------ the Go dropping out
    private val goReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED, UsbManager.ACTION_USB_DEVICE_DETACHED ->
                    if (goPower.isGo(usbDeviceOf(i))) goWatch.usb(i.action == UsbManager.ACTION_USB_DEVICE_ATTACHED, SystemClock.elapsedRealtime())
                else -> goWatch.locked = phoneLocked()           // unlocked, screen on or off
            }
            driveGoWatch()
        }
    }

    @Suppress("DEPRECATION")
    private fun usbDeviceOf(i: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java) else i.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    /** The phone is locked (a locked phone does not bring the Go's picture back). */
    private fun phoneLocked(): Boolean {
        val km = getSystemService(KeyguardManager::class.java) ?: return false
        return km.isKeyguardLocked || km.isDeviceLocked
    }

    /** Android 13 and newer ask before a note can be put on the lock screen; asked once, a while after the start. */
    private fun askNotifications() {
        if (Build.VERSION.SDK_INT < 33 || prefs.askedNotifications) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        prefs.askedNotifications = true
        main.postDelayed({ if (!isDestroyed) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 41) }, 6_000)
    }

    /** Lets [goWatch] look at what is going on and does what it asks, one step at a time. */
    private fun driveGoWatch() {
        if (!::goWatch.isInitialized) return
        val now = SystemClock.elapsedRealtime()
        goWatch.asleep(asleep && !recoverySleeping, now)
        goWatch.wakeUsesPower = prefs.sleepScreenOff
        goWatch.heatOk = heat.level <= HeatGuard.Level.WARM
        if (goWatch.pending) { goWatch.locked = phoneLocked(); goWatch.access = goPower.hasAccess }
        val step = goWatch.next(now)
        if (step !is GoWatch.Step.None) runGoStep(step)
        showGoNotice()
    }

    private fun runGoStep(step: GoWatch.Step) {
        when (step) {
            GoWatch.Step.None -> {}
            GoWatch.Step.AskDisplay -> { Log.i(TAG, "Go lost its picture: asking for the display again"); refreshPresentation(force = true) }
            GoWatch.Step.CheckPower -> {
                Log.i(TAG, "Go display gone, USB still there: reading its power")
                goPower.get { on -> Log.i(TAG, "Go power reads ${on ?: "no answer"}"); goWatch.power(on, SystemClock.elapsedRealtime()); driveGoWatch() }
            }
            // the same as the Sleep now and Wake up buttons, without their manual override and schedule changes
            GoWatch.Step.SleepNow -> { Log.i(TAG, "Go lost its picture: sleep"); recoverySleeping = true; setAsleep(true); render() }
            GoWatch.Step.WakeNow -> {
                Log.i(TAG, "Go lost its picture: wake")
                recoverySleeping = false; setAsleep(SleepSchedule.asleep(prefs.sleep)); render()
            }
            is GoWatch.Step.Power -> {
                Log.i(TAG, "Go lost its picture: screen ${if (step.on) "on" else "off"}")
                goPower.set(step.on, tries = 1) { st -> goWatch.power(st, SystemClock.elapsedRealtime()); driveGoWatch() }
            }
        }
    }

    private fun showGoNotice() {
        val n = goWatch.notice
        if (n === shownNotice) return
        shownNotice = n
        if (n == null) { goNotice.cancel(); Log.i(TAG, "Go watch: no notice"); render(); return }
        Log.i(TAG, "Go watch notice: ${n.text}")
        noticeSince = SystemClock.elapsedRealtime()
        lastTouch = System.currentTimeMillis(); showPanel(true)       // the phone's screen shows it
        goNotice.show(n.text)
        render()
    }

    // ------------------------------------------------------------------ playback
    private fun hologramFor(it: LoopItem, file: File, startAt: Long): HologramItem {
        val kind = when {
            it.kind == "quilt" && it.still -> HologramKind.QUILT_IMAGE
            it.kind == "quilt" -> HologramKind.QUILT_VIDEO
            it.still -> HologramKind.RGBD_IMAGE
            else -> HologramKind.RGBD_VIDEO
        }
        return HologramItem(
            uri = Uri.fromFile(file), displayName = it.name, kind = kind,
            cols = if (it.cols > 0) it.cols else 11, rows = if (it.rows > 0) it.rows else 6,
            viewAspect = if (it.aspect > 0) it.aspect else 0.5625f,
            depthLoc = it.depthLoc, loop = false,
            startAtMs = startAt,
            volume = if (prefs.muted) 0f else prefs.volume,
            videoW = it.width, videoH = it.height, id = it.key,
        ).let { h -> framingOf(it).let { (fr, mode) -> h.copy(framing = fr, frameMode = mode) } }
    }

    /**
     * Starts [it] on the Go. [resume]: it is the video that was on before the picture went away, the phone
     * slept or it failed, so it carries on from where it was (see [PlayRules.startAt]).
     */
    private fun play(it: LoopItem?, resume: Boolean = false) {
        stillRunnable?.let { r -> main.removeCallbacks(r) }; stillRunnable = null
        retryRun?.let { r -> main.removeCallbacks(r) }; retryRun = null
        val p = presentation
        if (it == null || p == null || asleep) { playing = false; current = it ?: current; p?.updateItem(null); return }
        val f = pc.localFile(it)
        if (!f.exists()) { playing = false; return }
        val back = resume && spot?.first == it.key
        val startAt = PlayRules.startAt((it.duration * 1000).toLong(), prefs.resumeAt(it.key), if (back) spot!!.second else 0L, back)
        current = it; playing = true; paused = false; posMs = startAt; durMs = (it.duration * 1000).toLong()
        if (!back) spot = it.key to startAt         // a put-back keeps the spot it came from: repeated drops do not wind it back
        if (history.lastOrNull() != it.key) { history.addLast(it.key); while (history.size > 200) history.removeFirst() }
        prefs.currentKey = it.key
        p.look = lookNow()
        p.frozen = heat.pausesVideo
        p.setLiveFraming(null)
        p.updateItem(hologramFor(it, f, startAt))
        if (it.still) {
            // not while the Go has no picture: the still is put back and gets its time then
            stillRunnable = Runnable { if (current?.key == it.key && playing && presentation != null && !asleep) playNext() }
                .also { r -> main.postDelayed(r, 20_000) }
        }
        Log.i(TAG, "play ${it.name}${if (startAt > 0) " from ${startAt / 1000} s" else ""} framing=${it.framingJson?.length ?: 0} chars, frame=${frameOf(it)}, turning ${turnOf(it)}")
    }

    /**
     * The Go has no video running: the one that was on comes back on at its spot, if it still can play.
     * Only when there was none (or it can't play any more) does the next one start.
     */
    private fun resumeOrNext() {
        val back = PlayRules.comeBack(current?.key, items.map { it.key }) { k -> errors[k] ?: 0 }
            ?.let { k -> items.firstOrNull { it.key == k } }
        if (back != null && pc.localFile(back).exists()) {
            Log.i(TAG, "putting ${back.name} back on at ${(spot?.takeIf { it.first == back.key }?.second ?: 0) / 1000} s")
            play(back, resume = true)
        } else playNext()
    }

    private fun playNext() {
        if (items.isEmpty()) { play(null); return }
        val cur = current
        // after a restart (or a video picked before the Go was plugged in), that one comes first, shuffled or not
        if (cur == null) items.firstOrNull { it.key == prefs.currentKey && (errors[it.key] ?: 0) < 3 }?.let { play(it, resume = true); return }
        val idx = if (cur == null) -1 else items.indexOfFirst { it.key == cur.key }
        if (prefs.shuffle && items.size > 1) {
            // shuffled: anything not played lately (last half of the list), never the same one twice in a row
            val recent = history.toList().takeLast(items.size / 2).toSet()
            val ok = items.filter { it.key != cur?.key && (errors[it.key] ?: 0) < 3 }
            val pick = ok.filter { it.key !in recent }.ifEmpty { ok }
            if (pick.isNotEmpty()) { play(pick.random()); return }
        }
        var n = (idx + 1).mod(items.size)
        // skip things that keep failing
        repeat(items.size) {
            if ((errors[items[n].key] ?: 0) < 3) { play(items[n]); return }
            n = (n + 1) % items.size
        }
        play(null)
    }

    private fun playPrev() {
        if (items.isEmpty()) return
        if (prefs.shuffle) {
            // shuffled: Back goes to what played before
            if (history.lastOrNull() == current?.key) history.removeLast()
            while (history.isNotEmpty()) {
                val k = history.removeLast()
                val it = items.firstOrNull { x -> x.key == k }
                if (it != null && it.key != current?.key) { play(it); return }
            }
        }
        val idx = items.indexOfFirst { it.key == current?.key }
        play(items[(idx - 1).mod(items.size)])
    }

    /**
     * Puts the Go's screen in the state that fits: off while asleep (when that option is on),
     * otherwise on. It also turns the screen back on after a restart that happened mid-sleep.
     */
    private fun syncGoScreen() {
        if (!::goPower.isInitialized || !goPower.present) return
        val off = asleep && prefs.sleepScreenOff
        goPowerPollAt = SystemClock.elapsedRealtime() + 15_000
        goPower.set(!off) { state -> goScreenOff = off && state == false }
    }

    private fun setAsleep(v: Boolean) {
        asleep = v
        Log.i(TAG, if (v) "sleep" else "wake")
        if (!v) goScreenOff = false
        syncGoScreen()
        if (v) { stillRunnable?.let { main.removeCallbacks(it) }; playing = false; presentation?.updateItem(null) }
        else {
            // the video that was on carries on where it was, whatever its length
            val cur = current?.let { c -> items.firstOrNull { it.key == c.key } }
            if (cur != null) play(cur, resume = true) else playNext()
        }
    }

    // PlaybackEvents (main thread)
    override fun onStarted(itemId: String?, durationMs: Long) {
        if (durationMs > 0) durMs = durationMs; itemId?.let { errors.remove(it) }
        if (heat.pausesVideo) presentation?.setPaused(true)       // a video that starts while the phone is too hot waits
    }
    override fun onEnded(itemId: String?) {
        if (itemId != current?.key) return
        // an "ended" that came well before the end is a cut-short file: treat it as an error, not as a skip
        if (!PlayRules.isRealEnd(posMs, durMs)) { failed(itemId, "ended at ${posMs / 1000} s of ${durMs / 1000} s"); return }
        itemId?.let { prefs.setResume(it, 0) }
        spot = null; prefs.setSpot("", 0)
        playNext()
    }
    override fun onError(itemId: String?, message: String) {
        Log.w(TAG, "play error $itemId: $message")
        if (itemId == null || itemId != current?.key) return
        // errors right around the Go's picture going away or coming back are the picture's, not the video's
        val gap = presentation == null || SystemClock.elapsedRealtime() - displayEventAt < GAP_GRACE_MS
        if (gap) { Log.i(TAG, "play error while the Go's picture changed: not counted, the video is put back"); retryLater(itemId, 1); return }
        failed(itemId, message)
    }

    /** The video [key] failed: try it again where it was, and only when it keeps failing move on. */
    private fun failed(key: String?, why: String) {
        if (key == null) return
        val n = playErrors.add(key, System.currentTimeMillis())
        if (!playErrors.gaveUp(n)) { Log.i(TAG, "will try $key again ($n of ${PlayRules.MAX_ERRORS}): $why"); retryLater(key, n); return }
        Log.w(TAG, "giving up on $key: $why")
        playErrors.clear(key); errors[key] = PlayRules.MAX_ERRORS
        main.postDelayed({ if (current?.key == key) playNext() }, 1500)
    }

    private fun retryLater(key: String, n: Int) {
        retryRun?.let { main.removeCallbacks(it) }
        // with no Go picture to play on, the ticker puts the video back when there is one
        val r = Runnable { retryRun = null; if (current?.key == key && presentation != null && !asleep) current?.let { play(it, resume = true) } }
        retryRun = r
        main.postDelayed(r, PlayRules.retryDelay(n))
    }

    override fun onPosition(itemId: String?, positionMs: Long, durationMs: Long) {
        posMs = positionMs; if (durationMs > 0) durMs = durationMs
        if (itemId == null || itemId != current?.key) return
        spot = itemId to positionMs
        val now = System.currentTimeMillis()
        if (now - lastResumeSave > 10_000) {
            lastResumeSave = now
            prefs.setSpot(itemId, positionMs)
            if (durMs >= PlayRules.LONG_MS) prefs.setResume(itemId, (positionMs - 5000).coerceAtLeast(0))
        }
    }

    // ------------------------------------------------------------------ sync
    private fun syncNow() {
        if (syncing || !isLinked()) { if (!isLinked()) syncText = ""; return }
        if (heatHeld) {
            syncHeld = true
            syncText = "Waiting for the phone to cool down (${HeatGuard.degrees(heat.tempC10) ?: "warm"}). Downloads carry on by themselves."
            return
        }
        syncHeld = false
        syncing = true; lastSyncAt = System.currentTimeMillis()
        syncText = "Checking the PC..."
        thread(name = "hololoop-sync") {
            try {
                val list = pc.fetchList()
                list.look?.let { prefs.pcLook = LoopPrefs.lookFrom(it) }
                list.calibration?.let { raw -> applyPcCalibration(raw) }
                main.post { presentation?.look = lookNow(); refreshLookUi(); goMenu?.refresh() }
                prefs.playlistJson = LoopItem.listJson(list.items)
                pc.dropReplaced(list.items)
                main.post { items = list.items.filter { x -> pc.isReady(x) } }
                if (pc.driveMissing()) throw PcLink.StorageError(if (!fileAccess()) needsAccessText
                    else "The flash drive isn't plugged in. Plug it back in, or pick This phone under Video storage.")
                var done = 0
                var noRoom: PcLink.StorageError? = null      // a video that does not fit must not hold back the ones after it
                for (it in list.items) {
                    if (heatHeld) throw PcLink.Held()
                    if (it.waitCopy && !pc.isReady(it)) { done++; continue }     // a smaller copy is on its way
                    if (!pc.localFile(it).exists() || pc.localFile(it).length() != it.size) {
                        try {
                            pc.download(it, { have, total ->
                                syncText = "Getting ${it.name}: ${(have * 100 / total.coerceAtLeast(1))}% (${done + 1} of ${list.items.count { x -> !pc.localFile(x).exists() } + done})"
                            }, { isDestroyed }, { heatHeld })
                        } catch (e: PcLink.StorageError) { if (noRoom == null) noRoom = e }
                    }
                    done++
                    val ready = list.items.filter { x -> pc.isReady(x) }
                    main.post { items = ready }
                }
                noRoom?.let { throw it }
                pc.prune(list.items)
                val ready = list.items.filter { pc.isReady(it) }
                main.post { items = ready }
                val coming = list.items.count { x -> x.waitCopy && !pc.isReady(x) }
                syncText = "Up to date: ${ready.size} video${if (ready.size == 1) "" else "s"}" +
                    (if (coming > 0) ", $coming more once the PC has made smaller copies" else "") + ". Checks again every 10 minutes."
                syncOkAt = System.currentTimeMillis(); syncErr = null; syncErrCode = 0
            } catch (e: PcLink.Held) {
                syncText = "Paused while the phone cools down. Carries on by itself."
                syncHeld = true
            } catch (e: PcLink.StorageError) {
                syncText = e.message ?: "Storage problem"
                syncErr = syncText; syncErrCode = STORAGE_ERR
            } catch (e: PcLink.HttpError) {
                syncText = if (e.code == 401) "The PC wants the PIN again." else "Couldn't reach the PC: ${e.message}"
                syncErr = syncText; syncErrCode = e.code
                if (e.code == 401) main.post { showPcForm = true; if (sections.isNotEmpty()) for (o in sections) setOpen(o, o === sections[0]) }
            } catch (e: Exception) {
                syncText = "Couldn't reach the PC (${e.javaClass.simpleName}). Is it on, with HoloLoop open?"
                syncErr = syncText; syncErrCode = 0
                Log.w(TAG, "sync", e)
            } finally { syncing = false }
        }
    }

    // ------------------------------------------------------------------ video storage
    /** syncErrCode for a storage problem (no drive, no room, no file access) rather than a PC one. */
    private val STORAGE_ERR = -1
    private val needsAccessText = "HoloLoop needs file access to use the flash drive. Tap Video storage to allow it."

    /** A flash drive came or went: replay what is there now and fetch what is missing. */
    private val driveReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            main.postDelayed({
                showStorage()
                items = LoopItem.listFrom(prefs.playlistJson).filter { pc.isReady(it) }
                current?.let { cur -> if (items.none { it.key == cur.key }) playNext() }
                lastSyncAt = 0; syncNow()
            }, 1500)
        }
    }

    /** Flash drives are only reachable with all-files access (Android 11 and newer). */
    private fun fileAccess() = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    private fun gb(bytes: Long) = if (bytes >= 10L shl 30) "${bytes shr 30} GB" else "%.1f GB".format(bytes / 1073741824.0)

    private fun showStorage() {
        val b = findViewById<MaterialButton>(R.id.storageBtn) ?: return
        val d = pc.driveDir()
        b.text = when {
            d == null -> "Video storage: this phone (${gb(pc.phoneDir.usableSpace)} free)"
            pc.driveMissing() -> if (!fileAccess()) "Video storage: flash drive (tap to allow file access)" else "Video storage: flash drive (not plugged in)"
            else -> "Video storage: flash drive (${gb(d.usableSpace)} free)"
        }
    }

    /** Removable drives that are plugged in and readable, with their names. */
    private fun drives(): List<Pair<String, File>> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val sm = getSystemService(StorageManager::class.java) ?: return emptyList()
        return sm.storageVolumes.filter { it.isRemovable && it.state == Environment.MEDIA_MOUNTED }
            .mapNotNull { v -> v.directory?.let { v.getDescription(this) to it } }
    }

    private fun pickStorage() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) { note("Flash drives need Android 11 or newer.", 8_000); return }
        if (!fileAccess()) {
            note("Allow HoloLoop to manage all files, then tap Video storage again.", 20_000)
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
                .onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            return
        }
        val found = drives()
        val names = listOf("This phone (${gb(pc.phoneDir.usableSpace)} free)") + found.map { (name, dir) -> "$name (${gb(dir.usableSpace)} free)" }
        val roots = listOf("") + found.map { it.second.path }
        val cur = roots.indexOf(prefs.storageRoot).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(if (found.isEmpty()) "No flash drive found" else "Keep the videos on")
            .setSingleChoiceItems(names.toTypedArray(), cur) { dlg, which ->
                dlg.dismiss()
                if (roots[which] == prefs.storageRoot) return@setSingleChoiceItems
                prefs.storageRoot = roots[which]
                showStorage()
                note(if (roots[which].isEmpty()) "New videos now download to the phone."
                    else "New videos now download to the flash drive. Videos already on the phone keep playing.", 12_000)
                lastSyncAt = 0; syncNow()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The PC knows the Go's calibration; keep a copy so a new phone works at once. */
    private fun applyPcCalibration(raw: org.json.JSONObject) {
        runCatching {
            val c = Calibration(
                serial = raw.optString("serial"), pitch = raw.getDouble("pitch").toFloat(), slope = raw.getDouble("slope").toFloat(),
                center = raw.getDouble("center").toFloat(), dpi = raw.optDouble("dpi", 491.0).toFloat(),
                screenW = raw.optInt("screenW", 1440), screenH = raw.optInt("screenH", 2560),
                flipImageX = raw.optBoolean("flipImageX"), flipImageY = raw.optBoolean("flipImageY"),
                invView = raw.optBoolean("invView"), viewCone = raw.optDouble("viewCone", 40.0).toFloat(),
            )
            val old = calibration
            if (old == null || old.serial != c.serial || old.pitch != c.pitch || old.center != c.center) {
                CalibrationStore.save(this, c)
                main.post {
                    calibration = c
                    presentation?.updateCalibration(c) ?: refreshPresentation()
                }
            }
        }.onFailure { Log.w(TAG, "calibration from PC", it) }
    }

    // ------------------------------------------------------------------ UI
    private fun bindViews() {
        panel = findViewById(R.id.panel); blackout = findViewById(R.id.blackout)
        chips = findViewById(R.id.chips); nowLabel = findViewById(R.id.nowLabel); nowTitle = findViewById(R.id.nowTitle)
        nowTimes = findViewById(R.id.nowTimes); nowProgress = findViewById(R.id.nowProgress)
        playBtn = findViewById(R.id.playBtn); sleepBtn = findViewById(R.id.sleepBtn)
        syncStatus = findViewById(R.id.syncStatus); pcStatus = findViewById(R.id.pcStatus)
        findViewById<TextView>(R.id.buildStamp).text = "HoloLoop ${BuildConfig.VERSION_NAME} · built ${BuildConfig.BUILD_STAMP}"

        findViewById<MaterialButton>(R.id.nextBtn).setOnClickListener { goNext() }
        findViewById<MaterialButton>(R.id.prevBtn).setOnClickListener { goPrev() }
        playBtn.setOnClickListener { goPlayPause() }
        findViewById<MaterialButton>(R.id.shuffleBtn).setOnClickListener { prefs.shuffle = !prefs.shuffle; render(); goMenu?.refresh() }
        bindPicker()
        bindFx()
        sleepBtn.setOnClickListener {
            val s = prefs.sleep
            wakeCache = null
            if (asleep) SleepSchedule.wakeNow(s) else SleepSchedule.sleepNow(s)
            setAsleep(SleepSchedule.asleep(s)); render()
        }
        findViewById<MaterialButton>(R.id.storageBtn).setOnClickListener { pickStorage() }
        showStorage()
        registerReceiver(driveReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED); addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT); addAction(Intent.ACTION_MEDIA_REMOVED)
            addDataScheme("file")
        })
        findViewById<MaterialButton>(R.id.syncBtn).setOnClickListener {
            if (!isLinked()) { note("Link your PC first (Your PC, below).", 8_000); for (o in sections) setOpen(o, o === sections.firstOrNull()); return@setOnClickListener }
            lastSyncAt = 0; syncNow()
        }

        val addr = findViewById<TextInputEditText>(R.id.pcAddress)
        val pin = findViewById<TextInputEditText>(R.id.pcPin)
        addr.setText(prefs.pcBase)
        findViewById<MaterialButton>(R.id.findBtn).setOnClickListener {
            notePc("Looking around the Wi-Fi...")
            thread {
                val found = runCatching { pc.discover() }.getOrDefault(emptyList())
                main.post {
                    if (found.isEmpty()) notePc("No PC found. Is HoloLoop open on it, with \"Let phones connect\" on?")
                    else { addr.setText(found[0].first); notePc("Found ${found[0].second}. Type its PIN and press Connect.", 120_000) }
                }
            }
        }
        findViewById<MaterialButton>(R.id.connectBtn).setOnClickListener {
            val base = addr.text?.toString()?.trim().orEmpty()
            val code = pin.text?.toString()?.trim().orEmpty()
            if (base.isEmpty()) { notePc("Type the PC's address first (or press Find my PC)."); return@setOnClickListener }
            notePc("Connecting...")
            thread {
                val err = runCatching { pc.login(if (base.contains(':')) base else "$base:8787", code) }.exceptionOrNull()
                main.post {
                    if (err == null) { notePc("Linked!", 5_000); pin.setText(""); showPcForm = false; syncOkAt = 0; syncErr = null; lastSyncAt = 0; syncNow() }
                    else notePc("That didn't work: ${err.message}", 60_000)
                }
            }
        }

        val sound = findViewById<MaterialSwitch>(R.id.soundSwitch)
        val vol = findViewById<Slider>(R.id.volumeSlider)
        sound.isChecked = !prefs.muted; vol.value = prefs.volume.coerceIn(0f, 1f)
        sound.setOnCheckedChangeListener { _, on -> prefs.muted = !on; presentation?.setVolume(if (on) prefs.volume else 0f) }
        vol.addOnChangeListener { _, v, fromUser -> if (fromUser) { prefs.volume = v; if (!prefs.muted) presentation?.setVolume(v); render() } }
        refreshSound = { sound.isChecked = !prefs.muted; vol.value = prefs.volume.coerceIn(0f, 1f); render() }

        val localLook = findViewById<MaterialSwitch>(R.id.localLookSwitch)
        val depth = findViewById<Slider>(R.id.depthSlider)
        val focus = findViewById<Slider>(R.id.focusSlider)
        val fill = findViewById<MaterialSwitch>(R.id.fillSwitch)
        val flip = findViewById<MaterialSwitch>(R.id.flipSwitch)
        val depthLabel = findViewById<TextView>(R.id.depthLabel)
        val focusLabel = findViewById<TextView>(R.id.focusLabel)
        fun showLook() {
            val l = prefs.look
            localLook.isChecked = prefs.useLocalLook
            depth.value = l.depthiness.coerceIn(0f, 0.8f); focus.value = l.focus.coerceIn(0f, 1f)
            fill.isChecked = l.fill; flip.isChecked = l.depthInvert
            depthLabel.text = "3D strength: ${(l.depthiness / 0.8f * 100).toInt()}%"
            focusLabel.text = "What sits on the glass: " + when { l.focus < 0.4f -> "far things"; l.focus > 0.6f -> "near things"; else -> "middle" }
            // always usable: changing one switches to this phone's own 3D settings
        }
        fun pushLook(edit: (com.alienware377.hololoop.model.Look) -> com.alienware377.hololoop.model.Look) {
            // touching any 3D control switches to this phone's own settings, starting from the PC's
            if (!prefs.useLocalLook) { prefs.localLook = prefs.pcLook; prefs.useLocalLook = true }
            prefs.localLook = edit(prefs.localLook); presentation?.look = lookNow(); showLook()
        }
        // 3D edge fixing: each tap moves to the next way of cleaning up edges
        val edgeBtn = findViewById<MaterialButton>(R.id.edgeBtn)
        val modes = com.alienware377.hololoop.model.Look.EDGE_MODES
        fun showEdge() { edgeBtn.text = "3D edges: " + modes[prefs.look.edgeFix.coerceIn(0, modes.size - 1)] }
        edgeBtn.setOnClickListener { pushLook { it.copy(edgeFix = (prefs.look.edgeFix + 1) % modes.size) }; showEdge() }
        showEdge()
        // steady edges: smoothing between frames, Off / Normal / Strong
        val steadyBtn = findViewById<MaterialButton>(R.id.steadyBtn)
        val steadyModes = com.alienware377.hololoop.model.Look.STEADY_MODES
        fun showSteady() { steadyBtn.text = "Steady edges: " + steadyModes[prefs.look.steady.coerceIn(0, steadyModes.size - 1)] }
        steadyBtn.setOnClickListener { pushLook { it.copy(steady = (prefs.look.steady + 1) % steadyModes.size) }; showSteady() }
        showSteady()
        val moveBtn = findViewById<MaterialButton>(R.id.steadyMoveBtn)
        val moveModes = com.alienware377.hololoop.model.Look.MOVE_MODES
        fun showMove() { moveBtn.text = "Steady moving things: " + moveModes[prefs.look.steadyMove.coerceIn(0, moveModes.size - 1)] }
        moveBtn.setOnClickListener { pushLook { it.copy(steadyMove = (prefs.look.steadyMove + 1) % moveModes.size) }; showMove() }
        showMove()
        // the depth curve: nine dots to drag, under the 3D look switches
        val lookSection = findViewById<android.widget.LinearLayout>(R.id.secLookBody)
        val depthPanel = DepthCurvePanel(this, { prefs.look }, { pushLook(it) }, { prefs.depthCurveOpen }, { prefs.depthCurveOpen = it })
        lookSection.addView(depthPanel.build(), lookSection.indexOfChild(flip) + 1)
        val coolBtn = findViewById<MaterialButton>(R.id.coolBtn)
        val coolFps = findViewById<Slider>(R.id.coolFpsSlider)
        fun showCool() {
            coolBtn.text = coolingFps?.let { "Cool mode: $it frames a second for now, while the phone cools" }
                ?: if (prefs.coolMode) "Cool mode: on (up to ${prefs.coolFps} frames a second, runs cooler)" else "Cool mode: off (every video frame)"
            coolFps.value = prefs.coolFps.toFloat()
            coolFps.visibility = if (prefs.coolMode) View.VISIBLE else View.GONE
        }
        coolBtn.setOnClickListener { prefs.coolMode = !prefs.coolMode; applyCool(); showCool(); goMenu?.refresh() }
        coolFps.addOnChangeListener { _, v, fromUser -> if (fromUser) { prefs.coolFps = v.toInt(); applyCool(); showCool(); goMenu?.refresh() } }
        showCool()
        refreshCool = { showCool() }
        val heatBtn = findViewById<MaterialButton>(R.id.heatBtn)
        val heatStatus = findViewById<TextView>(R.id.heatStatus)
        val heatLineView = findViewById<TextView>(R.id.heatLine)
        refreshHeatUi = {
            heatBtn.text = "Keep the phone cool: " + if (prefs.keepCool) "on" else "off"
            val temp = HeatGuard.degrees(heat.tempC10) ?: "unknown"
            val line = if (prefs.keepCool) HeatGuard.line(heat.level, heat.tempC10) else null
            heatStatus.text = when {
                !prefs.keepCool -> "Phone $temp. Not watched: nothing is held back."
                line != null -> "$line. It carries on when the phone has cooled."
                else -> "Phone $temp. Fine. Downloads wait when it gets warm, and the Go slows down when it is hot."
            }
            heatLineView.text = line ?: ""
            heatLineView.visibility = if (line != null) View.VISIBLE else View.GONE
        }
        heatBtn.setOnClickListener { keepCool = !prefs.keepCool }
        val chargeBtn = findViewById<MaterialButton>(R.id.chargeBtn)
        refreshChargeUi = {
            chargeBtn.text = when (Charging.fast(this)) {
                true -> "Phone fast charging: on"
                false -> "Phone fast charging: off"
                null -> "Phone charging settings"
            }
        }
        chargeBtn.setOnClickListener {
            if (!Charging.open(this)) Toast.makeText(this, "This phone has no charging page to open", Toast.LENGTH_SHORT).show()
        }
        refreshChargeUi()
        findViewById<MaterialButton>(R.id.goNoticeBtn).setOnClickListener { goPower.askAccess(force = true) }
        refreshHeatUi()
        // lens correction, for a magnifying lens in front of the Go (this phone only)
        val lensAlign = findViewById<Slider>(R.id.lensAlignSlider)
        val lensBoost = findViewById<Slider>(R.id.lensBoostSlider)
        val lensFlip = findViewById<MaterialSwitch>(R.id.lensFlipSwitch)
        val lensAlignLabel = findViewById<TextView>(R.id.lensAlignLabel)
        val lensBoostLabel = findViewById<TextView>(R.id.lensBoostLabel)
        fun showLens() {
            lensAlign.value = prefs.lensAlign.toFloat(); lensBoost.value = prefs.lensBoost.toFloat(); lensFlip.isChecked = prefs.lensFlip
            lensAlignLabel.text = "Lens alignment: " + if (prefs.lensAlign == 0) "0 (no lens)" else "%+d".format(prefs.lensAlign)
            lensBoostLabel.text = "Lens 3D boost: ${prefs.lensBoost}%"
        }
        lensAlign.addOnChangeListener { _, v, fromUser -> if (fromUser) { prefs.lensAlign = v.toInt(); applyLens(); showLens() } }
        lensBoost.addOnChangeListener { _, v, fromUser -> if (fromUser) { prefs.lensBoost = v.toInt(); applyLens(); showLens() } }
        lensFlip.setOnCheckedChangeListener { _, on -> if (on != prefs.lensFlip) { prefs.lensFlip = on; applyLens() } }
        showLens()
        refreshLens = { showLens() }
        showLook()
        lookEditor = { pushLook(it) }
        refreshLookUi = { showLook(); showEdge(); showSteady(); showMove(); depthPanel.refresh(); render() }
        localLook.setOnCheckedChangeListener { _, on ->
            if (on && !prefs.useLocalLook) prefs.localLook = prefs.pcLook     // start from what the PC had
            prefs.useLocalLook = on; presentation?.look = lookNow(); refreshLookUi(); goMenu?.refresh()
        }
        depth.addOnChangeListener { _, v, u -> if (u) pushLook { it.copy(depthiness = v) } }
        focus.addOnChangeListener { _, v, u -> if (u) pushLook { it.copy(focus = v) } }
        fill.setOnCheckedChangeListener { b, on -> if (b.isPressed) pushLook { it.copy(fill = on) } }
        flip.setOnCheckedChangeListener { b, on -> if (b.isPressed) pushLook { it.copy(depthInvert = on) } }
        findViewById<MaterialButton>(R.id.testBtn).setOnClickListener { showTestPattern() }
        findViewById<MaterialButton>(R.id.changePcBtn).setOnClickListener { showPcForm = true; render() }
        bindSections()

        bindSleep()

        val auto = findViewById<MaterialSwitch>(R.id.autoStartSwitch)
        auto.isChecked = prefs.autoStart && Settings.canDrawOverlays(this)
        auto.setOnCheckedChangeListener { b, on ->
            if (!b.isPressed) return@setOnCheckedChangeListener
            prefs.autoStart = on
            if (on && !Settings.canDrawOverlays(this)) {
                // Android only lets an app open itself after a restart with "display over other apps"
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }
    }

    // Settings live in sections that open like a menu; one is open at a time, and each
    // closed one shows a one-line summary of what it is set to.
    private data class Section(val header: View, val body: View, val chevron: View, val summary: TextView)
    private val sections = ArrayList<Section>()

    private fun bindSections() {
        for (key in listOf("Pc", "Look", "Sound", "Sleep", "Phone", "Cool")) {
            fun id(n: String) = resources.getIdentifier("sec$key$n", "id", packageName)
            val sec = Section(findViewById(id("Header")), findViewById(id("Body")), findViewById(id("Chevron")), findViewById(id("Summary")))
            sections += sec
            sec.header.setOnClickListener {
                val open = sec.body.visibility != View.VISIBLE
                for (o in sections) setOpen(o, o === sec && open)
            }
        }
        // not linked yet: open the PC section so the first thing to do is right there
        if (prefs.pcBase.isEmpty()) setOpen(sections[0], true)
    }

    private fun setOpen(sec: Section, open: Boolean) {
        sec.body.visibility = if (open) View.VISIBLE else View.GONE
        sec.chevron.animate().rotation(if (open) 90f else 0f).setDuration(150).start()
    }

    private fun isLinked() = prefs.pcBase.isNotEmpty() && prefs.token.isNotEmpty()

    /** When a sleep ends: a manual "sleep now" lasts until the schedule changes, then the schedule decides. */
    private var wakeCache: Pair<Long, Long?>? = null      // (worked out at, wake time), refreshed every 30 s
    private fun wakeTime(): Long? {
        val now = System.currentTimeMillis()
        wakeCache?.let { (at, v) -> if (now - at < 30_000) return v }
        val s = prefs.sleep
        val c = java.util.Calendar.getInstance()
        var found: Long? = null
        for (i in 0 until 8 * 24 * 60) {
            c.add(java.util.Calendar.MINUTE, 1)
            if (!SleepSchedule.asleep(s, c.timeInMillis)) { found = c.timeInMillis; break }
        }
        wakeCache = now to found
        return found
    }

    private fun ago(t: Long): String {
        val m = (System.currentTimeMillis() - t) / 60_000
        return when { m < 1 -> "just now"; m < 60 -> "$m min ago"; else -> "${m / 60} h ago" }
    }

    private fun bindSleep() {
        val sw = findViewById<MaterialSwitch>(R.id.sleepSwitch)
        val from = findViewById<MaterialButton>(R.id.sleepFrom)
        val to = findViewById<MaterialButton>(R.id.sleepTo)
        val daysGroup = findViewById<ChipGroup>(R.id.sleepDays)
        val names = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
        fun win() = prefs.sleep.windows.first()
        fun save(w: SleepSchedule.Window, enabled: Boolean = prefs.sleep.enabled) {
            prefs.sleep = SleepSchedule.Settings(enabled, listOf(w)); render()
        }
        fun show() {
            val w = win()
            sw.isChecked = prefs.sleep.enabled
            from.text = "Sleep at " + SleepSchedule.hhmm(w.fromMin)
            to.text = "Wake at " + SleepSchedule.hhmm(w.toMin)
        }
        names.forEachIndexed { i, n ->
            val chip = Chip(this).apply {
                text = n; isCheckable = true; isChecked = i in win().days
                setOnCheckedChangeListener { _, on ->
                    val w = win(); val d = w.days.toMutableSet(); if (on) d.add(i) else d.remove(i)
                    save(w.copy(days = d))
                }
            }
            daysGroup.addView(chip)
        }
        show()
        sw.setOnCheckedChangeListener { b, on -> if (b.isPressed) save(win(), on) }
        findViewById<MaterialSwitch>(R.id.sleepScreenOffSwitch).apply {
            isChecked = prefs.sleepScreenOff
            setOnCheckedChangeListener { b, on ->
                if (!b.isPressed) return@setOnCheckedChangeListener
                prefs.sleepScreenOff = on
                if (on) goPower.askAccess()
                if (!on) goScreenOff = false
                syncGoScreen(); render()
            }
        }
        from.setOnClickListener {
            val w = win()
            TimePickerDialog(this, { _, h, m -> save(w.copy(fromMin = h * 60 + m)); show() }, w.fromMin / 60, w.fromMin % 60, true).show()
        }
        to.setOnClickListener {
            val w = win()
            TimePickerDialog(this, { _, h, m -> save(w.copy(toMin = h * 60 + m)); show() }, w.toMin / 60, w.toMin % 60, true).show()
        }
    }

    // ------------------------------------------------------------------ video picker
    private lateinit var picker: View
    private lateinit var pickerCount: TextView
    private lateinit var pickerList: RecyclerView
    private val pickerAdapter = PickerAdapter()
    private val pickerBack = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = closePicker() }

    private fun bindPicker() {
        picker = findViewById(R.id.picker); pickerCount = findViewById(R.id.pickerCount); pickerList = findViewById(R.id.pickerList)
        val dm = resources.displayMetrics
        pickerList.layoutManager = GridLayoutManager(this, (dm.widthPixels / dm.density / 170).toInt().coerceAtLeast(2))
        pickerList.adapter = pickerAdapter
        findViewById<MaterialButton>(R.id.chooseBtn).setOnClickListener { openPicker() }
        findViewById<MaterialButton>(R.id.pickerClose).setOnClickListener { closePicker() }
        onBackPressedDispatcher.addCallback(this, pickerBack)
    }

    private fun openPicker() {
        if (items.isEmpty()) { note("No videos on this phone yet.", 8_000); return }
        thumbs.prune(items)
        refreshPicker()
        picker.visibility = View.VISIBLE; pickerBack.isEnabled = true
        val i = items.indexOfFirst { it.key == current?.key }
        if (i >= 0) pickerList.scrollToPosition(i)
    }

    private fun closePicker() { picker.visibility = View.GONE; pickerBack.isEnabled = false; root.requestFocus() }

    private fun refreshPicker() {
        pickerAdapter.list = items; pickerAdapter.playingKey = current?.key
        pickerAdapter.notifyDataSetChanged()
        pickerCount.text = "${items.size} video${if (items.size == 1) "" else "s"} on this phone. Tap one to play it on the Go."
    }

    private fun pick(it: LoopItem) {
        closePicker()
        errors.remove(it.key); playErrors.clear(it.key)
        if (presentation == null) {
            // no Go yet: this one plays first once it is plugged in
            current = null; prefs.currentKey = it.key
            note("Plug the Go in and \"${it.name}\" plays first.", 10_000); return
        }
        if (asleep) {
            wakeCache = null; SleepSchedule.wakeNow(prefs.sleep); asleep = SleepSchedule.asleep(prefs.sleep)
            // not setAsleep(false): that would start the old video first. The Go screen still has to come back on.
            if (!asleep) { Log.i(TAG, "wake"); goScreenOff = false; syncGoScreen() }
        }
        play(it); render()
    }

    private inner class PickerAdapter : RecyclerView.Adapter<PickerAdapter.Holder>() {
        var list: List<LoopItem> = emptyList()
        var playingKey: String? = null

        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val name: TextView = v.findViewById(R.id.name)
            val length: TextView = v.findViewById(R.id.length)
            val resume: TextView = v.findViewById(R.id.resume)
            val tag: View = v.findViewById(R.id.playingTag)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(layoutInflater.inflate(R.layout.item_loop_video, parent, false))
        override fun getItemCount() = list.size

        override fun onBindViewHolder(h: Holder, pos: Int) {
            val it = list[pos]
            h.name.text = it.name
            h.length.text = if (it.still) "Still" else fmt((it.duration * 1000).toLong())
            h.tag.visibility = if (it.key == playingKey) View.VISIBLE else View.GONE
            val at = if (!it.still && it.duration >= 10 * 60) prefs.resumeAt(it.key) else 0L
            h.resume.text = if (at > 0) "Carries on from ${fmt(at)}" else ""
            h.resume.visibility = if (at > 0) View.VISIBLE else View.GONE
            h.thumb.setImageBitmap(thumbs.get(it) { val i = list.indexOfFirst { x -> x.key == it.key }; if (i >= 0) notifyItemChanged(i) })
            h.itemView.setOnClickListener { _ -> pick(it) }
        }
    }

    private fun showTestPattern() {
        val p = presentation ?: run { note("Plug the Go in first.", 8_000); return }
        val f = File(cacheDir, "viewnum_qs11x6a0.667.png")
        if (!f.exists()) assets.open("test/viewnum_qs11x6a0.667.png").use { i -> f.outputStream().use { i.copyTo(it) } }
        stillRunnable?.let { main.removeCallbacks(it) }
        current = null; playing = true
        p.updateItem(HologramItem(Uri.fromFile(f), "view-number test", HologramKind.QUILT_IMAGE, cols = 11, rows = 6, viewAspect = 0.667f))
        stillRunnable = Runnable { playNext() }.also { main.postDelayed(it, 60_000) }
        note("Test pattern for a minute. Each eye should see one clean number; moving sideways should count up or down by one.")
    }

    private fun fmt(ms: Long): String {
        if (ms <= 0) return "0:00"
        val s = ms / 1000; val h = s / 3600; val m = (s / 60) % 60; val x = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, x) else "%d:%02d".format(m, x)
    }

    private fun render() {
        if (::blackout.isInitialized && blackout.visibility == View.VISIBLE) return    // nobody can see it; showPanel catches up
        val go = presentation != null
        val s = prefs.sleep
        val cal = calibration
        chips.text = listOf(
            if (go) "Go connected" else "Go not plugged in",
            if (cal != null) "calibration ${cal.serial.ifBlank { "saved" }}" else if (isLinked()) "no calibration yet (plug the Go into the PC once)" else "no calibration yet (link the PC)",
            "${items.size} ready",
        ).joinToString("  ·  ")
        nowLabel.text = when {
            asleep -> "Asleep"
            !go -> "Waiting for the Go"
            items.isEmpty() -> "Nothing to play yet"
            heat.pausesVideo -> "Paused: the phone is too hot"
            paused -> "Paused"
            playing -> "Playing on the Go"
            else -> "Starting..."
        }
        val linked = isLinked()
        val err = syncErr
        nowTitle.text = if (asleep) "Sleeping until " + (wakeTime()?.let { java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(it)) } ?: "you wake it")
            else current?.name ?: when {
                items.isNotEmpty() -> ""
                !linked -> "Link your PC below to get videos"
                syncing -> "Getting videos from the PC..."
                err != null -> when (syncErrCode) {
                    401 -> "The PC wants its PIN again"
                    STORAGE_ERR -> if (!fileAccess()) "HoloLoop needs file access" else if (pc.driveMissing()) "The flash drive isn't plugged in" else "Not enough room for videos"
                    else -> "Can't reach the PC right now"
                }
                syncOkAt > 0 -> "No 3D videos on the PC yet"
                else -> "Can't reach the PC right now"
            }
        nowTimes.text = if (current?.still == true || asleep) "" else "${fmt(posMs)} / ${fmt(durMs)}"
        nowProgress.progress = if (durMs > 0) (posMs * 1000 / durMs).toInt() else 0
        playBtn.text = getString(if (paused || !playing) R.string.loop_play else R.string.loop_pause)
        findViewById<MaterialButton>(R.id.shuffleBtn).text = getString(if (prefs.shuffle) R.string.loop_shuffle_on else R.string.loop_shuffle_off)
        sleepBtn.text = getString(if (asleep) R.string.loop_wake_now else R.string.loop_sleep_now)
        val now = System.currentTimeMillis()
        syncStatus.text = if (now < noteUntil) note else syncText
        pcStatus.text = when {
            now < pcNoteUntil -> pcNote
            !linked -> "Not linked yet. Open HoloLoop on the PC, then press Find my PC."
            syncing -> "Linked to ${prefs.pcBase}. Checking for videos..."
            err != null && syncErrCode == 401 -> "${prefs.pcBase} wants its PIN again. Type it below and press Connect."
            err != null -> "Can't reach ${prefs.pcBase} right now" + (if (syncOkAt > 0) " (last good check ${ago(syncOkAt)})." else ".")
            syncOkAt > 0 -> "Linked to ${prefs.pcBase}. Last good check ${ago(syncOkAt)}."
            else -> "Linked to ${prefs.pcBase}."
        }
        val gn = if (::goWatch.isInitialized) goWatch.notice else null
        findViewById<TextView>(R.id.goNoticeText).apply { text = gn?.text ?: ""; visibility = if (gn != null) View.VISIBLE else View.GONE }
        findViewById<View>(R.id.goNoticeBtn).visibility = if (gn?.needsAccess == true) View.VISIBLE else View.GONE
        findViewById<View>(R.id.pcForm).visibility = if (!linked || showPcForm) View.VISIBLE else View.GONE
        findViewById<View>(R.id.changePcBtn).visibility = if (linked && !showPcForm) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.sleepStatus).text = when {
            asleep && !SleepSchedule.scheduledAsleep(s) -> "Asleep now (you pressed Sleep now)."
            asleep -> "Asleep now (scheduled)."
            !s.enabled -> "Off: plays all day and night."
            prefs.sleepScreenOff && goPower.present && !goPower.hasAccess ->
                "Awake now. To switch the Go's screen fully off at night, allow HoloLoop to use the Looking Glass Go when Android asks."
            SleepSchedule.scheduledAsleep(s) -> "Awake now (you pressed Wake up)."
            else -> "Awake now."
        }
        renderSummaries(linked)
        if (::picker.isInitialized && picker.visibility == View.VISIBLE &&
            (pickerAdapter.list !== items || pickerAdapter.playingKey != current?.key)) refreshPicker()
    }

    /** What the Cool mode section shows when it is closed. */
    private fun coolSummary(): String {
        val rate = if (prefs.coolMode) "${prefs.coolFps} fps" else "off"
        val keep = if (prefs.keepCool) "keeps the phone cool" else "phone not watched"
        return "Cool mode $rate, $keep" + (coolingFps?.let { ", now $it fps" } ?: "")
    }

    private fun renderSummaries(linked: Boolean) {
        if (sections.size < 5) return
        val l = prefs.look
        val edge = com.alienware377.hololoop.model.Look.EDGE_MODES.getOrElse(l.edgeFix) { "" }
        val err = syncErr
        sections[0].summary.text = when {
            !linked -> "Not linked yet"
            syncing -> "Linked, getting videos"
            err != null && syncErrCode == 401 -> "PIN needed again"
            err != null && syncErrCode == STORAGE_ERR -> "Linked, but videos can't be saved right now"
            err != null -> "Can't reach the PC right now"
            syncOkAt > 0 -> "Linked, ${items.size} video${if (items.size == 1) "" else "s"}, last check ${ago(syncOkAt)}"
            else -> "Linked to ${prefs.pcBase}"
        }
        sections[1].summary.text = (if (prefs.useLocalLook) "This phone's settings, 3D ${(l.depthiness / 0.8f * 100).toInt()}%" else "The PC's settings") +
            ", edges: ${edge.lowercase()}"
        sections[2].summary.text = if (prefs.muted) "Off" else "On, ${(prefs.volume * 100).toInt()}%"
        val s = prefs.sleep
        val w = s.windows.firstOrNull()
        sections[3].summary.text = if (asleep && (!s.enabled || w == null)) "Asleep now (you pressed Sleep now)" else
            if (!s.enabled || w == null) "Off, plays all day and night" else
            "Black from ${SleepSchedule.hhmm(w.fromMin)} to ${SleepSchedule.hhmm(w.toMin)}" +
                (if (w.days.size == 7) ", every day" else ", ${w.days.size} days a week") +
                (if (asleep) ", asleep now" else "")
        sections[4].summary.text = "Starts with the phone: " + (if (prefs.autoStart && Settings.canDrawOverlays(this)) "on" else "off")
        if (sections.size > 5) sections[5].summary.text = coolSummary()
    }

    companion object { private const val TAG = "HoloLoop"; private const val HOLD_MS = 500L
        private const val DOUBLE_PRESS_MS = 350L; private const val MENU_TIMEOUT_MS = 30_000L
        private const val GAP_GRACE_MS = 5_000L
        /** The Go's lowest drawing rate (the bottom of cool mode's range), used while the phone is hot. */
        private const val HEAT_FPS = 12 }
}
