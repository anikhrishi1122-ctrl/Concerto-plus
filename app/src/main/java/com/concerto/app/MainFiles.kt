package com.concerto.app

import android.content.Context
import com.concerto.app.MainActivity.PendingPlugin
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

// Plugins, import, projects, export and recovery. These are extension functions of MainActivity, moved out of MainActivity.kt to keep that file smaller.

// ---- plugins ----

internal fun MainActivity.openManagePlugins() {
    showManagePlugins(this) { toast("Plugins updated.") }
}

/** Starts a plugin app. A generator gets the tempo and playhead, an effect also gets the selected audio. */
internal fun MainActivity.openPlugin(p: PluginHost.Plugin) {
    if (recorder.active) { toast("Stop recording first."); return }
    val intent = PluginHost.intentFor(p)
    intent.putExtra(PluginHost.EXTRA_MODE, p.type)
    intent.putExtra(PluginHost.EXTRA_RATE, SR)
    intent.putExtra(PluginHost.EXTRA_BPM, project.bpm)
    if (!p.isEffect) {
        intent.putExtra(PluginHost.EXTRA_START, timeline.head)
        launchPlugin(p, intent, timeline.head)
        return
    }
    val left: FloatArray
    val right: FloatArray?
    val start: Double
    if (timeline.hasRange) {
        val ps = rangePieces()
        if (ps.isEmpty()) { toast("There is no audio in the selection."); return }
        if (ps.size > 1) { toast("Plugins work on one clip. Select a range on one track, or tap a clip."); return }
        left = Effects.region(ps[0].clip)
        right = Effects.regionRight(ps[0].clip)
        start = ps[0].clip.start
    } else {
        val c = timeline.selClip
        if (c == null) { toast("Tap a clip or select a range first."); return }
        left = Effects.region(c)
        right = Effects.regionRight(c)
        start = c.start
    }
    if (left.isEmpty()) { toast("There is no audio to send."); return }
    intent.putExtra(PluginHost.EXTRA_START, start)
    showBusy("Sending audio to " + p.label + "...")
    Thread {
        var f: java.io.File? = null
        try {
            PluginHost.clean(this)
            f = java.io.File(PluginHost.dir(this), "input.wav")
            PluginHost.writeWav(f, left, right)
        } catch (e: Throwable) {
            f = null
        }
        val sent = f
        runOnUiThread {
            hideBusy()
            if (sent == null) { toast("Could not prepare the audio."); return@runOnUiThread }
            intent.data = PluginHost.uriFor(this, sent)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            launchPlugin(p, intent, start)
        }
    }.start()
}

internal fun MainActivity.launchPlugin(p: PluginHost.Plugin, intent: Intent, at: Double) {
    pendingPlugin = PendingPlugin(p, at)
    try {
        startActivityForResult(intent, MainActivity.REQ_PLUGIN)
    } catch (e: Exception) {
        pendingPlugin = null
        toast(p.label + " could not be opened. Is it still installed?")
    }
}

/** The plugin sent audio back. It lands on a new track so nothing in the project is replaced. */
internal fun MainActivity.pluginResult(result: Intent, uri: Uri) {
    val pp = pendingPlugin ?: return
    pendingPlugin = null
    val name = result.getStringExtra(PluginHost.EXTRA_NAME)?.takeIf { it.isNotBlank() }
        ?: (pp.plugin.label + if (pp.plugin.isEffect) " result" else "")
    importUri(uri, name, pp.at, null, true)
}

// ---- import ----

internal fun MainActivity.importFile() {
    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "audio/*"
    }
    startActivityForResult(i, MainActivity.REQ_IMPORT)
}

