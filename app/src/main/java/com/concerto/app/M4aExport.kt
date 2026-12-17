package com.concerto.app

import android.content.Intent
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Export to M4A (AAC), a small file that podcast hosts, YouTube and phones all accept.
 * It uses Android's own AAC encoder, so no extra library is needed.
 * The project is first rendered to a temporary 16-bit WAV, then encoded.
 */
object M4aExport {
    /** Set when the next file the user picks should be written as M4A instead of WAV. */
    @Volatile var pending = false
    @Volatile var kbps = 128
    @Volatile var mono = false

    private fun le16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, o: Int): Long = le16(b, o).toLong() or (le16(b, o + 2).toLong() shl 16)

    /** Encodes a 16-bit PCM WAV file into an AAC M4A file. */
    fun encode(wav: File, out: File, kbps: Int, mono: Boolean, progress: (Double) -> Unit) {
        RandomAccessFile(wav, "r").use { raf ->
            val len = raf.length()
            var channels = 2
            var rate = 44100
            var dataPos = -1L
            var dataLen = 0L
            var pos = 12L
            val h = ByteArray(8)
            while (pos + 8 <= len) {
                raf.seek(pos)
                raf.readFully(h)
                val id = String(h, 0, 4, Charsets.US_ASCII)
                val size = le32(h, 4)
                if (id == "fmt ") {
                    val f = ByteArray(16)
                    raf.readFully(f)
                    channels = le16(f, 2)
                    rate = le32(f, 4).toInt()
                } else if (id == "data") {
                    dataPos = pos + 8
                    dataLen = minOf(size, len - dataPos)
                    break
                }
                pos += 8 + size + (size and 1L)
            }
            if (dataPos < 0 || channels < 1 || channels > 2) throw IOException("Unreadable WAV")

            val outCh = if (mono) 1 else channels
            val frameIn = channels * 2
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, outCh)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            format.setInteger(MediaFormat.KEY_BIT_RATE, kbps * 1000)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)

            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            val mux = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var track = -1
            var started = false
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                val info = MediaCodec.BufferInfo()
                val totalFrames = dataLen / frameIn
                var remaining = totalFrames
                var fed = 0L
                var inDone = false
                var outDone = false
                val raw = ByteArray(4096 * frameIn)
                raf.seek(dataPos)
                while (!outDone) {
                    if (!inDone) {
                        val ii = codec.dequeueInputBuffer(10000)
                        if (ii >= 0) {
                            val buf = codec.getInputBuffer(ii)!!
                            buf.clear()
                            val pts = fed * 1000000L / rate
                            val want = minOf(4096L, remaining, (buf.capacity() / (outCh * 2)).toLong())
                            if (want <= 0L) {
                                codec.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inDone = true
                            } else {
                                val nf = want.toInt()
                                raf.readFully(raw, 0, nf * frameIn)
                                if (mono && channels == 2) {
                                    for (f in 0 until nf) {
                                        val l = (raw[f * 4].toInt() and 0xFF) or (raw[f * 4 + 1].toInt() shl 8)
                                        val r = (raw[f * 4 + 2].toInt() and 0xFF) or (raw[f * 4 + 3].toInt() shl 8)
                                        val m = (l + r) / 2
                                        buf.put((m and 0xFF).toByte())
                                        buf.put(((m shr 8) and 0xFF).toByte())
                                    }
                                } else {
                                    buf.put(raw, 0, nf * frameIn)
                                }
                                codec.queueInputBuffer(ii, 0, nf * outCh * 2, pts, 0)
                                fed += nf
                                remaining -= nf
                                progress(fed.toDouble() / maxOf(1L, totalFrames))
                            }
                        }
                    }
                    val oi = codec.dequeueOutputBuffer(info, 10000)
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = mux.addTrack(codec.outputFormat)
                        mux.start()
                        started = true
                    } else if (oi >= 0) {
                        val ob = codec.getOutputBuffer(oi)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && started) {
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            mux.writeSampleData(track, ob, info)
                        }
                        codec.releaseOutputBuffer(oi, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                    }
                }
                if (!started) throw IOException("Nothing was encoded")
            } finally {
                try { codec.stop() } catch (e: Exception) { }
                try { codec.release() } catch (e: Exception) { }
                try { if (started) mux.stop() } catch (e: Exception) { }
                try { mux.release() } catch (e: Exception) { }
            }
        }
    }
}

/** File menu: Export M4A. Asks for the quality, then for where to save the file. */
internal fun MainActivity.exportM4a() {
    if (project.end() <= 0.0) {
        toast("Nothing to export yet.")
        return
    }
    val items = arrayOf(
        "Stereo, 128 kbps (music or voice)",
        "Stereo, 192 kbps (best quality)",
        "Mono, 96 kbps (voice, small file)",
        "Mono, 64 kbps (voice, smallest file)"
    )
    var pick = 2
    dlgBuilder(this).setTitle("Export M4A")
        .setSingleChoiceItems(items, pick) { _, i -> pick = i }
        .setPositiveButton("Export") { _, _ ->
            M4aExport.kbps = intArrayOf(128, 192, 96, 64)[pick]
            M4aExport.mono = pick >= 2
            M4aExport.pending = true
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "audio/mp4"
                putExtra(Intent.EXTRA_TITLE, projectName + ".m4a")
            }
            startActivityForResult(intent, MainActivity.REQ_EXPORT)
        }
        .setNegativeButton("Cancel", null)
        .show()
}

/** Called by exportTo when the chosen file should get M4A. */
internal fun MainActivity.exportM4aTo(uri: Uri) {
    engine.stop()
    val kbps = M4aExport.kbps
    val mono = M4aExport.mono
    showBusy("Exporting 0%")
    Thread {
        var ok = false
        var last = -1
        val wav = File(cacheDir, "m4a-source.wav")
        val m4a = File(cacheDir, "m4a-output.m4a")
        fun report(p: Double) {
            val pct = (p * 100).toInt().coerceIn(0, 100)
            if (pct != last) {
                last = pct
                runOnUiThread { busyDialog?.setMessage("Exporting " + pct + "%") }
            }
        }
        try {
            wav.outputStream().use {
                WavExport.writeFormat(project, it, 0) { f -> report(f * 0.4) }
            }
            M4aExport.encode(wav, m4a, kbps, mono) { f -> report(0.4 + f * 0.55) }
            val os = contentResolver.openOutputStream(uri, "wt") ?: throw IOException()
            os.use { o -> m4a.inputStream().use { it.copyTo(o) } }
            ok = true
        } catch (e: Throwable) {
        }
        wav.delete()
        m4a.delete()
        runOnUiThread {
            hideBusy()
            toast(if (ok) "Exported" else "Couldn't export the M4A file.")
        }
    }.start()
}
