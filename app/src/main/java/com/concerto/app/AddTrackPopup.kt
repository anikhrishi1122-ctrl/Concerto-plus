package com.concerto.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.text.TextPaint
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow

/** The cards under the Add track button: Mono, Stereo, Label and (when given) MIDI, with a line icon each. */
class AddTrackPopup(
    private val ctx: Context, onMono: () -> Unit, onStereo: () -> Unit, onLabel: () -> Unit,
    onMidi: (() -> Unit)? = null
) {
    private val d = ctx.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private var pop: PopupWindow? = null

    private val cards = buildList<Triple<String, Int, () -> Unit>> {
        add(Triple("Mono", 0, onMono))
        add(Triple("Stereo", 1, onStereo))
        add(Triple("Label", 2, onLabel))
        if (onMidi != null) add(Triple("MIDI", 3, onMidi))
    }

    private inner class Card(val label: String, val kind: Int, val on: () -> Unit) : View(ctx) {
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1) * 1.4f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val txt = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = d * 13f; textAlign = Paint.Align.CENTER }
        private var pressed = false

        init {
            background = GradientDrawable().apply { setColor(C.m(0xFF3B4352.toInt())); cornerRadius = dp(4).toFloat() }
            isClickable = true
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val col = if (pressed) C.ACC else C.TEXT
            line.color = col
            txt.color = col
            val cx = w / 2f
            val cy = h * 0.36f
            val r = dp(7).toFloat()
            when (kind) {
                0 -> c.drawCircle(cx, cy, r, line)
                1 -> {
                    c.drawCircle(cx - r * 0.55f, cy, r, line)
                    c.drawCircle(cx + r * 0.55f, cy, r, line)
                }
                3 -> {
                    // A small piano keyboard: an outlined box with key lines and two black keys
                    val box = android.graphics.RectF(cx - r * 1.15f, cy - r, cx + r * 1.15f, cy + r)
                    c.drawRoundRect(box, dp(1).toFloat(), dp(1).toFloat(), line)
                    for (i in 1..3) {
                        val kx = box.left + box.width() * i / 4f
                        c.drawLine(kx, box.top + box.height() * 0.45f, kx, box.bottom, line)
                    }
                    c.drawLine(box.left + box.width() * 0.25f, box.top, box.left + box.width() * 0.25f, box.top + box.height() * 0.45f, line)
                    c.drawLine(box.left + box.width() * 0.5f, box.top, box.left + box.width() * 0.5f, box.top + box.height() * 0.45f, line)
                    c.drawLine(box.left + box.width() * 0.75f, box.top, box.left + box.width() * 0.75f, box.top + box.height() * 0.45f, line)
                }
                else -> {
                    val p = Path()
                    p.moveTo(cx - r * 0.5f, cy + r)
                    p.lineTo(cx - r * 0.5f, cy - r)
                    p.lineTo(cx + r * 0.9f, cy - r * 0.45f)
                    p.lineTo(cx - r * 0.5f, cy + r * 0.1f)
                    c.drawPath(p, line)
                }
            }
            c.drawText(label, cx, h * 0.8f, txt)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { pressed = true; invalidate() }
                MotionEvent.ACTION_UP -> {
                    pressed = false
                    invalidate()
                    if (e.x in 0f..width.toFloat() && e.y in 0f..height.toFloat()) {
                        dismiss()
                        on()
                    }
                }
                MotionEvent.ACTION_CANCEL -> { pressed = false; invalidate() }
            }
            return true
        }
    }

    fun dismiss() {
        pop?.dismiss()
        pop = null
    }

    /** Opens below (x, y), measured inside the anchor view. */
    fun show(anchor: View, x: Int, y: Int) = open(anchor, x, y - anchor.height, false)

    /**
     * Opens above [anchor], centred on it and kept inside the screen. The phone's Add track button sits in the
     * bottom bar, so the cards rise from the button instead of dropping below it.
     */
    fun showAbove(anchor: View) {
        val row = build()
        row.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val w = row.measuredWidth
        val h = row.measuredHeight
        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val screenW = ctx.resources.displayMetrics.widthPixels
        val margin = dp(12)
        val left = (loc[0] + anchor.width / 2 - w / 2).coerceIn(margin, maxOf(margin, screenW - margin - w))
        // y is relative to the anchor's bottom edge, so lift the popup past its full height plus a gap. The gap also
        // clears the phone's raised play button, which stands about 18dp above the bar.
        open(anchor, left - loc[0], -(anchor.height + h + dp(24)), true, row)
    }

    private fun build(): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        for ((i, c) in cards.withIndex()) {
            row.addView(
                Card(c.first, c.second, c.third),
                LinearLayout.LayoutParams(dp(if (cards.size > 3) 70 else 80), dp(72)).apply { if (i > 0) marginStart = dp(6) }
            )
        }
        return row
    }

    /** [y] is the offset from the anchor's bottom edge. [above] grows the panel from its bottom edge instead of its top. */
    private fun open(anchor: View, x: Int, y: Int, above: Boolean, built: LinearLayout? = null) {
        dismiss()
        val row = built ?: build()
        val p = PopupWindow(row, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        p.setBackgroundDrawable(GradientDrawable().apply {
            setColor(C.PANEL)
            setStroke(dp(1), C.LINE)
            cornerRadius = dp(6).toFloat()
        })
        p.elevation = dp(8).toFloat()
        p.animationStyle = if (above) R.style.PopAnimUp else R.style.PopAnim
        p.isOutsideTouchable = true
        p.setOnDismissListener { if (pop === p) pop = null }
        pop = p
        p.showAsDropDown(anchor, x, y)
        // The panel drops in (or rises, above the anchor), then the cards spring in one after another.
        val rise = if (above) 1f else -1f
        row.alpha = 0f
        row.scaleX = 0.9f
        row.scaleY = 0.8f
        row.post {
            row.pivotX = if (above) row.width / 2f else 0f
            row.pivotY = if (above) row.height.toFloat() else 0f
            row.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.5f)).start()
        }
        for (i in 0 until row.childCount) {
            val v = row.getChildAt(i)
            v.alpha = 0f
            v.scaleX = 0.5f
            v.scaleY = 0.5f
            v.translationY = rise * dp(10).toFloat()
            v.post {
                v.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                    .setStartDelay(70L + i * 60L).setDuration(320)
                    .setInterpolator(android.view.animation.OvershootInterpolator(2.4f)).start()
            }
        }
    }
}
