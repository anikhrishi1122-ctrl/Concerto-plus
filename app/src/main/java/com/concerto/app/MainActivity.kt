package com.concerto.app

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.IOException
import kotlin.math.min


class MainActivity : Activity() {

    internal val project = Project()
    internal lateinit var engine: Engine
    internal val recorder = Recorder()
    private val micMeter = MicMeter()
    private var micPopup: MicLevelPopup? = null
    private var micBtn: VecButton? = null
    private var phoneHost: FrameLayout? = null
    private var dial: SpeedDial? = null
    private var phoneMenuBtn: NavButton? = null
    private var phoneAddBtn: NavButton? = null
    internal lateinit var timeline: TimelineView
    internal lateinit var timelineHost: TimelineHost
    private lateinit var timeText: TextView
    private lateinit var playBtn: IconButton
    private lateinit var recBtn: IconButton
    private lateinit var panBtn: VecButton
    internal var gainBtn: VecButton? = null
    private lateinit var titleText: TextView
    private lateinit var browser: BrowserPanel
    private var browserHolder: FrameLayout? = null
    private var browserOpen = false
    private var browserAnim: ValueAnimator? = null
    private var browserBtn: VecButton? = null
    private var fxPanel: FxPanel? = null
    private var fxOpen = false
    private var fxOverlay: FrameLayout? = null
    internal val fxWindows = ArrayList<FxWindow>()
    private var time2Text: TextView? = null
    private var stText: TextView? = null
    private var s1Text: TextView? = null
    private var s2Text: TextView? = null
    private var s3Text: TextView? = null
    private var snapBox: CheckBox? = null
    private var recFrom = 0.0
    internal var toast: Toast? = null
    internal var projectUri: Uri? = null
    internal var projectName = "Untitled project"
    internal var savedRevision = 0
    internal var afterSave: (() -> Unit)? = null
    internal var exportFmt = 0
    internal var busyDialog: AlertDialog? = null
    internal var clipboard: List<Piece> = emptyList()
    private var loop = false
    private lateinit var loopBtn: VecButton
    private lateinit var spectralBtn: VecButton
    private var meterView: MasterStrip? = null
    private var muteBtn: VecButton? = null
    private var levelSlider: LevelSlider? = null
    private var bpmText: TextView? = null
    private var sigText: TextView? = null
    private var unitBox: View? = null
    private var builtWorkspace = -1
    private var builtToolbar = ""
    private val workspaceNames = listOf("Simple", "Full", "Studio")
    private val timeSigs = listOf(2 to 4, 3 to 4, 4 to 4, 5 to 4, 6 to 4, 7 to 4, 3 to 8, 6 to 8, 9 to 8, 12 to 8)
    internal var homeView: HomeView? = null
    internal var projectPane: View? = null
    internal var tabsBar: TabsBar? = null
    private var menuBarView: View? = null
    internal var homeShown = true
    internal var lastEffect = -1
    private val builtInNames = listOf("Fade In", "Fade Out", "Normalize", "Reverse")
    private val lastEffectName: String? get() = builtInNames.getOrNull(lastEffect)
    private var lastFxName: String? = null
    internal var lastFxRun: (() -> Unit)? = null
    private var recNewTrack = false
    internal var fullscreen = true
    private val menus: DeskMenus by lazy { DeskMenus(this) }
    internal val prefs: Prefs by lazy { Prefs(this) }
    private val menuNames = listOf("File", "Edit", "Select", "View", "Record", "Tracks", "Generate", "Effect", "Analyze", "Tools", "Help")

    /** A copied clip. start is relative to the start of the copied range. */
    internal class Piece(val trackOff: Int, val clip: Clip)

    /** The part of a clip that sits inside the selection, as a detached copy with an absolute start. */
    internal class RangePiece(val track: Track, val trackIdx: Int, val clip: Clip)
    internal lateinit var autosave: Autosave

    private val ticker = object : Runnable {
        override fun run() {
            if (recorder.active) {
                timeline.head = recFrom + recorder.seconds
                meterView?.feed(recorder.peak, recorder.peak)
            } else if (engine.playing) {
                timeline.head = engine.headSeconds()
                meterView?.feed(engine.peakL, engine.peakR)
            } else {
                meterView?.reset()
                timeline.invalidate() // one last redraw so the playhead rests where playback stopped
                return
            }
            timeline.followHead()
            timeline.invalidateIfMoved()
            updateInfo()
            timeline.postOnAnimation(this)
        }
    }

    internal fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Tablet layout with the menu bar, tabs and wide track headers. Used on tablets and on phones turned sideways (any screen at least 640dp wide). */
    private val desk: Boolean get() = resources.configuration.screenWidthDp >= 640

