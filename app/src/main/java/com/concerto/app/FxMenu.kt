package com.concerto.app

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** One setting in an effect window. A list of choices makes it a drop-down. */
class FxParam(
    val key: String,
    val label: String,
    val min: Double = 0.0,
    val max: Double = 100.0,
    val def: Double = 0.0,
    val unit: String = "",
    val choices: List<String>? = null
)

/** What an effect knows about the piece it is working on. */
class FxCtx(
    val off: Int,
    val total: Int,
    val index: Int,
    val count: Int,
    val from: Int,
    val pcmL: FloatArray,
    val pcmR: FloatArray?
)

typealias FxProc = (FloatArray, FloatArray?, FxCtx) -> Pair<FloatArray, FloatArray?>

class FxDef(
    val id: String,
    val name: String,
    val params: List<FxParam>,
    /** Needs at least this many clip pieces in the selection (cross fades). */
    val minPieces: Int = 1,
    /** When above 0 the selection may not be longer than this many seconds (Repair). */
    val maxSec: Double = 0.0,
    val build: (Map<String, Double>) -> FxProc
)

private fun mono(f: (FloatArray) -> FloatArray): FxProc = { l, r, _ -> f(l) to r?.let(f) }

object FxDefs {
    private val last = HashMap<String, Map<String, Double>>()

    fun remembered(id: String) = last[id]
    fun remember(id: String, p: Map<String, Double>) { last[id] = p }

