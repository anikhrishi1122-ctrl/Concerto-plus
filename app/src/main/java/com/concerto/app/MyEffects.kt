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
import kotlin.math.tan
import kotlin.math.tanh

/**
 * Extra effects added to Concerto for voice work:
 * Tube Saturation, De-esser, Hum Remover, Breath Reducer, Vocal Exciter,
 * Loudness Normalizer (LUFS) and the one tap Podcast Voice Preset.
 */
object MyEffects {

    private fun dbToLin(v: Double): Double = 10.0.pow(v / 20.0)

    private fun linToDb(v: Double): Double = 20.0 * log10(max(v, 1e-9))

    private fun gain(x: FloatArray, g: Double): FloatArray {
        val gf = g.toFloat()
        return FloatArray(x.size) { x[it] * gf }
    }

    private fun peq(src: FloatArray, f: Double, q: Double, gainDb: Double): FloatArray {
        val b = Dsp.Biquad().peaking(f, q, gainDb)
        return FloatArray(src.size) { b.tick(src[it]) }
    }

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

    /** A filter with coefficients given directly (used by the loudness meter). */
    private class Bq(
        private val b0: Double, private val b1: Double, private val b2: Double,
        private val a1: Double, private val a2: Double
    ) {
        private var z1 = 0.0
        private var z2 = 0.0
        fun tick(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    // =====================================================================
    // 1. Tube Saturation
    // =====================================================================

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
            val hp = wet - hpX + hpR * hpY
            hpX = wet
            hpY = hp
            wet = hp
            if (tone != null) wet = tone.tick(wet)
            out[i] = ((cur * (1.0 - mix) + wet * mix) * outG).toFloat()
        }
        return out
    }

    // =====================================================================
    // 2. De-esser
    // =====================================================================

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

    // =====================================================================
    // 3. Hum Remover
    // =====================================================================

    /** Removes mains hum (50 or 60 Hz) and its harmonics with narrow notch filters. */
    fun humRemove(src: FloatArray, mainsHz: Double, harmonics: Int, q: Double): FloatArray {
        var out = src
        for (k in 1..max(1, harmonics)) {
            val f = mainsHz * k
            if (f >= SR * 0.45) break
            out = Dsp.notchFilter(out, f, q)
        }
        return out
    }

    // =====================================================================
    // 4. Breath Reducer
    // =====================================================================

    /**
     * Finds breaths and returns the gain to apply to every sample (null if nothing was found).
     * A breath is a stretch that is much quieter than the speech, noisy (not a voiced tone)
     * and long enough (short quiet "s" or "f" sounds are left alone).
     */
    private fun breathGain(mix: FloatArray, detectDb: Double, reduceDb: Double, minMs: Double): FloatArray? {
        val n = mix.size
        val hop = max(1, (SR * 0.010).toInt())
        val frames = n / hop
        if (frames < 20) return null
        val lvl = DoubleArray(frames)
        val zcr = DoubleArray(frames)
        for (f in 0 until frames) {
            val a = f * hop
            val b = min(n, a + hop * 2)
            var sum = 0.0
            var cross = 0
            var prevSign = 0
            for (i in a until b) {
                val x = mix[i].toDouble()
                sum += x * x
                val s = if (x > 1e-4) 1 else if (x < -1e-4) -1 else 0
                if (s != 0) {
                    if (prevSign != 0 && s != prevSign) cross++
                    prevSign = s
                }
            }
            lvl[f] = linToDb(sqrt(sum / (b - a)))
            zcr[f] = cross.toDouble() / (b - a)
        }
        val loud = lvl.filter { it > -60.0 }.sorted()
        if (loud.size < 10) return null
        val ref = loud[(loud.size * 0.95).toInt().coerceAtMost(loud.size - 1)]
        val floorLvl = lvl.sorted()[(frames * 0.10).toInt()]
        val cand = BooleanArray(frames) {
            lvl[it] < ref - detectDb && lvl[it] > floorLvl + 8.0 && zcr[it] > 0.08
        }
        val minFrames = max(1, (minMs / 10.0).toInt())
        val mark = BooleanArray(frames)
        var found = false
        var i = 0
        while (i < frames) {
            if (!cand[i]) { i++; continue }
            var j = i
            var last = i
            while (j < frames && (cand[j] || j - last <= 3)) {
                if (cand[j]) last = j
                j++
            }
            if (last - i + 1 >= minFrames) {
                for (k in i..last) mark[k] = true
                found = true
            }
            i = last + 1
        }
        if (!found) return null
        val gMin = dbToLin(-reduceDb)
        val aC = exp(-1.0 / (0.015 * SR))
        val rC = exp(-1.0 / (0.030 * SR))
        val out = FloatArray(n)
        var g = 1.0
        for (s in 0 until n) {
            val f = min(frames - 1, s / hop)
            val target = if (mark[f]) gMin else 1.0
            g = if (target < g) aC * g + (1.0 - aC) * target else rC * g + (1.0 - rC) * target
            out[s] = g.toFloat()
        }
        return out
    }

