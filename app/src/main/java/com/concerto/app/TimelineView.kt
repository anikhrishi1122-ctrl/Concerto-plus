package com.concerto.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.DragEvent
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.OverScroller
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Shortest loop region in seconds, and the purple used for it on the ruler. */
private const val LOOP_MIN = 0.12
private val LOOP = 0xFF6D4CD8.toInt()

class TimelineView(ctx: Context, private val project: Project) : View(ctx) {

    private enum class Drag { NONE, MOVE, TRIML, TRIMR, VOL, PAN, HEAD, RANGE, RSTART, REND, LOOPA, LOOPB, SAMPLE, GAIN }

    private val dens = resources.displayMetrics.density
    private fun dp(v: Float) = v * dens

    var pps = 40f
        private set
    var head = 0.0
    var selClip: Clip? = null
    var selTrack: Track? = null
    var panOnly = false
    /** The Clip gain tool: drag up or down on a clip to change its gain. */
    var gainTool = false
    private var dGain0 = 1f
    private var dY0 = 0f
    var onChange: (() -> Unit)? = null
    var onHeadChanged: ((Double) -> Unit)? = null
    var onPanRequest: ((Track) -> Unit)? = null
    var onFxRequest: ((Track) -> Unit)? = null
    var onAddRequest: (() -> Unit)? = null
    var onBrowserToggle: (() -> Unit)? = null
    var onClipMenu: ((Clip, Float, Float) -> Unit)? = null
    /** Press and hold on empty timeline space (like a right click): the track under the finger or null, the time, and the x and y of the press. */
    var onEmptyMenu: ((Track?, Double, Float, Float) -> Unit)? = null
    private var emptyHold = false
    private var emptyX = 0f
    private var emptyY = 0f
    private var emptyTrack: Track? = null
    private var emptyTime = 0.0

    /** Called when an audio file from the browser is dropped. The track is null below the last track. */
    var onDropFile: ((Uri, String, Track?, Double) -> Unit)? = null

    /** True while the playhead is being dragged, so playback is not restarted on every move. */
    var scrubbing = false
        private set

    /** Tablet layout: the "..." button on a track header was tapped. The rect is the button, in this view. */
    var onTrackMenu: ((Track, RectF) -> Unit)? = null
    /** Press and hold on a track's vertical ruler: the track and the point tapped, in this view's coordinates. */
    var onRulerTap: ((Track, Float, Float) -> Unit)? = null

    /** The track whose menu is open, so its "..." button is drawn lit. */
    var menuTrack: Track? = null
        set(v) { field = v; invalidate() }
    // ---- live recording preview ----
    private var live: Recorder? = null
    private var liveFrom = 0.0
    private var liveTrack: Track? = null
    private val livePaint = Paint().apply { strokeWidth = 1f }

    /**
     * Starts drawing the sound being recorded: a red clip that grows from [from] on [track] (or on a new
     * row under the last track when track is null), with the level of every moment drawn as it arrives.
     */
    fun beginLive(r: Recorder, from: Double, track: Track?) {
        live = r
        liveFrom = from
        liveTrack = track
        val idx = liveRow()
        val need = rulerH + (idx + 1) * rowH - height
        if (need > oy) oy = need
        clampScroll()
        invalidate()
    }

    fun endLive() {
        live = null
        liveTrack = null
        clampScroll()
        invalidate()
    }

    private fun liveRow(): Int {
        val i = liveTrack?.let { project.tracks.indexOf(it) } ?: -1
        return if (i >= 0) i else project.tracks.size
    }

    private fun drawLive(c: Canvas, w: Float, hgt: Float) {
        val r = live ?: return
        val idx = liveRow()
        val top = rowTop(idx)
        if (top + rowH < rulerH || top > hgt) return
        if (idx == project.tracks.size) {
            fill.color = C.LANE
            c.drawRect(headerW, top, w, top + rowH, fill)
            hline(c, headerW, w, top + rowH - 1f, C.LANE_LINE)
        }
        val n = r.envCount
        val per = r.envPerSec
        val x0 = xOf(liveFrom)
        val x1 = max(xOf(liveFrom + n / per), x0 + dp(3f))
        val rect = clipRect.also { it.set(x0, top + dp(6f), x1, top + rowH - dp(6f)) }
        fill.color = (C.REC and 0x00FFFFFF) or 0x55000000
        c.drawRoundRect(rect, dp(6f), dp(6f), fill)
        stroke.color = C.REC
        stroke.strokeWidth = dp(1.5f)
        c.drawRoundRect(rect, dp(6f), dp(6f), stroke)

        val vx0 = max(x0, headerW).toInt()
        val vx1 = min(x1, w).toInt()
        val cols = vx1 - vx0
        if (cols > 0 && n > 0) {
            if (lines.size < cols * 4) lines = FloatArray(cols * 4)
            val mid = (rect.top + rect.bottom) / 2f
            val amp = (rect.bottom - rect.top) / 2f - dp(4f)
            var k = 0
            for (xi in vx0 until vx1) {
                val t0 = (xi - x0) / pps
                val b0 = (t0 * per).toInt().coerceIn(0, n - 1)
                val b1 = ((t0 + 1.0 / pps) * per).toInt().coerceIn(b0, n - 1)
                var pk = 0f
                for (b in b0..b1) {
                    val v = r.envAt(b)
                    if (v > pk) pk = v
                }
                // A little lift so quiet sound is still visible.
                val a = Math.sqrt(pk.toDouble()).toFloat() * amp
                lines[k++] = xi + 0.5f
                lines[k++] = mid - a
                lines[k++] = xi + 0.5f
                lines[k++] = max(mid + a, mid - a + 1f)
            }
            livePaint.color = 0xFFFFE3E8.toInt()
            c.drawLines(lines, 0, k, livePaint)
        }

        // Pulsing REC tag with the time recorded so far.
        val pulse = 0.5f + 0.5f * Math.sin(System.currentTimeMillis() / 160.0).toFloat()
        val tx = max(x0, headerW) + dp(8f)
        val ty = top + dp(10f)
        fill.color = 0xCC0B0F1A.toInt()
        c.drawRoundRect(rr(tx, ty, tx + dp(78f), ty + dp(20f)), dp(10f), dp(10f), fill)
        fill.color = (C.REC and 0x00FFFFFF) or ((120 + (pulse * 135f).toInt()) shl 24)
        c.drawCircle(tx + dp(10f), ty + dp(10f), dp(4f) + pulse * dp(1.2f), fill)
        val secs = n / per
        val label = String.format(Locale.US, "%d:%04.1f", (secs / 60).toInt(), secs % 60)
        text(c, label, tx + dp(20f), baselineFor(ty + dp(10f), 11f), 11f, 0xFFFFFFFF.toInt(), true, Paint.Align.LEFT)
    }

    /** The header cell of the row a take is going into, when that row is a new track. */
    private fun drawLiveHeader(c: Canvas) {
        if (live == null || liveRow() != project.tracks.size) return
        val top = rowTop(project.tracks.size)
        if (top + rowH < rulerH || top > height) return
        fill.color = C.PANEL
        c.drawRect(0f, top, headerW, top + rowH, fill)
        hline(c, 0f, headerW, top + rowH - 1f, C.LINE)
        fill.color = C.REC
        c.drawCircle(dp(14f), top + dp(18f), dp(4f), fill)
        text(c, "Recording", dp(24f), baselineFor(top + dp(18f), 12f), 12f, C.TEXT, true, Paint.Align.LEFT)
    }

    private val specCache = java.util.WeakHashMap<FloatArray, Spec>()
    private val specBusy = HashSet<FloatArray>()
    private val specExec = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val specPool = ArrayList<android.graphics.Bitmap>()
    private var specUsed = 0
    private var specPix = IntArray(0)
    private val specPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val specClip = Path()

    /** Loop region shown on the ruler. Playback repeats it while loopOn is true. */
    var loopOn = false
        set(v) { field = v; invalidate() }
    var loopA = 0.0
        private set
    var loopB = 0.0
        private set
    /** True once the person has dragged an edge, so toggling keeps their region. */
    var loopEdited = false
    var onLoopEdited: (() -> Unit)? = null

    fun setLoop(a: Double, b: Double) {
        loopA = max(0.0, min(a, b))
        loopB = max(loopA + LOOP_MIN, max(a, b))
        invalidate()
    }

    /** Time range selected by a long press and drag. rangeTrack null means every track. */
    var selStart = 0.0
        private set
    var selEnd = 0.0
        private set
    private var rangeTrack: Track? = null
    private var rangeAnchor = 0.0
    /** True while a range is being dragged out on the ruler. The old selection is kept so a plain tap on the ruler can restore it. */
    private var rulerSelect = false
    private var prevSelStart = 0.0
    private var prevSelEnd = 0.0
    private var prevRangeTrack: Track? = null
    private var prevSelClip: Clip? = null
    private var lastX = 0f
    private var lastY = 0f
    private var lastFollow = 0.0

    val hasRange: Boolean
        get() {
            val rt = rangeTrack
            return selEnd - selStart > 0.001 && (rt == null || rt in project.tracks)
        }

    /** Tracks the range applies to, in project order. */
    fun rangeTracks(): List<Track> {
        if (!hasRange) return emptyList()
        val rt = rangeTrack
        return if (rt != null) listOf(rt) else project.tracks.toList()
    }

    /** A band of frequencies drawn on a spectrogram track by dragging up or down while making a range. 0 and 0 means none. */
    var freqLo = 0.0
        private set
    var freqHi = 0.0
        private set
    private var freqY0 = 0f
    val hasFreqBand: Boolean get() = hasRange && freqHi > freqLo

    /** Where the spectrogram sits inside a track's lane (top and bottom), or null when the track shows none. */
    private fun specArea(t: Track, row: Int): FloatArray? {
        val top = rowTop(row) + dp(6f)
        val bottom = rowTop(row) + rowH - dp(6f)
        return when (t.viz) {
            TrackOpts.VIZ_SPEC -> floatArrayOf(top + dp(16f), bottom)
            TrackOpts.VIZ_MULTI -> floatArrayOf(top + (bottom - top) * 0.5f, bottom)
            else -> null
        }
    }

    /** The spectrogram is drawn once per channel, so a stereo track has two stacked ones. */
    private fun specHalves(t: Track, area: FloatArray): List<FloatArray> {
        if (t.clips.none { it.right != null }) return listOf(area)
        val mid = (area[0] + area[1]) / 2f
        return listOf(floatArrayOf(area[0], mid), floatArrayOf(mid, area[1]))
    }

    private fun hzAtY(t: Track, row: Int, y: Float): Double? {
        val area = specArea(t, row) ?: return null
        val h = specHalves(t, area).firstOrNull { y < it[1] } ?: specHalves(t, area).last()
        val frac = ((h[1] - y) / (h[1] - h[0])).coerceIn(0f, 1f)
        return Spectro.hzAtFrac(frac)
    }

    private fun updateFreqBand(y: Float) {
        val t = rangeTrack
        val row = if (t == null) -1 else project.tracks.indexOf(t)
        if (t == null || row < 0 || abs(y - freqY0) < dp(24f)) { freqLo = 0.0; freqHi = 0.0; return }
        val a = hzAtY(t, row, freqY0) ?: run { freqLo = 0.0; freqHi = 0.0; return }
        val b = hzAtY(t, row, y) ?: return
        freqLo = Math.round(min(a, b)).toDouble().coerceIn(20.0, 20000.0)
        freqHi = Math.round(max(a, b)).toDouble().coerceIn(20.0, 20000.0)
    }

    private fun drawFreqBand(c: Canvas, t: Track, row: Int, xa: Float, xb: Float) {
        val area = specArea(t, row) ?: return
        for (h in specHalves(t, area)) {
            val yHi = h[1] - Spectro.fracOfHz(freqHi) * (h[1] - h[0])
            val yLo = h[1] - Spectro.fracOfHz(freqLo) * (h[1] - h[0])
            fill.color = 0x40FFFFFF
            c.drawRect(xa, yHi, xb, yLo, fill)
            fill.color = C.ACC
            c.drawRect(xa, yHi - dp(0.75f), xb, yHi + dp(0.75f), fill)
            c.drawRect(xa, yLo - dp(0.75f), xb, yLo + dp(0.75f), fill)
        }
        val first = specHalves(t, area).first()
        val ty = first[1] - Spectro.fracOfHz(freqHi) * (first[1] - first[0]) + dp(13f)
        text(c, freqLo.toInt().toString() + " to " + freqHi.toInt() + " Hz", max(xa, headerW) + dp(6f), ty, 11f, 0xFFFFFFFF.toInt(), true, Paint.Align.LEFT)
    }

    fun setRange(a: Double, b: Double, track: Track?) {
        selStart = max(0.0, min(a, b))
        selEnd = max(0.0, max(a, b))
        rangeTrack = track
        selClip = null
        if (track != null) selTrack = track
        freqLo = 0.0
        freqHi = 0.0
        invalidate()
    }

    fun clearRange() {
        selStart = 0.0
        selEnd = 0.0
        rangeTrack = null
        freqLo = 0.0
        freqHi = 0.0
        invalidate()
    }

    // Sample editing: the lane being dragged, and the last sample touched so a fast drag leaves no gaps.
    private var sClip: Clip? = null
    private var sRight = false
    private var sTop = 0f
    private var sBottom = 0f
    private var sLast = -1
    private var sLastV = 0f

