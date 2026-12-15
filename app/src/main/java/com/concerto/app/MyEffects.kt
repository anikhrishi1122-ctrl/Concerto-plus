package com.concerto.app

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** Extra effects added to Concerto: Tube Saturation and De-esser. */
object MyEffects {

    private fun dbToLin(v: Double): Double = 10.0.pow(v / 20.0)

    private fun linToDb(v: Double): Double = 20.0 * log10(max(v, 1e-9))

    /** A small low-pass filter that works at any sample rate. */
    private class Lp(rate: Double, freq: Double) {
        private var b0 = 0.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private var z1 = 0.0
        private var z2 = 0.0

        init {
            val f = min(freq, rate * 0.49)
            val w0 = 2.0 * PI * f / rate
            val cw = cos(w0)
            val al = sin(w0) / (2.0 * 0.7071)
            val a0 = 1.0 + al
            b0 = (1.0 - cw) / 2.0 / a0
            b1 = (1.0 - cw) / a0
            b2 = b0
            a1 = -2.0 * cw / a0
            a2 = (1.0 - al) / a0
        }

        fun tick(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    /**
     * Tube style saturation. The sound is made louder (Drive), bent by a soft tanh curve,
     * and Warmth shifts the curve to one side so even harmonics appear, like a real tube.
     * It runs at 4 times the sample rate so the new harmonics do not fold back as harsh noise.
     */
    fun tube(
        src: FloatArray, driveDb: Double, warmthPct: Double, toneHz: Double,
        mixPct: Double, outDb: Double
    ): FloatArray {
        val n = src.size
        if (n == 0) return src
        val os = 4
        val rate = SR.toDouble() * os
        val drive = dbToLin(driveDb)
        val bias = warmthPct / 100.0 * 0.4
        val dc0 = tanh(bias)
        val mix = (mixPct / 100.0).coerceIn(0.0, 1.0)
        val comp = 1.0 / sqrt(max(1.0, drive))
        val outG = dbToLin(outDb)
        val aa1 = Lp(rate, SR * 0.45)
        val aa2 = Lp(rate, SR * 0.45)
        val tone = if (toneHz < 19000.0) Lp(SR.toDouble(), toneHz) else null
        val hpR = 1.0 - 2.0 * PI * 20.0 / SR
        var hpX = 0.0
        var hpY = 0.0
        var prev = 0.0
        val out = FloatArray(n)
        for (i in 0 until n) {
            val cur = src[i].toDouble()
            var kept = 0.0
            for (k in 0 until os) {
                val t = (k + 1).toDouble() / os
                val x = (prev + (cur - prev) * t) * drive
                var y = tanh(x + bias) - dc0
                y = aa2.tick(aa1.tick(y))
                if (k == os - 1) kept = y
            }
            prev = cur
            var wet = kept * comp
            // remove the small DC offset that the warmth setting creates
            val hp = wet - hpX + hpR * hpY
            hpX = wet
            hpY = hp
            wet = hp
            if (tone != null) wet = tone.tick(wet)
            out[i] = ((cur * (1.0 - mix) + wet * mix) * outG).toFloat()
        }
        return out
    }

    /**
     * De-esser. It listens to a narrow band around the "s" sound (Frequency). When that band
     * gets louder than Threshold, only that band is turned down, up to Max cut.
     * Left and right are measured together so the stereo picture does not move.
     */
    fun deEss(
        l: FloatArray, r: FloatArray?, freq: Double, thresholdDb: Double,
        ratio: Double, maxCutDb: Double, releaseMs: Double
    ): Pair<FloatArray, FloatArray?> {
        val n = l.size
        val outL = FloatArray(n)
        val outR = if (r != null) FloatArray(n) else null
        val bpL = Dsp.Biquad().bandpass(freq, 1.5)
        val bpR = if (r != null) Dsp.Biquad().bandpass(freq, 1.5) else null
        val aC = exp(-1.0 / (1.0 * 0.001 * SR))
        val rC = exp(-1.0 / (max(1.0, releaseMs) * 0.001 * SR))
        val slope = 1.0 - 1.0 / max(1.0, ratio)
        var env = 0.0
        for (i in 0 until n) {
            val bl = bpL.tick(l[i]).toDouble()
            var level = abs(bl)
            var br = 0.0
            if (r != null && bpR != null) {
                br = bpR.tick(r[i]).toDouble()
                level = max(level, abs(br))
            }
            env = if (level > env) aC * env + (1.0 - aC) * level else rC * env + (1.0 - rC) * level
            val over = linToDb(env) - thresholdDb
            val cutDb = if (over > 0.0) min(maxCutDb, over * slope) else 0.0
            val g = dbToLin(-cutDb)
            outL[i] = (l[i] - bl * (1.0 - g)).toFloat()
            if (outR != null && r != null) outR[i] = (r[i] - br * (1.0 - g)).toFloat()
        }
        return outL to outR
    }

    private fun monoFx(f: (FloatArray) -> FloatArray): FxProc = { l, r, _ -> f(l) to r?.let(f) }

    /** The effect definitions that FxMenu.kt adds to its list. */
    val list: List<FxDef> = listOf(
        FxDef("tubesat", "Tube Saturation", listOf(
            FxParam("drive", "Drive", 0.0, 36.0, 6.0, "dB"),
            FxParam("warm", "Warmth", 0.0, 100.0, 30.0, "%"),
            FxParam("tone", "Tone (high cut)", 1000.0, 20000.0, 12000.0, "Hz"),
            FxParam("mix", "Mix", 0.0, 100.0, 100.0, "%"),
            FxParam("out", "Output", -24.0, 12.0, -3.0, "dB")
        )) { p ->
            monoFx { tube(it, p["drive"]!!, p["warm"]!!, p["tone"]!!, p["mix"]!!, p["out"]!!) }
        },
        FxDef("deesser", "De-esser", listOf(
            FxParam("f", "Frequency", 2000.0, 12000.0, 6500.0, "Hz"),
            FxParam("th", "Threshold", -60.0, 0.0, -30.0, "dB"),
            FxParam("ratio", "Strength (ratio)", 1.0, 20.0, 4.0, ":1"),
            FxParam("cut", "Max cut", 0.0, 24.0, 10.0, "dB"),
            FxParam("rel", "Release", 5.0, 300.0, 50.0, "ms")
        )) { p ->
            { l, r, _ -> deEss(l, r, p["f"]!!, p["th"]!!, p["ratio"]!!, p["cut"]!!, p["rel"]!!) }
        }
    )
}