    fun breathReduce(
        l: FloatArray, r: FloatArray?, detectDb: Double, reduceDb: Double, minMs: Double
    ): Pair<FloatArray, FloatArray?> {
        val mix = if (r == null) l else FloatArray(l.size) { (l[it] + r[it]) * 0.5f }
        val g = breathGain(mix, detectDb, reduceDb, minMs) ?: return l to r
        val outL = FloatArray(l.size) { l[it] * g[it] }
        val outR = r?.let { rr -> FloatArray(rr.size) { rr[it] * g[it] } }
        return outL to outR
    }

    // =====================================================================
    // 5. Vocal Exciter
    // =====================================================================

    /** Adds fine high harmonics above Frequency, so a dull voice sounds clearer and more "airy". */
    fun exciter(src: FloatArray, freq: Double, amountPct: Double): FloatArray {
        val hp1 = Dsp.Biquad().highpass(freq, 0.7071)
        val hp2 = Dsp.Biquad().highpass(freq, 0.7071)
        val lp = Dsp.Biquad().lowpass(SR * 0.42, 0.7071)
        val amt = (amountPct / 100.0).coerceIn(0.0, 1.0) * 0.5
        val bias = 0.3
        val dc0 = tanh(bias)
        val out = FloatArray(src.size)
        for (i in src.indices) {
            val h = hp1.tick(src[i]).toDouble()
            val y = (tanh(3.0 * h + bias) - dc0).toFloat()
            val e = lp.tick(hp2.tick(y)).toDouble()
            out[i] = (src[i] + amt * e).toFloat()
        }
        return out
    }

    // =====================================================================
    // 6. Loudness Normalizer (LUFS, ITU-R BS.1770)
    // =====================================================================

    /** K-weighting filter of the loudness standard, for any sample rate. */
    private fun kWeighted(x: FloatArray): DoubleArray {
        val fs = SR.toDouble()
        val q1 = 0.7071752369554196
        val k1 = tan(PI * 1681.9744509555319 / fs)
        val vh = dbToLin(3.999843853973347)
        val vb = vh.pow(0.4996667741545416)
        val a01 = 1.0 + k1 / q1 + k1 * k1
        val s1 = Bq(
            (vh + vb * k1 / q1 + k1 * k1) / a01, 2.0 * (k1 * k1 - vh) / a01, (vh - vb * k1 / q1 + k1 * k1) / a01,
            2.0 * (k1 * k1 - 1.0) / a01, (1.0 - k1 / q1 + k1 * k1) / a01
        )
        val q2 = 0.5003270373253953
        val k2 = tan(PI * 38.13547087613982 / fs)
        val a02 = 1.0 + k2 / q2 + k2 * k2
        val s2 = Bq(1.0, -2.0, 1.0, 2.0 * (k2 * k2 - 1.0) / a02, (1.0 - k2 / q2 + k2 * k2) / a02)
        return DoubleArray(x.size) { s2.tick(s1.tick(x[it].toDouble())) }
    }