internal fun MainActivity.importUri(uri: Uri, nameIn: String? = null, atIn: Double? = null, target: Track? = null, forceNew: Boolean = false) {
    val name = nameIn ?: displayName(uri)
    val at = atIn ?: timeline.head
    toast("Importing")
    Thread {
        try {
            val d = AudioDecoder.decode(this, uri, SR)
            runOnUiThread {
                if (d.left.isEmpty()) toast("That file has no audio.") else {
                val firstAudio = project.end() <= 0.0
                if (firstAudio) maybeDetectTempo(d.left)
                val r = d.right
                if (r != null && prefs.alwaysMono) {
                    val m = FloatArray(d.left.size) { i -> (d.left[i] + (if (i < r.size) r[i] else 0f)) * 0.5f }
                    addClip(m, name, at, null, target, forceNew)
                } else addClip(d.left, name, at, r, target, forceNew)
            }
            }
        } catch (e: Throwable) {
            runOnUiThread { toast("That file couldn’t be decoded. Try MP3, WAV or M4A.") }
        }
    }.start()
}

/** Tempo detection for the first audio in a project, as chosen under Preferences, Music. */
internal fun MainActivity.maybeDetectTempo(pcm: FloatArray) {
    val on = when (prefs.detectTempo) {
        0 -> true
        1 -> when (prefs.workspace) { 0 -> prefs.tempoSimple; 1 -> prefs.tempoFull; else -> prefs.tempoStudio }
        else -> false
    }
    if (!on || pcm.size < SR * 6) return
    Thread {
        val t = Analyze.tempo(Analyze.envelopeOf(pcm), 0.0)
        if (t == null || t.bpm < 40.0 || t.bpm > 220.0) return@Thread
        val bpm = Math.round(t.bpm * 10.0) / 10.0
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (prefs.askMusicEachTime) {
                dlgBuilder(this).setTitle("Music detected")
                    .setMessage("This looks like music at about " + fmtBpm(bpm) + " BPM. Set the project tempo to match?")
                    .setPositiveButton("Set tempo") { _, _ -> setBpm(bpm) }
                    .setNegativeButton("Keep " + fmtBpm(project.bpm), null).show()
            } else setBpm(bpm)
        }
    }.start()
}

internal fun MainActivity.keepAccess(data: Intent, uri: Uri) {
    val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    try {
        contentResolver.takePersistableUriPermission(uri, flags)
    } catch (e: Exception) {
    }
}

// ---- projects and export ----

internal fun MainActivity.fileMenu() {
    if (recorder.active) {
        toast("Stop recording first.")
        return
    }
    if (busyDialog != null) return
    val items = arrayOf("New project", "Open project", "Save", "Save as", "Export WAV")
    dlgBuilder(this).setTitle("File").setItems(items) { _, i ->
        when (i) {
            0 -> guardUnsaved { newProject() }
            1 -> guardUnsaved { openProject() }
            2 -> saveProject(false, null)
            3 -> saveProject(true, null)
            4 -> exportWav()
        }
    }.show()
}

internal fun MainActivity.guardUnsaved(action: () -> Unit) {
    if (project.revision == savedRevision) {
        action()
        return
    }
    dlgBuilder(this)
        .setTitle("Unsaved changes")
        .setMessage("Save " + projectName + " first?")
        .setPositiveButton("Save") { _, _ -> saveProject(false, action) }
        .setNegativeButton("Discard") { _, _ -> action() }
        .setNeutralButton("Cancel", null)
        .show()
}

internal fun MainActivity.showBusy(msg: String) {
    hideBusy()
    busyDialog = dlgBuilder(this).setMessage(msg).setCancelable(false).show()
}

internal fun MainActivity.hideBusy() {
    try {
        busyDialog?.dismiss()
    } catch (e: Exception) {
    }
    busyDialog = null
}

internal fun MainActivity.resetView() {
    engine.stop()
    timeline.head = 0.0
    timeline.selClip = null
    timeline.clearRange()
    timeline.selTrack = project.tracks.firstOrNull()
    timeline.ox = 0.0
    timeline.oy = 0f
    timeline.refresh()
}