    /** Starts dragging the sample dot under the finger on the selected clip. False if no dot is close enough. */
    private fun beginSampleEdit(cl: Clip, t: Track, rowTop: Float, x: Float, y: Float): Boolean {
        val top = rowTop + dp(6f)
        val bottom = rowTop + rowH - dp(6f)
        val stereo = cl.right != null
        val mid = (top + bottom) / 2f
        val rightLane = stereo && y > mid
        val lt = if (rightLane) mid else top
        val lb = if (stereo && !rightLane) mid else bottom
        val pcm = (if (rightLane) cl.right else cl.pcm) ?: return false
        val amp = (lb - lt) / 2f - dp(4f)
        val i = Math.round((tOf(x) - cl.start + cl.off) * SR).toInt()
        if (i < 0 || i >= pcm.size || cl.start + i.toDouble() / SR - cl.off > cl.start + cl.dur) return false
        val sx = xOf(cl.start + i.toDouble() / SR - cl.off)
        val sy = (lt + lb) / 2f - pcm[i] * amp
        if (abs(x - sx) > dp(18f) || abs(y - sy) > dp(30f)) return false
        val idx = t.clips.indexOf(cl)
        if (idx < 0) return false
        // Edit a private copy of the audio so other clips cut from the same recording are untouched, and undo works.
        val edit = try {
            Clip(project.newId(), cl.pcm.copyOf(), cl.name, cl.start, cl.off, cl.dur, right = cl.right?.copyOf(), color = cl.color)
        } catch (e: OutOfMemoryError) {
            return false
        }
        project.pushUndo(project.snapshot("Edit samples"))
        t.clips[idx] = edit
        selClip = edit
        sClip = edit
        sRight = rightLane
        sTop = lt
        sBottom = lb
        sLast = -1
        drag = Drag.SAMPLE
        applySample(i, y)
        parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    /** Sets the sample at i from the finger height, joining it to the previous one, and refreshes the stored peaks. */
    private fun applySample(i: Int, y: Float) {
        val cl = sClip ?: return
        val pcm = (if (sRight) cl.right else cl.pcm) ?: return
        val pk = (if (sRight) cl.peaksR else cl.peaks) ?: return
        val amp = (sBottom - sTop) / 2f - dp(4f)
        val v = (((sTop + sBottom) / 2f - y) / amp).coerceIn(-1f, 1f)
        val from = if (sLast < 0) i else sLast
        val lo = min(from, i)
        val hi = max(from, i)
        for (j in lo..hi) {
            if (j < 0 || j >= pcm.size) continue
            pcm[j] = if (from == i) v else sLastV + (v - sLastV) * ((j - from).toFloat() / (i - from))
        }
        for (b in lo / PEAK_BLOCK..hi / PEAK_BLOCK) {
            if (b * 2 + 1 >= pk.size) break
            var mn = 0f
            var mx = 0f
            for (k in b * PEAK_BLOCK until min((b + 1) * PEAK_BLOCK, pcm.size)) {
                if (pcm[k] < mn) mn = pcm[k]
                if (pcm[k] > mx) mx = pcm[k]
            }
            pk[b * 2] = mn
            pk[b * 2 + 1] = mx
        }
        sLast = i
        sLastV = v
    }

    private fun loopDragging() = drag == Drag.LOOPA || drag == Drag.LOOPB

    private fun rangeDragging() = drag == Drag.RANGE || drag == Drag.RSTART || drag == Drag.REND

    private val rangeScroll = object : Runnable {
        override fun run() {
            if (!rangeDragging()) return
            val edge = dp(64f)
            val maxStep = dp(16f)
            val right = lastX - (width - edge)
            val left = headerW + edge - lastX
            var moved = false
            if (right > 0f) {
                ox += maxStep * (right / edge).coerceIn(0f, 1f)
                moved = true
            } else if (left > 0f) {
                ox -= maxStep * (left / edge).coerceIn(0f, 1f)
                moved = true
            }
            if (moved) {
                clampScroll()
                doDrag(lastX)
            }
            postOnAnimation(this)
        }
    }

    /** True while a dragged clip is over the empty area below the last track. Letting go there makes a new track. */
    private var newTrackDrop = false
    private var holdX = 0f
    private var holdY = 0f
    private var holdDone = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private val holdMenu = Runnable {
        val cl = dClip
        if (drag != Drag.MOVE || cl == null) return@Runnable
        val t = project.findClip(cl) ?: return@Runnable
        removeCallbacks(moveScroll)
        drag = Drag.NONE
        dClip = null
        dFrom = null
        pending = null
        newTrackDrop = false
        holdDone = true
        openClipMenu(cl, t, tOf(holdX), holdX, holdY)
    }

    private fun openClipMenu(cl: Clip, t: Track, time: Double, x: Float, y: Float) {
        if (hasRange) clearRange()
        selClip = cl
        selTrack = t
        moveHead(snapT(max(0.0, time)))
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        invalidate()
        onChange?.invoke()
        onClipMenu?.invoke(cl, x, y)
    }

    /** Scrolls up or down while a clip is dragged near the top or bottom edge, so the empty row below the last track can be reached. */
    private val moveScroll = object : Runnable {
        override fun run() {
            if (drag != Drag.MOVE) return
            val edge = dp(56f)
            val maxStep = dp(8f)
            val down = lastY - (height - edge)
            val up = rulerH + edge - lastY
            var moved = false
            if (down > 0f && oy < maxOy()) {
                oy += maxStep * (down / edge).coerceIn(0f, 1f)
                moved = true
            } else if (up > 0f && oy > 0f) {
                oy -= maxStep * (up / edge).coerceIn(0f, 1f)
                moved = true
            }
            if (moved) {
                clampScroll()
                doDrag(lastX)
            }
            postOnAnimation(this)
        }
    }

    private var dropOn = false
    private var fileDragging = false
    private val edgeScroll = object : Runnable {
        override fun run() {
            if (!dropOn) return
            val edge = dp(64f)
            val maxStep = dp(16f)
            val right = dropX - (width - edge)
            val left = headerW + edge - dropX
            if (right > 0f) ox += maxStep * (right / edge).coerceIn(0f, 1f)
            else if (left > 0f && dropX >= headerW) ox -= maxStep * (left / edge).coerceIn(0f, 1f)
            clampScroll()
            invalidate()
            postOnAnimation(this)
        }
    }
    private var dropX = 0f
    private var dropY = 0f

    /** Draws the browser toggle in its active state while the browser is open. */
    var browserOpen = false
        set(v) {
            field = v
            invalidate()
        }

    /** Horizontal scroll in pixels. A Double because very deep zoom puts it far past what a Float keeps exact. */
    var ox = 0.0
    var oy = 0f
    private var rulerH = dp(28f)
    private var rowH = dp(84f)
    private var headerW = dp(120f)

    /** Tablet layout: 236dp track headers, 40dp ruler and 116dp rows. Phone: 120dp, 28dp and 84dp. */
    var desk = false
        set(v) {
            field = v
            headerW = dp(if (v) 236f else 120f)
            rulerH = dp(if (v) 40f else 28f)
            rowH = dp(if (v) 116f else 84f)
            clampScroll()
            invalidate()
        }

    /** Music workspace: the ruler counts bars and beats instead of time, with beat lines in the lanes. */
    var barsRuler = false
        set(v) {
            field = v
            invalidate()
        }

    private val icX: Drawable = ctx.getDrawable(R.drawable.ic_x)!!.mutate()
    private val icPlus: Drawable = ctx.getDrawable(R.drawable.ic_plus)!!.mutate()
    private val icFx: Drawable = ctx.getDrawable(R.drawable.ic_fx)!!.mutate()
    private val icSide: Drawable = ctx.getDrawable(R.drawable.ic_sidebar)!!.mutate()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val wave = Paint().apply { color = 0xCC0A0E1C.toInt(); strokeWidth = 1f }
    private val txt = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = AppFont.canvas() }
    private val tri = Path()
    private var lines = FloatArray(0)

    private var drag = Drag.NONE
    private var dClip: Clip? = null
    private var dTrack: Track? = null
    private var dFrom: Track? = null
    private var dx0 = 0f
    private var dS = 0.0
    private var dGroup: List<Pair<Clip, Double>> = emptyList()
    var showClipping = false
    /** Formats a ruler tick for the chosen time format, or returns null to use the ruler's own label. */
    var rulerFmt: ((Double, Double) -> String?)? = null
    var showRms = false
    private var dO = 0.0
    private var dD = 0.0
    private var pending: Snapshot? = null

    private val scroller = OverScroller(ctx)