    /**
     * Integrated loudness in LUFS (with the standard gating). A mono clip is counted as
     * the same sound on both speakers, which is how it is heard and how the -16 LUFS podcast
     * level is meant to be used. Returns null if the audio is silent.
     */
    fun lufs(l: FloatArray, r: FloatArray?): Double? {
        val n = l.size
        val hop = max(1, (SR * 0.1).toInt())
        val nh = n / hop
        val kl = kWeighted(l)
        val kr = if (r != null) kWeighted(r) else null
        val hopZ = DoubleArray(max(nh, 1))
        val cnt = if (nh >= 1) nh else 1
        val per = if (nh >= 1) hop else max(n, 1)
        for (j in 0 until cnt) {
            var sl = 0.0
            var sr = 0.0
            val a = j * per
            val b = min(n, a + per)
            for (i in a until b) {
                sl += kl[i] * kl[i]
                if (kr != null) sr += kr[i] * kr[i]
            }
            val ml = sl / per
            val mr = if (kr != null) sr / per else ml
            hopZ[j] = ml + mr
        }
        val blocks = if (nh >= 4) nh - 3 else 1
        val z = DoubleArray(blocks) { b ->
            if (nh >= 4) (hopZ[b] + hopZ[b + 1] + hopZ[b + 2] + hopZ[b + 3]) / 4.0 else hopZ[0]
        }
        fun loud(v: Double) = -0.691 + 10.0 * log10(max(v, 1e-12))
        var sum = 0.0
        var c = 0
        for (v in z) if (loud(v) > -70.0) { sum += v; c++ }
        if (c == 0) return null
        val gate = loud(sum / c) - 10.0
        var sum2 = 0.0
        var c2 = 0
        for (v in z) if (loud(v) > gate) { sum2 += v; c2++ }
        if (c2 == 0) return null
        return loud(sum2 / c2)
    }

    private fun peakOf(x: FloatArray): Double {
        var p = 0.0
        for (v in x) p = max(p, abs(v.toDouble()))
        return p
    }

    /** Moves the loudness to the target and keeps the peaks under the ceiling. */
    fun normalizeLufs(
        l: FloatArray, r: FloatArray?, targetLufs: Double, ceilingDb: Double
    ): Pair<FloatArray, FloatArray?> {
        val now = lufs(l, r) ?: return l to r
        val g = dbToLin(targetLufs - now)
        var outL = gain(l, g)
        var outR = r?.let { gain(it, g) }
        val ceil = dbToLin(ceilingDb)
        if (peakOf(outL) > ceil || (outR != null && peakOf(outR) > ceil)) {
            outL = Dsp.limit(outL, ceilingDb, 5.0, 100.0, 0.0)
            outR = outR?.let { Dsp.limit(it, ceilingDb, 5.0, 100.0, 0.0) }
        }
        return outL to outR
    }

    // =====================================================================
    // 7. Podcast Voice Preset (one tap)
    // =====================================================================

    /**
     * Cleans up a voice recording in one go: low rumble cut, optional noise reduction,
     * mud cut, presence and air boost, de-esser, compressor, loudness target, safety limiter.
     */
    fun voicePreset(
        l: FloatArray, r: FloatArray?, female: Boolean, level: Int, noise: Int, target: Int
    ): Pair<FloatArray, FloatArray?> {
        val k = when (level) { 1 -> 0.6; 2 -> 1.3; else -> 1.0 }
        val ratio = when (level) { 1 -> 2.0; 2 -> 4.0; else -> 3.0 }
        val thr = when (level) { 1 -> -16.0; 2 -> -22.0; else -> -18.0 }
        fun tone(x: FloatArray): FloatArray {
            var y = Dsp.highPass(x, if (female) 100.0 else 80.0, 1)
            if (noise == 1) y = Dsp.noiseReduction(y, 6.0, 6.0, 3)
            if (noise == 2) y = Dsp.noiseReduction(y, 12.0, 6.0, 3)
            y = peq(y, if (female) 300.0 else 250.0, 1.0, -2.0 * k)
            y = peq(y, 3200.0, 0.9, 2.5 * k)
            y = Dsp.shelfFilter(y, false, 10000.0, 1.5 * k)
            return y
        }
        val toned = tone(l) to r?.let { tone(it) }
        val des = deEss(toned.first, toned.second, if (female) 7000.0 else 5500.0, -30.0, 4.0, 6.0, 50.0)
        var outL = Dsp.compress(des.first, thr, ratio, 10.0, 120.0, 6.0, 0.0)
        var outR = des.second?.let { Dsp.compress(it, thr, ratio, 10.0, 120.0, 6.0, 0.0) }
        if (target == 0 || target == 1) {
            val goal = if (target == 0) -16.0 else -14.0
            val n = normalizeLufs(outL, outR, goal, -1.0)
            return n
        }
        outL = Dsp.limit(outL, -1.0, 5.0, 100.0, 0.0)
        outR = outR?.let { Dsp.limit(it, -1.0, 5.0, 100.0, 0.0) }
        return outL to outR
    }

    // =====================================================================
    // Menu definitions
    // =====================================================================

    private fun monoFx(f: (FloatArray) -> FloatArray): FxProc = { l, r, _ -> f(l) to r?.let(f) }