    val ALL: List<FxDef> = MyEffects.list + listOf(
        FxDef("amplify", "Amplify", listOf(FxParam("db", "Amplification", -40.0, 40.0, 3.0, "dB"))) { p ->
            mono { Effects.gain(it, p["db"]!!) }
        },
        FxDef("compressor", "Compressor", listOf(
            FxParam("th", "Threshold", -60.0, 0.0, -12.0, "dB"),
            FxParam("ratio", "Ratio", 1.0, 20.0, 2.0, ":1"),
            FxParam("atk", "Attack", 0.1, 500.0, 10.0, "ms"),
            FxParam("rel", "Release", 1.0, 2000.0, 100.0, "ms"),
            FxParam("knee", "Knee width", 0.0, 24.0, 5.0, "dB"),
            FxParam("mk", "Make-up gain", 0.0, 24.0, 0.0, "dB")
        )) { p ->
            mono { Dsp.compress(it, p["th"]!!, p["ratio"]!!, p["atk"]!!, p["rel"]!!, p["knee"]!!, p["mk"]!!) }
        },
        FxDef("limiter", "Limiter", listOf(
            FxParam("ceil", "Limit to", -30.0, 0.0, -1.0, "dB"),
            FxParam("look", "Lookahead", 0.1, 50.0, 5.0, "ms"),
            FxParam("rel", "Release", 1.0, 1000.0, 100.0, "ms"),
            FxParam("mk", "Make-up gain", 0.0, 24.0, 0.0, "dB")
        )) { p ->
            mono { Dsp.limit(it, p["ceil"]!!, p["look"]!!, p["rel"]!!, p["mk"]!!) }
        },
        FxDef("matchloudness", "Match loudness", listOf(FxParam("target", "Target loudness", -70.0, -5.0, -23.0, "dB"))) { p ->
            { l, r, _ ->
                val g = Dsp.matchLoudnessGain(l, r, p["target"]!!)
                if (g == null) l to r else Effects.scale(l, g) to r?.let { Effects.scale(it, g) }
            }
        },
        FxDef("dc", "Remove DC offset", emptyList()) { _ -> mono { Dsp.removeDc(it) } },

        FxDef("shapedfade", "Shaped fade", listOf(
            FxParam("curve", "Curve", choices = listOf("Linear", "Logarithmic", "Exponential", "S-curve")),
            FxParam("a", "Start", 0.0, 100.0, 0.0, "%"),
            FxParam("b", "End", 0.0, 100.0, 100.0, "%")
        )) { p ->
            { l, r, c ->
                val f = { x: FloatArray -> Dsp.shapedFade(x, c.off, c.total, p["curve"]!!.toInt(), p["a"]!!, p["b"]!!) }
                f(l) to r?.let(f)
            }
        },
        FxDef("blendclips", "Blend clips", emptyList(), minPieces = 2) { _ -> crossfade() },
        FxDef("blendtracks", "Blend tracks", emptyList(), minPieces = 2) { _ -> crossfade() },
        FxDef("tailfade", "Tail fade", emptyList()) { _ ->
            { l, r, c ->
                val f = { x: FloatArray -> Dsp.tailFade(x, c.off, c.total) }
                f(l) to r?.let(f)
            }
        },

        FxDef("pitch", "Change pitch", listOf(FxParam("st", "Change", -24.0, 24.0, 2.0, "semitones"))) { p ->
            mono { Dsp.changePitch(it, p["st"]!!) }
        },
        FxDef("deepstretch", "Deep stretch", listOf(
            FxParam("f", "Stretch factor", 1.0, 100.0, 10.0, "x"),
            FxParam("w", "Time resolution", 0.05, 2.0, 0.25, "s")
        )) { p ->
            mono {
                val maxF = max(1.0, 180.0 * SR / max(1, it.size))
                Dsp.deepStretch(it, min(p["f"]!!, maxF), p["w"]!!)
            }
        },
        FxDef("glide", "Tempo and pitch glide", listOf(
            FxParam("t0", "Tempo change at start", -90.0, 300.0, 0.0, "%"),
            FxParam("t1", "Tempo change at end", -90.0, 300.0, 25.0, "%"),
            FxParam("p0", "Pitch shift at start", -24.0, 24.0, 0.0, "semitones"),
            FxParam("p1", "Pitch shift at end", -24.0, 24.0, 0.0, "semitones")
        )) { p ->
            mono { Dsp.glideStretch(it, p["t0"]!!, p["t1"]!!, p["p0"]!!, p["p1"]!!) }
        },

        FxDef("bass", "Bass and Treble", listOf(
            FxParam("bass", "Bass", -30.0, 30.0, 6.0, "dB"),
            FxParam("treble", "Treble", -30.0, 30.0, 0.0, "dB"),
            FxParam("vol", "Volume", -30.0, 30.0, 0.0, "dB")
        )) { p ->
            mono { Dsp.bassTreble(it, p["bass"]!!, p["treble"]!!, p["vol"]!!) }
        },
        FxDef("tonecurve", "Tone curve EQ", listOf(FxParam("preset", "Curve", choices = Dsp.CURVES.map { it.first }))) { p ->
            val c = Dsp.CURVES[p["preset"]!!.toInt().coerceIn(0, Dsp.CURVES.size - 1)].second
            mono { Dsp.curveEq(it, c) }
        },
        FxDef("bandeq", "Band EQ", Dsp.BAND_EQ_BANDS.mapIndexed { i, f ->
            FxParam("b$i", (if (f >= 1000) (f / 1000).toInt().toString() + " kHz" else f.toInt().toString() + " Hz"), -20.0, 20.0, 0.0, "dB")
        }) { p ->
            val g = DoubleArray(10) { p["b$it"]!! }
            mono { Dsp.graphicEq(it, g) }
        },
        FxDef("specamp", "Amplify selection", listOf(
            FxParam("lo", "Lowest frequency", 20.0, 20000.0, 200.0, "Hz"),
            FxParam("hi", "Highest frequency", 20.0, 20000.0, 4000.0, "Hz"),
            FxParam("db", "Amplification", -40.0, 40.0, 6.0, "dB")
        )) { p ->
            val g = 10.0.pow(p["db"]!! / 20.0)
            mono { Spectral.band(it, min(p["lo"]!!, p["hi"]!!), max(p["lo"]!!, p["hi"]!!), g) }
        },
        FxDef("specampc", "Amplify selection center frequency", listOf(
            FxParam("f", "Center frequency", 20.0, 20000.0, 1000.0, "Hz"),
            FxParam("w", "Width", 0.05, 4.0, 0.33, "octaves"),
            FxParam("db", "Amplification", -40.0, 40.0, 6.0, "dB")
        )) { p ->
            val g = 10.0.pow(p["db"]!! / 20.0)
            mono { Spectral.around(it, p["f"]!!, p["w"]!!, g) }
        },
        FxDef("specdel", "Delete selection", listOf(
            FxParam("lo", "Lowest frequency", 20.0, 20000.0, 200.0, "Hz"),
            FxParam("hi", "Highest frequency", 20.0, 20000.0, 4000.0, "Hz")
        )) { p ->
            mono { Spectral.band(it, min(p["lo"]!!, p["hi"]!!), max(p["lo"]!!, p["hi"]!!), 0.0) }
        },
        FxDef("specdelc", "Delete selection center frequency", listOf(
            FxParam("f", "Center frequency", 20.0, 20000.0, 1000.0, "Hz"),
            FxParam("w", "Width", 0.05, 4.0, 0.33, "octaves")
        )) { p ->
            mono { Spectral.around(it, p["f"]!!, p["w"]!!, 0.0) }
        },
        FxDef("hp", "High-pass filter", listOf(
            FxParam("f", "Frequency", 20.0, 20000.0, 100.0, "Hz"),
            FxParam("r", "Roll-off", choices = listOf("12 dB per octave", "24 dB per octave", "36 dB per octave", "48 dB per octave"))
        )) { p ->
            mono { Dsp.highPass(it, p["f"]!!, p["r"]!!.toInt()) }
        },
        FxDef("lp", "Low-pass filter", listOf(
            FxParam("f", "Frequency", 20.0, 20000.0, 8000.0, "Hz"),
            FxParam("r", "Roll-off", choices = listOf("12 dB per octave", "24 dB per octave", "36 dB per octave", "48 dB per octave"))
        )) { p ->
            mono { Dsp.lowPass(it, p["f"]!!, p["r"]!!.toInt()) }
        },
        FxDef("notch", "Notch filter", listOf(
            FxParam("f", "Frequency", 20.0, 20000.0, 1000.0, "Hz"),
            FxParam("q", "Q", 0.1, 100.0, 1.0)
        )) { p ->
            mono { Dsp.notchFilter(it, p["f"]!!, p["q"]!!) }
        },
        FxDef("shelf", "Shelf filter", listOf(
            FxParam("type", "Type", choices = listOf("Low shelf", "High shelf")),
            FxParam("f", "Frequency", 20.0, 20000.0, 500.0, "Hz"),
            FxParam("g", "Gain", -40.0, 40.0, 6.0, "dB")
        )) { p ->
            mono { Dsp.shelfFilter(it, p["type"]!!.toInt() == 0, p["f"]!!, p["g"]!!) }
        },

        FxDef("pop", "Pop remover", listOf(
            FxParam("th", "Threshold", 0.0, 900.0, 200.0),
            FxParam("w", "Max spike width", 0.0, 40.0, 20.0)
        )) { p ->
            mono { Dsp.popRemoval(it, p["th"]!!, p["w"]!!.toInt()) }
        },
        FxDef("nr", "Noise reduction", listOf(
            FxParam("red", "Noise reduction", 0.0, 48.0, 12.0, "dB"),
            FxParam("sens", "Sensitivity", 0.0, 24.0, 6.0),
            FxParam("sm", "Frequency smoothing", 0.0, 12.0, 3.0, "bands")
        )) { p ->
            mono { Dsp.noiseReduction(it, p["red"]!!, p["sens"]!!, p["sm"]!!.toInt()) }
        },
        FxDef("repair", "Repair", emptyList(), maxSec = 0.1) { _ ->
            { l, r, c ->
                Dsp.repair(l, c.pcmL, c.from) to (if (r != null && c.pcmR != null) Dsp.repair(r, c.pcmR, c.from) else r)
            }
        },
        FxDef("peakrebuild", "Peak rebuild", listOf(
            FxParam("th", "Threshold of clipping", 50.0, 100.0, 95.0, "%"),
            FxParam("ceil", "Maximum peak", -30.0, 0.0, -1.0, "dB")
        )) { p ->
            mono { Dsp.peakRebuild(it, p["th"]!!, p["ceil"]!!) }
        },
        FxDef("gate", "Noise gate", listOf(
            FxParam("th", "Threshold", -80.0, 0.0, -40.0, "dB"),
            FxParam("red", "Level reduction", 0.0, 80.0, 40.0, "dB"),
            FxParam("atk", "Attack", 0.1, 500.0, 10.0, "ms"),
            FxParam("hold", "Hold", 0.0, 2000.0, 50.0, "ms"),
            FxParam("rel", "Release", 1.0, 2000.0, 100.0, "ms")
        )) { p ->
            mono { Dsp.noiseGate(it, p["th"]!!, p["red"]!!, p["atk"]!!, p["hold"]!!, p["rel"]!!) }
        },

        FxDef("reverb", "Reverb", listOf(
            FxParam("room", "Room size", 0.0, 100.0, 60.0, "%"),
            FxParam("damp", "Damping", 0.0, 100.0, 50.0, "%"),
            FxParam("wet", "Wet gain", -40.0, 10.0, -3.0, "dB"),
            FxParam("dry", "Dry gain", -40.0, 10.0, 0.0, "dB"),
            FxParam("tail", "Tail", 0.0, 10.0, 1.5, "s")
        )) { p ->
            { l, r, _ ->
                val a = Dsp.reverb(l, p["room"]!!, p["damp"]!!, p["wet"]!!, p["dry"]!!, p["tail"]!!, 0)
                val b = r?.let { Dsp.reverb(it, p["room"]!!, p["damp"]!!, p["wet"]!!, p["dry"]!!, p["tail"]!!, 23) }
                a to b
            }
        },
        FxDef("delay", "Delay", listOf(
            FxParam("t", "Delay time", 0.01, 5.0, 0.3, "s"),
            FxParam("dec", "Decay", 0.0, 100.0, 50.0, "%"),
            FxParam("n", "Echoes", 1.0, 20.0, 4.0),
            FxParam("wet", "Echo level", -20.0, 10.0, 0.0, "dB")
        )) { p ->
            mono { Dsp.delay(it, p["t"]!!, p["dec"]!!, p["n"]!!.toInt(), p["wet"]!!) }
        },

        FxDef("vocoder", "Vocoder", listOf(
            FxParam("bands", "Bands", 3.0, 40.0, 20.0),
            FxParam("noise", "White noise in carrier", 0.0, 100.0, 0.0, "%")
        )) { p ->
            { l, r, _ ->
                // Stereo: the right channel is the voice and the left channel is the carrier. Mono: noise carrier.
                val o = if (r != null) Dsp.vocoder(r, l, p["bands"]!!.toInt(), p["noise"]!!) else Dsp.vocoder(l, null, p["bands"]!!.toInt(), 100.0)
                o to (if (r != null) o else null)
            }
        },
        FxDef("tremolo", "Tremolo", listOf(
            FxParam("f", "Frequency", 0.1, 20.0, 4.0, "Hz"),
            FxParam("d", "Depth", 0.0, 100.0, 80.0, "%"),
            FxParam("w", "Wave", choices = listOf("Sine", "Triangle", "Square")),
            FxParam("ph", "Start phase", 0.0, 360.0, 0.0, "deg")
        )) { p ->
            mono { Dsp.tremolo(it, p["f"]!!, p["d"]!!, p["w"]!!.toInt(), p["ph"]!!) }
        },

        FxDef("invert", "Invert", emptyList()) { _ -> mono { Dsp.invert(it) } },
        FxDef("shorten", "Shorten silences", listOf(
            FxParam("th", "Detect silence below", -80.0, 0.0, -20.0, "dB"),
            FxParam("min", "Longer than", 0.001, 10.0, 0.5, "s"),
            FxParam("keep", "Truncate to", 0.0, 10.0, 0.5, "s")
        )) { p ->
            { l, r, _ ->
                val lv = FloatArray(l.size) { i -> if (r != null && i < r.size) max(abs(l[i]), abs(r[i])) else abs(l[i]) }
                val idx = Dsp.shortenKeep(lv, p["th"]!!, p["min"]!!, p["keep"]!!)
                FloatArray(idx.size) { l[idx[it]] } to r?.let { rr -> FloatArray(idx.size) { rr[idx[it]] } }
            }
        },

        FxDef("hardlimit", "Hard limiter", listOf(
            FxParam("type", "Type", choices = listOf("Soft limit", "Hard limit", "Soft clip", "Hard clip")),
            FxParam("ceil", "Limit to", -30.0, 0.0, -3.0, "dB"),
            FxParam("gain", "Input gain", 0.0, 30.0, 0.0, "dB")
        )) { p ->
            mono { Dsp.hardLimit(it, p["type"]!!.toInt(), p["ceil"]!!, p["gain"]!!) }
        }
    )