    private val gd = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            ox += dx
            oy += dy
            clampScroll()
            invalidate()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            scroller.fling(
                ox.toInt(), oy.toInt(), (-vx).toInt(), (-vy).toInt(),
                0, maxOx().toInt(), 0, maxOy().toInt()
            )
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            tap(e.x, e.y)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (drag == Drag.NONE && e.x >= headerW && e.y >= rulerH) {
                val rrow = rowAt(e.y)
                if (rrow >= 0) {
                    val rt = project.tracks[rrow]
                    if (rulerStrip(rt, rowTop(rrow))?.contains(e.x, e.y) == true) {
                        selTrack = rt
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        invalidate()
                        onChange?.invoke()
                        onRulerTap?.invoke(rt, e.x, e.y)
                        return
                    }
                }
            }
            // Phone: holding a track header opens the same menu the tablet's "..." button does.
            if (!desk && drag == Drag.NONE && e.x < headerW && e.y >= rulerH) {
                val hrow = rowAt(e.y)
                if (hrow >= 0) {
                    val ht = project.tracks[hrow]
                    val top = rowTop(hrow)
                    val onControl = xRect(top).contains(e.x, e.y) ||
                        (!ht.isLabel && (mRect(top).contains(e.x, e.y) || sRect(top).contains(e.x, e.y) ||
                            knobRect(top).contains(e.x, e.y) || sliderRect(top).contains(e.x, e.y)))
                    if (!onControl) {
                        selTrack = ht
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        invalidate()
                        onChange?.invoke()
                        onTrackMenu?.invoke(ht, RectF(dp(8f), top, headerW, top + rowH))
                    }
                }
                return
            }
            if (drag != Drag.NONE || panOnly) return
            if (e.x < headerW || e.y < rulerH) return
            val row = rowAt(e.y)
            if (row < 0) {
                // Below the last track: nothing to select, so open the menu straight away.
                val t0 = snapT(max(0.0, tOf(e.x)))
                if (hasRange) clearRange()
                moveHead(t0)
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                invalidate()
                onChange?.invoke()
                onEmptyMenu?.invoke(null, t0, e.x, e.y)
                return
            }
            val pressed = project.tracks[row]
            val pt = tOf(e.x)
            val onClip = pressed.clips.lastOrNull { pt >= it.start && pt <= it.start + it.dur }
            if (onClip != null) {
                openClipMenu(onClip, pressed, pt, e.x, e.y)
                return
            }
            val t0 = snapT(max(0.0, tOf(e.x)))
            setRange(t0, t0, project.tracks[row])
            rangeAnchor = t0
            freqY0 = e.y
            dx0 = 0f
            lastX = e.x
            drag = Drag.RANGE
            // Lifting the finger without dragging opens the menu; dragging makes a selection as before.
            emptyHold = true
            emptyX = e.x
            emptyY = e.y
            emptyTrack = project.tracks[row]
            emptyTime = t0
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            parent?.requestDisallowInterceptTouchEvent(true)
            post(rangeScroll)
            onChange?.invoke()
        }
    })

    private val sd = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(det: ScaleGestureDetector): Boolean {
            zoomTo(pps * det.scaleFactor, det.focusX)
            return true
        }
    })

    // ---- geometry ----
    private fun laneW() = width - headerW
    private fun xOf(t: Double): Float = (headerW + t * pps - ox).toFloat()

    private var lastHeadPx = Float.NaN
    private var lastOx = Double.NaN

    /**
     * Used on every frame while playing or recording. It redraws only when the playhead has moved to another pixel,
     * the view has scrolled, or a recording is drawing live, so a slow song zoomed out is not redrawn 60 times a
     * second for nothing. Anything else that changes the picture calls invalidate() itself.
     */
    fun invalidateIfMoved() {
        val px = Math.round(xOf(head)).toFloat()
        if (live != null || px != lastHeadPx || ox != lastOx) {
            val onlyHead = live == null && ox == lastOx && overlay != null
            lastHeadPx = px
            lastOx = ox
            if (onlyHead) {
                // Only the playhead moved. It is a separate narrow view, so slide that and leave the lanes alone.
                syncHead()
            } else {
                invalidate()
            }
        }
    }

    // ---- the playhead is its own narrow view on top, so moving it does not redraw the timeline ----
    var overlay: PlayheadOverlay? = null
    internal val headerPx: Float get() = headerW
    internal val rulerPx: Float get() = rulerH

    override fun invalidate() {
        syncHead()
        overlay?.invalidate()
        super.invalidate()
    }

    /** Puts the playhead view at the playhead's place. Cheap: it only changes the view's position. */
    fun syncHead() {
        val o = overlay ?: return
        val hx = xOf(head)
        val on = width > 0 && hx >= headerW - dp(8f) && hx <= width + dp(8f)
        if (!on) {
            if (o.visibility != View.INVISIBLE) o.visibility = View.INVISIBLE
            return
        }
        if (o.visibility != View.VISIBLE) o.visibility = View.VISIBLE
        val tx = hx - headerW - o.width / 2f
        if (o.translationX != tx) o.translationX = tx
    }
    private fun tOf(x: Float): Double = (x - headerW + ox) / pps
    private fun maxOx(): Double = max(0.0, project.total() * pps - laneW() + (if (fileDragging || rangeDragging()) laneW() else 0f))
    /** Deepest zoom: about 40dp between neighbouring samples, enough to see and drag single samples. */
    private fun maxPps(): Float = SR * dp(40f)
    private fun maxOy() = max(0f, rulerH + project.tracks.size * rowH - height + (if (drag == Drag.MOVE || (live != null && liveRow() == project.tracks.size)) rowH else 0f))
    private fun rowTop(i: Int) = rulerH + i * rowH - oy

    private fun rowAt(y: Float): Int {
        if (y < rulerH) return -1
        val i = ((y - rulerH + oy) / rowH).toInt()
        return if (i >= 0 && i < project.tracks.size) i else -1
    }

    private fun snapT(t: Double): Double {
        if (!project.grid) return t
        val b = project.snapStep()
        return Math.round(t / b) * b
    }

    /** Draws vertical lines at every snap step, thinning out to every 2nd, 4th... when zoomed far out. */
    private fun drawSnapLines(c: Canvas, y0: Float, y1: Float, on: Boolean) {
        val step = if (on) project.snapStep() else project.beat()
        var m = 1L
        while (step * m * pps < dp(14f) && m < (1L shl 40)) m *= 2
        if (step * m * pps < dp(14f)) return
        val stepM = step * m
        val barLen = project.bar()
        var k = max(0L, floor(tOf(headerW) / stepM).toLong())
        var guard = 0
        while (guard++ < 2000) {
            val t = k * stepM
            val x = xOf(t)
            if (x > width) break
            val r = t / barLen
            val bar = abs(r - Math.round(r)) * barLen < 1e-6
            vline(c, x, y0, y1, if (bar) (if (on) 0x40FFFFFF else 0x26FFFFFF) else (if (on) 0x1CFFFFFF else 0x12FFFFFF))
            k++
        }
    }

    /** Faint vertical lines behind the clips: beats in the Music workspace, ruler steps otherwise. */
    private fun drawGuides(c: Canvas, y0: Float, y1: Float) {
        if (barsRuler) {
            drawSnapLines(c, y0, y1, project.grid)
        } else if (project.grid) {
            drawGrid(c, y0, y1)
        } else {
            val step = rulerStep()
            var t = floor(tOf(headerW) / step) * step
            if (t < 0.0) t = 0.0
            var guard = 0
            while (xOf(t) < width && guard++ < 400) {
                vline(c, xOf(t), y0, y1, 0x14FFFFFF)
                t += step
            }
        }
    }

    private fun drawGrid(c: Canvas, y0: Float, y1: Float) {
        if (!project.grid) return
        drawSnapLines(c, y0, y1, true)
    }

    private fun clampScroll() {
        ox = ox.coerceIn(0.0, maxOx())
        oy = oy.coerceIn(0f, maxOy())
    }

    private fun xRect(top: Float): RectF {
        val cx = headerW - dp(if (desk) 20f else 16f)
        val cy = top + dp(if (desk) 19f else 14f)
        return RectF(cx - dp(18f), cy - dp(18f), cx + dp(18f), cy + dp(18f))
    }

    private fun sliderRect(top: Float) =
        if (desk) RectF(dp(46f), top + dp(38f), headerW - dp(80f), top + dp(64f))
        else RectF(dp(10f), top + dp(24f), headerW - dp(10f), top + dp(48f))

    private fun mRect(top: Float) =
        if (desk) RectF(headerW - dp(72f), top + dp(39f), headerW - dp(46f), top + dp(63f))
        else RectF(dp(10f), top + dp(49f), dp(38f), top + dp(77f))

    private fun sRect(top: Float) =
        if (desk) RectF(headerW - dp(38f), top + dp(39f), headerW - dp(12f), top + dp(63f))
        else RectF(dp(46f), top + dp(49f), dp(74f), top + dp(77f))

    /** The pan knob. */
    private fun knobRect(top: Float) =
        if (desk) RectF(dp(12f), top + dp(38f), dp(38f), top + dp(64f))
        else RectF(dp(82f), top + dp(49f), dp(110f), top + dp(77f))

    private fun fxRect(top: Float) =
        if (desk) RectF(dp(12f), top + dp(74f), headerW - dp(12f), top + dp(100f)) else RectF()

    private fun toggleRect() =
        RectF(dp(12f), (rulerH - dp(30f)) / 2f, dp(42f), (rulerH + dp(30f)) / 2f)

    fun addButtonRect() = addRect()

    private fun addRect() =
        RectF(headerW - dp(116f), (rulerH - dp(30f)) / 2f, headerW - dp(12f), (rulerH + dp(30f)) / 2f)

    // ---- public controls ----
    fun refresh() {
        clampScroll()
        invalidate()
    }

    fun zoomTo(np: Float, fx: Float = headerW + laneW() / 2) {
        val ft = tOf(fx)
        pps = np.coerceIn(8f, maxPps())
        ox = ft * pps - (fx - headerW)
        clampScroll()
        invalidate()
    }

    /** Moves the edges of the selection and keeps the track it was made on. */
    fun resizeRange(a: Double, b: Double) {
        selStart = max(0.0, min(a, b))
        selEnd = max(0.0, max(a, b))
        selClip = null
        invalidate()
    }

    fun zoomDefault() = zoomTo(40f)

    fun clearLoop() {
        loopA = 0.0
        loopB = 0.0
        loopEdited = false
        invalidate()
    }

    fun zoomIn() = zoomTo(pps * 1.5f)
    fun zoomOut() = zoomTo(pps / 1.5f)

    fun fit() {
        val m = project.end()
        if (m <= 0.0) return
        pps = ((laneW() - dp(20f)) / m).toFloat().coerceIn(8f, maxPps())
        ox = 0.0
        invalidate()
    }

    /** Zooms so the selected range fills the lanes. Does nothing without a range. */
    fun zoomToSelection() {
        val len = selEnd - selStart
        if (!hasRange || len <= 0.0) return
        pps = ((laneW() - dp(20f)) / len).toFloat().coerceIn(8f, maxPps())
        ox = selStart * pps - dp(10f)
        clampScroll()
        invalidate()
    }

    private var toggleP = 0f
    private var toggleO = 0.0
    private var toggled = false

    /** Switches between fitting the whole project and the zoom you were at before. */
    fun zoomToggle() {
        if (!toggled) {
            if (project.end() <= 0.0) return
            toggleP = pps
            toggleO = ox
            fit()
            toggled = true
        } else {
            pps = toggleP.coerceIn(8f, maxPps())
            ox = toggleO
            clampScroll()
            invalidate()
            toggled = false
        }
    }

    /** Keeps the playhead on screen while playing, scrolling only when it reaches the right edge. */
    fun followHead() {
        val x = xOf(head)
        val wrapped = head < lastFollow - 0.05
        lastFollow = head
        if (wrapped && x < headerW) {
            ox = max(0.0, head * pps - dp(40f))
            clampScroll()
        } else if (x > width - dp(60f)) {
            ox = head * pps - dp(40f)
            clampScroll()
        }
    }

    /** Scrolls so the playhead is visible from either side. */
    fun revealHead() {
        val x = xOf(head)
        if (x < headerW || x > width - dp(20f)) {
            ox = max(0.0, head * pps - dp(40f))
            clampScroll()
        }
        invalidate()
    }

    private fun moveHead(t: Double) {
        head = max(0.0, t)
        onHeadChanged?.invoke(head)
        invalidate()
    }

    // ---- drawing ----
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        clampScroll()
        syncHead()
    }

    private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean, align: Paint.Align) {
        txt.textSize = dp(size)
        txt.color = color
        txt.isFakeBoldText = bold
        txt.textAlign = align
        c.drawText(s, x, y, txt)
    }

    private fun baselineFor(cy: Float, size: Float): Float {
        txt.textSize = dp(size)
        return cy - (txt.descent() + txt.ascent()) / 2f
    }

    private fun hline(c: Canvas, x0: Float, x1: Float, y: Float, color: Int) {
        fill.color = color
        c.drawRect(x0, y, x1, y + 1f, fill)
    }

    private fun vline(c: Canvas, x: Float, y0: Float, y1: Float, color: Int) {
        fill.color = color
        c.drawRect(x, y0, x + 1f, y1, fill)
    }

    // Reused every frame so drawing does not allocate.
    private val tmpRect = RectF()
    private val clipRect = RectF()
    /** The "..." button on the selected clip's header. Empty when none is showing. */
    private val clipMoreRect = RectF()
    private val handlePath = Path()

    private fun lighten(c: Int, f: Float): Int {
        fun ch(v: Int) = (v + (255 - v) * f).toInt().coerceIn(0, 255)
        return (c and 0xFF000000.toInt()) or (ch((c shr 16) and 255) shl 16) or (ch((c shr 8) and 255) shl 8) or ch(c and 255)
    }

    /** A trim handle drawn beside the selected clip: a bar on the clip side and a chevron pointing out. */
    private fun drawTrimHandle(c: Canvas, cx: Float, cy: Float, left: Boolean) {
        val s = if (left) -1f else 1f
        stroke.color = C.LANE_TEXT
        stroke.strokeWidth = dp(1.8f)
        handlePath.reset()
        handlePath.moveTo(cx - s * dp(5f), cy - dp(7f))
        handlePath.lineTo(cx - s * dp(5f), cy + dp(7f))
        handlePath.moveTo(cx + s * dp(1f), cy - dp(5f))
        handlePath.lineTo(cx + s * dp(5f), cy)
        handlePath.lineTo(cx + s * dp(1f), cy + dp(5f))
        c.drawPath(handlePath, stroke)
    }
    /** Vertical zoom and ruler format of the track being drawn. */
    private var wZoom = 1f
    private var wFmt = TrackOpts.RULER_AMP
    /** A sample value as a fraction of the lane's half height, after the ruler format and vertical zoom. */
    private fun sv(v: Float): Float = TrackOpts.shape(wFmt, v) * wZoom
    private fun rr(l: Float, t: Float, r: Float, b: Float): RectF { tmpRect.set(l, t, r, b); return tmpRect }

    override fun onDraw(c: Canvas) {
        specUsed = 0
        clipMoreRect.setEmpty()
        fill.style = Paint.Style.FILL
        c.drawColor(C.CANVAS)
        val w = width.toFloat()
        val hgt = height.toFloat()

        c.save()
        c.clipRect(headerW, rulerH, w, hgt)
        for ((i, t) in project.tracks.withIndex()) {
            val top = rowTop(i)
            if (top + rowH < rulerH || top > hgt) continue
            fill.color = C.LANE
            c.drawRect(headerW, top, w, top + rowH, fill)
            hline(c, headerW, w, top + rowH - 1f, C.LANE_LINE)
            drawGuides(c, top, top + rowH - 1f)
            wZoom = t.vZoom
            wFmt = t.rulerFmt
            for (cl in t.clips) drawClip(c, cl, t, top)
            wZoom = 1f
            wFmt = TrackOpts.RULER_AMP
            if (t.isLabel) drawLabels(c, t, top)
            if (t.rulers) drawVRuler(c, t, top)
        }
        drawLive(c, w, hgt)
        val below = max(rulerH, rowTop(project.tracks.size))
        if (below < hgt) drawGuides(c, below, hgt)
        if (loopOn) {
            val la = xOf(loopA)
            val lb = xOf(loopB)
            fill.color = (LOOP and 0x00FFFFFF) or 0x1F000000
            c.drawRect(la, rulerH, lb, hgt, fill)
            fill.color = (LOOP and 0x00FFFFFF) or 0x99000000.toInt()
            c.drawRect(la - dp(0.5f), rulerH, la + dp(0.5f), hgt, fill)
            c.drawRect(lb - dp(0.5f), rulerH, lb + dp(0.5f), hgt, fill)
        }
        if (hasRange) {
            val rt = rangeTrack
            val xa = xOf(selStart)
            val xb = xOf(selEnd)
            for ((i, t) in project.tracks.withIndex()) {
                if (rt != null && t !== rt) continue
                val top = rowTop(i)
                if (top + rowH < rulerH || top > hgt) continue
                val bottom = top + rowH - 1f
                fill.color = (C.ACC and 0x00FFFFFF) or 0x30000000
                c.drawRect(xa, top, xb, bottom, fill)
                fill.color = C.ACC
                c.drawRect(xa - dp(1f), top, xa + dp(1f), bottom, fill)
                c.drawRect(xb - dp(1f), top, xb + dp(1f), bottom, fill)
                if (freqHi > freqLo && t === rt) drawFreqBand(c, t, i, xa, xb)
                val gy = (top + bottom) / 2f
                c.drawRoundRect(rr(xa - dp(4f), gy - dp(14f), xa + dp(4f), gy + dp(14f)), dp(3f), dp(3f), fill)
                c.drawRoundRect(rr(xb - dp(4f), gy - dp(14f), xb + dp(4f), gy + dp(14f)), dp(3f), dp(3f), fill)
            }
        }
        if (overlay == null) {
            val hx = xOf(head)
            if (hx >= headerW && hx <= w) {
                fill.color = 0xFFFFFFFF.toInt()
                c.drawRect(hx - dp(1f), rulerH, hx + dp(1f), hgt, fill)
            }
        }
        if (dropOn && dropX >= headerW) {
            val r = rowAt(dropY)
            if (r >= 0) {
                val top = rowTop(r)
                fill.color = (C.ACC and 0x00FFFFFF) or 0x33000000
                c.drawRect(headerW, top, w, top + rowH - 1f, fill)
            }
            val dx = xOf(snapT(max(0.0, tOf(dropX))))
            fill.color = C.ACC
            c.drawRect(dx - dp(1f), rulerH, dx + dp(1f), hgt, fill)
        }
        c.restore()

        drawRuler(c)
        drawHeaders(c)
        drawLiveHeader(c)
        drawNewTrackGhost(c)
        drawTip(c)

        if (project.tracks.isEmpty()) drawEmpty(c)
    }

    /** While a dragged clip hovers below the last track: a ghost row showing that letting go makes a new track. */
    private fun drawNewTrackGhost(c: Canvas) {
        val cl = dClip ?: return
        if (drag != Drag.MOVE || !newTrackDrop) return
        val top = rowTop(project.tracks.size)
        val bottom = top + rowH - 1f
        if (bottom < rulerH || top > height) return
        val w = width.toFloat()
        c.save()
        c.clipRect(0f, rulerH, w, height.toFloat())
        fill.color = C.LANE
        c.drawRect(0f, top, w, bottom, fill)
        fill.color = (C.ACC and 0x00FFFFFF) or 0x26000000
        c.drawRect(0f, top, w, bottom, fill)
        val x0 = max(xOf(cl.start), headerW)
        val x1 = xOf(cl.start + cl.dur)
        if (x1 > x0) {
            val color = cl.color.takeIf { it != 0 } ?: project.findClip(cl)?.color ?: C.ACC
            fill.color = (color and 0x00FFFFFF) or 0x99000000.toInt()
            c.drawRoundRect(rr(x0, top + dp(6f), x1, bottom - dp(6f)), dp(6f), dp(6f), fill)
        }
        stroke.color = C.ACC
        stroke.strokeWidth = dp(1.5f)
        c.drawRect(dp(1f), top, w - dp(1f), bottom, stroke)
        text(c, "New track", dp(14f), baselineFor(top + rowH / 2f, 14f), 14f, C.LANE_TEXT, true, Paint.Align.LEFT)
        c.restore()
    }

    private fun drawEmpty(c: Canvas) {
        val laneL = headerW
        val laneR = width.toFloat()
        val cx = (laneL + laneR) / 2f
        txt.textSize = dp(14f)
        txt.color = C.LANE_DIM
        txt.isFakeBoldText = false
        txt.textAlign = Paint.Align.LEFT
        val wd = min(dp(300f), laneR - laneL - dp(32f)).toInt().coerceAtLeast(dp(120f).toInt())
        val msg = "No tracks yet. Record from the microphone or import a file."
        val lay = StaticLayout.Builder.obtain(msg, 0, msg.length, txt, wd)
            .setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        val blockH = lay.height.toFloat()
        val y = max(rulerH + dp(8f), rulerH + (height - rulerH - blockH) / 2f)
        c.save()
        c.translate(cx - wd / 2f, y)
        lay.draw(c)
        c.restore()
    }

    private fun drawClip(c: Canvas, cl: Clip, t: Track, top: Float) {
        val x0 = xOf(cl.start)
        val x1 = xOf(cl.start + cl.dur)
        if (x1 < headerW || x0 > width) return
        val r = clipRect.also { it.set(x0, top + dp(6f), x1, top + rowH - dp(6f)) }
        val base = if (cl.color != 0) cl.color else t.color
        fill.color = if (cl === selClip) lighten(base, 0.6f) else base
        c.drawRoundRect(r, dp(6f), dp(6f), fill)
        when (t.viz) {
            TrackOpts.VIZ_SPEC -> {
                // A name strip in the track colour, then the spectrogram of each channel below it.
                drawSpecBlock(c, cl, r, r.top + dp(16f), r.bottom, x0)
            }
            TrackOpts.VIZ_MULTI -> {
                // Waveform on top, spectrogram underneath.
                val split = r.top + (r.bottom - r.top) * 0.5f
                drawWaveBlock(c, cl, r.top, split, x0, r.left, r.right)
                drawSpecBlock(c, cl, r, split, r.bottom, x0)
                fill.color = 0x66000000
                c.drawRect(r.left, split, r.right, split + 1f, fill)
            }
            TrackOpts.VIZ_HALF -> {
                // Only the upper half of the wave, drawn twice as tall, standing on the bottom edge.
                specClip.reset()
                specClip.addRoundRect(r, dp(6f), dp(6f), Path.Direction.CW)
                c.save()
                c.clipPath(specClip)
                val base = r.bottom - dp(3f)
                val a = (base - r.top - dp(14f)) + dp(4f)
                drawLane(c, cl, cl.peaks, cl.pcm, base - a, base + a, x0, r.left, r.right)
                c.restore()
            }
            else -> drawWaveBlock(c, cl, r.top, r.bottom, x0, r.left, r.right)
        }
        c.save()
        c.clipRect(r)
        text(c, cl.name, max(x0, headerW) + dp(6f), r.top + dp(14f), 11f * C.textScale.coerceIn(0.8f, 1.2f), 0xFF0B0F1A.toInt(), true, Paint.Align.LEFT)
        c.restore()
        if ((cl.gain != 1f || (gainTool && cl === selClip)) && x1 - x0 > dp(60f)) {
            val db = if (cl.gain <= 0.0001f) -60f else 20f * Math.log10(cl.gain.toDouble()).toFloat()
            val label = (if (db > 0.05f) "+" else "") + String.format(java.util.Locale.US, "%.1f", db) + " dB"
            val gy = r.bottom - dp(8f)
            fill.color = 0xCC0B0F1A.toInt()
            val lw = txt.also { it.textSize = dp(10f) }.measureText(label) + dp(10f)
            val lx = max(x0, headerW) + dp(6f)
            c.drawRoundRect(rr(lx, gy - dp(11f), lx + lw, gy + dp(4f)), dp(4f), dp(4f), fill)
            text(c, label, lx + dp(5f), gy, 10f, 0xFFFFFFFF.toInt(), true, Paint.Align.LEFT)
        }
        if (gainTool && cl === selClip && x1 - x0 > dp(40f)) {
            // The handle: drag up or down to change the gain.
            val hx = (max(x0, headerW) + min(x1, width.toFloat())) / 2f
            val hy = r.top + (r.bottom - r.top) * 0.25f
            stroke.color = 0xFF0B0F1A.toInt()
            stroke.strokeWidth = dp(1.5f)
            c.drawLine(max(x0, headerW), hy, min(x1, width.toFloat()), hy, stroke)
            fill.color = 0xFFFFFFFF.toInt()
            c.drawCircle(hx, hy, dp(6f), fill)
            c.drawCircle(hx, hy, dp(6f), stroke)
        }
        if (cl.group != 0 && x1 - x0 > dp(24f)) {
            // Two linked dots mark a clip that belongs to a group.
            fill.color = 0xFF0B0F1A.toInt()
            val gx = min(x1, width.toFloat()) - dp(12f) - (if (cl === selClip) dp(24f) else 0f)
            c.drawCircle(gx - dp(4f), r.top + dp(9f), dp(3f), fill)
            c.drawCircle(gx + dp(2f), r.top + dp(9f), dp(3f), fill)
            c.drawRect(gx - dp(4f), r.top + dp(8f), gx + dp(2f), r.top + dp(10f), fill)
        }
        if (cl === selClip) {
            // Lighter header strip with the "..." menu button.
            specClip.reset()
            specClip.addRoundRect(r, dp(6f), dp(6f), Path.Direction.CW)
            c.save()
            c.clipPath(specClip)
            fill.color = 0x66FFFFFF
            c.drawRect(r.left, r.top, r.right, r.top + dp(18f), fill)
            c.restore()
            val rx = min(x1, width.toFloat()) - dp(14f)
            if (x1 - x0 > dp(70f) && rx > headerW) {
                clipMoreRect.set(rx - dp(16f), r.top, rx + dp(16f), r.top + dp(22f))
                fill.color = 0xFF0B0F1A.toInt()
                for (k in -1..1) c.drawCircle(rx + k * dp(5f), r.top + dp(9f), dp(1.5f), fill)
            }
            stroke.color = 0xCC000000.toInt()
            stroke.strokeWidth = dp(1.5f)
            c.drawRoundRect(r, dp(6f), dp(6f), stroke)
            // Trim handles just outside both edges.
            val cy = (r.top + r.bottom) / 2f
            if (x0 - dp(14f) > headerW + dp(4f) && x0 < width) drawTrimHandle(c, x0 - dp(14f), cy, true)
            if (x1 + dp(14f) < width - dp(4f) && x1 > headerW) drawTrimHandle(c, x1 + dp(14f), cy, false)
        }
    }

    /** The waveform of a clip (one lane, or two for a stereo clip) between top and bottom. */
    private fun drawWaveBlock(c: Canvas, cl: Clip, top: Float, bottom: Float, x0: Float, left: Float, right: Float) {
        val pkR = cl.peaksR
        if (pkR != null) {
            val mid = (top + bottom) / 2f
            drawLane(c, cl, cl.peaks, cl.pcm, top, mid, x0, left, right)
            drawLane(c, cl, pkR, cl.right ?: cl.pcm, mid, bottom, x0, left, right)
            fill.color = 0x330A0E1C
            c.drawRect(left, mid, right, mid + 1f, fill)
        } else {
            drawLane(c, cl, cl.peaks, cl.pcm, top, bottom, x0, left, right)
        }
    }

    /** The spectrogram of a clip, clipped to its rounded outline, between top and bottom. */
    private fun drawSpecBlock(c: Canvas, cl: Clip, r: RectF, top: Float, bottom: Float, x0: Float) {
        specClip.reset()
        specClip.addRoundRect(r, dp(6f), dp(6f), Path.Direction.CW)
        c.save()
        c.clipPath(specClip)
        val right = cl.right
        if (right != null) {
            val mid = (top + bottom) / 2f
            drawSpec(c, cl, cl.pcm, top, mid, x0, r.left, r.right)
            drawSpec(c, cl, right, mid, bottom, x0, r.left, r.right)
            fill.color = 0x66000000
            c.drawRect(r.left, mid, r.right, mid + 1f, fill)
        } else {
            drawSpec(c, cl, cl.pcm, top, bottom, x0, r.left, r.right)
        }
        c.restore()
    }

    private val stripRect = RectF()
    private fun stripWidth() = dp(40f)
    /** The vertical ruler strip of a track, or null when it is not showing. */
    private fun rulerStrip(t: Track, top: Float): RectF? {
        if (!t.rulers || t.isLabel || t.viz == TrackOpts.VIZ_SPEC) return null
        val y0 = top + dp(6f)
        stripRect.set(headerW, y0, headerW + stripWidth(), y0 + rowH - dp(12f))
        return stripRect
    }

    /** Amplitude scale down the left edge of a track's lane, following its ruler format and vertical zoom. */
    private fun drawVRuler(c: Canvas, t: Track, top: Float) {
        val strip = rulerStrip(t, top) ?: return
        val x = strip.left
        val y0 = strip.top
        val h = strip.height()
        val stripW = strip.width()
        fill.color = 0xCC14171F.toInt()
        c.drawRect(x, y0, x + stripW, y0 + h, fill)
        vline(c, x + stripW, y0, y0 + h, C.LANE_LINE)
        val stereo = t.clips.any { it.peaksR != null }
        when (t.viz) {
            TrackOpts.VIZ_HALF -> {
                val zero = y0 + h - dp(3f)
                drawScale(c, t, x + stripW, zero, h - dp(17f), y0, y0 + h, true)
            }
            TrackOpts.VIZ_MULTI -> {
                // The wave sits in the top half of the lane
                val lanes = if (stereo) 2 else 1
                val lh = h / 2f / lanes
                for (k in 0 until lanes) {
                    val lt = y0 + k * lh
                    drawScale(c, t, x + stripW, lt + lh / 2f, lh / 2f - dp(4f), lt, lt + lh, false)
                }
            }
            else -> {
                val lanes = if (stereo) 2 else 1
                val lh = h / lanes
                for (k in 0 until lanes) {
                    val lt = y0 + k * lh
                    drawScale(c, t, x + stripW, lt + lh / 2f, lh / 2f - dp(4f), lt, lt + lh, false)
                    if (k > 0) hline(c, x, x + stripW, lt, C.LANE_LINE)
                }
            }
        }
    }

    /** Ticks and labels for one channel: zero sits at [zero], full scale at [amp] pixels away before vertical zoom. */
    private fun drawScale(c: Canvas, t: Track, right: Float, zero: Float, amp: Float, laneTop: Float, laneBot: Float, upOnly: Boolean) {
        val z = t.vZoom
        val fmt = t.rulerFmt
        val minGap = dp(20f)
        // Each tick is a magnitude (0..1 of the sample range) and its label.
        val mags = ArrayList<Float>()
        val names = ArrayList<String>()
        when (fmt) {
            TrackOpts.RULER_AMP -> {
                val steps = floatArrayOf(0.5f, 0.25f, 0.1f, 0.05f, 0.025f, 0.01f, 0.005f, 0.0025f, 0.001f)
                val step = steps.firstOrNull { it * z * amp >= minGap } ?: steps.last()
                val dec = if (step >= 0.1f) 1 else if (step >= 0.01f) 2 else 3
                val n = Math.ceil(1.0 / step).toInt()
                for (k in 0..n) {
                    val v = k * step
                    if (v > 1.0001f) break
                    if (v * z * amp > amp * z + 1f) break
                    mags.add(v)
                    names.add(String.format(Locale.US, "%." + dec + "f", v))
                }
            }
            TrackOpts.RULER_LIN_DB -> {
                mags.add(0f); names.add("-\u221E")
                val dbs = intArrayOf(-60, -48, -40, -36, -30, -24, -20, -18, -15, -12, -10, -8, -6, -4, -3, -2, -1, 0)
                var lastPix = Float.MAX_VALUE
                for (db in dbs.reversed()) {
                    val v = Math.pow(10.0, db / 20.0).toFloat()
                    val pix = v * z * amp
                    if (pix < minGap * 0.7f) continue
                    if (lastPix - pix < minGap && lastPix != Float.MAX_VALUE) continue
                    lastPix = pix
                    mags.add(v)
                    names.add(db.toString())
                }
            }
            else -> {
                val steps = intArrayOf(1, 2, 3, 5, 6, 10, 12, 15, 20, 30, 60)
                val dbPix = amp * z / TrackOpts.DB_RANGE
                val stepDb = steps.firstOrNull { it * dbPix >= minGap } ?: 60
                var db = 0
                while (db >= -60) {
                    mags.add(TrackOpts.shape(fmt, Math.pow(10.0, db / 20.0).toFloat()))
                    names.add(db.toString())
                    db -= stepDb
                }
                if ((db + stepDb) != -60) {
                    mags.add(0f); names.add("-60")
                }
            }
        }
        val topLim = laneTop + dp(2f)
        val botLim = laneBot - dp(2f)
        val ids = if (upOnly) intArrayOf(1) else intArrayOf(1, -1)
        for (i in mags.indices) {
            val p = mags[i] * z
            for (sgn in ids) {
                if (p == 0f && sgn == -1) continue
                if (p != 0f && p * amp < dp(9f)) continue
                // In the linear (dB) ruler the position is the amplitude itself; the others are already shaped.
                val y = zero - sgn * p * amp
                if (y < topLim || y > botLim) continue
                hline(c, right - dp(5f), right, y, C.LANE_DIM)
                val ty = min(max(y + dp(3f), laneTop + dp(10f)), laneBot - dp(2f))
                text(c, names[i], right - dp(7f), ty, 9f, C.LANE_DIM, false, Paint.Align.RIGHT)
            }
        }
    }

    /** The labels of a label track: a flag for a point, a shaded span for a region, with the text beside it. */
    private fun drawLabels(c: Canvas, t: Track, top: Float) {
        val bottom = top + rowH - 1f
        val y0 = top + dp(12f)
        val y1 = bottom - dp(12f)
        for (lb in t.labels) {
            val xa = xOf(lb.start)
            val xb = xOf(lb.end)
            if (xb < headerW - dp(200f) || xa > width) continue
            fill.color = (t.color and 0x00FFFFFF) or 0x55000000
            if (lb.end - lb.start > 0.0005) c.drawRect(xa, y0, max(xb, xa + 1f), y1, fill)
            fill.color = t.color
            c.drawRect(xa - dp(0.75f), top + dp(5f), xa + dp(0.75f), bottom - dp(5f), fill)
            if (lb.end - lb.start > 0.0005) c.drawRect(xb - dp(0.75f), top + dp(5f), xb + dp(0.75f), bottom - dp(5f), fill)
            text(c, lb.text, xa + dp(5f), baselineFor((y0 + y1) / 2f, 12f), 12f, C.LANE_TEXT, false, Paint.Align.LEFT)
        }
    }

    /** The spectrogram for this audio, or null while it is still being worked out. */
    private fun specFor(pcm: FloatArray): Spec? {
        val want = Spectro.params
        synchronized(specCache) { specCache[pcm]?.let { if (it.key == want.key) return it } }
        if (specBusy.add(pcm)) {
            specExec.execute {
                val s = try { Spectro.compute(pcm, want) } catch (e: Throwable) { Spec(0, 1, ByteArray(0), want.key) }
                post {
                    specBusy.remove(pcm)
                    synchronized(specCache) { specCache[pcm] = s }
                    invalidate()
                }
            }
        }
        return null
    }

    /** One bitmap per lane drawn in this frame, reused from frame to frame. */
    private fun specBitmap(w: Int): android.graphics.Bitmap {
        if (specUsed < specPool.size) {
            val b = specPool[specUsed]
            if (b.width == w) {
                specUsed++
                return b
            }
            specPool[specUsed] = android.graphics.Bitmap.createBitmap(w, Spectro.ROWS, android.graphics.Bitmap.Config.ARGB_8888)
            return specPool[specUsed++]
        }
        val b = android.graphics.Bitmap.createBitmap(w, Spectro.ROWS, android.graphics.Bitmap.Config.ARGB_8888)
        specPool.add(b)
        specUsed++
        return b
    }

    private val specDst = RectF()

    private fun drawSpec(c: Canvas, cl: Clip, pcm: FloatArray, top: Float, bottom: Float, x0: Float, left: Float, right: Float) {
        val vx0 = max(left, headerW).toInt()
        val vx1 = min(right, width.toFloat()).toInt()
        if (vx1 <= vx0) return
        fill.color = Spectro.lut[0]
        c.drawRect(left, top, right, bottom, fill)
        val spec = specFor(pcm)
        if (spec == null) {
            text(c, "Analysing…", max(left, headerW) + dp(6f), (top + bottom) / 2f, 11f, C.LANE_DIM, false, Paint.Align.LEFT)
            return
        }
        if (spec.frames == 0) return
        val step = 2
        val rows = Spectro.ROWS
        val cols = (vx1 - vx0 + step - 1) / step
        val maxCols = (width + step - 1) / step + 2
        if (specPix.size < maxCols * rows) specPix = IntArray(maxCols * rows)
        val fps = SR.toDouble() / spec.hop
        val lut = Spectro.lut
        val data = spec.data
        for (col in 0 until cols) {
            val px = vx0 + col * step
            val f0 = ((cl.off + (px - x0) / pps.toDouble()) * fps).toInt().coerceIn(0, spec.frames - 1)
            val f1 = ((cl.off + (px + step - x0) / pps.toDouble()) * fps).toInt().coerceIn(f0, spec.frames - 1)
            val stride = (f1 - f0) / 8 + 1
            for (ry in 0 until rows) {
                val rr = rows - 1 - ry
                var m = 0
                var f = f0
                while (f <= f1) {
                    val v = data[f * rows + rr].toInt() and 0xFF
                    if (v > m) m = v
                    f += stride
                }
                specPix[ry * cols + col] = lut[m]
            }
        }
        val bmp = specBitmap(maxCols)
        bmp.setPixels(specPix, 0, cols, 0, 0, cols, rows)
        specSrc.set(0, 0, cols, rows)
        specDst.set(vx0.toFloat(), top, (vx0 + cols * step).toFloat(), bottom)
        c.drawBitmap(bmp, specSrc, specDst, specPaint)
    }

    private val specSrc = android.graphics.Rect()

    /** Picks how to draw a channel: stored peaks when zoomed out, raw samples as you zoom in, then individual samples. */
    private fun drawLane(c: Canvas, cl: Clip, pk: FloatArray, pcm: FloatArray, top: Float, bottom: Float, x0: Float, left: Float, right: Float) {
        val spp = SR / pps
        val g = cl.gain
        val zoomed = wZoom != 1f
        if (g != 1f || zoomed) {
            c.save()
            c.clipRect(left, top, right, bottom)
        }
        if (g != 1f) {
            val mid = (top + bottom) / 2f
            c.translate(0f, mid)
            c.scale(1f, g)
            c.translate(0f, -mid)
        }
        when {
            spp >= PEAK_BLOCK -> drawWave(c, cl, pk, pcm, top, bottom, x0, left, right)
            spp >= 1f -> drawWaveRaw(c, cl, pcm, top, bottom, x0, left, right)
            else -> drawSamples(c, cl, pcm, top, bottom, left, right)
        }
        if (g != 1f || zoomed) c.restore()
    }

    /** Min and max straight from the samples in each pixel column, for zoom levels where blocks are too coarse. */
    private fun drawWaveRaw(c: Canvas, cl: Clip, pcm: FloatArray, top: Float, bottom: Float, x0: Float, left: Float, right: Float) {
        if (pcm.isEmpty()) return
        val vx0 = max(left, headerW).toInt()
        val vx1 = min(right, width.toFloat()).toInt()
        val cols = vx1 - vx0
        if (cols <= 0) return
        if (lines.size < cols * 4) lines = FloatArray(cols * 4)
        val mid = (top + bottom) / 2f
        val amp = (bottom - top) / 2f - dp(4f)
        val spp = SR / pps
        var n = 0
        var cn = 0
        for (xi in vx0 until vx1) {
            val s0 = cl.off * SR + (xi - x0).toDouble() / pps * SR
            val i0 = s0.toInt().coerceIn(0, pcm.size - 1)
            val i1 = (s0 + spp).toInt().coerceIn(i0, pcm.size - 1)
            var mn = 0f
            var mx = 0f
            for (i in i0..i1) {
                if (pcm[i] < mn) mn = pcm[i]
                if (pcm[i] > mx) mx = pcm[i]
            }
            val y1 = mid - sv(mx) * amp
            val y2 = max(mid - sv(mn) * amp, y1 + 1f)
            lines[n++] = xi + 0.5f
            lines[n++] = y1
            lines[n++] = xi + 0.5f
            lines[n++] = y2
            if (showClipping && (mx >= 0.999f || mn <= -0.999f)) {
                if (clipLines.size < cols * 4) clipLines = FloatArray(cols * 4)
                if (cn + 4 <= clipLines.size) {
                    clipLines[cn++] = xi + 0.5f; clipLines[cn++] = top; clipLines[cn++] = xi + 0.5f; clipLines[cn++] = bottom
                }
            }
        }
        c.drawLines(lines, 0, n, wave)
        if (cn > 0) c.drawLines(clipLines, 0, cn, clipPaint)
    }

    /** True when samples are far enough apart to show as stems with a dot on top that can be dragged. */
    private fun stemsOn() = pps / SR >= dp(6f)

    /** Below one sample per pixel: a zero line, then the samples joined up, or stems and dots when they are well apart. */
    private fun drawSamples(c: Canvas, cl: Clip, pcm: FloatArray, top: Float, bottom: Float, left: Float, right: Float) {
        val vx0 = max(left, headerW)
        val vx1 = min(right, width.toFloat())
        if (vx1 <= vx0 || pcm.isEmpty()) return
        val mid = (top + bottom) / 2f
        val amp = (bottom - top) / 2f - dp(4f)
        // Time of the sample under a screen x, measured on the clip's own clock.
        val first = ((tOf(vx0) - cl.start + cl.off) * SR).toLong()
        val last = ((tOf(vx1) - cl.start + cl.off) * SR).toLong() + 1
        val lo = max(max(first - 1, (cl.off * SR).toLong()), 0L).toInt()
        val hi = min(last + 1, min(((cl.off + cl.dur) * SR).toLong(), pcm.size.toLong() - 1)).toInt()
        if (hi < lo) return
        val count = hi - lo + 1
        c.drawLine(vx0, mid, vx1, mid, wave)
        val stems = stemsOn()
        if (lines.size < count * 4) lines = FloatArray(count * 4)
        var n = 0
        var px = 0f
        var py = 0f
        for (i in lo..hi) {
            val x = xOf(cl.start + i.toDouble() / SR - cl.off)
            val y = mid - sv(pcm[i]) * amp
            if (stems) {
                lines[n++] = x
                lines[n++] = mid
                lines[n++] = x
                lines[n++] = y
            } else if (i > lo) {
                lines[n++] = px
                lines[n++] = py
                lines[n++] = x
                lines[n++] = y
            }
            px = x
            py = y
        }
        wave.strokeWidth = max(1f, dp(1f))
        c.drawLines(lines, 0, n, wave)
        wave.strokeWidth = 1f
        if (stems) {
            fill.color = 0xFF0A0E1C.toInt()
            for (i in lo..hi) {
                c.drawCircle(xOf(cl.start + i.toDouble() / SR - cl.off), mid - sv(pcm[i]) * amp, dp(2.5f), fill)
            }
        }
    }

    private fun drawWave(c: Canvas, cl: Clip, pk: FloatArray, pcm: FloatArray, top: Float, bottom: Float, x0: Float, left: Float, right: Float) {
        if (pk.isEmpty()) return
        val vx0 = max(left, headerW).toInt()
        val vx1 = min(right, width.toFloat()).toInt()
        val cols = vx1 - vx0
        if (cols <= 0) return
        if (lines.size < cols * 4) lines = FloatArray(cols * 4)
        val mid = (top + bottom) / 2f
        val amp = (bottom - top) / 2f - dp(4f)
        val spp = SR / pps
        val maxBlock = pk.size / 2 - 1
        var n = 0
        var rn = 0
        var cn = 0
        val rmsB = if (showRms) rmsBlocks(pcm) else null
        if (rmsLines.size < cols * 4) rmsLines = FloatArray(cols * 4)
        if (clipLines.size < cols * 4) clipLines = FloatArray(cols * 4)
        for (xi in vx0 until vx1) {
            val s0 = cl.off * SR + (xi - x0).toDouble() / pps * SR
            val b0 = (s0 / PEAK_BLOCK).toInt().coerceIn(0, maxBlock)
            val b1 = ((s0 + spp) / PEAK_BLOCK).toInt().coerceIn(b0, maxBlock)
            var mn = 0f
            var mx = 0f
            for (b in b0..b1) {
                if (pk[b * 2] < mn) mn = pk[b * 2]
                if (pk[b * 2 + 1] > mx) mx = pk[b * 2 + 1]
            }
            val y1 = mid - sv(mx) * amp
            val y2 = max(mid - sv(mn) * amp, y1 + 1f)
            lines[n++] = xi + 0.5f
            lines[n++] = y1
            lines[n++] = xi + 0.5f
            lines[n++] = y2
            if (showRms && rmsB != null) {
                var rm = 0f
                for (b in b0..min(b1, rmsB.size - 1)) if (rmsB[b] > rm) rm = rmsB[b]
                val r1 = mid - sv(min(rm, mx)) * amp
                val r2 = mid - sv(max(-rm, mn)) * amp
                if (rn + 4 <= rmsLines.size) {
                    rmsLines[rn++] = xi + 0.5f; rmsLines[rn++] = r1; rmsLines[rn++] = xi + 0.5f; rmsLines[rn++] = max(r2, r1 + 1f)
                }
            }
            if (showClipping && (mx >= 0.999f || mn <= -0.999f) && cn + 4 <= clipLines.size) {
                clipLines[cn++] = xi + 0.5f; clipLines[cn++] = top; clipLines[cn++] = xi + 0.5f; clipLines[cn++] = bottom
            }
        }
        c.drawLines(lines, 0, n, wave)
        if (rn > 0) c.drawLines(rmsLines, 0, rn, rmsPaint)
        if (cn > 0) c.drawLines(clipLines, 0, cn, clipPaint)
    }

    private val rmsPaint = Paint().apply { color = 0x990A0E1C.toInt(); strokeWidth = 1f }
    private val clipPaint = Paint().apply { color = 0xFFFF3B30.toInt(); strokeWidth = 1f }
    private var rmsLines = FloatArray(0)
    private var clipLines = FloatArray(0)
    private val rmsCache = java.util.WeakHashMap<FloatArray, FloatArray>()

    /** RMS of each block of PEAK_BLOCK samples, worked out once per audio buffer. */
    private fun rmsBlocks(pcm: FloatArray): FloatArray {
        rmsCache[pcm]?.let { return it }
        val blocks = (pcm.size + PEAK_BLOCK - 1) / PEAK_BLOCK
        val r = FloatArray(blocks)
        for (b in 0 until blocks) {
            var sum = 0.0
            val s0 = b * PEAK_BLOCK
            val e = min(s0 + PEAK_BLOCK, pcm.size)
            for (i in s0 until e) sum += pcm[i] * pcm[i]
            r[b] = Math.sqrt(sum / max(1, e - s0)).toFloat()
        }
        rmsCache[pcm] = r
        return r
    }

    private fun label(t: Double, step: Double): String {
        val m = (t / 60).toInt()
        val s = t - m * 60
        return when {
            step >= 1.0 -> String.format(Locale.US, "%d:%02d", m, Math.round(s).toInt())
            step >= 0.01 -> String.format(Locale.US, "%d:%05.2f", m, s)
            else -> {
                // Sample-level zoom needs more decimals so neighbouring ticks stay distinct.
                val d = if (step >= 0.001) 3 else if (step >= 0.0001) 4 else 5
                String.format(Locale.US, "%d:%0" + (d + 3) + "." + d + "f", m, s)
            }
        }
    }

    private val rulerSteps = doubleArrayOf(0.00002, 0.00005, 0.0001, 0.0002, 0.0005, 0.001, 0.002, 0.005, 0.01, 0.02, 0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 5.0, 10.0, 15.0, 30.0, 60.0, 120.0, 300.0)

    /** Seconds between labelled ruler ticks at the current zoom. */
    private fun rulerStep(): Double = rulerSteps.firstOrNull { it * pps >= (if (it < 0.01) 110.0 else 70.0) } ?: 600.0

    /** The Music ruler: bar numbers with a tick on every beat. */
    private fun drawBarTicks(c: Canvas, w: Float) {
        val beat = project.beat()
        val per = max(1, project.beatsPerBar).toLong()
        val bar = beat * per
        val counts = intArrayOf(1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024)
        val n = (counts.firstOrNull { it * bar * pps >= dp(70f) } ?: 2048).toLong()
        val tick = (C.DIM and 0x00FFFFFF) or 0x99000000.toInt()
        if (beat * pps >= dp(6f)) {
            var k = max(0L, floor(tOf(headerW) / beat).toLong())
            var guard = 0
            while (guard++ < 4000) {
                val x = xOf(k * beat)
                if (x > w) break
                vline(c, x, if (k % per == 0L) rulerH - dp(12f) else rulerH - dp(6f), rulerH, tick)
                k++
            }
        }
        var b = max(0L, floor(tOf(headerW) / bar).toLong())
        b -= b % n
        var guard = 0
        while (guard++ < 400) {
            val x = xOf(b * bar)
            if (x > w) break
            vline(c, x, 0f, rulerH, C.LINE)
            text(c, (b + 1).toString(), x + dp(4f), dp(18f), 11f, C.DIM, false, Paint.Align.LEFT)
            b += n
        }
    }

    private fun drawRuler(c: Canvas) {
        val w = width.toFloat()
        fill.color = C.PANEL
        c.drawRect(0f, 0f, w, rulerH, fill)
        val step = rulerStep()
        c.save()
        c.clipRect(headerW, 0f, w, rulerH)
        if (loopOn) {
            fill.color = LOOP
            c.drawRect(xOf(loopA), 0f, xOf(loopB), rulerH - 1f, fill)
        }
        if (barsRuler) drawBarTicks(c, w)
        var t = floor(tOf(headerW) / step) * step
        if (t < 0.0) t = 0.0
        var guard = 0
        while (!barsRuler && xOf(t) < w && guard++ < 400) {
            val x = xOf(t)
            val inLoop = loopOn && t >= loopA - 0.0005 && t <= loopB
            vline(c, x, 0f, rulerH, if (inLoop) 0x55FFFFFF else C.LINE)
            text(c, rulerFmt?.invoke(t, step) ?: label(t, step), x + dp(4f), dp(18f), 11f * C.textScale.coerceIn(0.8f, 1.4f), if (inLoop) 0xFFFFFFFF.toInt() else C.DIM, false, Paint.Align.LEFT)
            t += step
        }
        if (loopOn) {
            // White edge handles, low on the ruler so the playhead triangle above stays easy to grab.
            fill.color = 0xFFFFFFFF.toInt()
            for (lt in doubleArrayOf(loopA, loopB)) {
                val lx = xOf(lt)
                c.drawRect(lx - dp(1f), 0f, lx + dp(1f), rulerH - 1f, fill)
                c.drawRoundRect(rr(lx - dp(5f), rulerH - dp(15f), lx + dp(5f), rulerH - dp(2f)), dp(3f), dp(3f), fill)
            }
        }
        if (hasRange) {
            fill.color = (C.ACC and 0x00FFFFFF) or 0x99000000.toInt()
            c.drawRect(xOf(selStart), rulerH - dp(8f), xOf(selEnd), rulerH - 1f, fill)
        }
        val hx = xOf(head)
        if (overlay == null && hx >= headerW - dp(8f) && hx <= w + dp(8f)) {
            tri.reset()
            tri.moveTo(hx - dp(7f), 0f)
            tri.lineTo(hx + dp(7f), 0f)
            tri.lineTo(hx, dp(12f))
            tri.close()
            fill.color = 0xFFFFFFFF.toInt()
            c.drawPath(tri, fill)
        }
        c.restore()
        hline(c, 0f, w, rulerH - 1f, C.LINE)
    }

    // Tap animations for icons drawn on the canvas. A key starts a 420 ms animation, drawn by icon() and drawMoreButton().
    private val bumps = HashMap<String, Long>()

    private fun bump(key: String) {
        bumps[key] = android.os.SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
    }

    /** Progress 0 to 1 of the animation for a key, or 1 when none is running. */
    private fun bumpT(key: String?): Float {
        if (key == null) return 1f
        val t0 = bumps[key] ?: return 1f
        val t = (android.os.SystemClock.uptimeMillis() - t0) / 420f
        if (t >= 1f) {
            bumps.remove(key)
            return 1f
        }
        postInvalidateOnAnimation()
        return t
    }

    private fun icon(c: Canvas, d: Drawable, cx: Float, cy: Float, size: Float, color: Int, key: String? = null) {
        val h = dp(size) / 2f
        d.setBounds((cx - h).toInt(), (cy - h).toInt(), (cx + h).toInt(), (cy + h).toInt())
        d.setTint(color)
        val t = bumpT(key)
        if (t >= 1f) {
            d.draw(c)
            return
        }
        val pi = Math.PI.toFloat()
        c.save()
        when (key!!.substringBefore(':')) {
            "add" -> c.rotate(90f * t, cx, cy)
            "fx" -> c.rotate(kotlin.math.sin(t * 4f * pi) * (1f - t) * 20f, cx, cy)
            "x" -> c.translate(kotlin.math.sin(t * 6f * pi) * (1f - t) * dp(3f), 0f)
            else -> {
                val k = 1f + 0.25f * kotlin.math.sin(t * pi)
                c.scale(k, k, cx, cy)
            }
        }
        d.draw(c)
        c.restore()
    }

    private fun outlineBox(c: Canvas, r: RectF) {
        fill.color = C.BG
        c.drawRoundRect(r, dp(6f), dp(6f), fill)
        stroke.color = C.LINE
        stroke.strokeWidth = dp(1f)
        c.drawRoundRect(r, dp(6f), dp(6f), stroke)
    }

    // ---- value tooltips (volume fader and pan knob) ----
    private var tipTrack: Track? = null
    private var tipPan = false
    private var tipText = ""
    private var tipAnim = 0f      // 0 hidden .. 1 shown, drives fade, scale and thumb growth
    private var tipAnimator: ValueAnimator? = null
    private var panX0 = 0f
    private var panY0 = 0f
    private var panStart = 0f
    private var panMoved = false
    private val tipPath = Path()
    private val tipRect = RectF()

    private fun animateTip(to: Float) {
        tipAnimator?.cancel()
        val a = ValueAnimator.ofFloat(tipAnim, to)
        a.duration = if (to > 0f) 180L else 160L
        a.interpolator = if (to > 0f) OvershootInterpolator(2.2f) else android.view.animation.DecelerateInterpolator()
        a.addUpdateListener {
            tipAnim = it.animatedValue as Float
            if (to == 0f && tipAnim <= 0.01f) { tipAnim = 0f; tipTrack = null }
            invalidate()
        }
        tipAnimator = a
        a.start()
    }

    private fun showTip(t: Track, pan: Boolean) {
        tipTrack = t
        tipPan = pan
        updateTipText()
        animateTip(1f)
    }

    private fun hideTip() {
        if (tipTrack != null) animateTip(0f)
    }

    private fun volDbText(v: Float): String =
        if (v <= 0.0005f) "-\u221EdB" else String.format(Locale.US, "%.1fdB", 20f * Math.log10(v.toDouble()).toFloat())

    private fun updateTipText() {
        val t = tipTrack ?: return
        tipText = if (tipPan) "Pan: " + panLabel(t.pan) else volDbText(t.vol)
    }

    override fun onDetachedFromWindow() {
        tipAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    /** Rounded tooltip with a small pointer, centred on cx and sitting above anchorY. Scales and fades with tipAnim. */
    private fun drawTip(c: Canvas) {
        val t = tipTrack ?: return
        val i = project.tracks.indexOf(t)
        if (i < 0 || tipAnim <= 0f) return
        val top = rowTop(i)
        val cx: Float
        val anchorY: Float
        if (tipPan) {
            val kr = knobRect(top)
            cx = kr.centerX() + dp(24f)
            anchorY = kr.top - dp(4f)
        } else {
            val sr = sliderRect(top)
            cx = sr.left + sr.width() * (t.vol / 1.5f)
            anchorY = sr.centerY() - dp(14f)
        }
        txt.textSize = dp(13f)
        txt.isFakeBoldText = false
        val tw = txt.measureText(tipText)
        val bw = tw + dp(24f)
        val bh = dp(28f)
        val half = bw / 2f
        val x = cx.coerceIn(half + dp(4f), headerW - half - dp(4f))
        val a = tipAnim.coerceIn(0f, 1f)
        val sc = 0.6f + 0.4f * tipAnim
        c.save()
        c.clipRect(0f, 0f, headerW, height.toFloat())
        c.translate(x, anchorY)
        c.scale(sc, sc, 0f, 0f)
        c.translate(0f, -dp(6f) * (1f - a))
        tipRect.set(-half, -bh - dp(6f), half, -dp(6f))
        fill.color = (0xFF000000.toInt()) or (C.BG and 0xFFFFFF)
        fill.alpha = (a * 255).toInt()
        c.drawRoundRect(tipRect, dp(6f), dp(6f), fill)
        stroke.color = C.ACC
        stroke.alpha = (a * 255).toInt()
        stroke.strokeWidth = dp(1f)
        c.drawRoundRect(tipRect, dp(6f), dp(6f), stroke)
        tipPath.reset()
        tipPath.moveTo(-dp(5f), -dp(6f))
        tipPath.lineTo(dp(5f), -dp(6f))
        tipPath.lineTo(0f, 0f)
        tipPath.close()
        fill.style = Paint.Style.FILL
        c.drawPath(tipPath, fill)
        txt.color = C.TEXT
        txt.alpha = (a * 255).toInt()
        txt.textAlign = Paint.Align.CENTER
        c.drawText(tipText, 0f, tipRect.centerY() - (txt.descent() + txt.ascent()) / 2f, txt)
        txt.alpha = 255
        stroke.alpha = 255
        fill.alpha = 255
        c.restore()
    }

    private fun drawKnob(c: Canvas, r: RectF, pan: Float, glow: Float = 0f) {
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) / 2f - dp(1f)
        if (glow > 0f) {
            fill.color = (C.ACC and 0xFFFFFF) or ((glow * 70).toInt() shl 24)
            c.drawCircle(cx, cy, rad + dp(4f) * glow, fill)
        }
        fill.color = C.BG
        c.drawCircle(cx, cy, rad, fill)
        stroke.color = if (pan != 0f) C.ACC else C.DIM
        stroke.strokeWidth = dp(2f)
        c.drawCircle(cx, cy, rad, stroke)
        c.save()
        c.rotate(pan * 135f, cx, cy)
        fill.color = C.ACC
        c.drawRect(cx - dp(1f), cy - rad + dp(2f), cx + dp(1f), cy - rad + dp(10f), fill)
        c.restore()
    }

    private fun drawHeaders(c: Canvas) {
        val hgt = height.toFloat()
        fill.color = C.PANEL
        c.drawRect(0f, 0f, headerW, rulerH, fill)
        if (desk) {
            val tr = toggleRect()
            if (browserOpen) {
                fill.color = C.ACC
                c.drawRoundRect(tr, dp(6f), dp(6f), fill)
            } else {
                outlineBox(c, tr)
            }
            icon(c, icSide, tr.centerX(), tr.centerY(), 16f, if (browserOpen) 0xFFFFFFFF.toInt() else C.TEXT, "side")
            text(c, "Tracks", dp(52f), baselineFor(rulerH / 2f, 14f), 14f, C.TEXT, true, Paint.Align.LEFT)
            val ar = addRect()
            outlineBox(c, ar)
            icon(c, icPlus, ar.left + dp(20f), ar.centerY(), 16f, C.TEXT, "add")
            text(c, "Add new", ar.left + dp(34f), baselineFor(ar.centerY(), 14f), 14f, C.TEXT, false, Paint.Align.LEFT)
        }
        c.save()
        c.clipRect(0f, rulerH, headerW, hgt)
        for ((i, t) in project.tracks.withIndex()) {
            val top = rowTop(i)
            if (top + rowH < rulerH || top > hgt) continue
            fill.color = C.PANEL
            c.drawRect(0f, top, headerW, top + rowH, fill)
            if (t === selTrack) {
                fill.color = C.ACC
                c.drawRect(0f, top, dp(3f), top + rowH, fill)
            }
            hline(c, 0f, headerW, top + rowH - 1f, C.LINE)

            // name and remove icon
            val pad = dp(if (desk) 12f else 8f)
            val xr = xRect(top)
            txt.textSize = dp(13f)
            txt.isFakeBoldText = true
            val name = TextUtils.ellipsize(t.name, txt, xr.left + dp(4f) - pad, TextUtils.TruncateAt.END).toString()
            text(c, name, pad, baselineFor(top + dp(if (desk) 19f else 14f), 13f), 13f, C.TEXT, true, Paint.Align.LEFT)
            if (desk) drawMoreButton(c, xr, t === menuTrack, "more:" + t.id) else icon(c, icX, xr.centerX(), xr.centerY(), 16f, C.DIM, "x:" + t.id)

            // A label track has no volume, pan, mute or effects.
            if (t.isLabel) continue
            // volume slider
            val sr = sliderRect(top)
            val cy = sr.centerY()
            stroke.strokeCap = Paint.Cap.ROUND
            stroke.color = C.LINE
            stroke.strokeWidth = dp(4f)
            c.drawLine(sr.left, cy, sr.right, cy, stroke)
            val tx = sr.left + sr.width() * (t.vol / 1.5f)
            stroke.color = C.ACC
            c.drawLine(sr.left, cy, tx, cy, stroke)
            val vg = if (tipTrack === t && !tipPan) tipAnim else 0f
            fill.color = C.ACC
            if (vg > 0f) {
                fill.alpha = (vg * 60).toInt()
                c.drawCircle(tx, cy, dp(if (desk) 8f else 7f) + dp(5f) * vg, fill)
                fill.alpha = 255
            }
            c.drawCircle(tx, cy, dp(if (desk) 8f else 7f) * (1f + 0.25f * vg), fill)

            // pan knob, mute and solo
            drawKnob(c, knobRect(top), t.pan, if (tipTrack === t && tipPan) tipAnim.coerceIn(0f, 1f) else 0f)
            drawToggle(c, mRect(top), "M", t.mute, C.MUTE, C.TEXT)
            drawToggle(c, sRect(top), "S", t.solo, C.SOLO, 0xFF111111.toInt())

            if (desk) {
                val fr = fxRect(top)
                outlineBox(c, fr)
                icon(c, icFx, fr.centerX(), fr.centerY(), 16f, if (t.fxOn && t.fx.any { it.enabled }) FX_PURPLE else C.TEXT, "fx:" + t.id)
            }
        }
        c.restore()
        vline(c, headerW - 1f, 0f, hgt, C.LINE)
    }

    /** The "..." button at the top right of a tablet track header. It is filled while its menu is open. */
    private fun drawMoreButton(c: Canvas, hit: RectF, open: Boolean, key: String) {
        val b = moreRect(hit)
        if (open) {
            fill.color = C.ACC
            c.drawRoundRect(b, dp(6f), dp(6f), fill)
        }
        fill.color = if (open) 0xFFFFFFFF.toInt() else C.DIM
        // On a tap the three dots hop one after another.
        val t = bumpT(key)
        for (k in -1..1) {
            val ph = (t - (k + 1) * 0.15f) / 0.55f
            val hop = if (ph in 0f..1f) kotlin.math.sin(ph * Math.PI.toFloat()) * dp(4f) else 0f
            c.drawCircle(b.centerX() + k * dp(6f), b.centerY() - hop, dp(1.6f), fill)
        }
    }

    private fun moreRect(hit: RectF) = RectF(
        hit.centerX() - dp(15f), hit.centerY() - dp(15f), hit.centerX() + dp(15f), hit.centerY() + dp(15f)
    )

    /** Removes a track and fixes the selection. The caller does the undo checkpoint. */
    fun deleteTrack(t: Track) {
        project.tracks.remove(t)
        if (selTrack === t) selTrack = project.tracks.firstOrNull()
        if (project.findClip(selClip) == null) selClip = null
        clampScroll()
        invalidate()
    }

    private fun drawToggle(c: Canvas, r: RectF, s: String, on: Boolean, onColor: Int, onText: Int, size: Float = 13f) {
        if (on) {
            fill.color = onColor
            c.drawRoundRect(r, dp(6f), dp(6f), fill)
        } else {
            stroke.color = C.LINE
            stroke.strokeWidth = dp(1f)
            c.drawRoundRect(r, dp(6f), dp(6f), stroke)
        }
        text(c, s, r.centerX(), baselineFor(r.centerY(), size), size, if (on) onText else C.TEXT, true, Paint.Align.CENTER)
    }

    // ---- touch ----
    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            ox = scroller.currX.toDouble()
            oy = scroller.currY.toFloat()
            clampScroll()
            postInvalidateOnAnimation()
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        sd.onTouchEvent(e)
        if (sd.isInProgress) {
            if (drag != Drag.NONE) finishDrag()
            return true
        }
        if (holdDone) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) holdDone = false
            return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                startDrag(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> if (drag != Drag.NONE) {
                if (abs(e.x - holdX) > slop || abs(e.y - holdY) > slop) removeCallbacks(holdMenu)
                lastY = e.y
                doDrag(e.x)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (drag != Drag.NONE) {
                finishDrag(e.actionMasked == MotionEvent.ACTION_CANCEL)
                return true
            }
        }
        if (drag != Drag.NONE) return true
        return gd.onTouchEvent(e)
    }

    private fun finishDrag(cancelled: Boolean = false) {
        removeCallbacks(holdMenu)
        val cl = dClip
        if (drag == Drag.MOVE) {
            removeCallbacks(moveScroll)
            // Let go below the last track: the clip gets a track of its own. Undo takes both back in one step.
            if (newTrackDrop && !cancelled && cl != null) {
                val from = project.findClip(cl)
                if (from != null) {
                    val n = project.addTrack()
                    from.clips.remove(cl)
                    n.clips.add(cl)
                    selTrack = n
                }
            }
        }
        newTrackDrop = false
        // The clip left its track and nothing is left there: the empty track goes. Undo brings it back.
        val src = dFrom
        if (drag == Drag.MOVE && !cancelled && cl != null && src != null && src.clips.isEmpty() &&
            project.findClip(cl) !== src && src in project.tracks) {
            deleteTrack(src)
        }
        val snap = pending
        if (snap != null && cl != null && (cl.start != dS || cl.off != dO || cl.dur != dD || project.findClip(cl) !== dFrom || (drag == Drag.GAIN && cl.gain != dGain0))) project.pushUndo(snap)
        if (drag == Drag.GAIN) project.touch()
        if (drag == Drag.VOL) {
            project.touch()
            hideTip()
        }
        if (drag == Drag.PAN) {
            val t = dTrack
            val snap2 = pending
            if (panMoved) {
                if (snap2 != null) project.pushUndo(snap2)
                project.touch()
                hideTip()
            } else if (t != null && !cancelled) {
                onPanRequest?.invoke(t)
            }
        }
        val openEmpty = emptyHold && !cancelled && drag == Drag.RANGE &&
            abs(lastX - emptyX) < slop * 2 && abs(lastY - emptyY) < slop * 2
        emptyHold = false
        val wasHead = drag == Drag.HEAD
        val wasRange = rangeDragging()
        val wasLoop = loopDragging()
        if (drag == Drag.SAMPLE) {
            project.touch()
            sClip = null
        }
        pending = null
        drag = Drag.NONE
        dClip = null
        dTrack = null
        dFrom = null
        clampScroll()
        invalidate()
        if (wasHead) {
            scrubbing = false
            moveHead(head)
        }
        if (wasRange) {
            removeCallbacks(rangeScroll)
            if (selEnd - selStart < 0.02) clearRange()
        }
        if (rulerSelect) {
            rulerSelect = false
            if (!hasRange) {
                // It was only a tap on the ruler: bring back the old selection and move the playhead there.
                selStart = prevSelStart
                selEnd = prevSelEnd
                rangeTrack = prevRangeTrack
                selClip = prevSelClip
                moveHead(rangeAnchor)
            } else if (loopOn) {
                // With the loop region on, it follows the range that was just selected.
                setLoop(selStart, selEnd)
                loopEdited = true
                onLoopEdited?.invoke()
            }
            prevRangeTrack = null
            prevSelClip = null
            invalidate()
        }
        if (wasLoop) {
            loopEdited = true
            onLoopEdited?.invoke()
        }
        onChange?.invoke()
        if (openEmpty) {
            val et = emptyTrack
            if (et != null) selTrack = et
            moveHead(emptyTime)
            invalidate()
            onEmptyMenu?.invoke(et, emptyTime, emptyX, emptyY)
        }
    }

    private fun startDrag(x: Float, y: Float) {
        drag = Drag.NONE
        if (loopOn && !panOnly && y < rulerH && y > rulerH * 0.4f && x >= headerW) {
            val da = abs(x - xOf(loopA))
            val db = abs(x - xOf(loopB))
            if (min(da, db) <= dp(22f)) {
                val a = da <= db
                drag = if (a) Drag.LOOPA else Drag.LOOPB
                dx0 = x - xOf(if (a) loopA else loopB)
                parent?.requestDisallowInterceptTouchEvent(true)
                return
            }
        }
        if (y < rulerH && x >= headerW && !panOnly && abs(x - xOf(head)) <= dp(28f)) {
            drag = Drag.HEAD
            dx0 = x - xOf(head)
            scrubbing = true
            parent?.requestDisallowInterceptTouchEvent(true)
            return
        }
        if (y < rulerH && x >= headerW && !panOnly && project.tracks.isNotEmpty()) {
            // Dragging along the ruler selects a time range on every track. A plain tap still just moves the playhead.
            prevSelStart = selStart
            prevSelEnd = selEnd
            prevRangeTrack = rangeTrack
            prevSelClip = selClip
            val t0 = snapT(max(0.0, tOf(x)))
            setRange(t0, t0, null)
            rangeAnchor = t0
            freqY0 = y
            dx0 = 0f
            lastX = x
            rulerSelect = true
            drag = Drag.RANGE
            parent?.requestDisallowInterceptTouchEvent(true)
            post(rangeScroll)
            return
        }
        if (hasRange && !panOnly && x >= headerW && y >= rulerH) {
            val rrow = rowAt(y)
            val rt = rangeTrack
            if (rrow >= 0 && (rt == null || project.tracks[rrow] === rt)) {
                val ds = abs(x - xOf(selStart))
                val de = abs(x - xOf(selEnd))
                if (min(ds, de) <= dp(20f)) {
                    val atStart = ds <= de
                    drag = if (atStart) Drag.RSTART else Drag.REND
                    rangeAnchor = if (atStart) selEnd else selStart
                    dx0 = x - xOf(if (atStart) selStart else selEnd)
                    lastX = x
                    parent?.requestDisallowInterceptTouchEvent(true)
                    post(rangeScroll)
                    return
                }
            }
        }
        val row = rowAt(y)
        if (row < 0) return
        val t = project.tracks[row]
        val top = rowTop(row)
        if (x < headerW) {
            // A label track header has no volume or pan, so those spots must not react.
            if (t.isLabel) return
            val hit = RectF(sliderRect(top))
            hit.inset(-dp(8f), 0f)
            if (hit.contains(x, y)) {
                drag = Drag.VOL
                dTrack = t
                setVol(t, x)
                showTip(t, false)
                parent?.requestDisallowInterceptTouchEvent(true)
                return
            }
            val kh = RectF(knobRect(top))
            kh.inset(-dp(6f), -dp(6f))
            if (kh.contains(x, y)) {
                drag = Drag.PAN
                dTrack = t
                panX0 = x
                panY0 = y
                panStart = t.pan
                panMoved = false
                pending = project.snapshot("Track pan")
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            return
        }
        if (rulerStrip(t, top)?.contains(x, y) == true) return
        if (panOnly) return
        if (gainTool && x >= headerW) {
            val tm = tOf(x)
            val gc = t.clips.lastOrNull { tm >= it.start && tm <= it.start + it.dur }
            if (gc != null) {
                selClip = gc
                selTrack = t
                drag = Drag.GAIN
                dClip = gc
                dFrom = t
                dGain0 = gc.gain
                dY0 = y
                dS = gc.start
                dO = gc.off
                dD = gc.dur
                dx0 = x
                lastX = x
                lastY = y
                pending = project.snapshot("Clip gain")
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                onChange?.invoke()
                return
            }
        }
        val cl = selClip ?: return
        if (cl !in t.clips) return
        val x0 = xOf(cl.start)
        val x1 = xOf(cl.start + cl.dur)
        val ho = dp(28f)
        val cyc = top + rowH / 2f
        val nearY = abs(y - cyc) <= dp(26f)
        val outL = nearY && x < x0 && x >= x0 - ho && x >= headerW
        val outR = nearY && x > x1 && x <= x1 + ho
        if ((x < x0 && !outL) || (x > x1 && !outR)) return
        val h = min(dp(22f), (x1 - x0) / 3f)
        if (t.viz == TrackOpts.VIZ_WAVE && t.vZoom == 1f && t.rulerFmt == TrackOpts.RULER_AMP && stemsOn() && x - x0 >= h && x1 - x >= h && beginSampleEdit(cl, t, top, x, y)) return
        drag = when {
            outL -> Drag.TRIML
            outR -> Drag.TRIMR
            x - x0 < h -> Drag.TRIML
            x1 - x < h -> Drag.TRIMR
            else -> Drag.MOVE
        }
        dClip = cl
        dFrom = t
        lastX = x
        lastY = y
        dx0 = x
        dS = cl.start
        dGroup = if (cl.group != 0 && drag == Drag.MOVE) project.tracks.flatMap { it.clips.toList() }.filter { it !== cl && it.group == cl.group }.map { it to it.start } else emptyList()
        dO = cl.off
        dD = cl.dur
        pending = project.snapshot(when (drag) { Drag.MOVE -> "Move clip"; Drag.VOL -> "Track volume"; else -> "Trim clip" })
        parent?.requestDisallowInterceptTouchEvent(true)
        if (drag == Drag.MOVE) {
            post(moveScroll)
            holdX = x
            holdY = y
            postDelayed(holdMenu, ViewConfiguration.getLongPressTimeout().toLong())
        }
    }

    private fun setVol(t: Track, x: Float) {
        val r = sliderRect(0f)
        t.vol = (((x - r.left) / r.width()) * 1.5f).coerceIn(0f, 1.5f)
        updateTipText()
        invalidate()
    }

    private fun doDrag(x: Float) {
        val dt = ((x - dx0) / pps).toDouble()
        val cl = dClip
        when (drag) {
            Drag.GAIN -> if (cl != null) {
                val db0 = if (dGain0 <= 0.0001f) -60f else 20f * Math.log10(dGain0.toDouble()).toFloat()
                var db = (db0 + (dY0 - lastY) / dp(3f)).coerceIn(-40f, 24f)
                if (abs(db) < 0.4f) db = 0f
                cl.gain = Math.pow(10.0, (db / 20f).toDouble()).toFloat()
                invalidate()
            }
            Drag.VOL -> dTrack?.let { setVol(it, x) }
            Drag.PAN -> dTrack?.let { t ->
                val dist = (x - panX0) + (panY0 - lastY)
                if (!panMoved && abs(dist) < dp(6f)) return
                if (!panMoved) { panMoved = true; showTip(t, true) }
                var p = (panStart + dist / dp(90f)).coerceIn(-1f, 1f)
                if (abs(p) < 0.04f) p = 0f
                t.pan = Math.round(p * 100) / 100f
                updateTipText()
                invalidate()
            }
            Drag.HEAD -> {
                head = max(0.0, snapT(tOf(x - dx0)))
                onHeadChanged?.invoke(head)
            }
            Drag.SAMPLE -> {
                val sc = sClip
                if (sc != null) {
                    val n = (if (sRight) sc.right else sc.pcm)?.size ?: 0
                    if (n > 0) applySample(Math.round((tOf(x) - sc.start + sc.off) * SR).toInt().coerceIn(0, n - 1), lastY)
                }
            }
            Drag.LOOPA -> loopA = snapT(max(0.0, tOf(x - dx0))).coerceIn(0.0, loopB - LOOP_MIN)
            Drag.LOOPB -> loopB = max(loopA + LOOP_MIN, snapT(max(0.0, tOf(x - dx0))))
            Drag.RANGE, Drag.RSTART, Drag.REND -> {
                lastX = x
                val tt = snapT(max(0.0, tOf(x - dx0)))
                selStart = min(rangeAnchor, tt)
                selEnd = max(rangeAnchor, tt)
                if (drag == Drag.RANGE) updateFreqBand(lastY)
            }
            Drag.MOVE -> if (cl != null) {
                lastX = x
                cl.start = max(0.0, snapT(dS + dt))
                for ((g, s0) in dGroup) g.start = max(0.0, s0 + (cl.start - dS))
                // Dragging up or down hands the clip to the track under the finger.
                val row = rowAt(lastY)
                val from = project.findClip(cl)
                // Below the last track there is no track to hand it to. Letting go there makes a new one.
                val below = row < 0 && lastY >= rulerH && lastY >= rowTop(project.tracks.size)
                if (below && !newTrackDrop) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                newTrackDrop = below
                if (row >= 0 && from != null) {
                    val to = project.tracks[row]
                    if (to !== from) {
                        from.clips.remove(cl)
                        to.clips.add(cl)
                        selTrack = to
                    }
                }
            }
            Drag.TRIMR -> if (cl != null) cl.dur = min(cl.bufDur - cl.off, max(0.05, snapT(dS + dD + dt) - dS))
            Drag.TRIML -> if (cl != null) {
                val hi = max(0.0, dD - 0.05)
                val lo = min(max(-dS, -dO), hi)
                val k = (snapT(dS + dt) - dS).coerceIn(lo, hi)
                cl.start = dS + k
                cl.off = dO + k
                cl.dur = dD - k
            }
            Drag.NONE -> {}
        }
        invalidate()
    }

    override fun onDragEvent(e: DragEvent): Boolean {
        when (e.action) {
            DragEvent.ACTION_DRAG_STARTED -> {
                fileDragging = e.localState is BrowserDrag
                return fileDragging
            }
            DragEvent.ACTION_DRAG_ENTERED, DragEvent.ACTION_DRAG_LOCATION -> {
                val was = dropOn
                dropOn = true
                dropX = e.x
                dropY = e.y
                if (!was) postOnAnimation(edgeScroll)
                invalidate()
            }
            DragEvent.ACTION_DRAG_EXITED -> {
                dropOn = false
                removeCallbacks(edgeScroll)
                invalidate()
            }
            DragEvent.ACTION_DRAG_ENDED -> {
                dropOn = false
                fileDragging = false
                removeCallbacks(edgeScroll)
                clampScroll()
                invalidate()
            }
            DragEvent.ACTION_DROP -> {
                dropOn = false
                removeCallbacks(edgeScroll)
                invalidate()
                val d = e.localState as? BrowserDrag ?: return false
                if (e.x < headerW || e.y < rulerH) return false
                val row = rowAt(e.y)
                val track = if (row >= 0) project.tracks[row] else null
                onDropFile?.invoke(d.uri, d.name, track, snapT(max(0.0, tOf(e.x))))
                return true
            }
        }
        return true
    }

    private fun tap(x: Float, y: Float) {
        if (desk && y < rulerH && x < headerW) {
            if (toggleRect().contains(x, y)) {
                bump("side")
                onBrowserToggle?.invoke()
                return
            }
            if (addRect().contains(x, y)) {
                bump("add")
                onAddRequest?.invoke()
                return
            }
        }
        if (y < rulerH) {
            if (x >= headerW && !panOnly) moveHead(snapT(tOf(x)))
            return
        }
        if (project.tracks.isEmpty()) return
        val row = rowAt(y)
        if (row < 0) return
        val t = project.tracks[row]
        val top = rowTop(row)
        if (x < headerW) {
            when {
                desk && xRect(top).contains(x, y) -> {
                    selTrack = t
                    bump("more:" + t.id)
                    onTrackMenu?.invoke(t, moreRect(xRect(top)))
                }
                xRect(top).contains(x, y) -> {
                    project.checkpoint("Delete track")
                    deleteTrack(t)
                }
                t.isLabel -> selTrack = t
                mRect(top).contains(x, y) -> { t.mute = !t.mute; project.touch() }
                sRect(top).contains(x, y) -> { t.solo = !t.solo; project.touch() }
                knobRect(top).contains(x, y) -> {}
                desk && fxRect(top).contains(x, y) -> {
                    selTrack = t
                    bump("fx:" + t.id)
                    onFxRequest?.invoke(t)
                }
                else -> selTrack = t
            }
            invalidate()
            onChange?.invoke()
            return
        }
        if (rulerStrip(t, top)?.contains(x, y) == true) {
            // A tap only selects the track; press and hold opens the ruler popup.
            selTrack = t
            invalidate()
            onChange?.invoke()
            return
        }
        if (panOnly) return
        val sel = selClip
        if (sel != null && !clipMoreRect.isEmpty && clipMoreRect.contains(x, y)) {
            onClipMenu?.invoke(sel, x, y)
            return
        }
        if (hasRange) clearRange()
        val time = tOf(x)
        val hit = t.clips.lastOrNull { time >= it.start && time <= it.start + it.dur }
        selTrack = t
        if (hit != null) {
            selClip = hit
        } else {
            selClip = null
            moveHead(snapT(time))
        }
        invalidate()
        onChange?.invoke()
    }
}