internal fun MainActivity.showTab() {
    val home = homeView ?: return
    val pane = projectPane ?: return
    pane.visibility = if (homeShown) View.GONE else View.VISIBLE
    for (w in fxWindows) w.view.visibility = if (homeShown) View.GONE else View.VISIBLE
    home.visibility = if (homeShown) View.VISIBLE else View.GONE
    tabsBar?.homeActive = homeShown
    if (homeShown) home.setItems(Recents.list(this))
    // Fade the page that just appeared in, with a small rise.
    val shown: View = if (homeShown) home else pane
    shown.alpha = 0f
    shown.translationY = 12f * resources.displayMetrics.density
    shown.animate().alpha(1f).translationY(0f).setDuration(200)
        .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
}

internal fun MainActivity.showHome() {
    if (recorder.active) {
        toast("Stop recording first.")
        return
    }
    if (engine.playing) {
        engine.stop()
        timeline.head = engine.headSeconds()
    }
    homeShown = true
    showTab()
    refreshUi()
}

internal fun MainActivity.showProject() {
    homeShown = false
    showTab()
}

internal fun MainActivity.newProject() {
    autosave.clear()
    project.replace(emptyList(), 1f, 1)
    projectUri = null
    projectName = "Untitled project"
    MetaTemplates(this).default()?.let { for ((k, v) in it) if (v.isNotBlank()) project.meta[k] = v }
    savedRevision = project.revision
    resetView()
    refreshUi()
    showProject()
}

internal fun MainActivity.openProject() {
    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
    }
    startActivityForResult(i, MainActivity.REQ_OPEN)
}

internal fun MainActivity.loadProject(uri: Uri) {
    engine.stop()
    showBusy("Opening")
    Thread {
        var loaded: LoadedProject? = null
        try {
            val input = contentResolver.openInputStream(uri) ?: throw IOException()
            loaded = input.use { ProjectFile.read(it) }
        } catch (e: Throwable) {
        }
        val result = loaded
        runOnUiThread {
            hideBusy()
            if (result == null) {
                toast("That isn’t a Concerto project, or it is damaged.")
            } else {
                autosave.clear()
                project.replace(
                    result.tracks, result.master, result.nextId,
                    result.bpm, result.grid, result.click, result.masterFx, result.masterFxOn,
                    result.beatsPerBar, result.beatUnit, result.meta,
                    result.snapUnit, result.triplets
                )
                projectUri = uri
                projectName = displayName(uri)
                savedRevision = project.revision
                resetView()
                timeline.fit()
                refreshUi()
                Recents.add(this, uri, projectName)
                showProject()
                toast("Opened")
            }
        }
    }.start()
}

internal fun MainActivity.saveProject(asNew: Boolean, then: (() -> Unit)?) {
    if (busyDialog != null) return
    val uri = projectUri
    if (asNew || uri == null) {
        afterSave = then
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, projectName + ProjectFile.EXT)
        }
        startActivityForResult(i, MainActivity.REQ_SAVE)
        return
    }
    writeProject(uri, projectName, then)
}

internal fun MainActivity.writeProject(uri: Uri, name: String, then: (() -> Unit)?) {
    val data = ProjectFile.capture(project)
    val rev = project.revision
    showBusy("Saving")
    Thread {
        var ok = false
        try {
            val tmp = File(cacheDir, "save.tmp")
            tmp.outputStream().use { ProjectFile.write(data, it) }
            val out = contentResolver.openOutputStream(uri, "wt") ?: throw IOException()
            out.use { o -> tmp.inputStream().use { it.copyTo(o) } }
            tmp.delete()
            ok = true
        } catch (e: Throwable) {
        }
        runOnUiThread {
            hideBusy()
            if (ok) {
                projectUri = uri
                projectName = name
                savedRevision = rev
                autosave.clear()
                refreshUi()
                Recents.add(this, uri, name)
                toast("Saved")
                then?.invoke()
            } else {
                toast("Couldn’t save. Try Save as.")
            }
        }
    }.start()
}