    /** The effect definitions that FxMenu.kt adds to its list. */
    val list: List<FxDef> = listOf(
        FxDef("voicepreset", "Podcast Voice Preset", listOf(
            FxParam("voice", "Voice", choices = listOf("Male (deeper voice)", "Female (higher voice)")),
            FxParam("level", "Strength", def = 0.0, choices = listOf("Normal", "Light", "Strong")),
            FxParam("noise", "Background noise", choices = listOf("Leave as is", "Reduce a little", "Reduce more")),
            FxParam("target", "Final loudness", choices = listOf("Podcast (-16 LUFS)", "YouTube (-14 LUFS)", "Do not change"))
        )) { p ->
            { l, r, _ ->
                voicePreset(l, r, p["voice"]!!.toInt() == 1, p["level"]!!.toInt(), p["noise"]!!.toInt(), p["target"]!!.toInt())
            }
        },
        FxDef("lufsnorm", "Loudness Normalizer (LUFS)", listOf(
            FxParam("target", "Target", choices = listOf("Podcast (-16 LUFS)", "YouTube / Spotify (-14 LUFS)", "Broadcast (-23 LUFS)")),
            FxParam("ceil", "Peak ceiling", -6.0, 0.0, -1.0, "dB")
        )) { p ->
            { l, r, _ ->
                val goal = when (p["target"]!!.toInt()) { 1 -> -14.0; 2 -> -23.0; else -> -16.0 }
                normalizeLufs(l, r, goal, p["ceil"]!!)
            }
        },
        FxDef("humremove", "Hum Remover", listOf(
            FxParam("mains", "Mains frequency", choices = listOf("50 Hz (Bangladesh, India, Europe)", "60 Hz (USA)")),
            FxParam("harm", "Harmonics to remove", 1.0, 10.0, 3.0),
            FxParam("q", "Sharpness (Q)", 5.0, 80.0, 30.0)
        )) { p ->
            val hz = if (p["mains"]!!.toInt() == 1) 60.0 else 50.0
            monoFx { humRemove(it, hz, p["harm"]!!.toInt(), p["q"]!!) }
        },
        FxDef("breath", "Breath Reducer", listOf(
            FxParam("detect", "Breaths quieter than speech by", 6.0, 40.0, 18.0, "dB"),
            FxParam("cut", "Reduce by", 0.0, 30.0, 12.0, "dB"),
            FxParam("min", "Shortest breath", 50.0, 500.0, 150.0, "ms")
        )) { p ->
            { l, r, _ -> breathReduce(l, r, p["detect"]!!, p["cut"]!!, p["min"]!!) }
        },
        FxDef("exciter", "Vocal Exciter", listOf(
            FxParam("f", "Start frequency", 2000.0, 12000.0, 5000.0, "Hz"),
            FxParam("amt", "Amount", 0.0, 100.0, 25.0, "%")
        )) { p ->
            monoFx { exciter(it, p["f"]!!, p["amt"]!!) }
        },
        FxDef("deesser", "De-esser", listOf(
            FxParam("f", "Frequency", 2000.0, 12000.0, 6500.0, "Hz"),
            FxParam("th", "Threshold", -60.0, 0.0, -30.0, "dB"),
            FxParam("ratio", "Strength (ratio)", 1.0, 20.0, 4.0, ":1"),
            FxParam("cut", "Max cut", 0.0, 24.0, 10.0, "dB"),
            FxParam("rel", "Release", 5.0, 300.0, 50.0, "ms")
        )) { p ->
            { l, r, _ -> deEss(l, r, p["f"]!!, p["th"]!!, p["ratio"]!!, p["cut"]!!, p["rel"]!!) }
        },
        FxDef("tubesat", "Tube Saturation", listOf(
            FxParam("drive", "Drive", 0.0, 36.0, 6.0, "dB"),
            FxParam("warm", "Warmth", 0.0, 100.0, 30.0, "%"),
            FxParam("tone", "Tone (high cut)", 1000.0, 20000.0, 12000.0, "Hz"),
            FxParam("mix", "Mix", 0.0, 100.0, 100.0, "%"),
            FxParam("out", "Output", -24.0, 12.0, -3.0, "dB")
        )) { p ->
            monoFx { tube(it, p["drive"]!!, p["warm"]!!, p["tone"]!!, p["mix"]!!, p["out"]!!) }
        }
    )
}