    private fun crossfade(): FxProc = { l, r, c ->
        when (c.index) {
            0 -> Dsp.crossOut(l) to r?.let { Dsp.crossOut(it) }
            c.count - 1 -> Dsp.crossIn(l) to r?.let { Dsp.crossIn(it) }
            else -> l to r
        }
    }

    fun byId(id: String): FxDef = ALL.first { it.id == id }

    /** Names shown in the Manage plugins besides the effects above. */
    val BUILT_IN = listOf("Fade In", "Fade Out", "Normalize", "Reverse")

    private fun off(a: Activity): Set<String> =
        a.getSharedPreferences("ui", Activity.MODE_PRIVATE).getStringSet("fxoff", emptySet()) ?: emptySet()

    fun enabled(a: Activity, name: String): Boolean = name !in off(a)

    fun setEnabled(a: Activity, disabled: Set<String>) {
        a.getSharedPreferences("ui", Activity.MODE_PRIVATE).edit().putStringSet("fxoff", HashSet(disabled)).apply()
    }
}

private fun fmtNum(v: Double): String =
    if (v == Math.floor(v) && abs(v) < 1e9) v.toLong().toString() else String.format(Locale.US, "%.3f", v).trimEnd('0').trimEnd('.')

/** Opens a small window with the effect's settings and calls onOk with the values when OK is tapped. */
fun showFxDialog(act: Activity, def: FxDef, onOk: (Map<String, Double>) -> Unit) {
    if (def.params.isEmpty()) { onOk(emptyMap()); return }
    val d = act.resources.displayMetrics.density
    fun dp(v: Int) = (v * d).toInt()
    val vc = dialogContext(act)
    val col = LinearLayout(vc).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(8))
    }
    val before = FxDefs.remembered(def.id)
    val fields = HashMap<String, View>()
    for (p in def.params) {
        val unit = if (p.unit.isEmpty()) "" else " (" + p.unit + ")"
        col.addView(TextView(vc).apply {
            text = p.label + unit
            textSize = 13f
            setPadding(0, dp(10), 0, dp(2))
        })
        if (p.choices != null) {
            val sp = Spinner(vc)
            sp.adapter = ArrayAdapter(vc, android.R.layout.simple_spinner_dropdown_item, p.choices)
            sp.setSelection((before?.get(p.key) ?: p.def).toInt().coerceIn(0, p.choices.size - 1))
            col.addView(sp, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            fields[p.key] = sp
        } else {
            val et = EditText(vc).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                setText(fmtNum(before?.get(p.key) ?: p.def))
                setSingleLine()
                hint = fmtNum(p.min) + " to " + fmtNum(p.max)
            }
            col.addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            fields[p.key] = et
        }
    }
    val dlg = dlgBuilder(act)
        .setTitle(def.name)
        .setView(ScrollView(vc).apply { addView(col) })
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Apply", null)
        .create()
    dlg.setOnShowListener {
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val out = HashMap<String, Double>()
            for (p in def.params) {
                val v = fields[p.key]
                if (v is Spinner) out[p.key] = v.selectedItemPosition.toDouble()
                else {
                    val t = (v as EditText).text.toString().trim()
                    val x = t.toDoubleOrNull()
                    if (x == null) {
                        Toast.makeText(act, p.label + " needs a number.", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    out[p.key] = x.coerceIn(p.min, p.max)
                }
            }
            FxDefs.remember(def.id, out)
            dlg.dismiss()
            onOk(out)
        }
    }
    dlg.show()
}