internal fun MainActivity.exportWav() {
    M4aExport.pending = false
    if (project.end() <= 0.0) {
        toast("Nothing to export yet.")
        return
    }
    if (!prefs.showExportDialog) {
        exportFmt = suggestedBits()
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/wav"
            putExtra(Intent.EXTRA_TITLE, projectName + ".wav")
        }, MainActivity.REQ_EXPORT)
        return
    }
    val items = arrayOf("16-bit PCM", "24-bit PCM", "32-bit float")
    var pick = suggestedBits()
    dlgBuilder(this).setTitle("Export WAV")
        .setSingleChoiceItems(items, pick) { _, i -> pick = i }
        .setPositiveButton("Export") { _, _ ->
            exportFmt = pick
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "audio/wav"
                putExtra(Intent.EXTRA_TITLE, projectName + ".wav")
            }
            startActivityForResult(intent, MainActivity.REQ_EXPORT)
        }
        .setNegativeButton("Cancel", null)
        .show()
}

/** The export format to preselect: the Preferences choice, but never more precise than the tracks themselves. */
internal fun MainActivity.suggestedBits(): Int {
    val formats = project.tracks.filter { !it.isLabel && it.clips.isNotEmpty() }.map { it.format }
    val most = formats.maxOrNull() ?: TrackOpts.FORMAT_FLOAT
    return minOf(prefs.exportBits, most).coerceIn(0, 2)
}

/** Renders the project to a WAV file and hands it to Android's share sheet. */
internal fun MainActivity.shareAudio() {
    if (project.end() <= 0.0) { toast("Nothing to share yet."); return }
    if (busyDialog != null) return
    val start = MetaTags.title(project.meta).ifEmpty { projectName }
    showShareDialog(this, start) { title -> doShareAudio(title) }
}

internal fun MainActivity.doShareAudio(title: String) {
    if (busyDialog != null) return
    engine.stop()
    val fmt = suggestedBits()
    val safe = title.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().take(80).ifEmpty { "audio" }
    showBusy("Preparing 0%")
    Thread {
        var name = ""
        var ok = false
        var last = -1
        try {
            val dir = PluginHost.dir(this)
            dir.listFiles()?.filter { it.name.startsWith("share-") }?.forEach { it.delete() }
            name = "share-" + System.currentTimeMillis() + "-" + safe + ".wav"
            File(dir, name).outputStream().use {
                WavExport.writeFormat(project, it, fmt) { f ->
                    val pct = (f * 100).toInt()
                    if (pct != last) {
                        last = pct
                        runOnUiThread { busyDialog?.setMessage("Preparing " + pct + "%") }
                    }
                }
            }
            ok = true
        } catch (e: Throwable) {
        }
        runOnUiThread {
            hideBusy()
            if (!ok) { toast("Couldn’t prepare the audio to share."); return@runOnUiThread }
            val uri = PluginHost.uriFor(this, File(PluginHost.dir(this), name))
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "audio/wav"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, title)
                clipData = android.content.ClipData.newRawUri(name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(Intent.createChooser(send, "Share audio"))
            } catch (e: Exception) {
                toast("No app can take this file.")
            }
        }
    }.start()
}

/** Find plugins: the window with the plugin, built-in and live effect cards. */
internal fun MainActivity.findPlugins() {
    showFindPlugins(this, { openManagePlugins() }) { }
}

internal fun MainActivity.exportTo(uri: Uri) {
    if (M4aExport.pending) {
        M4aExport.pending = false
        exportM4aTo(uri)
        return
    }
    engine.stop()
    val fmt = exportFmt
    showBusy("Exporting 0%")
    Thread {
        var ok = false
        var last = -1
        try {
            val out = contentResolver.openOutputStream(uri, "wt") ?: throw IOException()
            out.use {
                WavExport.writeFormat(project, it, fmt) { f ->
                    val pct = (f * 100).toInt()
                    if (pct != last) {
                        last = pct
                        runOnUiThread { busyDialog?.setMessage("Exporting " + pct + "%") }
                    }
                }
            }
            ok = true
        } catch (e: Throwable) {
        }
        runOnUiThread {
            hideBusy()
            toast(if (ok) "Exported" else "Couldn’t export the WAV file.")
        }
    }.start()
}