/**
 * The playhead: a thin white line down the lanes with a small triangle on the ruler. It is a separate view, laid
 * over the timeline, so that moving it (a change of position only) does not make the timeline draw itself again.
 * It never takes touches. The timeline still handles grabbing and dragging the playhead.
 */
class PlayheadOverlay(ctx: Context, private val tl: TimelineView) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFFFFF.toInt()
    }
    private val tri = Path()

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = false

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        c.drawRect(cx - d, tl.rulerPx, cx + d, height.toFloat(), p)
        tri.reset()
        tri.moveTo(cx - 7f * d, 0f)
        tri.lineTo(cx + 7f * d, 0f)
        tri.lineTo(cx, 12f * d)
        tri.close()
        c.drawPath(tri, p)
    }
}

/**
 * Holds the timeline with the playhead view on top of it. The playhead sits in a container that covers only the lanes,
 * so it is cut off at the track headers and the right edge without the playhead view having to redraw.
 */
class TimelineHost(ctx: Context, val timeline: TimelineView) : android.widget.FrameLayout(ctx) {
    private val playhead = PlayheadOverlay(ctx, timeline)
    private val lanes = android.widget.FrameLayout(ctx)

    init {
        addView(timeline, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        lanes.clipChildren = true
        lanes.addView(playhead, LayoutParams((16f * ctx.resources.displayMetrics.density).toInt(), LayoutParams.MATCH_PARENT))
        addView(lanes, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        timeline.overlay = playhead
        playhead.visibility = View.INVISIBLE
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val lp = lanes.layoutParams as LayoutParams
        val hw = timeline.headerPx.toInt()
        if (lp.leftMargin != hw) {
            lp.leftMargin = hw
            lanes.layoutParams = lp
        }
        timeline.syncHead()
    }
}