    /** Only a very narrow landscape window (for example split screen) falls back to the compact side-rail layout. */
    private val phoneLand: Boolean
        get() = !desk && resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    private var builtLand = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try { Perf.onCreateStart() } catch (e: Throwable) { }
        AppFont.applyTo(theme)
        AudioDevices.load(this)
        BUFFER_MS = prefs.bufferMs
        DITHER_MODE = prefs.dither
        Dsp.quality = prefs.quality
        Spectro.setParams(SpecParams.from(prefs))
        TrackOpts.newFormat = prefs.defaultFormat
        applyTheme()
        fullscreen = getSharedPreferences("ui", MODE_PRIVATE).getBoolean("fullscreen", true)
        // Draw edge to edge on every Android version, so the layout pads itself for the bars and the cutout
        // (see the insets listener in buildUi). This is what makes full screen look the same in both landscape directions.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or LAYOUT_FLAGS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val wlp = window.attributes
            wlp.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            window.attributes = wlp
        }
        engine = Engine(project)
        autosave = Autosave(filesDir)
        engine.onFinished = {
            timeline.head = engine.headSeconds()
            refreshUi()
        }

        timeline = TimelineView(this, project)
        timelineHost = TimelineHost(this, timeline)
        timeline.showClipping = prefs.showClipping
        timeline.showRms = prefs.showRms
        timeline.rulerFmt = { t, step ->
            val f = prefs.timeFormat
            val min = when (f) { 1, 5 -> 0.001; 2, 3 -> 1.0; 4 -> 0.01; 8, 9, 10, 11, 12, 13, 14, 15, 16 -> 0.05; else -> 0.0 }
            if (f != TimeFmt.DEFAULT && step >= min) TimeFmt.format(f, t, project.bpm, project.beatsPerBar) else null
        }
        timeline.onChange = { refreshUi() }
        timeline.onLoopEdited = {
            // The engine reads the loop region when playback starts, so restart from where we are.
            if (loop && engine.playing && !recorder.active) startPlayback(engine.headSeconds())
            refreshUi()
        }
        timeline.onTrackMenu = { t, r -> trackMenu(t, r) }
        timeline.onClipMenu = { c, x, y -> clipMenu(c, x, y) }
        timeline.onEmptyMenu = { t, _, x, y -> emptyMenu(t, x, y) }
        timeline.onRulerTap = { t, x, y -> rulerPopup(t, x, y) }
        timeline.onPanRequest = { panDialog(it) }
        timeline.onFxRequest = { t -> openFxPanel(t) }
        timeline.onAddRequest = { showAddTrackPopup() }
        timeline.onBrowserToggle = { toggleBrowser() }
        timeline.onDropFile = { uri, name, track, at -> importUri(uri, name, at, track, track == null) }
        browser = BrowserPanel(this).apply {
            onAddFolder = { pickFolder() }
            onOpenFile = { uri, _ -> importUri(uri, forceNew = true) }
            onMessage = { toast(it) }
        }
        timeline.onHeadChanged = { h ->
            if (engine.playing && !recorder.active && !timeline.scrubbing) startPlayback(h)
            refreshUi()
        }

        buildUi()
        // The start animation plays on a fresh launch only, not when the screen is turned or the app is rebuilt.
        try { Perf.watchFirstFrame(window.decorView) } catch (e: Throwable) { }
        // A failure in the start animation must never stop the app from opening.
        if (savedInstanceState == null && prefs.startupAnimation) {
            try { SplashView.show(this) } catch (e: Throwable) { }
        }
        val opened = viewedFile(intent)
        if (opened != null) {
            // A tapped .cnp file wins over the crash recovery prompt. The recovery file stays for next time.
            keepAccess(intent, opened)
            loadProject(opened)
        } else {
            restoreAutosave()
        }
        offerCrashReport()
        // The first run pages. They wait until the window is laid out.
        if (!prefs.setupDone) window.decorView.post { SplashView.whenDone { if (!isFinishing && !isDestroyed) showQuickSetup() } }
    }

    /** If the last run crashed and crash reports are on, offers to send the saved report by any mail or messaging app. */
    private fun offerCrashReport() {
        val f = File(filesDir, "crash.txt")
        if (!f.exists()) return
        if (!prefs.crashReports) { f.delete(); return }
        val text = try { f.readText() } catch (e: Exception) { f.delete(); return }
        f.delete()
        window.decorView.post { SplashView.whenDone {
            if (isFinishing || isDestroyed) return@whenDone
            dlgBuilder(this).setTitle("Concerto closed unexpectedly")
                .setMessage("Send the crash report to the developer? It holds the app version, device model and the error, and no audio.")
                .setPositiveButton("Send") { _, _ ->
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "Concerto crash report")
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    try { startActivity(Intent.createChooser(send, "Send crash report")) } catch (e: Exception) { toast("No app can send it.") }
                }
                .setNegativeButton("Not now", null).show()
        } }
    }

    /** The project a "open with" intent points at, or null. */
    private fun viewedFile(i: Intent?): Uri? =
        if (i != null && i.action == Intent.ACTION_VIEW) i.data else null

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val uri = viewedFile(intent) ?: return
        if (recorder.active) {
            toast("Stop recording first.")
            return
        }
        if (busyDialog != null) return
        keepAccess(intent, uri)
        guardUnsaved { loadProject(uri) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (desk != timeline.desk || phoneLand != builtLand) buildUi()
    }

    // ---- layout ----
    internal fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

    private fun boxBg(radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(C.BG)
        setStroke(dp(1), C.LINE)
    }

    private fun pressBg(radius: Int) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
            cornerRadius = dp(radius).toFloat()
            setColor(C.LINE)
        })
        addState(intArrayOf(), ColorDrawable(0))
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(C.LINE)
        layoutParams = lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    internal fun tv(size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        textSize = size * C.textScale.coerceIn(0.8f, 1.4f)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        fontFeatureSettings = "tnum"
    }

    private fun vb(res: Int, desc: String, radius: Float, tip: String = desc, onClick: () -> Unit) = VecButton(this, res, radius).apply {
        contentDescription = desc
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) tooltipText = tip
        setOnClickListener { onClick() }
    }

    private fun iconView(res: Int, color: Int, sizeDp: Int, padDp: Int) = ImageView(this).apply {
        setImageResource(res)
        setColorFilter(color)
        setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp))
        layoutParams = lp(dp(sizeDp + padDp * 2), dp(sizeDp + padDp * 2))
    }

    private fun buildUi() {
        dial?.dismiss(false)
        dial = null
        phoneMenuBtn = null
        phoneAddBtn = null
        phoneDock = null
        phoneDockLine = null
        phoneHost = null
        browserBtn = null
        timeline.desk = desk
        timeline.barsRuler = desk && prefs.workspace == 2
        (timelineHost.parent as? ViewGroup)?.removeView(timelineHost)
        micPopup?.dismiss()
        micBtn = null
        time2Text = null
        lockedShape.clear()
        stText = null
        s1Text = null
        s2Text = null
        s3Text = null
        snapBox = null
        meterView = null
        levelSlider = null
        bpmText = null
        sigText = null
        unitBox = null
        homeView = null
        projectPane = null
        tabsBar = null
        menuBarView = null
        if (!desk) homeShown = false
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Full screen: the layout draws right to the screen edge, under the camera cutout, so there is no
            // empty strip beside the camera. Only the system bars and the keyboard are padded for (the cutout
            // is deliberately left out; the window is set to LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS / SHORT_EDGES).
            setBackgroundColor(C.PANEL)
            setOnApplyWindowInsetsListener { v, ins ->
                val l: Int
                val t: Int
                val r: Int
                val b: Int
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val i = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                    l = i.left; t = i.top; r = i.right; b = i.bottom
                } else {
                    @Suppress("DEPRECATION")
                    l = ins.systemWindowInsetLeft
                    @Suppress("DEPRECATION")
                    t = ins.systemWindowInsetTop
                    @Suppress("DEPRECATION")
                    r = ins.systemWindowInsetRight
                    @Suppress("DEPRECATION")
                    b = ins.systemWindowInsetBottom
                }
                v.setPadding(l, t, r, b)
                ins
            }
        }
        timeText = tv(22f, C.TEXT, true)
        titleText = tv(15f, C.TEXT, true).apply {
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { fileMenu() }
        }
        builtLand = phoneLand
        if (desk) buildDesk(root) else if (phoneLand) buildPhoneLand(root) else buildPhone(root)
        if (desk) {
            setContentView(root)
        } else {
            // The phone menu draws over everything, so the layout sits in a frame it can add to.
            val host = FrameLayout(this)
            host.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            phoneHost = host
            fxWindows.clear()
            fxOverlay = host
            setContentView(host)
        }
        refreshUi()
    }

    /** Stop, play and record, sized differently on phone and tablet. The phone's are flat, with a ringed play button. */
    private fun transportButtons(radius: Float, phone: Boolean = false): List<View> {
        val stopBtn = IconButton(this, IconButton.Kind.STOP, radiusDp = radius, flat = phone)
        playBtn = if (phone) IconButton(this, IconButton.Kind.PLAY, primary = true, radiusDp = radius, ringColor = C.BG)
            else IconButton(this, IconButton.Kind.PLAY, primary = true, radiusDp = radius)
        recBtn = IconButton(this, IconButton.Kind.REC, radiusDp = radius, flat = phone)
        stopBtn.contentDescription = "Stop"
        playBtn.contentDescription = "Play or pause"
        recBtn.contentDescription = "Record"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            stopBtn.tooltipText = "Stop"
            playBtn.tooltipText = "Play/Pause (P)"
            recBtn.tooltipText = "Record"
        }
        stopBtn.setOnClickListener { stopAndRewind() }
        playBtn.setOnClickListener { togglePlay() }
        recBtn.setOnClickListener { toggleRec() }
        return listOf(stopBtn, playBtn, recBtn)
    }

    /** A flat icon for the phone's bottom bar. Its tap animation runs, then the action. */
    private fun nav(res: Int, desc: String, anim: NavAnim, onClick: () -> Unit) = NavButton(this, res, anim).apply {
        contentDescription = desc
        setOnClickListener {
            bump()
            onClick()
        }
    }

    private fun buildPhone(root: LinearLayout) {
        // The browser button sits left of the title; the title moves right to make room for it.
        val toggle = vb(R.drawable.ic_sidebar, "Browser and effects", 8f, "Show or hide the browser") { toggleBrowser() }
        browserBtn = toggle
        toggle.active = browserOpen || fxOpen
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C.PANEL)
            setPadding(dp(10), dp(8), dp(14), dp(8))
            addView(toggle, lp(dp(38), dp(34)).apply { marginEnd = dp(10) })
            addView(titleText, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(timeText)
        }
        root.addView(top)
        root.addView(divider())
        root.addView(timelineHost, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.setBackgroundColor(C.BG)
        root.addView(phoneSheet(), lp(ViewGroup.LayoutParams.MATCH_PARENT, if (browserOpen || fxOpen) sheetSize() else 0))
        val dockLine = divider()
        phoneDockLine = dockLine
        root.addView(dockLine)

        // Bottom bar: a rounded bar with three icons each side and a raised play button in the middle.
        val tb = transportButtons(34f, phone = true)
        val menuBtn = nav(R.drawable.ic_list, "Menu", NavAnim.QUARTER) { phoneMenu() }
        phoneMenuBtn = menuBtn
        val left = listOf(
            nav(R.drawable.ic_undo, "Undo", NavAnim.SPIN_LEFT) { undo() },
            nav(R.drawable.ic_redo, "Redo", NavAnim.SPIN_RIGHT) { redo() },
            tb[0]
        )
        // Add track opens the same Mono, Stereo and Label cards as the tablet's Add new button, rising above the bar.
        val addBtn = nav(R.drawable.ic_plus, "Add track", NavAnim.QUARTER) { showAddTrackPopup(phoneAddBtn) }
        phoneAddBtn = addBtn
        val right = listOf(tb[2], addBtn, menuBtn)
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(32).toFloat()
                setColor(C.PANEL)
                setStroke(dp(1), C.LINE)
            }
            elevation = dp(6).toFloat()
            setPadding(dp(6), 0, dp(6), 0)
        }
        for (v in left) pill.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        pill.addView(View(this), LinearLayout.LayoutParams(dp(72), 1))
        for (v in right) pill.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        panBtn = vb(R.drawable.ic_hand, "Pan only, lock editing", 10f) { togglePan() }
        loopBtn = vb(R.drawable.ic_loop, "Loop region", 10f, "Toggle loop region (L)") { toggleLoop() }
        spectralBtn = vb(R.drawable.ic_spectral, "Spectral view", 10f, "Toggle spectral view") { toggleSpectral() }
        // panBtn, loopBtn and spectralBtn are not shown on the phone; they only keep their on/off state for the menu.
        val dock = FrameLayout(this).apply {
            setBackgroundColor(0)
            setPadding(dp(12), 0, dp(12), dp(10))
            clipChildren = false
            clipToPadding = false
        }
        dock.addView(pill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)).apply { topMargin = dp(26) })
        dock.addView(tb[1], FrameLayout.LayoutParams(dp(68), dp(68), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(8) })
        phoneDock = dock
        root.addView(dock)
        syncDockOverlap(if (browserOpen || fxOpen) sheetSize() else 0)
    }

    /**
     * A phone turned sideways, after Sequence's landscape phone layout: the whole height goes to the tracks. A slim title
     * strip sits on top, the browser and effects open as a side panel on the left, and the transport and edit buttons
     * are a vertical pill on the right, where the thumb is. System bars are hidden when Full screen is on.
     */
    private fun buildPhoneLand(root: LinearLayout) {
        root.orientation = LinearLayout.HORIZONTAL
        root.setBackgroundColor(C.BG)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        val toggle = vb(R.drawable.ic_sidebar, "Browser and effects", 8f, "Show or hide the browser") { toggleBrowser() }
        browserBtn = toggle
        toggle.active = browserOpen || fxOpen

        // Left: the browser and the Live effects panel, one at a time, sliding in from the edge.
        val pw = dp(LAND_PANEL_W)
        val holder = FrameLayout(this).apply { setBackgroundColor(C.PANEL) }
        (browser.parent as? ViewGroup)?.removeView(browser)
        browser.sheet(false)
        holder.addView(browser, FrameLayout.LayoutParams(pw, match))
        browserHolder = holder
        timeline.browserOpen = browserOpen
        holder.addView(makeFxPanel(), FrameLayout.LayoutParams(pw, match))
        browser.visibility = if (fxOpen) View.GONE else View.VISIBLE
        root.addView(holder, lp(if (browserOpen || fxOpen) pw else 0, match))

        // Middle: title strip and the tracks.
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C.PANEL)
            setPadding(dp(8), dp(2), dp(12), dp(2))
            addView(toggle, lp(dp(34), dp(30)).apply { marginEnd = dp(8) })
            addView(titleText, lp(0, wrap, 1f))
            addView(timeText)
        }
        col.addView(top)
        col.addView(divider())
        col.addView(timelineHost, lp(match, 0, 1f))
        root.addView(col, lp(0, match, 1f))

        // Right: a vertical pill. Undo, redo, stop, play, record, add track, menu.
        val tb = transportButtons(24f, phone = true)
        val menuBtn = nav(R.drawable.ic_list, "Menu", NavAnim.QUARTER) { phoneMenu() }
        phoneMenuBtn = menuBtn
        val addBtn = nav(R.drawable.ic_plus, "Add track", NavAnim.QUARTER) { showAddTrackPopup(phoneAddBtn) }
        phoneAddBtn = addBtn
        val undoBtn = nav(R.drawable.ic_undo, "Undo", NavAnim.SPIN_LEFT) { undo() }
        val redoBtn = nav(R.drawable.ic_redo, "Redo", NavAnim.SPIN_RIGHT) { redo() }
        panBtn = vb(R.drawable.ic_hand, "Pan only, lock editing", 10f) { togglePan() }
        loopBtn = vb(R.drawable.ic_loop, "Loop region", 10f, "Toggle loop region (L)") { toggleLoop() }
        spectralBtn = vb(R.drawable.ic_spectral, "Spectral view", 10f, "Toggle spectral view") { toggleSpectral() }
        // panBtn, loopBtn and spectralBtn are not shown on the phone; they only keep their on/off state for the menu.
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(C.PANEL)
                setStroke(dp(1), C.LINE)
            }
            elevation = dp(6).toFloat()
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        fun add(v: View, size: Int, gap: Int = 2) =
            pill.addView(v, LinearLayout.LayoutParams(dp(size), dp(size)).apply { topMargin = dp(gap); bottomMargin = dp(gap) })
        add(undoBtn, 44)
        add(redoBtn, 44)
        add(tb[0], 44)
        add(tb[1], 58, 4)
        add(tb[2], 44)
        add(addBtn, 44)
        add(menuBtn, 44)
        val rail = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(dp(4), dp(6), dp(8), dp(6))
            addView(pill, FrameLayout.LayoutParams(match, wrap, Gravity.CENTER_VERTICAL))
        }
        root.addView(rail, lp(dp(LAND_RAIL_W), match))
    }

    /** Height of the phone's bottom sheet that holds the browser and the Live effects. */
    private fun sheetSize(): Int =
        (resources.displayMetrics.heightPixels * 0.36f).toInt().coerceIn(dp(230), dp(380)) + dp(PHONE_OVERLAP)

    /** The phone's bottom bar has this much empty space above its pill. The sheet runs down behind it, so the list reaches the pill. */
    private val PHONE_OVERLAP = 26
    private var phoneDock: View? = null
    private var phoneDockLine: View? = null

    private fun syncDockOverlap(sheetH: Int) {
        val d = phoneDock ?: return
        val lp = d.layoutParams as? LinearLayout.LayoutParams ?: return
        val m = -Math.min(sheetH, dp(PHONE_OVERLAP))
        phoneDockLine?.visibility = if (sheetH > 0) View.INVISIBLE else View.VISIBLE
        if (lp.topMargin != m) {
            lp.topMargin = m
            d.layoutParams = lp
        }
    }

    /** Size of the left or bottom slot for the browser, by layout. */
    private fun panelSize(): Int = if (desk) dp(BROWSER_W) else if (phoneLand) dp(LAND_PANEL_W) else sheetSize()

    /**
     * The phone's bottom sheet. It sits between the timeline and the bottom bar, holds the browser and the Live
     * effects panel (one at a time, like the tablet's left slot) and slides up from the bar. The timeline gives way.
     */
    private fun phoneSheet(): FrameLayout {
        val sheet = FrameLayout(this).apply { setBackgroundColor(C.PANEL) }
        val h = sheetSize()
        (browser.parent as? ViewGroup)?.removeView(browser)
        browser.sheet(true)
        browser.visibility = if (fxOpen) View.GONE else View.VISIBLE
        sheet.addView(browser, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))
        val panel = makeFxPanel()
        sheet.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))
        // A line along the top edge and a handle. Pulling the handle down, or tapping it, closes the sheet.
        sheet.addView(View(this).apply { setBackgroundColor(C.LINE) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        val grab = FrameLayout(this)
        grab.addView(View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(2).toFloat()
                setColor(C.LINE)
            }
        }, FrameLayout.LayoutParams(dp(36), dp(4), Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(5) })
        var downY = 0f
        var closed = false
        grab.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { downY = e.rawY; closed = false }
                android.view.MotionEvent.ACTION_MOVE -> if (!closed && e.rawY - downY > dp(28)) { closed = true; closeSheet() }
                android.view.MotionEvent.ACTION_UP -> {
                    if (!closed && Math.abs(e.rawY - downY) < dp(8)) { closed = true; v.performClick(); closeSheet() }
                }
            }
            true
        }
        // Only the middle of the top edge is the handle, so the panel headers' own buttons stay tappable.
        sheet.addView(grab, FrameLayout.LayoutParams(dp(120), dp(16), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        browserHolder = sheet
        return sheet
    }

    /** Slides the phone's sheet away, whichever panel is showing. */
    private fun closeSheet() {
        if (fxOpen) closeFxPanel()
        if (browserOpen) toggleBrowser()
    }

    private fun syncBrowserBtn() {
        browserBtn?.active = if (desk) false else (browserOpen || fxOpen)
    }

    /**
     * Makes a toolbar row fit [availPx] without scrolling. It takes space back in steps, stopping as soon
     * as the row fits: tighter gaps, a shorter level slider, then slightly narrower buttons.
     */
    private fun fitToolbar(row: LinearLayout, availPx: Int) {
        val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val kids = (0 until row.childCount).map { row.getChildAt(it) }
        fun fits(): Boolean {
            // measure() skips work when it thinks nothing changed, so mark the row and its children dirty first.
            row.forceLayout()
            for (k in kids) k.forceLayout()
            row.measure(spec, spec)
            return row.measuredWidth <= availPx
        }
        if (fits()) return
        fun lpOf(v: View) = v.layoutParams as LinearLayout.LayoutParams
        for (k in kids) lpOf(k).marginEnd = minOf(lpOf(k).marginEnd, dp(3))
        if (fits()) { row.requestLayout(); return }
        levelSlider?.let { lpOf(it).width = dp(80) }
        if (fits()) { row.requestLayout(); return }
        levelSlider?.let { lpOf(it).width = dp(64) }
        for (w in intArrayOf(32, 30, 28, 26)) {
            if (fits()) break
            for (k in kids) {
                val p = lpOf(k)
                if (p.weight == 0f && (p.width == dp(36) || p.width == dp(38) || p.width == dp(32) || p.width == dp(30) || p.width == dp(28))) p.width = dp(w)
            }
        }
        row.requestLayout()
    }

    /** The phone's menu button: rows rise from the bar in a stack. */
    private fun phoneMenu() {
        val host = phoneHost ?: return
        val anchor = phoneMenuBtn ?: return
        if (dial?.isOpen == true) {
            dial?.back()
            return
        }
        dial = SpeedDial(this, host, anchor).also { it.show(dialTop()) }
    }

    private fun dialTop(): List<DialItem> = listOf(
        DialItem("File", R.drawable.ic_file, children = { fileDial() }),
        DialItem("Edit", R.drawable.ic_copy, children = { editDial() }),
        DialItem("Generate", R.drawable.ic_wave, children = { generateDial() }),
        DialItem("Effects", R.drawable.ic_fx, children = { effectsDial() }),
        DialItem("View", R.drawable.ic_zfit, children = { viewDial() }),
        DialItem("Grid and tempo", R.drawable.ic_grid, children = { gridDial() }),
        DialItem("Pan only", R.drawable.ic_hand, on = timeline.panOnly, action = { togglePan() }),
        DialItem("Loop region", R.drawable.ic_loop, on = loop, action = { toggleLoop() }),
        DialItem("Split at playhead", R.drawable.ic_split, action = { split() }),
        DialItem("Import audio", R.drawable.ic_import, action = { importFile() })
    )

    private fun fileDial(): List<DialItem>? {
        if (recorder.active) {
            toast("Stop recording first.")
            return null
        }
        if (busyDialog != null) return null
        return listOf(
            DialItem("New project", R.drawable.ic_file_plus, action = { guardUnsaved { newProject() } }),
            DialItem("Open project", R.drawable.ic_folder, action = { guardUnsaved { openProject() } }),
            DialItem("Save", R.drawable.ic_save, action = { saveProject(false, null) }),
            DialItem("Save as", R.drawable.ic_save_as, action = { saveProject(true, null) }),
            DialItem("Export WAV", R.drawable.ic_export, action = { exportWav() })
        )
    }

    private fun editDial(): List<DialItem>? {
        if (timeline.panOnly) {
            toast("Turn off pan only to edit.")
            return null
        }
        return listOf(
            DialItem("Cut", R.drawable.ic_cut, action = { cutSelection() }),
            DialItem("Copy", R.drawable.ic_copy, action = { if (copySelection()) toast("Copied") }),
            DialItem("Paste at playhead", R.drawable.ic_paste, action = { pasteClip() }),
            DialItem("Duplicate", R.drawable.ic_duplicate, action = { duplicateClip() }),
            DialItem("Delete", R.drawable.ic_trash, action = { deleteClip() }),
            DialItem("Silence", R.drawable.ic_silence, action = { silenceRange() }),
            DialItem("Select", R.drawable.ic_select_all, action = { selectMenu() })
        )
    }

    private fun effectsDial(): List<DialItem>? {
        if (!effectsReady()) return null
        val names = listOf(
            "Fade in" to R.drawable.ic_fade_in, "Fade out" to R.drawable.ic_fade_out,
            "Normalize" to R.drawable.ic_bars, "Reverse" to R.drawable.ic_reverse,
            "Louder 3 dB" to R.drawable.ic_speaker, "Louder 6 dB" to R.drawable.ic_speaker,
            "Quieter 3 dB" to R.drawable.ic_volume_low, "Quieter 6 dB" to R.drawable.ic_volume_low
        )
        return names.mapIndexed { i, n -> DialItem(n.first, n.second, action = { applyEffect(i) }) }
    }

    private fun viewDial(): List<DialItem> {
        val spec = project.tracks.any { it.viz == TrackOpts.VIZ_SPEC }
        return listOf(
            DialItem("Zoom in", R.drawable.ic_zi, action = { timeline.zoomIn() }),
            DialItem("Zoom out", R.drawable.ic_zo, action = { timeline.zoomOut() }),
            DialItem("Fit project", R.drawable.ic_zfit, action = { timeline.fit() }),
            DialItem("Spectral view", R.drawable.ic_spectral, on = spec, action = { toggleSpectral() })
        )
    }

    private fun gridDial(): List<DialItem> = listOf(
        DialItem("Grid and snap", R.drawable.ic_grid, on = project.grid, action = {
            project.grid = !project.grid
            project.touch()
            refreshUi()
        }),
        DialItem("Metronome click", R.drawable.ic_music, on = project.click, action = {
            project.click = !project.click
            project.touch()
            refreshUi()
        }),
        DialItem("Tempo " + fmtBpm(project.bpm) + " BPM", R.drawable.ic_metronome, action = { tempoDialog() })
    )

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onBackPressed() {
        if (dial?.isOpen == true) {
            dial?.back()
            return
        }
        if (!desk && (browserOpen || fxOpen)) {
            closeSheet()
            return
        }
        super.onBackPressed()
    }

    private fun deskMenu(name: String, anchor: View) {
        if (name == "File") {
            if (recorder.active) {
                toast("Stop recording first.")
                return
            }
            if (busyDialog != null) return
        }
        menus.show(anchor, menuFor(name))
    }

    private fun menuFor(name: String): List<MItem> {
        val proj = !homeShown
        val editable = proj && !timeline.panOnly
        val hasClip = timeline.selClip?.let { project.findClip(it) != null } == true
        val hasRange = timeline.hasRange
        val hasSel = hasRange || hasClip
        val canFx = hasSel || (prefs.applyAllWhenNoSel && project.end() > 0.0)
        val hasAudio = project.end() > 0.0
        val trackSel = timeline.selTrack?.let { it in project.tracks } == true
        val recents = if (name == "File") Recents.list(this) else emptyList()
        return buildMenu {
            when (name) {
                "File" -> {
                    item("New...") { guardUnsaved { newProject() } }
                    item("Open...") { guardUnsaved { openProject() } }
                    sub("Open recent") {
                        for (r in recents.take(10)) item(r.name) { guardUnsaved { loadProject(Uri.parse(r.uri)) } }
                    }
                    sep()
                    item("Import...", proj) { importFile() }
                    sep()
                    item("Save", proj) { saveProject(false, null) }
                    item("Save as...", proj) { saveProject(true, null) }
                    sep()
                    item("Export audio...", proj) { exportWav() }
                    item("Export M4A (small file)...", proj) { exportM4a() }
                    item("Export labels...", proj && allLabels().isNotEmpty()) { exportLabels() }
                    sep()
                    item("Close project", proj) { guardUnsaved { newProject(); showHome() } }
                    item("Exit") { guardUnsaved { finish() } }
                }
                "Edit" -> {
                    item("Undo", editable && project.canUndo) { undo() }
                    item("Redo", editable && project.canRedo) { redo() }
                    sep()
                    item("Cut", editable && hasSel) { cutSelection() }
                    item("Copy", proj && hasSel) { if (copySelection()) toast("Copied") }
                    item("Paste", editable && clipboard.isNotEmpty()) { pasteClip() }
                    item("Delete", editable && hasSel) {
                        if (timeline.hasRange) deleteRange(prefs.closeGapOnDelete) else deleteClip()
                    }
                    sep()
                    item("Duplicate", editable && hasClip) { duplicateClip() }
                    item("Delete and close gap (per track)", editable && hasRange) { deleteRange(true) }
                    sep()
                    sub("Clip") {
                        item("Rename clip", editable && hasClip) { renameClip() }
                        sep()
                        item("Split", editable && hasAudio) { split() }
                        item("Split into new track", editable && hasClip) { splitIntoNewTrack() }
                        item("Split clips at silences", editable && (hasClip || hasRange)) { splitAtSilences() }
                        item("Join selected clips", editable && hasRange) { joinClips() }
                        sep()
                        item("Group clips", editable && hasRange) { groupClips() }
                        item("Ungroup clips", editable && ((timeline.selClip?.group ?: 0) != 0 || hasRange)) { ungroupClips() }
                        sep()
                        item("Delete clip", editable && hasClip) { removeSelectedClip() }
                    }
                    sub("Label") {
                        item("Add label", editable) { addLabelDialog() }
                        item("Rename label", editable && allLabels().isNotEmpty()) { renameLabelCmd() }
                        item("Manage labels", proj && allLabels().isNotEmpty()) { manageLabels() }
                    }
                    item("Silence audio", editable && hasRange) { silenceRange() }
                    sep()
                    item("Track tags", proj) { trackTagsEditor() }
                    sep()
                    item("Preferences", true) { showPreferences() }
                }
                "Select" -> {
                    item("Select all", editable && hasAudio) { selectAction(0) }
                    item("Clear selection", proj && hasRange) { selectAction(5) }
                    item("Select all tracks", editable && hasAudio) { selectAllTracks() }
                    sep()
                    sub("Region", editable) {
                        item("Left of playback position", hasAudio) { regionLeft() }
                        item("Right of playback position", hasAudio) { regionRight() }
                        item("Track start to cursor", hasAudio) { selectAction(3) }
                        item("Cursor to track end", hasAudio) { selectAction(4) }
                        item("Track start to end", hasAudio) { if (trackSel) selectAction(1) else selectAction(0) }
                        sep()
                        item("Selected clip", hasClip) { selectAction(2) }
                    }
                    sep()
                    sub("Looping", proj) {
                        item("Toggle loop region", true, loop, icon = R.drawable.ic_loop) { toggleLoop() }
                        item("Clear loop region") { clearLoopRegion() }
                        item("Set loop region to selection", hasRange) { loopToSelection() }
                        item("Set loop region in out", hasAudio) { loopInOut() }
                    }
                    sep()
                    sub("Move playhead", proj) {
                        item("Back " + prefs.longSkip + " s") { skipBy(-prefs.longSkip) }
                        item("Back " + prefs.shortSkip + " s") { skipBy(-prefs.shortSkip) }
                        item("Forward " + prefs.shortSkip + " s") { skipBy(prefs.shortSkip) }
                        item("Forward " + prefs.longSkip + " s") { skipBy(prefs.longSkip) }
                    }
                    item("Move cursor to closest zero crossing", proj && hasAudio) { zeroCross() }
                }
                "View" -> {
                    sub("Zoom", proj) {
                        item("Zoom in", icon = R.drawable.ic_zi) { timeline.zoomIn() }
                        item("Zoom out", icon = R.drawable.ic_zo) { timeline.zoomOut() }
                        item("Zoom default") { timeline.zoomDefault() }
                        item("Zoom to selection", hasRange, icon = R.drawable.ic_zsel) { timeline.zoomToSelection() }
                        item("Zoom toggle") { zoomToggle() }
                        item("Zoom to fit project", icon = R.drawable.ic_zfit) { timeline.fit() }
                    }
                    item("Spectral view", proj, project.tracks.any { it.viz == TrackOpts.VIZ_SPEC }) { toggleSpectral() }
                    sep()
                    item("Show effects panel", proj) { val t = timeline.selTrack; if (t != null && t in project.tracks) openFxPanel(t) else toast("Tap a track header first.") }
                    item("Show label editor", proj && allLabels().isNotEmpty()) { manageLabels() }
                    item("Show track tags", proj) { trackTagsEditor() }
                    item("Show history", proj && (project.canUndo || project.canRedo)) { showHistory() }
                    sep()
                    sub("Workspaces", true) {
                        for (i in intArrayOf(1, 2, 0)) item(workspaceNames[i], true, prefs.workspace == i && prefs.customWsName.isEmpty()) { setWorkspace(i) }
                        for ((n, base) in customList()) item(n, true, prefs.customWsName == n) { useCustom(n, base) }
                        sep()
                        item("Edit workspaces...") { editWorkspaces() }
                        item("Create new workspace...") { createWorkspace() }
                    }
                    sep()
                    item("Full screen", true, fullscreen) { toggleFullscreen() }
                    sep()
                    item("Show clipping in waveform", proj, prefs.showClipping) { prefs.showClipping = !prefs.showClipping; applyPrefs() }
                    item("Startup animation", true, prefs.startupAnimation) { prefs.startupAnimation = !prefs.startupAnimation }
                    item("Show RMS in waveform", proj, prefs.showRms) { prefs.showRms = !prefs.showRms; applyPrefs() }
                    item("Show vertical rulers", proj, project.tracks.any { !it.isLabel } && project.tracks.filter { !it.isLabel }.all { it.rulers }) { toggleRulers() }
                    sep()
                    item("Restore the default layout", proj) { restoreLayout() }
                }
                "Record" -> {
                    if (recorder.active) {
                        item("Stop recording", proj) { toggleRec() }
                    } else {
                        item("Record on current track", proj) {
                            recNewTrack = false
                            toggleRec()
                        }
                        item("Record on new track", proj) {
                            recNewTrack = true
                            toggleRec()
                        }
                    }
                    item("Lead-in recording...", true) {
                        paramDialog(this@MainActivity, "Lead-in recording", listOf(DField("Countdown before recording (seconds, 0 to 30)", prefs.leadInSec.toString()))) { v ->
                            prefs.leadInSec = gNum(v[0], 2.0, 0.0, 30.0).toInt()
                            toast(if (prefs.leadInSec == 0) "Recording starts at once." else "Recording starts " + prefs.leadInSec + " s after you tap record.")
                        }
                    }
                }
                "Tracks" -> {
                    item("New mono track", editable) { addTrack() }
                    item("New stereo track", editable) { addStereoTrack() }
                    item("New label track", editable) { addLabelTrack() }
                    sep()
                    item("Duplicate", editable && trackSel) { duplicateTrack() }
                }
                "Generate" -> {
                    item("Manage plugins") { openManagePlugins() }
                    sep()
                    val gens = PluginHost.list(this@MainActivity).filter { !it.isEffect }
                    for (pl in gens) item(pl.label, editable) { openPlugin(pl) }
                    if (gens.isNotEmpty()) sep()
                    item("Sweep...", editable) { genSweep() }
                    item("Keypad tones...", editable) { genKeypad() }
                    item("Noise...", editable) { genNoise() }
                    item("Silence...", editable) { genSilence() }
                    item("Tone...", editable) { genTone() }
                    item("Plucked string...", editable) { genPluck() }
                    item("Click pattern...", editable) { genClicks() }
                    item("Layered drum...", editable) { genLayered() }
                }
                "Effect" -> {
                    item("Manage plugins") { openManagePlugins() }
                    item("Track effect chain", proj) {
                        val t = timeline.selTrack
                        if (t != null && t in project.tracks) openFxPanel(t) else toast("Tap a track header first.")
                    }
                    sep()
                    item("Repeat last effect", editable && canFx && ((lastEffect >= 0 && lastEffectName?.let { FxDefs.enabled(this@MainActivity, it) } != false) || (lastFxRun != null && lastEffect < 0 && lastFxName?.let { FxDefs.enabled(this@MainActivity, it) } != false))) {
                        val r = lastFxRun
                        if (r != null) r() else applyEffect(lastEffect)
                    }
                    sep()
                    val ok = editable && canFx
                    grp("Voice tools", ok) {
                        fx("voicepreset", ok)
                        fx("lufsnorm", ok)
                        fx("autolevel", ok)
                        fx("humremove", ok)
                        fx("breath", ok)
                        fx("deesser", ok)
                        fx("exciter", ok)
                    }
                    grp("Volume and compression", ok) {
                        fx("amplify", ok)
                        fx("compressor", ok)
                        fx("limiter", ok)
                        fx("matchloudness", ok)
                        item("Normalize", ok && FxDefs.enabled(this@MainActivity, "Normalize")) { applyEffect(2) }
                        fx("dc", ok)
                    }
                    grp("Fading", ok) {
                        item("Fade In", ok && FxDefs.enabled(this@MainActivity, "Fade In")) { applyEffect(0) }
                        item("Fade Out", ok && FxDefs.enabled(this@MainActivity, "Fade Out")) { applyEffect(1) }
                        fx("shapedfade", ok)
                        fx("blendclips", ok)
                        fx("blendtracks", ok)
                        fx("tailfade", ok)
                    }
                    grp("Pitch and tempo", ok) {
                        fx("pitch", ok)
                        fx("deepstretch", ok)
                        fx("glide", ok)
                    }
                    grp("EQ and filters", ok) {
                        fx("bass", ok)
                        fx("tonecurve", ok)
                        fx("bandeq", ok)
                        fx("hp", ok)
                        fx("lp", ok)
                        fx("notch", ok)
                        fx("shelf", ok)
                    }
                    grp("Noise removal and repair", ok) {
                        fx("pop", ok)
                        fx("nr", ok)
                        fx("repair", ok)
                        fx("peakrebuild", ok)
                        fx("gate", ok)
                    }
                    grp("Delay and reverb", ok) {
                        fx("reverb", ok)
                        fx("delay", ok)
                    }
                    grp("Distortion and modulation", ok) {
                        fx("vocoder", ok)
                        fx("tremolo", ok)
                        fx("tubesat", ok)
                        fx("chorus", ok)
                        fx("phaser", ok)
                    }
                    grp("Special", ok) {
                        fx("invert", ok)
                        fx("stereowidth", ok)
                        item("Reverse", ok && FxDefs.enabled(this@MainActivity, "Reverse")) { applyEffect(3) }
                        fx("shorten", ok)
                    }
                    grp("Band tools", ok) {
                        fx("specamp", ok)
                        fx("specampc", ok)
                        fx("specdel", ok)
                        fx("specdelc", ok)
                    }
                    grp("Older tools", ok) {
                        fx("hardlimit", ok)
                    }
                    val effs = PluginHost.list(this@MainActivity).filter { it.isEffect }
                    if (effs.isNotEmpty()) {
                        sep()
                        for (pl in effs) item(pl.label, ok) { openPlugin(pl) }
                    }
                }
                "Analyze" -> {
                    item("Manage plugins") { openManagePlugins() }
                    sep()
                    item("Tempo estimate", proj && hasAudio) { beatFinder() }
                    item("Mark sounds", proj && hasAudio) { labelSounds() }
                    item("Measure RMS", proj && hasAudio) { measureRms() }
                }
                "Tools" -> {
                    item("Manage plugins") { openManagePlugins() }
                    sep()
                    item("Regular interval labels", editable && hasAudio) { regularLabels() }
                    item("Sample data export", proj && hasAudio) { sampleExport() }
                    item("Sample data import", editable) { sampleImport() }
                }
                "Help" -> {
                    item("Check for update", true) { checkForUpdate() }
                    sep()
                    item("Quick setup...") { showQuickSetup() }
                    item("Take the tour...") { startTour() }
                    item("About Concerto...") { showAbout() }
                    item("Performance report...") { showPerfReport() }
                    sep()
                    item("Revert to factory settings", true) { revertFactory() }
                }
                else -> {}
            }
        }
    }

    /** Moves the playhead by the Short skip or Long skip from Preferences. */
    private fun skipBy(seconds: Int) {
        if (homeShown || recorder.active) return
        val to = (timeline.head + seconds).coerceIn(0.0, maxOf(project.end(), 0.0))
        val was = engine.playing
        if (was) engine.stop()
        timeline.head = to
        if (was) startPlayback(to)
        timeline.revealHead()
        refreshUi()
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        getSharedPreferences("ui", MODE_PRIVATE).edit().putBoolean("fullscreen", fullscreen).apply()
        applyFullscreen()
    }

    /** Hides or shows the status and navigation bars. Swiping from the edge shows them for a moment. */
    internal fun applyFullscreen(w: Window = window) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val c = w.insetsController ?: return
            if (fullscreen) {
                c.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c.hide(WindowInsets.Type.systemBars())
            } else {
                c.show(WindowInsets.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            run {
                val keep = w.decorView.systemUiVisibility and (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or 0x10 /* LIGHT_NAVIGATION_BAR */)
                val layout = if (w === window) LAYOUT_FLAGS else 0
                val hide = if (fullscreen) {
                    View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                } else {
                    0
                }
                w.decorView.systemUiVisibility = keep or layout or hide
            }
        }
    }

    // The system brings the bars back after dialogs, pickers and menus, so hide them again whenever we get focus.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && fullscreen) applyFullscreen()
    }

    private fun restoreLayout() {
        if (fxOpen) closeFxPanel()
        if (browserOpen) toggleBrowser()
        if (!fullscreen) toggleFullscreen()
        timeline.ox = 0.0
        timeline.oy = 0f
        timeline.fit()
        refreshUi()
    }

    private fun showPreferences(page: Int = 0) {
        if (recorder.active) {
            toast("Stop recording first.")
            return
        }
        PreferencesDialog(this, prefs, fullscreen, { applyPrefs() }) { d -> applyFullscreen(d.window ?: window) }.show(page)
    }

    /** The first run pages. Also under Help, Quick setup. */
    private fun showQuickSetup() {
        if (recorder.active || isFinishing || isDestroyed) return
        QuickSetup(this, prefs, fullscreen, { applyPrefs(); if (!prefs.tourDone) window.decorView.postDelayed({ startTour() }, 450) }, { applyPrefs() }, { d -> applyFullscreen(d.window ?: window) }) { page -> showPreferences(page) }.show()
    }

    /** The first-use tour. It runs once after the Quick setup pages, and again from Help, Take the tour. */
    private fun startTour() {
        if (recorder.active || isFinishing || isDestroyed) return
        if (homeShown) showProject()
        val steps = ArrayList<TourStep>()
        steps.add(TourStep("Welcome to Concerto", "A multitrack audio editor. Here is a quick look at the main controls. It takes less than a minute.") { null })
        if (desk) {
            steps.add(TourStep("Menus", "File, Edit, Select, Effect and the rest live here. Open a menu to import, edit, add effects or generate sounds.") { Tour.rectOf(menuBarView) })
            steps.add(TourStep("Tabs and undo", "Switch between Home and your project, change the audio setup, undo and redo, or pick a workspace layout.") { Tour.rectOf(tabsBar) })
            steps.add(TourStep("Play and record", "Press the round red button to record from the microphone. Play starts playback from the playhead, and Stop to its left ends it.") {
                Tour.union(Tour.rectOf(playBtn), Tour.rectOf(recBtn))
            })
            steps.add(TourStep("Add a track", "Add a Mono, Stereo or Label track. You can also import a file from the File menu.") {
                Tour.rectOf(timeline)?.let { t -> timeline.addButtonRect().let { a -> Rect(t.left + a.left.toInt(), t.top + a.top.toInt(), t.left + a.right.toInt(), t.top + a.bottom.toInt()) } }
            })
            steps.add(TourStep("Your tracks", "Recordings and imported audio appear as clips. Tap a clip to select it, drag to move it, pinch to zoom.") { Tour.rectOf(timeline) })
        } else {
            steps.add(TourStep("Your tracks", "Recordings and imported audio appear as clips. Tap a clip to select it, drag to move it, pinch to zoom.") { Tour.rectOf(timeline) })
            steps.add(TourStep("Record", "Press the round red button to record from the microphone.") { Tour.rectOf(recBtn) })
            steps.add(TourStep("Play", "Plays from the playhead. Tap again to pause.") { Tour.rectOf(playBtn) })
            steps.add(TourStep("Add a track", "Add a Mono, Stereo or Label track.") { Tour.rectOf(phoneAddBtn) })
            steps.add(TourStep("Browser and effects", "Find audio files on your device and add live effects to a track.") { Tour.rectOf(browserBtn) })
            steps.add(TourStep("Menu", "Open files, save your project, edit, generate sounds and apply effects.") { Tour.rectOf(phoneMenuBtn) })
        }
        steps.add(TourStep("You are ready", "Record something or import a file to begin. You can replay this tour any time from Help, Take the tour.") { null })
        Tour(this, steps) { prefs.tourDone = true }.start()
    }

    /** Pushes Preferences values into the parts of the app that cache them. */
    private var builtLight = false
    private var builtAccent = 0

    /** Sets the colors for the chosen theme and the system bars to match. */
    private fun applyTheme() {
        val light = prefs.isLight(this)
        builtLight = light
        builtContrast = prefs.highContrast
        builtTextSize = prefs.bodyTextSize
        C.textScale = prefs.bodyTextSize / 12f
        C.highContrast = prefs.highContrast
        C.setLight(light)
        C.ACC = prefs.accentColor()
        builtAccent = C.ACC
        window.statusBarColor = C.PANEL
        window.navigationBarColor = C.PANEL
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(C.BG))
        @Suppress("DEPRECATION")
        run {
            var f = window.decorView.systemUiVisibility
            f = if (light) f or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else f and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                f = if (light) f or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else f and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            }
            window.decorView.systemUiVisibility = f
        }
    }

    private var builtContrast = false
    private var builtTextSize = 12

    internal fun applyPrefs() {
        BUFFER_MS = prefs.bufferMs
        DITHER_MODE = prefs.dither
        Dsp.quality = prefs.quality
        Spectro.setParams(SpecParams.from(prefs))
        TrackOpts.newFormat = prefs.defaultFormat
        timeline.showClipping = prefs.showClipping
        timeline.showRms = prefs.showRms
        timeline.invalidate()
        if (prefs.isLight(this) != builtLight || prefs.accentColor() != builtAccent ||
            prefs.highContrast != builtContrast || prefs.bodyTextSize != builtTextSize || prefs.toolbarSet != builtToolbar) {
            applyTheme()
            buildUi()
            return
        }
        if (desk && prefs.workspace != builtWorkspace) {
            buildUi()
            return
        }
        meterView?.dbRange = prefs.meterDb.toFloat()
        levelSlider?.dbRange = prefs.meterDb.toFloat()
        refreshUi()
    }

    /** Merges the clips that touch the selected range into one clip per track. Gaps between them become silence. */
    private fun joinClips() {
        if (!timeline.hasRange) { toast("Select a range across two or more clips first."); return }
        val a = timeline.selStart
        val b = timeline.selEnd
        val jobs = ArrayList<Pair<Track, List<Clip>>>()
        for (t in timeline.rangeTracks()) {
            val hit = t.clips.filter { it.start < b && it.start + it.dur > a }.sortedBy { it.start }
            if (hit.size >= 2) jobs.add(t to hit)
        }
        if (jobs.isEmpty()) { toast("There are no two clips in the selection to join."); return }
        project.checkpoint("Join clips")
        for ((t, hit) in jobs) {
            val s0 = hit.first().start
            val e0 = hit.maxOf { it.start + it.dur }
            val n = ((e0 - s0) * SR).toInt().coerceAtLeast(1)
            val stereo = hit.any { it.stereo }
            val l = FloatArray(n)
            val r = if (stereo) FloatArray(n) else null
            for (c in hit) {
                val sl = Effects.region(c)
                val sr = Effects.regionRight(c)
                val o = ((c.start - s0) * SR).toInt()
                for (i in sl.indices) {
                    val k = o + i
                    if (k < 0 || k >= n) continue
                    l[k] += sl[i]
                    if (r != null) r[k] += (if (sr != null && i < sr.size) sr[i] else sl[i])
                }
            }
            val joined = Clip(project.newId(), l, hit.first().name, s0, 0.0, n.toDouble() / SR, right = r, color = hit.first().color)
            t.clips.removeAll(hit.toSet())
            t.clips.add(joined)
            if (t === timeline.selTrack) timeline.selClip = joined
        }
        timeline.clearRange()
        timeline.refresh()
        refreshUi()
        toast("Joined clips on " + jobs.size + (if (jobs.size == 1) " track." else " tracks."))
    }

    /** Cuts clips into separate clips wherever the audio stays below -40 dB for half a second or more. */
    private fun splitAtSilences() {
        val targets = ArrayList<Pair<Track, Clip>>()
        if (timeline.hasRange) {
            val a = timeline.selStart
            val b = timeline.selEnd
            for (t in timeline.rangeTracks()) for (c in t.clips) if (c.start < b && c.start + c.dur > a) targets.add(t to c)
        } else {
            val c = timeline.selClip
            val t = project.findClip(c)
            if (c != null && t != null) targets.add(t to c)
        }
        if (targets.isEmpty()) { toast("Tap a clip, or select a range first."); return }
        val thr = Math.pow(10.0, -40.0 / 20.0).toFloat()
        val win = SR / 100
        val minWins = 50
        val plans = ArrayList<Triple<Track, Clip, List<IntArray>>>()
        for ((t, c) in targets) {
            val l = Effects.region(c)
            val r = Effects.regionRight(c)
            val nWin = l.size / win
            if (nWin < minWins * 2) continue
            val quiet = BooleanArray(nWin)
            for (w in 0 until nWin) {
                var pk = 0f
                for (i in w * win until (w + 1) * win) {
                    pk = maxOf(pk, Math.abs(l[i]))
                    if (r != null && i < r.size) pk = maxOf(pk, Math.abs(r[i]))
                }
                quiet[w] = pk < thr
            }
            // runs of sound separated by long enough quiet runs
            val segs = ArrayList<IntArray>()
            var start = -1
            var w = 0
            var found = false
            while (w < nWin) {
                if (!quiet[w]) {
                    if (start < 0) start = w
                    w++
                } else {
                    var e = w
                    while (e < nWin && quiet[e]) e++
                    if (e - w >= minWins) {
                        if (start >= 0) segs.add(intArrayOf(start * win, w * win))
                        start = -1
                        found = true
                    }
                    w = e
                }
            }
            if (start >= 0) segs.add(intArrayOf(start * win, l.size))
            if (found && segs.isNotEmpty()) plans.add(Triple(t, c, segs))
        }
        if (plans.isEmpty()) { toast("No silences found."); return }
        project.checkpoint("Split at silences")
        var made = 0
        for ((t, c, segs) in plans) {
            val idx = t.clips.indexOf(c)
            if (idx < 0) continue
            t.clips.remove(c)
            var first: Clip? = null
            for (sg in segs) {
                val s0 = sg[0].toDouble() / SR
                val s1 = sg[1].toDouble() / SR
                val n = c.copy(project.newId(), c.start + s0, c.off + s0, s1 - s0)
                t.clips.add(n)
                if (first == null) first = n
                made++
            }
            if (c === timeline.selClip) timeline.selClip = first
        }
        timeline.refresh()
        refreshUi()
        toast("Split into " + made + " clips.")
    }

    private fun clipMenu(c: Clip, x: Float, y: Float) {
        if (recorder.active) {
            toast("Stop recording first.")
            return
        }
        val t = project.findClip(c) ?: return
        val editable = !timeline.panOnly
        val items = buildMenu {
            item("Clip properties") { clipProperties(c) }
            item("Rename clip", editable) { renameClip() }
            item("Reset clip gain", editable && c.gain != 1f) {
                project.checkpoint("Reset clip gain")
                c.gain = 1f
                project.touch()
                timeline.refresh()
            }
            sub("Clip color") {
                item("Same as track", checked = c.color == 0, dot = t.color) { setClipColor(c, 0) }
                sep()
                TrackColors.NAMES.forEachIndexed { i, n ->
                    item(n, checked = c.color == TrackColors.VALUES[i], dot = TrackColors.VALUES[i]) { setClipColor(c, TrackColors.VALUES[i]) }
                }
            }
            sep()
            item("Cut", editable, icon = R.drawable.ic_cut) { cutSelection() }
            item("Copy", icon = R.drawable.ic_copy) { if (copySelection()) toast("Copied") }
            item("Duplicate", editable) { duplicateClip() }
            item("Delete", editable, icon = R.drawable.ic_trash) { deleteClip() }
            sep()
            sub("Cut and...", editable) {
                item("Cut and close gap") { if (copyClip()) removeClipClosingGap() }
                item("Cut and leave gap") { if (copyClip()) deleteClip() }
            }
            sub("Delete and...", editable) {
                item("Delete and close gap") { removeClipClosingGap() }
                item("Delete and leave gap") { deleteClip() }
            }
            sep()
            item("Split", editable, icon = R.drawable.ic_split) { split() }
            item("Split at silences", editable) { splitAtSilences() }
            sep()
            item("Stretch with tempo changes", editable, c.tempoLock) {
                c.tempoLock = !c.tempoLock
                project.touch()
                toast(if (c.tempoLock) "This clip now follows tempo changes." else "This clip keeps its length when the tempo changes.")
            }
            item("Open pitch and speed dialog", editable) { pitchSpeedDialog(c) }
            item("Reset pitch and speed", editable && c.orig != null) { resetPitchSpeed(c) }
            item("Render pitch and speed", editable && c.orig != null) { renderPitchSpeed(c) }
        }
        menus.showAt(timeline, x.toInt(), y.toInt(), items, big = !desk) { }
    }

    /** The press and hold menu for empty timeline space. */
    private fun emptyMenu(t: Track?, x: Float, y: Float) {
        if (recorder.active) {
            toast("Stop recording first.")
            return
        }
        val editable = !timeline.panOnly
        val hasAudio = project.tracks.any { it.clips.isNotEmpty() }
        val items = buildMenu {
            item("Paste", editable && clipboard.isNotEmpty(), icon = R.drawable.ic_paste) { pasteClip() }
            sep()
            item("Undo", editable && project.canUndo, icon = R.drawable.ic_undo) { undo() }
            item("Redo", editable && project.canRedo, icon = R.drawable.ic_redo) { redo() }
            sep()
            item("Select all", editable && hasAudio, icon = R.drawable.ic_select_all) { selectAction(0) }
            item("Select all tracks", editable && hasAudio, icon = R.drawable.ic_layers) { selectAllTracks() }
            sep()
            item("New mono track", editable, icon = R.drawable.ic_mono) { addTrack() }
            item("New stereo track", editable, icon = R.drawable.ic_stereo) { addStereoTrack() }
            item("Import...", editable, icon = R.drawable.ic_import) { importFile() }
            item("Add label", editable, icon = R.drawable.ic_tag) { addLabelDialog() }
            sep()
            item("Zoom in", icon = R.drawable.ic_zi) { timeline.zoomIn() }
            item("Zoom out", icon = R.drawable.ic_zo) { timeline.zoomOut() }
            item("Zoom to fit project", hasAudio, icon = R.drawable.ic_zfit) { timeline.fit() }
            sep()
            item("Show history", project.canUndo || project.canRedo, icon = R.drawable.ic_clock) { showHistory() }
        }
        menus.showAt(timeline, x.toInt(), y.toInt(), items, big = !desk) { }
    }

    private fun setClipColor(c: Clip, color: Int) {
        if (project.findClip(c) == null || c.color == color) return
        project.checkpoint("Clip color")
        c.color = color
        project.touch()
        timeline.refresh()
        refreshUi()
    }

    private fun removeClipClosingGap() {
        if (timeline.panOnly) { toast("Turn off pan only to edit."); return }
        val c = timeline.selClip
        val t = project.findClip(c)
        if (c == null || t == null) return
        project.checkpoint("Delete clip and close gap")
        val end = c.start + c.dur
        t.clips.remove(c)
        for (o in t.clips) if (o.start >= end - 1e-6) o.start -= c.dur
        timeline.selClip = null
        if (t.clips.isEmpty()) timeline.deleteTrack(t)
        timeline.refresh()
        refreshUi()
    }

    private fun renameClip() {
        val c = timeline.selClip
        if (c == null || project.findClip(c) == null) { toast("Tap a clip to select it first."); return }
        val input = EditText(dialogContext(this)).apply {
            setText(c.name)
            setSelectAllOnFocus(true)
            setSingleLine()
            setTextColor(C.TEXT)
        }
        dlgBuilder(this).setTitle("Rename clip").setView(input)
            .setPositiveButton("OK") { _, _ ->
                val n = input.text.toString().trim()
                val t = project.findClip(c)
                if (t != null && n.isNotEmpty() && n != c.name) {
                    project.checkpoint("Rename clip")
                    val r = Clip(project.newId(), c.pcm, n, c.start, c.off, c.dur, c.peaks, c.right, c.peaksR, c.color, c.orig, c.pitch, c.speed, c.tempoLock, c.group, c.gain)
                    t.clips[t.clips.indexOf(c)] = r
                    timeline.selClip = r
                    timeline.refresh()
                    refreshUi()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun splitIntoNewTrack() {
        if (timeline.panOnly) { toast("Turn off pan only to edit."); return }
        val c = timeline.selClip
        val t = project.findClip(c)
        if (c == null || t == null) { toast("Tap a clip to select it first."); return }
        val h = timeline.head
        if (h <= c.start + 0.01 || h >= c.start + c.dur - 0.01) {
            toast("Move the playhead over the selected clip to split.")
            return
        }
        project.checkpoint("Split into new track")
        val c2 = c.copy(project.newId(), h, c.off + (h - c.start), c.start + c.dur - h)
        c.dur = h - c.start
        val n = Track(project.newId(), t.name, t.color)
        n.vol = t.vol
        n.pan = t.pan
        n.clips.add(c2)
        project.tracks.add(project.tracks.indexOf(t) + 1, n)
        timeline.selTrack = n
        timeline.selClip = c2
        timeline.refresh()
        refreshUi()
    }

    private fun showAbout() {
        val v = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            null
        }
        val ctx = dialogContext(this)
        val d = resources.displayMetrics.density
        fun dp(x: Int) = (x * d).toInt()
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(24), dp(28), dp(8))
        }
        col.addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_launcher)
            scaleType = ImageView.ScaleType.FIT_CENTER
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(18).toFloat())
                }
            }
        }, LinearLayout.LayoutParams(dp(72), dp(72)))
        col.addView(TextView(ctx).apply {
            text = "CONCERTO"
            textSize = 22f
            letterSpacing = 0.18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(C.TEXT)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(14) })
        col.addView(TextView(ctx).apply {
            text = (if (v != null) "Version " + v + "\n" else "") + "A multitrack audio editor for Android."
            textSize = 13f
            setTextColor(C.DIM)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
        col.addView(View(ctx).apply {
            setBackgroundColor(C.LINE)
        }, LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(18); bottomMargin = dp(14) })
        col.addView(TextView(ctx).apply {
            text = "Concerto is free, with no ads. If it helps your work, a tip keeps it going."
            textSize = 12f
            setTextColor(C.DIM)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2))
        fun supportRow(icon: Int, title: String, url: String) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(14), dp(10))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(C.BG)
                    setStroke(dp(1), C.LINE)
                    cornerRadius = dp(14).toFloat()
                }
                isClickable = true
                isFocusable = true
                contentDescription = title
                setOnClickListener { openUrl(url) }
            }
            row.addView(ImageView(ctx).apply {
                setImageResource(icon)
                setColorFilter(C.ACC)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(C.PANEL)
                    cornerRadius = dp(10).toFloat()
                }
            }, LinearLayout.LayoutParams(dp(38), dp(38)))
            row.addView(TextView(ctx).apply {
                text = title
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(C.TEXT)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
            col.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        supportRow(R.drawable.ic_heart, "Support me on Ko-fi", "https://ko-fi.com/urnedksueh")
        supportRow(R.drawable.ic_cup, "Buy me a coffee", "https://buymeacoffee.com/UrnedKsueh")
        dlgBuilder(this)
            .setView(android.widget.ScrollView(ctx).apply { addView(col) })
            .setPositiveButton("OK", null)
            .show()
    }

    private fun duplicateTrack(from: Track? = timeline.selTrack) {
        val t = from
        if (t == null || t !in project.tracks) {
            toast("Tap a track header first.")
            return
        }
        project.checkpoint("Duplicate track")
        val n = Track(project.newId(), t.name, t.color)
        n.vol = t.vol
        n.pan = t.pan
        n.mute = t.mute
        n.solo = t.solo
        n.viz = t.viz
        n.rulers = t.rulers
        n.rulerFmt = t.rulerFmt
        n.vZoom = t.vZoom
        n.format = t.format
        n.rate = t.rate
        for (c in t.clips) n.clips.add(c.copy(project.newId(), c.start, c.off, c.dur))
        project.tracks.add(project.tracks.indexOf(t) + 1, n)
        timeline.selTrack = n
        timeline.selClip = null
        timeline.refresh()
        refreshUi()
    }

    private fun removeSelectedClip() {
        val c = timeline.selClip
        val t = project.findClip(c)
        if (c == null || t == null) return
        project.checkpoint("Delete clip")
        t.clips.remove(c)
        timeline.selClip = null
        if (t.clips.isEmpty()) timeline.deleteTrack(t)
        timeline.refresh()
        refreshUi()
    }

    private fun selectAllTracks() {
        val a = if (timeline.hasRange) timeline.selStart else 0.0
        val b = if (timeline.hasRange) timeline.selEnd else project.end()
        if (b - a <= 0.001) return
        timeline.setRange(a, b, null)
        refreshUi()
    }

    private fun buildDesk(root: LinearLayout) {
        // menu bar
        val menu = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(C.PANEL)
            // "File" starts at the same left edge as the toolbar's grip below it.
            setPadding(dp(3), dp(4), dp(8), dp(4))
        }
        val names = menuNames
        for (n in names) {
            menu.addView(TextView(this).apply {
                text = n
                textSize = 13f
                setTextColor(C.TEXT)
                setPadding(dp(9), dp(5), dp(9), dp(5))
                background = pressBg(5)
                setOnClickListener { deskMenu(n, it) }
            })
        }
        menuBarView = menu
        root.addView(menu)
        root.addView(divider())

        // tabs
        val tabs = TabsBar(this)
        tabsBar = tabs
        tabs.onTap = { id ->
            if (homeShown && id in 3..6) showProject()
            when (id) {
                0 -> showHome()
                1 -> showProject()
                2 -> showAudioSetup()
                3 -> shareAudio()
                4 -> findPlugins()
                5 -> undo()
                6 -> redo()
                7 -> workspaceMenu()
            }
        }
        tabs.workspaceName = prefs.customWsName.ifEmpty { workspaceNames[prefs.workspace.coerceIn(0, 2)] }
        root.addView(tabs, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val pane = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // toolbar
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        fun add(v: View, w: Int, h: Int, after: Int) {
            if (v.tag == "sep" && (row.childCount <= 1 || row.getChildAt(row.childCount - 1).tag == "sep")) return
            val p = lp(if (w > 0) dp(w) else ViewGroup.LayoutParams.WRAP_CONTENT, dp(h))
            p.marginEnd = dp(after)
            row.addView(v, p)
        }
        fun sep() = View(this).apply { setBackgroundColor(C.LINE); tag = "sep" }

        val ws = prefs.workspace.coerceIn(0, 2) // 0 Simple, 1 Full, 2 Studio
        fun vis(k: String) = ToolbarItems.visible(prefs, k, ws)
        builtWorkspace = prefs.workspace
        builtToolbar = prefs.toolbarSet
        fun tool(res: Int, desc: String, tip: String = desc, onClick: () -> Unit) = add(vb(res, desc, 8f, tip, onClick), 36, 32, 6)

        row.addView(iconView(R.drawable.ic_grip, C.DIM, 18, 0).apply { layoutParams = lp(dp(18), dp(18)).apply { marginEnd = dp(16) } })
        val t = transportButtons(8f)
        if (vis("play")) add(playBtn, 38, 34, 4)
        if (vis("stop")) add(t[0], 38, 34, 4)
        if (vis("record")) add(t[2], 38, 34, 4)
        if (vis("rewind")) add(vb(R.drawable.ic_back, "Skip to start", 8f) { stopAndRewind() }, 38, 34, 4)
        if (vis("end")) add(vb(R.drawable.ic_fwd, "Skip to end", 8f) { skipToEnd() }, 38, 34, 4)
        loopBtn = vb(R.drawable.ic_loop, "Loop region", 8f, "Toggle loop region (L)") { toggleLoop() }
        if (vis("loop")) add(loopBtn, 38, 34, 16)

        // Which buttons show follows the Customize toolbar. Until a button is changed in
        // Preferences it follows the workspace: Simple has tools, split, spectral view and zoom,
        // Full adds the zoom, edit and trim buttons, Studio adds tempo and time signature.
        panBtn = vb(R.drawable.ic_hand, "Pan only, lock editing", 8f) { togglePan() }
        if (vis("pan")) add(panBtn, 36, 32, 6)
        val gb = vb(R.drawable.ic_gain, "Clip gain", 8f, "Clip gain") { toggleGainTool() }
        gb.active = timeline.gainTool
        gainBtn = gb
        if (vis("gain")) add(gb, 36, 32, 6)
        if (vis("split")) tool(R.drawable.ic_split, "Split at playhead") { split() }
        spectralBtn = vb(R.drawable.ic_spectral, "Spectral view", 8f, "Toggle spectral view") { toggleSpectral() }
        if (vis("spectral")) add(spectralBtn, 36, 32, 6)
        add(sep(), 1, 22, 6)
        if (vis("zin")) tool(R.drawable.ic_zi, "Zoom in") { timeline.zoomIn() }
        if (vis("zout")) tool(R.drawable.ic_zo, "Zoom out") { timeline.zoomOut() }
        if (vis("zsel")) tool(R.drawable.ic_zsel, "Zoom to selection") { timeline.zoomToSelection() }
        if (vis("fit")) tool(R.drawable.ic_zfit, "Fit project") { timeline.fit() }
        if (vis("ztog")) tool(R.drawable.ic_ztog, "Zoom toggle") { timeline.zoomToggle() }
        add(sep(), 1, 22, 6)
        if (vis("cut")) tool(R.drawable.ic_cut, "Cut") { editGuard { cutSelection() } }
        if (vis("copy")) tool(R.drawable.ic_copy, "Copy") { copySelection() }
        if (vis("paste")) tool(R.drawable.ic_paste, "Paste at playhead") { editGuard { pasteClip() } }
        add(sep(), 1, 22, 6)
        if (vis("trim")) tool(R.drawable.ic_trim, "Trim audio outside selection") { trimToSelection() }
        if (vis("silence")) tool(R.drawable.ic_silence, "Silence selected audio") { silenceRange() }
        add(sep(), 1, 22, 6)

        val clock = tv(20f, C.TEXT, true).apply { gravity = Gravity.CENTER }
        time2Text = clock
        val clockBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(2), dp(10), dp(2))
            background = boxBg(5)
            contentDescription = "Time format"
            addView(clock)
            addView(tv(11f, C.DIM).apply {
                text = "▾"
                setPadding(dp(8), 0, 0, 0)
            })
            setOnClickListener { timeFormatMenu(it, false) }
        }
        if (vis("timecode")) add(clockBox, 0, 34, 12)

        val snap = CheckBox(this).apply {
            text = "Snap"
            textSize = 13f
            setTextColor(C.TEXT)
            buttonTintList = ColorStateList.valueOf(C.ACC)
            minWidth = 0
            minHeight = 0
            includeFontPadding = false
            setPadding(dp(10), 0, dp(10), 0)
            isChecked = project.grid
            setOnCheckedChangeListener { _, on ->
                if (on != project.grid) {
                    project.grid = on
                    project.touch()
                    refreshUi()
                }
            }
        }
        snapBox = snap
        if (vis("snap")) add(snap, 0, 34, 6)
        val unit = tv(13f, C.TEXT).apply {
            text = project.snapLabel() + "  ▾"
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(10), 0)
            background = boxBg(6)
            contentDescription = "Snap unit"
            alpha = if (project.grid) 1f else 0.45f
            isEnabled = project.grid
            setOnClickListener { if (project.grid) snapMenu(it) }
            setOnLongClickListener { if (project.grid) { tempoDialog(); true } else false }
        }
        unitBox = unit
        if (vis("snap")) add(unit, 0, 30, 6)
        if (vis("tempo") || vis("timesig")) {
            // Tempo with up and down arrows, then the time signature.
            fun nudge(by: Double) {
                setBpm(project.bpm + by)
            }
            fun arrow(s: String, by: Double) = tv(8f, C.DIM).apply {
                text = s
                gravity = Gravity.CENTER
                background = pressBg(3)
                setOnClickListener { nudge(by) }
            }
            val bpm = tv(15f, C.TEXT, true).apply {
                text = fmtBpm(project.bpm) + " bpm"
                gravity = Gravity.CENTER_VERTICAL
                setOnClickListener { tempoDialog() }
            }
            bpmText = bpm
            val bpmBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), 0, dp(3), 0)
                background = boxBg(5)
                contentDescription = "Tempo"
                addView(bpm, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(arrow("▲", 1.0), lp(dp(22), dp(15)))
                    addView(arrow("▼", -1.0), lp(dp(22), dp(15)))
                }, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            if (vis("tempo")) row.addView(bpmBox, lp(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { marginEnd = dp(6) })
            val sig = tv(15f, C.TEXT, true).apply {
                text = project.beatsPerBar.toString() + " / " + project.beatUnit + "  ▾"
                gravity = Gravity.CENTER
                setPadding(dp(12), 0, dp(10), 0)
                background = boxBg(5)
                contentDescription = "Time signature"
                setOnClickListener { timeSigMenu(it) }
            }
            sigText = sig
            if (vis("timesig")) add(sig, 0, 34, 6)
        }
        add(sep(), 1, 22, 6)
        val mic = vb(R.drawable.ic_mic, "Microphone level", 8f) { toggleMicLevel() }
        micBtn = mic
        if (vis("reclevel")) add(mic, 36, 32, 6)
        if (vis("playback")) {
            muteBtn = vb(R.drawable.ic_speaker, "Mute playback", 8f, "Mute or unmute playback") { toggleMute() }
            add(muteBtn!!, 36, 32, 6)
            muteBtn?.active = project.masterMute
            muteBtn?.setIcon(if (project.masterMute) R.drawable.ic_speaker_off else R.drawable.ic_speaker)
            val slider = LevelSlider(this).apply {
                dbRange = prefs.meterDb.toFloat()
                setGain(project.master)
                onGain = {
                    project.master = it
                    meterView?.setGain(it)
                }
                onGainDone = {
                    project.touch()
                    refreshUi()
                }
                contentDescription = "Playback level"
            }
            levelSlider = slider
            add(slider, 170, 36, 6)
        }

        if (row.childCount > 0 && row.getChildAt(row.childCount - 1).tag == "sep") row.removeViewAt(row.childCount - 1)
        row.addView(View(this), lp(0, 1, 1f))
        val gearRef = arrayOfNulls<View>(1)
        val gear = vb(R.drawable.ic_gear, "Customize toolbar", 8f, "Customize toolbar (hold for grid and tempo)") { gearRef[0]?.let { customizeToolbar(it) } }
        gearRef[0] = gear
        gear.setOnLongClickListener { gridMenu(); true }
        add(gear, 36, 32, 0)

        val barScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            setBackgroundColor(C.PANEL)
            addView(row, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        pane.addView(barScroll)
        pane.addView(divider())
        // Squeeze the toolbar to the screen width so it never needs to scroll sideways.
        barScroll.post { if (barScroll.width > 0) fitToolbar(row, barScroll.width) }

        // browser on the left, tracks and timeline to its right
        val holder = FrameLayout(this)
        (browser.parent as? ViewGroup)?.removeView(browser)
        browser.sheet(false)
        holder.addView(browser, FrameLayout.LayoutParams(dp(BROWSER_W), ViewGroup.LayoutParams.MATCH_PARENT))
        browserHolder = holder
        timeline.browserOpen = browserOpen
        val panel = makeFxPanel()
        holder.addView(panel, FrameLayout.LayoutParams(dp(BROWSER_W), ViewGroup.LayoutParams.MATCH_PARENT))
        browser.visibility = if (fxOpen) View.GONE else View.VISIBLE
        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        body.addView(holder, lp(if (browserOpen || fxOpen) dp(BROWSER_W) else 0, ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(timelineHost, lp(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        val strip = MasterStrip(this).apply {
            dbRange = prefs.meterDb.toFloat()
            setGain(project.master)
            visibility = if (ws == 0) View.VISIBLE else View.GONE
            muted = project.masterMute
            onMute = { toggleMute() }
            onGain = {
                project.master = it
                levelSlider?.setGain(it)
            }
            onGainDone = {
                project.touch()
                refreshUi()
            }
        }
        meterView = strip
        body.addView(strip, lp(dp(64), ViewGroup.LayoutParams.MATCH_PARENT))
        pane.addView(body, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        pane.addView(divider())

        // status footer
        val status = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C.PANEL)
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        fun box(): TextView = tv(13f, C.TEXT, true).apply {
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = boxBg(5)
        }
        fun label(s: String) = tv(13f, C.DIM).apply {
            text = s
            setPadding(dp(8), 0, 0, 0)
        }
        stText = tv(13f, C.DIM)
        s1Text = box()
        s2Text = box()
        s3Text = box()
        status.addView(stText, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        status.addView(label("Selection"))
        status.addView(s1Text, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        status.addView(caretBox(s2Text!!), lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        status.addView(label("Duration"))
        status.addView(caretBox(s3Text!!), lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        pane.addView(status)
        val home = HomeView(this).apply {
            onNew = { guardUnsaved { newProject() } }
            onOpenOther = { guardUnsaved { openProject() } }
            onOpen = { r -> guardUnsaved { loadProject(Uri.parse(r.uri)) } }
            onForget = { r ->
                Recents.remove(this@MainActivity, r.uri)
                setItems(Recents.list(this@MainActivity))
            }
        }
        homeView = home
        projectPane = pane
        val stack = FrameLayout(this)
        stack.addView(pane, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        stack.addView(home, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        fxWindows.clear()
        fxOverlay = stack
        root.addView(stack, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        showTab()
    }

    /** The Live effects panel, for the tablet's left slot and the phone's bottom sheet. */
    private fun makeFxPanel(): FxPanel {
        val panel = FxPanel(this, project, menus).apply {
            visibility = if (fxOpen) View.VISIBLE else View.GONE
            hooks = FxHooks({ project.checkpoint("Live effect change") }) {
                project.touch()
                refreshUi()
            }
            onClose = { closeFxPanel() }
            onOpenEditor = { e, title -> openFxEditor(e, title) }
        }
        (fxPanel?.parent as? ViewGroup)?.removeView(fxPanel)
        fxPanel = panel
        return panel
    }

    internal fun toast(msg: String) {
        toast?.cancel()
        toast = Toast.makeText(this, msg, Toast.LENGTH_SHORT).also { it.show() }
    }

    internal fun refreshUi() {
        playBtn.kind = if (engine.playing && !recorder.active) IconButton.Kind.PAUSE else IconButton.Kind.PLAY
        recBtn.active = recorder.active
        panBtn.active = timeline.panOnly
        loopBtn.active = loop
        spectralBtn.active = project.tracks.any { it.viz == TrackOpts.VIZ_SPEC }
        if (!engine.playing && !recorder.active) meterView?.reset()
        snapBox?.let { if (it.isChecked != project.grid) it.isChecked = project.grid }
        meterView?.setGain(project.master)
        levelSlider?.setGain(project.master)
        bpmText?.text = fmtBpm(project.bpm) + " bpm"
        sigText?.text = project.beatsPerBar.toString() + " / " + project.beatUnit + "  ▾"
        unitBox?.alpha = if (project.grid) 1f else 0.45f
        unitBox?.isEnabled = project.grid
        (unitBox as? TextView)?.text = project.snapLabel() + "  ▾"
        if (fxOpen) fxPanel?.sync(timeline.selTrack)
        for (w in fxWindows.toList()) {
            if (w.isAlive()) w.updateHeader() else w.close()
        }
        titleText.text = (if (project.revision != savedRevision) "• " else "") + projectName
        updateInfo()
        timeline.invalidate()
    }

    /**
     * Keeps a running clock from changing width while its digits change, which would push the
     * buttons next to it sideways. The width is that of the current text with every digit set to
     * the widest digit, and it is only measured again when the shape of the text changes.
     */
    private val lockedShape = HashMap<TextView, String>()

    private fun lockWidth(t: TextView) {
        val txt = t.text.toString()
        val shape = StringBuilder(txt.length)
        for (ch in txt) shape.append(if (ch in '0'..'9') '#' else ch)
        val key = shape.toString()
        if (lockedShape[t] == key) return
        lockedShape[t] = key
        val paint = t.paint
        var widest = '0'
        var wMax = 0f
        for (d in '0'..'9') {
            val w = paint.measureText(d.toString())
            if (w > wMax) { wMax = w; widest = d }
        }
        val sample = key.replace('#', widest)
        val w = Math.ceil(paint.measureText(sample).toDouble()).toInt() + dp(2)
        t.minWidth = w
        t.gravity = Gravity.CENTER
    }

    /** Clock, status and selection read-outs. Cheap enough to run every frame. */
    /** Sets a read-out only when its text changed, so the per-frame update during playback does not re-lay-out text that is the same. */
    private fun setInfo(t: TextView, s: String): Boolean {
        if (android.text.TextUtils.equals(t.text, s)) return false
        t.text = s
        return true
    }

    private fun updateInfo() {
        val h = timeline.head
        if (setInfo(timeText, fmt(h))) lockWidth(timeText)
        time2Text?.let { if (setInfo(it, tf(h))) lockWidth(it) }
        stText?.let { setInfo(it, if (recorder.active) "Recording" else if (engine.playing) "Playing" else "Stopped") }
        val c = timeline.selClip
        val r = timeline.hasRange
        val a = if (r) timeline.selStart else c?.start ?: h
        val b = if (r) timeline.selEnd else c?.let { it.start + it.dur } ?: h
        s1Text?.let { setInfo(it, tf(a)) }
        s2Text?.let { setInfo(it, tf(b)) }
        s3Text?.let { setInfo(it, tf(b - a)) }
    }

    /** A time in the format chosen from the clock dropdown. */
    private fun tf(t: Double) = TimeFmt.format(prefs.timeFormat, t, project.bpm, project.beatsPerBar)

    /** A read-out box with a small arrow that opens the same time format list as the clock. */
    private fun caretBox(t: TextView): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(4), dp(6), dp(4))
        background = boxBg(5)
        contentDescription = "Time format"
        t.background = null
        t.setPadding(0, 0, 0, 0)
        addView(t)
        addView(tv(11f, C.DIM).apply {
            text = "▾"
            setPadding(dp(8), 0, 0, 0)
        })
        setOnClickListener { timeFormatMenu(it, true) }
    }

    private fun timeFormatMenu(anchor: View, above: Boolean) {
        val cur = prefs.timeFormat
        menus.show(anchor, buildMenu {
            TimeFmt.NAMES.forEachIndexed { i, name ->
                item(name, checked = i == cur) {
                    prefs.timeFormat = i
                    updateInfo()
                }
            }
        }, above)
    }

    // ---- track menu ("..." on a track header) ----
    private fun trackMenu(t: Track, r: RectF) {
        if (recorder.active) {
            toast("Stop recording first.")
            return
        }
        val idx = project.tracks.indexOf(t)
        val last = project.tracks.size - 1
        timeline.menuTrack = t
        val items = buildMenu {
            item("Rename") { renameTrack(t) }
            item("Duplicate") { duplicateTrack(t) }
            item("Delete") { deleteTrackCmd(t) }
            sep()
            // The tablet has an Effects button on the header; on the phone the panel opens from here and slides up.
            if (!desk) item("Track effect chain") { openFxPanel(t) }
            sub("Move track") {
                item("Move track up", idx > 0) { moveTrack(t, idx - 1) }
                item("Move track down", idx < last) { moveTrack(t, idx + 1) }
                sep()
                item("Move track to top", idx > 0) { moveTrack(t, 0) }
                item("Move track to bottom", idx < last) { moveTrack(t, last) }
            }
            sub("Track visualization") {
                val icons = intArrayOf(R.drawable.ic_viz_wave, R.drawable.ic_spectral, R.drawable.ic_viz_multi, R.drawable.ic_viz_half)
                TrackOpts.VIZ_NAMES.forEachIndexed { i, n ->
                    item(n, checked = t.viz == i, icon = icons[i]) { setViz(t, i) }
                }
                sep()
                item("Spectrogram settings…") { showPreferences(5) }
            }
            sub("Track color") {
                TrackColors.NAMES.forEachIndexed { i, n ->
                    item(n, checked = t.color == TrackColors.VALUES[i], dot = TrackColors.VALUES[i]) { setTrackColor(t, TrackColors.VALUES[i]) }
                }
            }
            item("Show vertical rulers", checked = t.rulers) {
                t.rulers = !t.rulers
                project.touch()
                refreshUi()
            }
            sub("Meters & monitoring") {
                item("Show mic metering", checked = prefs.micMeter) {
                    prefs.micMeter = !prefs.micMeter
                    if (!prefs.micMeter) micMeter.stop()
                }
                sep()
                item("Turn on input monitoring", checked = prefs.inputMonitor) {
                    prefs.inputMonitor = !prefs.inputMonitor
                    recorder.monitor = prefs.inputMonitor
        recorder.stereo = !prefs.recMono
                    if (prefs.inputMonitor) toast("Use headphones with input monitoring to avoid feedback.")
                }
            }
            sep()
            item("Make stereo track", idx < last) { makeStereoTrack(t) }
            sep()
            sub("Format: " + TrackOpts.FORMAT_NAMES[t.format]) {
                TrackOpts.FORMAT_NAMES.forEachIndexed { i, n ->
                    item(n, checked = t.format == i) { setTrackFormat(t, i) }
                }
            }
            sub("Rate: " + t.rate + " Hz") {
                for (rt in TrackOpts.RATES) item(rt.toString() + " Hz" + (if (rt == SR) "  (project rate)" else ""), checked = t.rate == rt) { setTrackRate(t, rt) }
                sep()
                item("Other…") { trackRateDialog(t) }
            }
            item("Resample track…") { resampleDialog(t) }
        }
        menus.showAt(timeline, r.left.toInt(), r.bottom.toInt() + dp(2), items) { timeline.menuTrack = null }
    }

    private fun renameTrack(t: Track) {
        val input = EditText(dialogContext(this)).apply {
            setText(t.name)
            setSelectAllOnFocus(true)
            setSingleLine()
            setTextColor(C.TEXT)
        }
        dlgBuilder(this).setTitle("Rename track").setView(input)
            .setPositiveButton("OK") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty() && n != t.name && t in project.tracks) {
                    project.checkpoint("Rename track")
                    t.name = n
                    refreshUi()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteTrackCmd(t: Track) {
        if (t !in project.tracks) return
        project.checkpoint("Delete track")
        timeline.deleteTrack(t)
        refreshUi()
    }

    private fun moveTrack(t: Track, to: Int) {
        if (t !in project.tracks) return
        project.checkpoint("Move track")
        project.tracks.remove(t)
        project.tracks.add(to.coerceIn(0, project.tracks.size), t)
        timeline.selTrack = t
        timeline.refresh()
        refreshUi()
    }

    private fun setViz(t: Track, v: Int) {
        if (t.viz == v) return
        project.checkpoint("Track visualization")
        t.viz = v
        timeline.refresh()
        refreshUi()
    }

    private var rulerPop: android.widget.PopupWindow? = null

    private fun setRulerFormat(t: Track, f: Int) {
        if (t.rulerFmt == f) return
        project.checkpoint("Ruler format")
        t.rulerFmt = f
        timeline.refresh()
        refreshUi()
    }

    private fun zoomRuler(t: Track, factor: Float) {
        val z = (t.vZoom * factor).coerceIn(1f, TrackOpts.VZOOM_MAX)
        if (z == t.vZoom) return
        project.checkpoint("Vertical zoom")
        t.vZoom = z
        timeline.refresh()
        refreshUi()
    }

    /** The popup opened by tapping a track's vertical ruler: vertical zoom, ruler format and half wave. */
    private fun rulerPopup(t: Track, tapX: Float, tapY: Float) {
        if (recorder.active) {
            toast("Stop recording first.")
            return
        }
        rulerPop?.dismiss()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }
        fun mark(on: Boolean, round: Boolean): View = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = if (round) GradientDrawable.OVAL else GradientDrawable.RECTANGLE
                if (!round) cornerRadius = dp(4).toFloat()
                setStroke(dp(2), if (on) C.ACC else C.DIM)
                setColor(if (on && !round) C.ACC else 0)
            }
            if (on) {
                if (round) {
                    addView(View(context).apply {
                        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(C.ACC) }
                    }, FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER))
                } else {
                    addView(TextView(context).apply {
                        text = "✓"
                        textSize = 13f
                        setTextColor(0xFFFFFFFF.toInt())
                        gravity = Gravity.CENTER
                    }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
            }
        }
        fun choice(label: String, on: Boolean, round: Boolean, action: () -> Unit): View = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(8), 0)
            background = pressBg(6)
            addView(mark(on, round), lp(dp(20), dp(20)))
            addView(tv(14f, C.TEXT).apply { text = label }, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
            layoutParams = lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
            setOnClickListener { action() }
        }
        lateinit var build: () -> Unit
        build = {
            col.removeAllViews()
            val zrow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val zin = vb(R.drawable.ic_zi, "Vertical zoom in", 6f) { zoomRuler(t, 2f); build() }
            val zout = vb(R.drawable.ic_zo, "Vertical zoom out", 6f) { zoomRuler(t, 0.5f); build() }
            zin.alpha = if (t.vZoom < TrackOpts.VZOOM_MAX) 1f else 0.4f
            zout.alpha = if (t.vZoom > 1f) 1f else 0.4f
            zrow.addView(zin, lp(dp(64), dp(44)))
            zrow.addView(zout, lp(dp(64), dp(44)).apply { marginStart = dp(10) })
            col.addView(zrow)
            col.addView(tv(13f, C.DIM, true).apply {
                text = "Ruler format"
                setPadding(dp(2), dp(14), 0, dp(4))
            })
            TrackOpts.RULER_NAMES.forEachIndexed { i, n ->
                col.addView(choice(n, t.rulerFmt == i, true) { setRulerFormat(t, i); build() })
            }
            col.addView(divider().apply { (layoutParams as LinearLayout.LayoutParams).setMargins(0, dp(6), 0, dp(6)) })
            col.addView(choice("Half wave", t.viz == TrackOpts.VIZ_HALF, false) {
                setViz(t, if (t.viz == TrackOpts.VIZ_HALF) TrackOpts.VIZ_WAVE else TrackOpts.VIZ_HALF)
                build()
            })
        }
        build()
        val w = dp(230)
        val pop = android.widget.PopupWindow(col, w, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            animationStyle = R.style.PopAnim
            setBackgroundDrawable(GradientDrawable().apply {
                setColor(C.PANEL)
                setStroke(dp(1), C.LINE)
                cornerRadius = dp(8).toFloat()
            })
            isOutsideTouchable = true
            elevation = dp(12).toFloat()
            setOnDismissListener { if (rulerPop === this) rulerPop = null }
        }
        rulerPop = pop
        col.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val loc = IntArray(2)
        timeline.getLocationOnScreen(loc)
        val dm = resources.displayMetrics
        val px = (loc[0] + tapX + dp(36)).toInt().coerceIn(dp(8), maxOf(dp(8), dm.widthPixels - w - dp(8)))
        val py = (loc[1] + tapY - dp(24)).toInt().coerceIn(dp(8), maxOf(dp(8), dm.heightPixels - col.measuredHeight - dp(24)))
        pop.showAtLocation(timeline, Gravity.TOP or Gravity.START, px, py)
    }

    private fun setTrackColor(t: Track, color: Int) {
        if (t.color == color) return
        project.checkpoint("Track color")
        t.color = color
        timeline.refresh()
        refreshUi()
    }

    private fun makeStereoTrack(t: Track) {
        val why = TrackOps.makeStereo(project, t)
        if (why != null) {
            toast(why)
            return
        }
        timeline.selTrack = t
        timeline.selClip = null
        timeline.refresh()
        refreshUi()
        toast("Made a stereo track.")
    }

    private fun setTrackFormat(t: Track, f: Int) {
        if (t.format == f) return
        project.checkpoint("Track format")
        TrackOps.convertFormat(t, f) { project.newId() }
        afterTrackAudioChanged()
        toast(if (f < TrackOpts.FORMAT_FLOAT) "Converted to " + TrackOpts.FORMAT_NAMES[f] + "." else "Format set to 32-bit Float.")
    }

    /** Changes the rate the track is read at: the same samples at a new rate play slower or faster. */
    private fun setTrackRate(t: Track, rate: Int) {
        if (t.rate == rate) return
        project.checkpoint("Track rate")
        TrackOps.reinterpret(t, rate) { project.newId() }
        afterTrackAudioChanged()
        toast("Track rate is now " + rate + " Hz. The audio is read at the new rate, so its speed and pitch change.")
    }

    private fun trackRateDialog(t: Track) {
        val input = EditText(dialogContext(this)).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(t.rate.toString())
            setSelectAllOnFocus(true)
            setSingleLine()
            setTextColor(C.TEXT)
        }
        dlgBuilder(this).setTitle("Track rate (Hz)").setView(input)
            .setPositiveButton("OK") { _, _ ->
                val v = input.text.toString().trim().toIntOrNull()
                if (v == null || v < 1000 || v > 400000) toast("Enter a rate from 1000 to 400000 Hz.")
                else if (t in project.tracks) setTrackRate(t, v)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun resampleDialog(t: Track) {
        val labels = TrackOpts.RATES.map { it.toString() + " Hz" }.toTypedArray()
        dlgBuilder(this).setTitle("Resample track to")
            .setItems(labels) { _, which ->
                if (t !in project.tracks) return@setItems
                val rate = TrackOpts.RATES[which]
                project.checkpoint("Resample track")
                TrackOps.resampleTo(t, rate) { project.newId() }
                afterTrackAudioChanged()
                toast(
                    if (rate < SR) "Resampled to " + rate + " Hz."
                    else "Track rate is " + rate + " Hz. Concerto plays at " + SR + " Hz, so the sound is unchanged."
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** After an edit that replaced clips: drop a selection that points at an old clip and redraw. */
    private fun afterTrackAudioChanged() {
        if (project.findClip(timeline.selClip) == null) timeline.selClip = null
        if (engine.playing && !recorder.active) startPlayback(engine.headSeconds())
        timeline.refresh()
        refreshUi()
    }

    // ---- microphone level ----
    private fun toggleMicLevel() {
        val open = micPopup
        if (open != null && open.showing) {
            open.dismiss()
            return
        }
        if (prefs.micMeter && !recorder.active &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC_LEVEL)
            return
        }
        showMicLevel()
    }

    private fun showMicLevel(anchor: View? = micBtn) {
        val a = anchor ?: return
        if (homeShown) return
        val gain = prefs.micGain / 100f
        recorder.gain = gain
        micMeter.gain = gain
        val popup = MicLevelPopup(
            this, prefs,
            peak = {
                if (recorder.active) recorder.peak
                else if (prefs.micMeter && micMeter.active) micMeter.peak
                else null
            },
            onGain = { g ->
                recorder.gain = g
                micMeter.gain = g
            },
            onMonitor = { on ->
                recorder.monitor = on
                if (on) toast("Use headphones with input monitoring to avoid feedback.")
            },
            onMetering = { on -> if (on) startMicMeter() else micMeter.stop() },
            onDismissed = {
                micMeter.stop()
                micBtn?.active = false
                micPopup = null
            }
        )
        micPopup = popup
        micBtn?.active = true
        popup.show(a)
        startMicMeter()
    }

    /** Opens the microphone for the live level, when it is allowed and nothing is recording. */
    private fun startMicMeter() {
        if (!prefs.micMeter || recorder.active || micMeter.active) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (!micMeter.start()) toast("Couldn’t open the microphone for the level meter.")
    }

    /** Slides the browser in or out; the tracks and timeline are pushed along with it. */
    private fun toggleBrowser() {
        if (browserHolder == null) return
        if (fxOpen) {
            // The sidebar button swaps the Live effects panel back for the browser.
            swapFxPanel(false)
            browserOpen = true
            timeline.browserOpen = true
            syncBrowserBtn()
            return
        }
        browserOpen = !browserOpen
        timeline.browserOpen = browserOpen
        slideHolder(if (browserOpen) panelSize() else 0)
        syncBrowserBtn()
    }

    private fun slideHolder(to: Int) {
        val holder = browserHolder ?: return
        // The tablet's slot slides in from the left (its width changes); the phone's slides up from the bottom bar (its height).
        val side = desk || phoneLand
        val from = if (side) holder.layoutParams.width else holder.layoutParams.height
        if (from == to) return
        browserAnim?.cancel()
        val anim = ValueAnimator.ofInt(from, to)
        anim.duration = if (side) 220L else 260L
        anim.interpolator = DecelerateInterpolator()
        anim.addUpdateListener {
            if (side) holder.layoutParams.width = it.animatedValue as Int
            else {
                holder.layoutParams.height = it.animatedValue as Int
                syncDockOverlap(it.animatedValue as Int)
            }
            holder.requestLayout()
        }
        browserAnim = anim
        anim.start()
    }

    /** Crossfades between the browser and the Live effects panel in the left slot. */
    private fun swapFxPanel(toFx: Boolean) {
        val panel = fxPanel ?: return
        val show: View = if (toFx) panel else browser
        val hide: View = if (toFx) browser else panel
        fxOpen = toFx
        hide.visibility = View.GONE
        show.alpha = 0f
        show.visibility = View.VISIBLE
        show.animate().alpha(1f).setDuration(200).start()
    }

    /** The Effects button on a track header opens the Live effects panel for that track. */
    private fun openFxPanel(t: Track) {
        val panel = fxPanel ?: return
        panel.track = t
        panel.rebuild()
        if (!fxOpen) {
            swapFxPanel(true)
            val holder = browserHolder
            val size = if (holder == null) 1 else if (desk || phoneLand) holder.layoutParams.width else holder.layoutParams.height
            if (size == 0) slideHolder(panelSize())
            syncBrowserBtn()
        }
    }

    private fun closeFxPanel() {
        if (!fxOpen) return
        swapFxPanel(false)
        if (!browserOpen) slideHolder(0)
        syncBrowserBtn()
    }

    private fun openFxEditor(e: RtEffect, title: String) {
        val overlay = fxOverlay ?: return
        val open = fxWindows.firstOrNull { it.fx === e }
        if (open != null) {
            open.pulse()
            return
        }
        val hooks = FxHooks({ project.checkpoint("Live effect change") }) {
            project.touch()
            refreshUi()
        }
        val w = FxWindow(
            this, overlay, e, title, hooks, { fxAlive(e) },
            previewKey = { d -> fxPreviewKey(d) },
            previewBuild = { d -> previewDyn(project, d, timeline.head) },
            onClosed = { fxWindows.remove(it) }
        )
        fxWindows.add(w)
    }

    /** Changes whenever the graph preview of a compressor or limiter would look different. */
    private fun fxPreviewKey(d: DynEffect): Long {
        val chain: List<RtEffect> = project.tracks.firstOrNull { d in it.fx }?.fx ?: project.masterFx
        var k = project.revision.toLong()
        for (e in chain) k = k * 31 + e.version * 2 + (if (e.enabled) 1 else 0)
        k = k * 31 + project.tracks.size
        if (!engine.playing) k = k * 31 + (timeline.head * 1000.0).toLong()
        return k
    }

    private fun fxAlive(e: RtEffect): Boolean =
        e in project.masterFx || project.tracks.any { e in it.fx }

    private fun pickFolder() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            startActivityForResult(i, REQ_FOLDER)
        } catch (e: Exception) {
            toast("No file picker is available on this device.")
        }
    }

    private fun skipToEnd() {
        if (recorder.active) return
        engine.stop()
        timeline.head = project.end()
        timeline.revealHead()
        refreshUi()
    }

    // ---- transport ----
    private fun togglePlay() {
        if (recorder.active) return
        if (engine.playing) {
            engine.stop()
            timeline.head = engine.headSeconds()
            refreshUi()
            return
        }
        if (project.end() <= 0.01) {
            toast("Nothing to play yet.")
            return
        }
        if (!timeline.hasRange && !loop && timeline.head >= project.end() - 0.01) {
            toast("Nothing to play after the playhead.")
            return
        }
        if (!startPlayback(timeline.head)) {
            toast("Couldn’t start audio playback.")
            return
        }
        refreshUi()
        timeline.postOnAnimation(ticker)
    }

    /**
     * With the loop region on, playback repeats that region. Otherwise it plays the selection if
     * there is one, or runs from the playhead.
     */
    private fun startPlayback(from: Double): Boolean {
        var start = from
        var until = -1.0
        if (loop) {
            engine.loopStart = timeline.loopA
            engine.loopEnd = timeline.loopB
            engine.loopOn = true
            if (start < timeline.loopA || start >= timeline.loopB - 0.01) start = timeline.loopA
        } else {
            engine.loopOn = false
            if (timeline.hasRange) {
                val a = timeline.selStart
                val b = timeline.selEnd
                if (start < a || start >= b - 0.01) start = a
                until = b
            }
        }
        return engine.play(start, false, until)
    }

    /** Shows or hides the purple loop region on the ruler. It starts from the selection or the whole project. */
    private fun toggleLoop() {
        if (homeShown) return
        loop = !loop
        if (loop) {
            if (timeline.hasRange) timeline.setLoop(timeline.selStart, timeline.selEnd)
            else if (!timeline.loopEdited || timeline.loopB - timeline.loopA < 0.1) {
                timeline.setLoop(0.0, maxOf(project.end(), 1.0))
            }
        }
        timeline.loopOn = loop
        loopBtn.active = loop
        toast(if (loop) "Loop region on. Drag its ends on the ruler." else "Loop region off.")
        if (engine.playing && !recorder.active) startPlayback(engine.headSeconds())
        refreshUi()
    }

    private fun toggleSpectral() {
        val on = project.tracks.none { it.viz == TrackOpts.VIZ_SPEC }
        for (t in project.tracks) {
            if (on) t.viz = TrackOpts.VIZ_SPEC else if (t.viz == TrackOpts.VIZ_SPEC) t.viz = TrackOpts.VIZ_WAVE
        }
        project.touch()
        refreshUi()
        toast(if (on) "Spectral view on." else "Spectral view off.")
    }

    /** Hardware keyboard shortcuts: P for play/pause and L for the loop region. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.repeatCount == 0 && !homeShown && !event.isCtrlPressed && !event.isAltPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_P -> { togglePlay(); return true }
                KeyEvent.KEYCODE_L -> { toggleLoop(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun MBuilder.fx(id: String, ok: Boolean) {
        val d = FxDefs.byId(id)
        item(d.name, ok && FxDefs.enabled(this@MainActivity, d.name)) {
            fillFromBand(d)
            fillFromTrackFx(d)
            showFxDialog(this@MainActivity, d) { p -> runFx(d, p) }
        }
    }

    /** Menu effect id to the matching track effect type and, for each menu setting, the track effect setting it shares. */
    private val fxLinks: Map<String, Pair<String, Map<String, String>>> = mapOf(
        "bass" to (RtFx.BASS to mapOf("bass" to "bass", "treble" to "treble", "vol" to "output")),
        "compressor" to (RtFx.COMP to mapOf("th" to "threshold", "ratio" to "ratio", "atk" to "attack", "rel" to "release", "knee" to "knee", "mk" to "makeup")),
        "limiter" to (RtFx.LIM to mapOf("ceil" to "output", "look" to "lookahead", "rel" to "release")),
        "reverb" to (RtFx.REV to mapOf("room" to "room", "damp" to "damping", "wet" to "wet", "dry" to "dry"))
    )

    /**
     * If the selected track already has the same effect in its Live effects list and its settings were changed,
     * the menu effect opens with those settings, so the two lists do not drift apart. Settings the two do not share keep their last value.
     */
    private fun fillFromTrackFx(d: FxDef) {
        val link = fxLinks[d.id] ?: return
        val t = timeline.selTrack ?: return
        val e = t.fx.firstOrNull { it.type == link.first } ?: return
        if (e.values.indices.all { e.values[it] == e.defs[it].def }) return
        val add = HashMap<String, Double>()
        for ((menuKey, rtKey) in link.second) {
            val p = d.params.firstOrNull { it.key == menuKey } ?: continue
            if (e.indexOf(rtKey) < 0) continue
            add[menuKey] = e.get(rtKey).toDouble().coerceIn(p.min, p.max)
        }
        FxDefs.remember(d.id, (FxDefs.remembered(d.id) ?: emptyMap()) + add)
    }

    /** When a frequency band was drawn on a spectrogram, the spectral tools start with its frequencies filled in. */
    private fun fillFromBand(d: FxDef) {
        if (!d.id.startsWith("spec") || !timeline.hasFreqBand) return
        val lo = timeline.freqLo
        val hi = timeline.freqHi
        val old = FxDefs.remembered(d.id) ?: emptyMap()
        val add = if (d.id == "specamp" || d.id == "specdel") {
            mapOf("lo" to lo, "hi" to hi)
        } else {
            mapOf("f" to Math.round(Math.sqrt(lo * hi)).toDouble(), "w" to (Math.log(hi / lo) / Math.log(2.0)).coerceIn(0.05, 4.0))
        }
        FxDefs.remember(d.id, old + add)
    }

    /** Runs a new style effect on the selection, the selected clip, or everything. The work happens off the main thread. */
    private fun runFx(def: FxDef, p: Map<String, Double>) {
        if (timeline.panOnly) { toast("Turn off pan only to edit."); return }
        lastEffect = -1
        lastFxName = def.name
        lastFxRun = { runFx(def, p) }
        var auto = false
        if (!timeline.hasRange) {
            val c = timeline.selClip
            val t = project.findClip(c)
            if (c != null && t != null) timeline.setRange(c.start, c.start + c.dur, t)
            else if (prefs.applyAllWhenNoSel && project.end() > 0.0) timeline.setRange(0.0, project.end(), null)
            else { toast("Tap a clip, or long press and drag to select a range."); return }
            auto = true
        }
        val pieces = rangePieces()
        val a = timeline.selStart
        val b = timeline.selEnd
        fun giveUp(msg: String) {
            if (auto) timeline.clearRange()
            toast(msg)
            refreshUi()
        }
        if (pieces.isEmpty()) { giveUp("No audio in the selection."); return }
        if (pieces.size < def.minPieces) { giveUp("Select a range that covers two clips."); return }
        if (def.maxSec > 0.0 && b - a > def.maxSec) { giveUp("Select a very short region, under " + def.maxSec + " s."); return }
        val proc = def.build(p)
        val total = ((b - a) * SR).toInt()
        showBusy("Applying " + def.name + "...")
        Thread {
            val res = ArrayList<Triple<RangePiece, FloatArray, FloatArray?>>()
            var err: String? = null
            try {
                for ((i, pc) in pieces.withIndex()) {
                    val c = pc.clip
                    val l = Effects.region(c)
                    if (l.isEmpty()) continue
                    val r = Effects.regionRight(c)
                    val ctx = FxCtx(((c.start - a) * SR).toInt(), total, i, pieces.size, (c.off * SR).toInt(), c.pcm, c.right)
                    val o = proc(l, r, ctx)
                    if (o.first.isNotEmpty()) res.add(Triple(pc, o.first, o.second))
                }
            } catch (e: Throwable) {
                err = e.message ?: "something went wrong"
            }
            runOnUiThread {
                hideBusy()
                if (err != null || res.isEmpty()) {
                    giveUp(if (err != null) def.name + " failed: " + err else "Nothing to change.")
                    return@runOnUiThread
                }
                val outs = res.map { (pc, l, r) ->
                    pc.track to Clip(project.newId(), l, pc.clip.name, pc.clip.start, 0.0, l.size.toDouble() / SR, right = r, color = pc.clip.color)
                }
                commitRange(false, outs, def.name)
                if (auto) timeline.clearRange()
                timeline.refresh()
                refreshUi()
            }
        }.start()
    }

    private fun regionLeft() {
        val h = timeline.head
        val b = if (timeline.hasRange) timeline.selEnd else project.end()
        if (b - h < 0.002) { toast("Nothing to select to the right of the playhead."); return }
        if (timeline.hasRange) timeline.resizeRange(h, b) else timeline.setRange(h, b, null)
        refreshUi()
    }

    internal fun regionRight() {
        val h = timeline.head
        val a = if (timeline.hasRange) timeline.selStart else 0.0
        if (h - a < 0.002) { toast("Nothing to select to the left of the playhead."); return }
        if (timeline.hasRange) timeline.resizeRange(a, h) else timeline.setRange(a, h, null)
        refreshUi()
    }

    private fun clearLoopRegion() {
        loop = false
        timeline.loopOn = false
        timeline.clearLoop()
        loopBtn.active = false
        if (engine.playing && !recorder.active) startPlayback(engine.headSeconds())
        toast("Loop region cleared.")
        refreshUi()
    }

    private fun setLoopTo(a: Double, b: Double) {
        timeline.setLoop(a, b)
        timeline.loopEdited = true
        loop = true
        timeline.loopOn = true
        loopBtn.active = true
        if (engine.playing && !recorder.active) startPlayback(engine.headSeconds())
        toast("Loop region set.")
        refreshUi()
    }

    private fun loopToSelection() {
        if (!timeline.hasRange) { toast("Select a range first."); return }
        setLoopTo(timeline.selStart, timeline.selEnd)
    }

    /** With a selection the loop takes its ends. Without one the loop runs from the playhead to the end. */
    private fun loopInOut() {
        if (timeline.hasRange) { setLoopTo(timeline.selStart, timeline.selEnd); return }
        val a = timeline.head
        setLoopTo(a, maxOf(project.end(), a + 1.0))
    }

    private fun zeroCross() {
        val h = timeline.head
        val sel = timeline.selTrack?.takeIf { it in project.tracks }
        val tr = (if (sel != null) listOf(sel) else project.tracks.toList()) + project.tracks
        var c: Clip? = null
        for (t in tr) {
            c = t.clips.firstOrNull { h >= it.start && h <= it.start + it.dur }
            if (c != null) break
        }
        if (c == null) { toast("No audio under the playhead."); return }
        val pcm = c.pcm
        val lo = (c.off * SR).toInt() + 1
        val hi = minOf(((c.off + c.dur) * SR).toInt(), pcm.size - 1)
        if (hi <= lo) return
        val i0 = (((h - c.start) + c.off) * SR).toInt().coerceIn(lo, hi)
        var found = -1
        var d = 0
        while (d < SR / 5 && found < 0) {
            for (s in intArrayOf(i0 - d, i0 + d)) {
                if (s in lo..hi && (pcm[s - 1] * pcm[s] < 0f || (pcm[s] == 0f && pcm[s - 1] != 0f))) { found = s; break }
            }
            d++
        }
        if (found < 0) { toast("No zero crossing nearby."); return }
        timeline.head = c.start + found.toDouble() / SR - c.off
        timeline.revealHead()
        refreshUi()
    }

    private fun zoomToggle() {
        zoomAlt = !zoomAlt
        applyZoomState(if (zoomAlt) prefs.zoomState2 else prefs.zoomState1)
        timeline.refresh()
    }

    private fun stopAndRewind() {
        if (recorder.active) stopRecording()
        engine.stop()
        timeline.head = 0.0
        timeline.revealHead()
        refreshUi()
    }

    private fun toggleRec() {
        val pend = leadPending
        if (pend != null) {
            timeline.removeCallbacks(pend)
            leadPending = null
            toast("Recording cancelled.")
            return
        }
        if (recorder.active) {
            stopRecording()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        startRecording()
    }

    private var leadPending: Runnable? = null

    private fun startRecording() {
        val sec = prefs.leadInSec
        if (sec > 0) {
            toast("Recording starts in " + sec + " s. Tap record again to cancel.")
            val r = Runnable {
                leadPending = null
                beginRecording()
            }
            leadPending = r
            timeline.postDelayed(r, sec * 1000L)
            return
        }
        beginRecording()
    }

    private fun beginRecording() {
        engine.stop()
        recFrom = timeline.head
        micMeter.stop()
        recorder.gain = prefs.micGain / 100f
        recorder.monitor = prefs.inputMonitor
        if (!recorder.start()) {
            toast("Microphone unavailable. Check the permission and try again.")
            return
        }
        if (project.click) engine.play(recFrom, true)
        // The take goes to the selected track, or to a new one, so the live preview draws on that row.
        val sel = timeline.selTrack
        val liveOn = if (!recNewTrack && sel != null && sel in project.tracks) sel else null
        timeline.beginLive(recorder, recFrom, liveOn)
        refreshUi()
        timeline.postOnAnimation(ticker)
    }

    private fun stopRecording() {
        val pcm = recorder.stop()
        val pcmR = recorder.lastRight
        timeline.endLive()
        val newTrack = recNewTrack
        recNewTrack = false
        engine.stop()
        if (pcm.isNotEmpty()) {
            // Latency compensation: a negative value moves the take earlier, a positive one later.
            val shifted = recFrom + prefs.latencyMs / 1000.0
            val cut = if (shifted < 0.0) minOf(pcm.size, (-shifted * SR).toInt()) else 0
            val data = if (cut > 0) pcm.copyOfRange(cut, pcm.size) else pcm
            val dataR = pcmR?.let { if (cut > 0) it.copyOfRange(cut, it.size) else it }
            if (data.isNotEmpty()) addClip(data, "Recording", maxOf(0.0, shifted), dataR, forceNew = newTrack)
            timeline.head = recFrom + pcm.size.toDouble() / SR
        }
        refreshUi()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startRecording()
            else toast("Microphone access is needed to record.")
        } else if (requestCode == REQ_MIC_LEVEL) {
            // The popup opens either way; without permission its bar just stays empty.
            if (grantResults.isEmpty() || grantResults[0] != PackageManager.PERMISSION_GRANTED) {
                toast("Microphone access is needed for the live level.")
            }
            showMicLevel()
        }
    }

    // ---- editing ----
    internal fun addClip(
        pcm: FloatArray, name: String, at: Double, right: FloatArray? = null,
        target: Track? = null, forceNew: Boolean = false
    ) {
        project.checkpoint("Add clip")
        val sel = timeline.selTrack
        val t = when {
            target != null && target in project.tracks -> target
            forceNew -> project.addTrack()
            sel != null && sel in project.tracks -> sel
            else -> project.addTrack()
        }
        // A stereo track keeps new mono audio as two matching channels.
        val stereoRight = if (right == null && t.stereo) pcm.copyOf() else right
        val c = Clip(project.newId(), pcm, name, at, 0.0, pcm.size.toDouble() / SR, right = stereoRight)
        t.clips.add(c)
        timeline.selTrack = t
        timeline.selClip = c
        timeline.refresh()
        refreshUi()
    }

    private fun addTrack() {
        project.checkpoint("Add track")
        timeline.selTrack = project.addTrack()
        timeline.refresh()
        refreshUi()
    }

    private fun addStereoTrack() {
        project.checkpoint("Add stereo track")
        val t = project.addTrack()
        t.stereo = true
        timeline.selTrack = t
        timeline.refresh()
        refreshUi()
    }

    /**
     * The Mono, Stereo and Label cards. On the tablet they drop under the Add new button; on the phone they rise
     * from [phoneAnchor], the Add track button in the bottom bar.
     */
    private fun showAddTrackPopup(phoneAnchor: View? = null) {
        if (homeShown) return
        val popup = AddTrackPopup(this, { addTrack() }, { addStereoTrack() }, { addLabelTrack() }, { openPianoRoll() })
        if (phoneAnchor != null) {
            popup.showAbove(phoneAnchor)
        } else {
            val r = timeline.addButtonRect()
            popup.show(timeline, r.left.toInt(), r.bottom.toInt() + dp(4))
        }
    }

    /** The MIDI card under Add new: opens the built-in Piano Roll. Send in it puts the notes on a new track as audio. */
    private fun openPianoRoll() {
        val pl = PluginHost.list(this).firstOrNull { it.builtin && it.label == "Piano Roll" }
        if (pl == null) {
            toast("Piano Roll is switched off. Turn it on in Find plugins > Manage plugins.")
            return
        }
        openPlugin(pl)
    }

    private fun restartPlaybackIfPlaying() {
        if (engine.playing && !recorder.active) startPlayback(engine.headSeconds())
    }

    /** The Audio setup menu: Host, Playback device, Recording device, Recording channels, Rescan and Audio settings. */
    private fun showAudioSetup() {
        val tb = tabsBar ?: return
        val r = tb.rectOf(2)
        val items = buildMenu {
            sub("Host") {
                item("Android AudioTrack", true, true) { }
            }
            sub("Playback device") {
                item("System default", true, AudioDevices.out == null) {
                    AudioDevices.selectOut(this@MainActivity, null)
                    restartPlaybackIfPlaying()
                    toast("Playback device: System default.")
                }
                for (d in AudioDevices.outputs(this@MainActivity)) {
                    item(AudioDevices.label(d), true, AudioDevices.isOut(d)) {
                        AudioDevices.selectOut(this@MainActivity, d)
                        restartPlaybackIfPlaying()
                        toast("Playback device: " + AudioDevices.label(d) + ".")
                    }
                }
            }
            sub("Recording device") {
                item("System default", true, AudioDevices.inp == null) {
                    AudioDevices.selectIn(this@MainActivity, null)
                    toast("Recording device: System default.")
                }
                for (d in AudioDevices.inputs(this@MainActivity)) {
                    item(AudioDevices.label(d), true, AudioDevices.isIn(d)) {
                        AudioDevices.selectIn(this@MainActivity, d)
                        toast("Recording device: " + AudioDevices.label(d) + ". It is used for the next recording.")
                    }
                }
            }
            sub("Recording channels") {
                item("1 (Mono)", true, prefs.recMono) { prefs.recMono = true }
                item("2 (Stereo)", true, !prefs.recMono) { prefs.recMono = false }
            }
            item("Rescan audio devices") {
                val n = AudioDevices.rescan(this@MainActivity)
                toast("Found " + n.first + " playback and " + n.second + " recording devices.")
            }
            item("Audio settings") { showPreferences(2) }
        }
        menus.showAt(tb, r.left.toInt(), tb.height, items) { }
    }

    // ---- Generate menu ----
    // ---- Analyze menu ----
    // ---- Help menu ----
    // ---- labels ----
    // ---- groups ----
    // ---- metadata and history ----
    // ---- views ----

    private fun toggleRulers() {
        val audio = project.tracks.filter { !it.isLabel }
        if (audio.isEmpty()) return
        val on = !audio.all { it.rulers }
        project.checkpoint("Vertical rulers")
        for (t in audio) t.rulers = on
        timeline.refresh()
    }

    // ---- clip properties, pitch and speed ----
    // ---- sample data ----
    // ---- workspaces ----

    private fun customList(): List<Pair<String, Int>> = prefs.customWorkspaces.lines().mapNotNull { ln ->
        val i = ln.lastIndexOf('|')
        if (i <= 0) null else ln.substring(0, i) to (ln.substring(i + 1).toIntOrNull()?.coerceIn(0, 2) ?: 0)
    }

    private fun saveCustom(l: List<Pair<String, Int>>) {
        prefs.customWorkspaces = l.joinToString("\n") { it.first + "|" + it.second }
    }

    private fun curWsId(): String = prefs.customWsName.ifEmpty { workspaceNames[prefs.workspace.coerceIn(0, 2)] }

    private fun switchWs(id: String, base: Int, custom: Boolean) {
        if (id == curWsId()) return
        prefs.setWsToolbar(curWsId(), prefs.toolbarSet)
        prefs.toolbarSet = prefs.wsToolbar(id)
        prefs.customWsName = if (custom) id else ""
        prefs.workspace = base
        buildUi()
    }

    private fun useCustom(name: String, base: Int) = switchWs(name, base, true)

    private fun cleanWs(raw: String): String = raw.replace('|', ' ').trim()

    private fun createWs(raw: String): Boolean {
        val n = cleanWs(raw)
        if (n.isEmpty() || n in workspaceNames || customList().any { it.first == n }) {
            toast("Choose a name that is not used yet.")
            return false
        }
        prefs.setWsToolbar(n, prefs.toolbarSet)
        saveCustom(customList() + (n to prefs.workspace))
        return true
    }

    private fun createWorkspace() {
        showNewWorkspaceDialog(this) { raw ->
            val ok = createWs(raw)
            if (ok) useCustom(cleanWs(raw), prefs.workspace)
            ok
        }
    }

    private fun deleteWs(n: String) {
        val base = customList().firstOrNull { it.first == n }?.second ?: return
        val wasCurrent = curWsId() == n
        saveCustom(customList().filter { it.first != n })
        prefs.setWsToolbar(n, "")
        if (wasCurrent) {
            prefs.customWsName = ""
            prefs.workspace = base
            prefs.toolbarSet = prefs.wsToolbar(workspaceNames[base])
            buildUi()
        }
    }

    private fun resetWs(n: String) {
        prefs.setWsToolbar(n, "")
        if (curWsId() == n) {
            prefs.toolbarSet = ""
            buildUi()
        }
    }

    private fun selectWs(n: String) {
        val c = customList().firstOrNull { it.first == n }
        if (c != null) switchWs(n, c.second, true)
        else switchWs(n, workspaceNames.indexOf(n).coerceAtLeast(0), false)
    }

    private fun editWorkspaces() {
        showWorkspacesDialog(
            this,
            rows = {
                intArrayOf(1, 2, 0).map { WsRow(workspaceNames[it], false) } + customList().map { WsRow(it.first, true) }
            },
            current = curWsId(),
            onSaveNew = { createWs(it) },
            onDelete = { deleteWs(it) },
            onReset = { resetWs(it) },
            onSelect = { selectWs(it) }
        )
    }

    private fun applyZoomState(n: String) {
        when (n) {
            "Zoom Default" -> timeline.zoomDefault()
            "Fit project" -> timeline.fit()
            "Zoom to selection" -> if (timeline.hasRange) timeline.zoomToSelection() else timeline.fit()
            "1 Pixel per Sample" -> timeline.zoomTo(SR.toFloat())
            "4 Pixels per Sample" -> timeline.zoomTo(SR * 4f)
            "8 Pixels per Sample" -> timeline.zoomTo(SR * 8f)
            "1 Pixel per 100 Samples" -> timeline.zoomTo(SR / 100f)
        }
    }

    private var zoomAlt = false

    private fun MBuilder.grp(name: String, on: Boolean, build: MBuilder.() -> Unit) {
        if (prefs.effectMenuFlat == 1) build() else sub(name, enabled = on, build = build)
    }

    internal fun split() {
        if (timeline.panOnly) { toast("Turn off pan only to edit."); return }
        val c = timeline.selClip
        val t = project.findClip(c)
        if (c == null || t == null) { toast("Tap a clip to select it first."); return }
        val h = timeline.head
        if (h <= c.start + 0.01 || h >= c.start + c.dur - 0.01) {
            toast("Move the playhead over the selected clip to split.")
            return
        }
        project.checkpoint("Split clip")
        val c2 = c.copy(project.newId(), h, c.off + (h - c.start), c.start + c.dur - h)
        c.dur = h - c.start
        t.clips.add(c2)
        timeline.selClip = c2
        timeline.refresh()
        refreshUi()
    }

    private fun deleteClip() {
        if (timeline.panOnly) { toast("Turn off pan only to edit."); return }
        if (timeline.hasRange) { deleteRange(true); return }
        val c = timeline.selClip
        val t = project.findClip(c)
        if (c == null || t == null) { toast("Tap a clip to select it first."); return }
        project.checkpoint("Delete clip")
        t.clips.remove(c)
        timeline.selClip = null
        if (t.clips.isEmpty()) timeline.deleteTrack(t)
        timeline.refresh()
        refreshUi()
    }

    private fun panDialog(t: Track) {
        val label = TextView(this).apply {
            setTextColor(C.TEXT)
            textSize = 16f
            gravity = Gravity.CENTER
            text = t.name + "  " + panLabel(t.pan)
        }
        val bar = SeekBar(this).apply {
            max = 200
            progress = Math.round(t.pan * 100) + 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    t.pan = (value - 100) / 100f
                    label.text = t.name + "  " + panLabel(t.pan)
                    project.touch()
                    timeline.invalidate()
                }

                override fun onStartTrackingTouch(sb: SeekBar) {}

                override fun onStopTrackingTouch(sb: SeekBar) {
                    refreshUi()
                }
            })
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), 0)
            addView(label)
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        dlgBuilder(this).setTitle("Pan").setView(box)
            .setPositiveButton("Done") { _, _ -> refreshUi() }
            .setNeutralButton("Center") { _, _ ->
                t.pan = 0f
                project.touch()
                timeline.invalidate()
                refreshUi()
            }
            .show()
    }

    private var toolbarPop: android.widget.PopupWindow? = null

    /** The Customize toolbar: a popup under the gear with an eye for each button. Changes show at once. */
    private fun customizeToolbar(anchor: View) {
        toolbarPop?.dismiss()
        val ws = prefs.workspace.coerceIn(0, 2)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
        }
        col.addView(tv(16f, C.TEXT, true).apply { text = "Customize toolbar" }, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
        for (item in ToolbarItems.all()) {
            var on = ToolbarItems.visible(prefs, item.key, ws)
            val eye = ImageView(this).apply {
                setImageResource(if (on) R.drawable.ic_eye else R.drawable.ic_eye_off)
                setColorFilter(if (on) C.TEXT else C.DIM)
            }
            val icon = ImageView(this).apply {
                if (item.icon != 0) {
                    setImageResource(item.icon)
                    setColorFilter(C.TEXT)
                } else {
                    setImageDrawable(android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(0xFFE5315D.toInt())
                        setSize(dp(14), dp(14))
                    })
                }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(9))
                addView(eye, lp(dp(22), dp(22)))
                addView(icon, lp(dp(20), dp(20)).apply { marginStart = dp(16) })
                addView(tv(14f, C.TEXT).apply { text = item.label }, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(14) })
                setOnClickListener {
                    on = !on
                    prefs.setToolbar(item.key, on)
                    eye.setImageResource(if (on) R.drawable.ic_eye else R.drawable.ic_eye_off)
                    eye.setColorFilter(if (on) C.TEXT else C.DIM)
                    eye.scaleX = 0.5f
                    eye.scaleY = 0.5f
                    eye.animate().scaleX(1f).scaleY(1f).setDuration(240)
                        .setInterpolator(android.view.animation.OvershootInterpolator(3.5f)).start()
                    applyPrefs()
                }
            }
            col.addView(row, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            // Rows slide in one after another and the icons pop in.
            val i = col.childCount
            row.alpha = 0f
            row.translationX = dp(14).toFloat()
            row.post {
                row.animate().alpha(1f).translationX(0f).setStartDelay(minOf(i, 16) * 22L).setDuration(220)
                    .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
            }
            icon.scaleX = 0f
            icon.scaleY = 0f
            icon.post {
                icon.animate().scaleX(1f).scaleY(1f).setStartDelay(120L + minOf(i, 16) * 22L).setDuration(280)
                    .setInterpolator(android.view.animation.OvershootInterpolator(2.8f)).start()
            }
        }
        val reset = tv(13f, C.ACC, true).apply {
            text = "Reset toolbar"
            setPadding(0, dp(12), 0, dp(6))
            setOnClickListener {
                prefs.toolbarSet = ""
                toolbarPop?.dismiss()
                applyPrefs()
                anchorGear?.let { customizeToolbar(it) }
            }
        }
        col.addView(reset)
        anchorGear = anchor
        val scroll = ScrollView(this).apply { addView(col) }
        val w = dp(300)
        val h = minOf((resources.displayMetrics.heightPixels * 0.72f).toInt(), dp(560))
        val pop = android.widget.PopupWindow(scroll, w, h, true).apply {
            animationStyle = R.style.PopAnim
            setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                setColor(C.PANEL)
                setStroke(dp(1), C.LINE)
                cornerRadius = dp(8).toFloat()
            })
            isOutsideTouchable = true
            elevation = dp(12).toFloat()
        }
        toolbarPop = pop
        pop.showAsDropDown(anchor, anchor.width - w, dp(6))
    }

    private var anchorGear: View? = null

    private fun gridMenu() {
        val items = arrayOf(
            "Grid and snap " + (if (project.grid) "on" else "off"),
            "Metronome click " + (if (project.click) "on" else "off"),
            "Tempo " + fmtBpm(project.bpm) + " BPM"
        )
        dlgBuilder(this).setTitle("Grid").setItems(items) { _, i ->
            when (i) {
                0 -> {
                    project.grid = !project.grid
                    project.touch()
                    refreshUi()
                }
                1 -> {
                    project.click = !project.click
                    project.touch()
                    refreshUi()
                }
                else -> tempoDialog()
            }
        }.show()
    }

    private fun setWorkspace(i: Int) = switchWs(workspaceNames[i], i, false)

    /** The Workspace dropdown at the top right of the tab bar. */
    private fun workspaceMenu() {
        val bar = tabsBar ?: return
        val at = bar.workspaceAnchor()
        val cur = prefs.workspace
        val cn = prefs.customWsName
        menus.showAt(bar, at[0], at[1], buildMenu {
            for (i in intArrayOf(1, 2, 0)) item(workspaceNames[i], true, i == cur && cn.isEmpty()) { setWorkspace(i) }
            for ((n, base) in customList()) item(n, true, cn == n) { useCustom(n, base) }
            sep()
            item("Edit workspaces...") { editWorkspaces() }
            item("Create new workspace...") { createWorkspace() }
        }) {}
    }

    private fun setSnapUnit(key: String) {
        project.snapUnit = key
        project.touch()
        refreshUi()
        timeline.invalidate()
    }

    private fun snapMenu(anchor: View) {
        menus.show(anchor, buildMenu {
            item("Bar", checked = project.snapUnit == "bar") { setSnapUnit("bar") }
            for (n in SnapUnits.FRACTIONS) {
                val k = "1/$n"
                item(k, checked = project.snapUnit == k) { setSnapUnit(k) }
            }
            sep()
            item("Enable triplets", checked = project.triplets) {
                project.triplets = !project.triplets
                project.touch()
                refreshUi()
                timeline.invalidate()
            }
            sep()
            sub("Seconds samples") {
                for ((k, n, _) in SnapUnits.TIMES) item(n, checked = project.snapUnit == k) { setSnapUnit(k) }
            }
            sub("Video frames") {
                for ((k, n, _) in SnapUnits.VIDEO) item(n, checked = project.snapUnit == k) { setSnapUnit(k) }
            }
            sub("CD frames") {
                for ((k, n, _) in SnapUnits.CD) item(n, checked = project.snapUnit == k) { setSnapUnit(k) }
            }
        })
    }

    private fun timeSigMenu(anchor: View) {
        menus.show(anchor, buildMenu {
            for ((n, d) in timeSigs) {
                item("$n / $d", true, n == project.beatsPerBar && d == project.beatUnit) {
                    project.beatsPerBar = n
                    project.beatUnit = d
                    project.touch()
                    refreshUi()
                }
            }
        })
    }

    private fun toggleMute() {
        project.masterMute = !project.masterMute
        meterView?.muted = project.masterMute
        muteBtn?.active = project.masterMute
        muteBtn?.setIcon(if (project.masterMute) R.drawable.ic_speaker_off else R.drawable.ic_speaker)
        toast(if (project.masterMute) "Playback muted" else "Playback unmuted")
    }

    private fun editGuard(block: () -> Unit) {
        if (timeline.panOnly) {
            toast("Turn off pan only to edit.")
            return
        }
        block()
    }

    /** Keeps only the selected range on the tracks in it. One undo step. */
    private fun trimToSelection() {
        if (timeline.panOnly) { toast("Turn off pan only to edit."); return }
        if (!timeline.hasRange) { toast("Long press and drag on a track to select a range first."); return }
        if (rangePieces().isEmpty()) { toast("No audio in the selection."); return }
        val a = timeline.selStart
        val b = timeline.selEnd
        project.checkpoint("Trim to selection")
        for (t in timeline.rangeTracks()) {
            splitAt(t, a)
            splitAt(t, b)
            val gone = t.clips.filter { it.start + it.dur <= a + 1e-6 || it.start >= b - 1e-6 }
            t.clips.removeAll(gone.toSet())
        }
        timeline.selClip = null
        timeline.refresh()
        refreshUi()
    }

    private fun tempoDialog() {
        val input = EditText(dialogContext(this)).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(fmtBpm(project.bpm))
            setSelectAllOnFocus(true)
        }
        val box = LinearLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        dlgBuilder(this).setTitle("Tempo in BPM").setView(box)
            .setPositiveButton("OK") { _, _ ->
                val v = input.text.toString().toDoubleOrNull()
                if (v == null || v < 30.0 || v > 300.0) {
                    toast("Enter a tempo from 30 to 300.")
                } else {
                    setBpm(v)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun cutSelection() {
        if (timeline.hasRange) {
            if (copyRange()) deleteRange(true)
        } else if (copyClip()) {
            deleteClip()
        }
    }

    private fun copySelection(): Boolean = if (timeline.hasRange) copyRange() else copyClip()

    private fun copyClip(): Boolean {
        val c = timeline.selClip
        if (c == null || project.findClip(c) == null) {
            toast("Tap a clip, or long press and drag to select a range.")
            return false
        }
        clipboard = listOf(Piece(0, c.copy(0, 0.0, c.off, c.dur)))
        return true
    }

    private fun pasteClip() {
        val cb = clipboard
        if (cb.isEmpty()) { toast("Copy or cut something first."); return }
        project.checkpoint("Paste")
        val sel = timeline.selTrack
        val base = if (sel != null && sel in project.tracks) sel else project.addTrack()
        val baseIdx = project.tracks.indexOf(base)
        var last: Clip? = null
        if (prefs.pastePushes) {
            val len = cb.maxOf { it.clip.start + it.clip.dur }
            val at = timeline.head
            for (p in cb) {
                val ti = baseIdx + p.trackOff
                while (project.tracks.size <= ti) project.addTrack()
            }
            for (ti in cb.map { baseIdx + it.trackOff }.toSet()) {
                val t = project.tracks[ti]
                splitAt(t, at)
                for (c in t.clips) if (c.start >= at - 1e-6) c.start += len
            }
        }
        for (p in cb) {
            val ti = baseIdx + p.trackOff
            while (project.tracks.size <= ti) project.addTrack()
            val c = p.clip.copy(project.newId(), timeline.head + p.clip.start, p.clip.off, p.clip.dur)
            project.tracks[ti].clips.add(c)
            last = c
        }
        timeline.clearRange()
        timeline.selTrack = base
        timeline.selClip = if (cb.size == 1) last else null
        timeline.refresh()
        refreshUi()
    }

    // ---- range editing ----
    // ---- plugins ----
    internal class PendingPlugin(val plugin: PluginHost.Plugin, val at: Double)
    internal var pendingPlugin: PendingPlugin? = null

    // ---- import ----
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) {
            if (requestCode == REQ_SAVE) afterSave = null
            if (requestCode == REQ_PLUGIN) pendingPlugin = null
            return
        }
        val result = data ?: return
        val uri = result.data ?: return
        when (requestCode) {
            REQ_IMPORT -> importUri(uri)
            REQ_PLUGIN -> pluginResult(result, uri)
            REQ_SAVE -> {
                keepAccess(result, uri)
                val then = afterSave
                afterSave = null
                writeProject(uri, displayName(uri), then)
            }
            REQ_OPEN -> {
                keepAccess(result, uri)
                loadProject(uri)
            }
            REQ_EXPORT -> exportTo(uri)
            REQ_EXPORT_LABELS -> writeLabels(uri)
            REQ_SAMPLE_EXPORT -> writeSamples(uri)
            REQ_SAMPLE_IMPORT -> readSamples(uri)
            REQ_FOLDER -> {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: Exception) {
                }
                browser.addTree(uri)
            }
        }
    }

    // ---- projects and export ----
    // ---- recovery ----
    // ---- lifecycle ----
    override fun onStop() {
        super.onStop()
        if (project.revision == savedRevision || busyDialog != null) return
        getSharedPreferences("autosave", MODE_PRIVATE).edit()
            .putString("name", projectName)
            .putString("uri", projectUri?.toString())
            .apply()
        autosave.store(ProjectFile.capture(project))
    }

    override fun onPause() {
        super.onPause()
        leadPending?.let {
            timeline.removeCallbacks(it)
            leadPending = null
        }
        micPopup?.dismiss()
        micMeter.stop()
        if (recorder.active) stopRecording()
        if (engine.playing) {
            engine.stop()
            timeline.head = engine.headSeconds()
            refreshUi()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { Perf.cancel(this) } catch (e: Throwable) { }
        engine.stop()
        micMeter.stop()
        if (recorder.active) recorder.stop()
    }

    companion object {
        internal const val REQ_IMPORT = 1
        private const val REQ_MIC = 2
        internal const val REQ_SAVE = 3
        internal const val REQ_OPEN = 4
        internal const val REQ_EXPORT = 5
        private const val REQ_FOLDER = 6
        private const val REQ_MIC_LEVEL = 7
        internal const val REQ_PLUGIN = 8
        internal const val REQ_EXPORT_LABELS = 10
        internal const val REQ_SAMPLE_EXPORT = 11
        internal const val REQ_SAMPLE_IMPORT = 12
        private const val BROWSER_W = 236
        private const val LAND_PANEL_W = 280
        private const val LAND_RAIL_W = 68
        @Suppress("DEPRECATION")
        private const val LAYOUT_FLAGS = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }
}