/** Lists every effect with an Enabled box. Disabled effects go grey in the menu. */
fun showManagePlugins(act: Activity, onDone: () -> Unit) {
    val d = act.resources.displayMetrics.density
    fun dp(v: Int) = (v * d).toInt()
    val vc = dialogContext(act)
    class Row(val name: String, val vendor: String, val kind: String)
    val rows = ArrayList<Row>()
    for (n in FxDefs.BUILT_IN) rows.add(Row(n, "Concerto", "Built-in"))
    for (e in FxDefs.ALL) rows.add(Row(e.name, "Concerto", "Built-in"))
    for (n in listOf("Bass and Treble", "Compressor", "Limiter", "Reverb")) rows.add(Row("$n (live)", "Concerto", "Live"))
    for (pl in PluginHost.list(act, true)) rows.add(Row(pl.label, pl.pkg, if (pl.isEffect) "Plugin (effect)" else "Plugin (generator)"))
    rows.sortBy { it.name.lowercase() }
    val disabled = HashSet(act.getSharedPreferences("ui", Activity.MODE_PRIVATE).getStringSet("fxoff", emptySet()) ?: emptySet())
    val root = LinearLayout(vc).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(8), dp(14), dp(4))
    }
    val search = EditText(vc).apply { hint = "Search"; setSingleLine() }
    root.addView(search)
    root.addView(TextView(vc).apply {
        text = "On           Name                                  State     Maker      Kind"
        textSize = 11f
        setPadding(0, dp(8), 0, dp(4))
    })
    val list = LinearLayout(vc).apply { orientation = LinearLayout.VERTICAL }
    root.addView(ScrollView(vc).apply { addView(list) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)))
    fun fill(q: String) {
        list.removeAllViews()
        for (r in rows) {
            if (q.isNotEmpty() && !r.name.lowercase().contains(q.lowercase())) continue
            val line = LinearLayout(vc).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val cb = CheckBox(vc).apply {
                isChecked = r.name !in disabled
                setOnCheckedChangeListener { _, on -> if (on) disabled.remove(r.name) else disabled.add(r.name) }
            }
            line.addView(cb, LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT))
            line.addView(TextView(vc).apply { text = r.name; textSize = 13f }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            line.addView(TextView(vc).apply { text = "OK  ·  " + r.vendor + "  ·  " + r.kind; textSize = 11f })
            list.addView(line)
        }
    }
    fill("")
    search.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { fill(s?.toString() ?: "") }
        override fun afterTextChanged(s: android.text.Editable?) {}
    })
    dlgBuilder(act)
        .setTitle("Manage plugins")
        .setView(root)
        .setNegativeButton("Cancel", null)
        .setPositiveButton("OK") { _, _ ->
            FxDefs.setEnabled(act, disabled)
            onDone()
        }
        .show()
}
