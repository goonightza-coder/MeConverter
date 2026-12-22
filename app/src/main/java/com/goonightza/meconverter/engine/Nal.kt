package com.goonightza.meconverter.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Diag
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale

/**
 * Reads an HEVC file's structure (no picture is decoded): which samples carry parameter sets (VPS/SPS/PPS) after a
 * slice of the same picture, and whether those are the same as the ones in the file's header.
 *
 * 3.14, OnePlus 10T: the phone's HEVC encoder splits each picture into several slices and now and then puts a PPS
 * between them. Phones' own players do not mind; FFmpeg (and players built on it) says "PPS changed between slices",
 * drops the rest of the picture, and what is left shows green. When those PPS are the same as the header's, taking the
 * in-band copies out changes no picture at all.
 */
object Nal {
    class Rep(val hevc: Boolean, val samples: Int, val midAu: Int, val midSame: Int, val midDiff: Int, val inbandDiff: Int,
              val maxSlices: Int, val firstMidS: Double) {
        val clean get() = midAu == 0
        /** Every in-band parameter set is a copy of the header's: they can all go. */
        val strippable get() = hevc && midAu > 0 && midDiff == 0 && inbandDiff == 0
        fun text() = if (!hevc) "not HEVC" else "$samples pictures · up to $maxSlices slices a picture · $midAu with a parameter set between slices" +
            (if (midAu > 0) String.format(Locale.US, " (first at %.1fs) · %d same as the header, %d different", firstMidS, midSame, midDiff) else "") +
            (if (inbandDiff > 0) " · $inbandDiff in-band sets differ from the header" else "")
    }

    fun scan(f: File): Rep? = scan { it.setDataSource(f.path) }
    fun scan(ctx: Context, uri: Uri): Rep? = scan { it.setDataSource(ctx, uri, null) }

    private fun scan(open: (MediaExtractor) -> Unit): Rep? {
        val ex = MediaExtractor()
        try {
            open(ex)
            val vt = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return null
            val fmt = ex.getTrackFormat(vt)
            if (fmt.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_VIDEO_HEVC) return Rep(false, 0, 0, 0, 0, 0, 0, 0.0)
            ex.selectTrack(vt)
            // the header's parameter sets
            val header = HashSet<String>()
            for (k in listOf("csd-0", "csd-1", "csd-2")) fmt.getByteBuffer(k)?.let { b -> val a = ByteArray(b.remaining()); b.duplicate().get(a); units(a, a.size) { s, e -> header.add(key(a, s, e)) } }
            var buf = ByteBuffer.allocate(4 shl 20)
            var samples = 0; var midAu = 0; var midSame = 0; var midDiff = 0; var inbandDiff = 0; var maxSlices = 0; var firstMid = -1.0
            while (true) {
                val size = try { ex.readSampleData(buf, 0) } catch (_: IllegalArgumentException) { buf = ByteBuffer.allocate(buf.capacity() * 2); continue }
                if (size < 0) break
                val a = if (buf.hasArray()) buf.array() else ByteArray(size).also { buf.get(it, 0, size) }
                var slices = 0; var mid = false
                units(a, size) { s, e ->
                    val type = (a[s].toInt() shr 1) and 0x3f
                    if (type < 32) slices++
                    else if (type in 32..34) {
                        val same = key(a, s, e) in header
                        if (!same) inbandDiff++
                        if (slices > 0) { mid = true; if (same) midSame++ else midDiff++ }
                    }
                }
                if (mid) { midAu++; if (firstMid < 0) firstMid = ex.sampleTime / 1e6 }
                maxSlices = maxOf(maxSlices, slices); samples++
                buf.clear()
                if (!ex.advance()) break
            }
            return Rep(true, samples, midAu, midSame, midDiff, inbandDiff, maxSlices, firstMid)
        } catch (e: Throwable) { CrashLog.record(e, "nal"); return null } finally { ex.release() }
    }

    /** The NAL units of a sample: start codes (what MediaExtractor gives) or 4-byte lengths. Trailing zeros left out. */
    private inline fun units(a: ByteArray, n: Int, each: (Int, Int) -> Unit) {
        if (n >= 4 && a[0].toInt() == 0 && a[1].toInt() == 0 && (a[2].toInt() == 1 || (a[2].toInt() == 0 && a[3].toInt() == 1))) {
            var i = 0; var start = -1
            while (i + 2 < n) {
                if (a[i].toInt() == 0 && a[i + 1].toInt() == 0 && a[i + 2].toInt() == 1) {
                    if (start >= 0) each(start, trim(a, start, i))
                    i += 3; start = i
                } else i++
            }
            if (start in 0 until n) each(start, trim(a, start, n))
        } else {
            var i = 0
            while (i + 4 <= n) {
                val len = ((a[i].toInt() and 0xff) shl 24) or ((a[i + 1].toInt() and 0xff) shl 16) or ((a[i + 2].toInt() and 0xff) shl 8) or (a[i + 3].toInt() and 0xff)
                if (len <= 0 || i + 4 + len > n) break
                each(i + 4, i + 4 + len); i += 4 + len
            }
        }
    }
    private fun trim(a: ByteArray, s: Int, e0: Int): Int { var e = e0; while (e > s + 1 && a[e - 1].toInt() == 0) e--; return e }
    private fun key(a: ByteArray, s: Int, e: Int) = String(a, s, e - s, Charsets.ISO_8859_1)

    /**
     * Takes the in-band parameter sets out of [inp] into [out] (picture data copied as it is), only when every one of them
     * is a copy of the header's; the result must read clean. Returns false (and leaves [out] absent) otherwise.
     */
    suspend fun strip(inp: File, out: File, step: String = "ps_strip"): Boolean {
        out.delete()
        val r = Ff.run(listOf("-hide_banner", "-nostdin", "-y", "-i", inp.path, "-map", "0", "-c", "copy",
            "-bsf:v", "filter_units=remove_types=32|33|34", "-tag:v", "hvc1", "-movflags", "+faststart", out.path), step)
        if (!r.ok || out.length() < inp.length() / 2) { out.delete(); Diag.count("nal.strip_failed"); return false }
        val chk = scan(out)
        if (chk == null || !chk.clean || chk.samples == 0) { out.delete(); Diag.count("nal.strip_unclean"); return false }
        return true
    }
}
