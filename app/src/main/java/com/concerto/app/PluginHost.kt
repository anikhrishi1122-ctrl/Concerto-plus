package com.concerto.app

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Concerto plugins are separate apps. A plugin app has an activity that answers the action ACTION, and Concerto
 * finds it, starts it and takes the audio it sends back. See PLUGINS.md for the details a plugin author needs.
 */
object PluginHost {
    const val ACTION = "com.concerto.action.PLUGIN"
    /** Meta-data on the plugin's activity. "generator" makes audio from nothing, "effect" changes audio Concerto sends. */
    const val META_TYPE = "com.concerto.plugin.type"
    const val META_DESC = "com.concerto.plugin.description"

    const val EXTRA_MODE = "com.concerto.extra.MODE"
    const val EXTRA_BPM = "com.concerto.extra.BPM"
    const val EXTRA_START = "com.concerto.extra.START"
    const val EXTRA_RATE = "com.concerto.extra.SAMPLE_RATE"
    const val EXTRA_NAME = "com.concerto.extra.NAME"


    class Plugin(
        val label: String, val pkg: String, val cls: String, val type: String, val desc: String,
        /** True for a plugin that ships inside Concerto. It needs no install and no trust step. */
        val builtin: Boolean = false,
    ) {
        val isEffect: Boolean get() = type == "effect"
    }

    private const val OWN = "com.concerto.app"

    /** Generators that ship inside Concerto. They answer the same contract as separate plugin apps. */
    private val BUILTIN = listOf(
        Plugin("Piano Roll", OWN, "$OWN.pianoroll.PluginActivity", "generator", "Piano roll with a built-in synth", true),
        Plugin("Step Sequencer", OWN, "$OWN.stepseq.PluginActivity", "generator", "Step sequencer with 808 drums and keys", true),
    )

    /** Plugins that are installed now. Ones switched off in Manage plugins are left out unless all is true. */
    fun list(act: Activity, all: Boolean = false): List<Plugin> {
        val pm = act.packageManager
        val found = ArrayList<android.content.pm.ResolveInfo>()
        // Ask with and without the DEFAULT category so a plugin is found either way.
        for (q in listOf(Intent(ACTION).addCategory(Intent.CATEGORY_DEFAULT), Intent(ACTION))) {
            try {
                found.addAll(pm.queryIntentActivities(q, PackageManager.GET_META_DATA or PackageManager.MATCH_ALL))
            } catch (e: Exception) {
            }
        }
        val out = ArrayList<Plugin>()
        val seen = HashSet<String>()
        for (ri in found) {
            val ai = ri.activityInfo ?: continue
            if (ai.packageName == act.packageName || !ai.exported) continue
            if (!seen.add(ai.packageName + "/" + ai.name)) continue
            val meta = ai.metaData
            val type = if (meta?.getString(META_TYPE) == "effect") "effect" else "generator"
            val label = ri.loadLabel(pm).toString()
            val p = Plugin(label, ai.packageName, ai.name, type, meta?.getString(META_DESC) ?: "")
            if (all || (isTrusted(act, p.pkg) && FxDefs.enabled(act, p.label))) out.add(p)
        }
        for (b in BUILTIN) if (all || FxDefs.enabled(act, b.label)) out.add(b)
        out.sortBy { it.label.lowercase() }
        return out
    }

    private const val TRUST_KEY = "plugtrust"

    /** A detected plugin is only used after the person trusts it in Find plugins. */
    fun isTrusted(ctx: Context, pkg: String): Boolean =
        pkg == ctx.packageName || pkg in (ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getStringSet(TRUST_KEY, emptySet()) ?: emptySet())

    fun setTrusted(ctx: Context, pkg: String, on: Boolean) {
        val sp = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE)
        val set = HashSet(sp.getStringSet(TRUST_KEY, emptySet()) ?: emptySet())
        if (on) set.add(pkg) else set.remove(pkg)
        sp.edit().putStringSet(TRUST_KEY, set).apply()
    }

    fun intentFor(p: Plugin): Intent = Intent(ACTION).setClassName(p.pkg, p.cls)

    fun dir(ctx: Context): File = File(ctx.cacheDir, "plugin").apply { mkdirs() }

    fun uriFor(ctx: Context, f: File): Uri =
        Uri.Builder().scheme("content").authority(ctx.packageName + ".pluginfiles").appendPath(f.name).build()

    /** Removes files left from earlier sends. */
    fun clean(ctx: Context) {
        dir(ctx).listFiles()?.forEach { it.delete() }
    }

    /** Writes 16-bit PCM, mono when right is null. */
    fun writeWav(file: File, left: FloatArray, right: FloatArray?) {
        val ch = if (right != null) 2 else 1
        val n = left.size
        val dataLen = n * ch * 2
        BufferedOutputStream(file.outputStream(), 1 shl 16).use { o ->
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt(36 + dataLen).put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(ch.toShort())
            h.putInt(SR).putInt(SR * ch * 2).putShort((ch * 2).toShort()).putShort(16)
            h.put("data".toByteArray()).putInt(dataLen)
            o.write(h.array())
            val chunk = ByteBuffer.allocate(8192 * ch * 2).order(ByteOrder.LITTLE_ENDIAN)
            var i = 0
            while (i < n) {
                chunk.clear()
                val end = minOf(n, i + 8192)
                for (k in i until end) {
                    chunk.putShort((left[k].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                    if (right != null) {
                        val r = if (k < right.size) right[k] else 0f
                        chunk.putShort((r.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                    }
                }
                o.write(chunk.array(), 0, chunk.position())
                i = end
            }
        }
    }
}

/**
 * Lets a plugin read the audio Concerto sends it from Concerto's cache.
 * Read only, one folder, and only for apps that Concerto gave a temporary grant to.
 */
class PluginFiles : ContentProvider() {
    override fun onCreate() = true

    private fun fileFor(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException()
        val dir = PluginHost.dir(ctx).canonicalFile
        val f = File(dir, uri.lastPathSegment ?: throw FileNotFoundException()).canonicalFile
        if (f.parentFile != dir || !f.exists()) throw FileNotFoundException()
        return f
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r") throw SecurityException("Read only")
        return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        val f = try { fileFor(uri) } catch (e: Exception) { return null }
        val c = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        // Shared audio is stored as share-<time>-<title>.wav; the app that receives it sees just the title.
        c.addRow(arrayOf<Any>(f.name.replace(Regex("^share-\\d+-"), ""), f.length()))
        return c
    }

    override fun getType(uri: Uri): String? {
        uri.lastPathSegment ?: return null
        return "audio/wav"
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}