internal fun MainActivity.displayName(uri: android.net.Uri): String {
    val raw = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: "Audio"
    return raw.replace(Regex("\\.[^.]+$"), "")
}

// ---- recovery ----

internal fun MainActivity.restoreAutosave() {
    if (!autosave.exists()) return
    Thread {
        val loaded = try { autosave.load() } catch (e: Throwable) { null }
        runOnUiThread {
            if (loaded == null) {
                autosave.clear()
            } else if (project.revision == 0 && !isFinishing && !isDestroyed) {
                // Wait for the start animation to finish, so the prompt does not cover the logo.
                SplashView.whenDone {
                    if (!isFinishing && !isDestroyed) {
                        askRestore(
                            onYes = { restoreFrom(loaded) },
                            onNo = { autosave.clear() }
                        )
                    }
                }
            }
        }
    }.start()
}

internal fun MainActivity.restoreFrom(loaded: LoadedProject) {
    val prefs = getSharedPreferences("autosave", Context.MODE_PRIVATE)
    val saved = prefs.getString("uri", null)?.let { Uri.parse(it) }
    val writable = saved != null && contentResolver.persistedUriPermissions.any {
        it.uri == saved && it.isWritePermission
    }
    project.replace(
        loaded.tracks, loaded.master, loaded.nextId,
        loaded.bpm, loaded.grid, loaded.click, loaded.masterFx, loaded.masterFxOn,
        loaded.beatsPerBar, loaded.beatUnit, loaded.meta,
        loaded.snapUnit, loaded.triplets
    )
    projectUri = if (writable) saved else null
    projectName = prefs.getString("name", null) ?: "Untitled project"
    savedRevision = -1
    resetView()
    timeline.fit()
    refreshUi()
    showProject()
    toast("Restored your unsaved work.")
}

/** The "previous session quit unexpectedly" prompt, shown over the Home tab. */
internal fun MainActivity.askRestore(onYes: () -> Unit, onNo: () -> Unit) {
    val dlg = Dialog(this)
    dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
    dlg.setCancelable(false)

    fun button(label: String, fill: Int, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 14f
        setTextColor(C.onFill(fill))
        gravity = Gravity.CENTER
        background = RippleDrawable(
            ColorStateList.valueOf(0x33FFFFFF),
            GradientDrawable().apply {
                setColor(fill)
                cornerRadius = dp(4).toFloat()
            },
            null
        )
        setOnClickListener {
            dlg.dismiss()
            onClick()
        }
    }

    val buttons = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(button("Yes", C.ACC, onYes), lp(0, dp(40), 1f))
        addView(button("No", C.m(0xFF4A5163.toInt()), onNo), lp(0, dp(40), 1f).apply { marginStart = dp(12) })
    }
    val card = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(24), dp(24), dp(24))
        background = GradientDrawable().apply {
            setColor(C.PANEL)
            setStroke(dp(1), C.LINE)
            cornerRadius = dp(6).toFloat()
        }
        addView(tv(16f, C.TEXT, true).apply { text = "The previous session quit unexpectedly." })
        addView(
            tv(14f, C.TEXT).apply { text = "Do you want to restore the session?" },
            lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) }
        )
        addView(buttons, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })
    }
    dlg.setContentView(card)
    dlg.window?.apply {
        setBackgroundDrawable(ColorDrawable(0))
        setLayout(minOf(dp(360), resources.displayMetrics.widthPixels - dp(32)), ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    dlg.show()
    // A dialog window brings the system bars back unless it hides them too.
    if (fullscreen) dlg.window?.let { applyFullscreen(it) }
}
