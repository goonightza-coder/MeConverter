package com.goonightza.meconverter.engine

import android.media.MediaExtractor
import android.media.MediaFormat
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.appCtx
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 3.26: is the new file its original? Whatever goes wrong while converting, in the end the new file differs from its
 * original in its picture, its timing, its sound, its length, its colours or shape, or it does not play. So these six are
 * checked, not the causes. Here: the timing and the sound (the rest is in Quality and Convert.verify).
 */
object Clock {
    /** Emulator test only: an original whose readers hold its pictures back for this long after every jump (ms). */
    @Volatile var testHoldMs = 0L
    /** … and its keyframes (µs): reading on over one of them puts the pictures right (nothing else does). */
    @Volatile var testKeys = LongArray(0)
    /** Emulator test only: how late the picture at [atMs] comes when reading began at [fromMs]. */
    fun held(fromMs: Long, atMs: Long): Long = if (testHoldMs == 0L || atMs <= 0 || testKeys.any { it / 1000 > fromMs && it / 1000 <= atMs }) 0L else testHoldMs
    private fun sec(us: Long) = String.format(Locale.US, "%.6f", us / 1e6)

    /**
     * When (µs) FFmpeg says the keyframe at or before [us] is shown. Android's reading and FFmpeg's can differ by a few
     * frames (hidden starts, several edits in one file). The pieces were placed by Android's times while the sound, the
     * checks and players go by the file's own edits: every later scene came a little early or late (OnePlus 10T, 3.25).
     */
    suspend fun keyAt(src: String, us: Long, fps: Float): Long? {
        val at = if (us <= 0) 0L else us + (250_000 / fps.coerceAtLeast(1f)).toLong()
        val r = Ff.run(listOf("-hide_banner", "-nostdin", "-nostats") + (if (at > 0) listOf("-noaccurate_seek", "-ss", sec(at)) else emptyList()) +
            listOf("-threads", "1", "-i", src, "-an", "-sn", "-dn", "-frames:v", "1", "-vf", "scale=64:36,showinfo", "-f", "null", "-"), "clock", keepLines = 80)
        return Regex("pts_time:(-?[0-9.]+)").find(r.tail)?.groupValues?.get(1)?.toDoubleOrNull()?.let { at + (it * 1e6).toLong() + (if (at > 0) testHoldMs * 1000 else 0L) }
    }

    /** How the pieces have to be placed: their starts in the file's own time, when its first picture is shown, and Android's lead. */
    class Line(val b: List<Long>, val lead: Long, val by: List<Long>, /** parts are left out in the middle: only one pass follows them */ val whole: Boolean = false)

    /** null = both readings agree (nearly every file: four short looks). */
    suspend fun line(src: String, b: List<Long>, fps: Float): Line? {
        val half = (500_000 / fps.coerceAtLeast(1f)).toLong()
        val lead = (keyAt(src, 0, fps) ?: return null).let { if (it < half / 2) 0L else it }
        val n = b.size; val at = HashMap<Int, Long>()
        for (k in listOf(1, n / 2, n - 1).distinct().filter { it in 1 until n }) at[k] = b[k] - (keyAt(src, b[k], fps) ?: return null)
        if (lead == 0L && at.values.all { abs(it) < 3_000 }) return null
        if (at.isNotEmpty() && at.values.max() - at.values.min() > 100_000) { Diag.count("clock.edited"); return Line(listOf(0L), lead, listOf(0L), whole = true) }
        // not the same everywhere: every piece on its own
        if (at.isNotEmpty() && at.values.max() - at.values.min() > 3_000) for (k in 1 until n) if (k !in at) at[k] = b[k] - (keyAt(src, b[k], fps) ?: return null)
        val same = at.values.firstOrNull() ?: 0L
        val by = b.indices.map { if (it == 0) 0L else at[it] ?: same }
        val nb = b.indices.map { if (it == 0) 0L else b[it] - by[it] }
        if (nb.zipWithNext().any { (x, y) -> y <= x }) return null
        Diag.count("clock.moved"); Diag.note("clock", String.format(Locale.US, "first picture at %d ms · Android reads %d to %d ms later than the file's own time", lead / 1000, by.drop(1).minOrNull()?.div(1000) ?: 0, by.drop(1).maxOrNull()?.div(1000) ?: 0))
        return Line(nb, lead, by)
    }

    /** The picture track's edits: how many show something (1 = an ordinary .mp4, 0 = none or another kind of file), and for how long in all (µs). */
    fun shown(path: String): Pair<Int, Long> = try { java.io.RandomAccessFile(path, "r").use { r ->
        val len = r.length(); var budget = 4000; var scale = 0L; var here = 0 to 0L; var video = false; var found = 0 to 0L
        fun walk(from: Long, to: Long) { var p = from
            while (p + 8 <= to && budget-- > 0) { r.seek(p); var n = r.readInt().toLong() and 0xffffffffL; val t = ByteArray(4).also { r.readFully(it) }.toString(Charsets.ISO_8859_1); var h = 8L
                if (n == 1L) { n = r.readLong(); h = 16L } else if (n == 0L) n = to - p
                if (n < h) return
                when (t) {
                    "moov", "edts", "mdia" -> walk(p + h, minOf(p + n, to))
                    "trak" -> { here = 0 to 0L; video = false; walk(p + h, minOf(p + n, to)); if (video && here.first > found.first) found = here }
                    "mvhd" -> { r.seek(p + h); val v = r.readInt() ushr 24; r.seek(p + h + (if (v == 1) 20 else 12)); scale = r.readInt().toLong() and 0xffffffffL }
                    "hdlr" -> { r.seek(p + h + 8); if (ByteArray(4).also { r.readFully(it) }.toString(Charsets.ISO_8859_1) == "vide") video = true }
                    "elst" -> { r.seek(p + h); val v = r.readInt() ushr 24; val c = r.readInt().coerceIn(0, 1000); var k = 0; var sum = 0L
                        repeat(c) { val d = if (v == 1) r.readLong() else r.readInt().toLong() and 0xffffffffL; val m = if (v == 1) r.readLong() else r.readInt().toLong(); r.readInt(); if (m >= 0) { k++; sum += d } }; here = k to sum } }
                p += n } }
        walk(0, len); found.first to (if (scale > 0) found.second * 1_000_000 / scale else 0L) } } catch (_: Throwable) { 0 to 0L }
    fun edits(path: String): Int = shown(path).first

    private fun times(f: String): LongArray? { val ex = MediaExtractor()
        return try { ex.setDataSource(f)
            val v = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }; ex.selectTrack(v)
            val l = ArrayList<Long>(4096); while (ex.sampleTime >= 0) { l.add(ex.sampleTime); if (!ex.advance()) break }
            l.sort(); LongArray(l.size) { l[it] } } catch (_: Throwable) { null } finally { ex.release() } }

    /** A piece's frames against the same frames of the original (times only, nothing decoded). null = all in time. */
    fun fault(piece: File, want: LongArray, fps: Float): String? {
        val got = times(piece.path) ?: return "unreadable"; if (got.isEmpty() || want.isEmpty()) return "empty"
        val w = want.sortedArray(); val half = (500_000 / fps.coerceAtLeast(1f)).toLong()
        var i = 0; var worst = 0L
        for (g in got) { val t = g - got[0]
            while (i + 1 < w.size && abs(w[i + 1] - w[0] - t) <= abs(w[i] - w[0] - t)) i++
            worst = maxOf(worst, abs(w[i] - w[0] - t)) }
        if (worst > half) return "a frame ${worst / 1000} ms off"
        if (w.size - got.size > maxOf(3, w.size / 50)) return "${got.size} of ${w.size} frames"
        return null
    }
}

/** Where a moment of the new file is in the original. */
object Align {
    /** ms = original's time minus the new file's; same = that moment is there and nothing else fits better. */
    sealed interface Found
    class At(val ms: Long, val best: Double, val here: Double, val worst: Double) : Found
    /** The picture hardly moves (it is there, when exactly cannot be told); nothing like it within reach. */
    object Still : Found
    object Nowhere : Found
    private val names = java.util.concurrent.atomic.AtomicInteger(0)
    /** What the last look that found nothing saw, for the report. */
    val lastSay = java.util.concurrent.atomic.AtomicReference("")
    private const val W = 64; private const val H = 36; private const val RATE = 60

    private suspend fun grab(f: String, ms: Long, len: Long, pre: String, rate: Int, runUp: Long = 0): Array<IntArray>? {
        val out = File(appCtx.cacheDir, "align_${names.incrementAndGet()}.mov"); out.delete()   // two can run at the same time
        try {
            val r = Ff.run(listOf("-hide_banner", "-nostdin", "-nostats", "-y", "-threads", "2", "-ss", String.format(Locale.US, "%.3f", (ms - runUp) / 1000.0), "-t", String.format(Locale.US, "%.3f", (len + runUp) / 1000.0), "-i", f,
                "-an", "-sn", "-dn", "-vf", (if (runUp > 0) String.format(Locale.US, "trim=start=%.3f,setpts=PTS-%.3f/TB,", runUp / 1000.0, runUp / 1000.0) else "") + pre + "scale=$W:$H:flags=area,format=gray,fps=$rate:start_time=0", "-c:v", "rawvideo", "-f", "mov", out.path), "align")
            if (!r.ok) return null
            val (at, n) = mdat(out) ?: return null; val k = (n / (W * H)).toInt(); if (k < 10) return null
            val b = ByteArray(k * W * H); java.io.RandomAccessFile(out, "r").use { it.seek(at); it.readFully(b) }
            return Array(k) { i -> IntArray(W * H) { b[i * W * H + it].toInt() and 255 } }
        } finally { out.delete() }
    }
    /** Where the plain data lies in a .mov (position, length). */
    internal fun mdat(f: File): Pair<Long, Long>? = java.io.RandomAccessFile(f, "r").use { r -> var p = 0L; val len = r.length()
        while (p + 8 <= len) { r.seek(p); var n = r.readInt().toLong() and 0xffffffffL; val t = ByteArray(4).also { r.readFully(it) }.toString(Charsets.US_ASCII); var h = 8L
            if (n == 1L) { n = r.readLong(); h = 16L }
            if (t == "mdat") return (p + h) to (if (n == 0L) len - p - h else n - h)
            if (n < 8) return null; p += n }
        null }

    /**
     * Compares 1.2 s of both, small and grey, at every shift of up to half a second (sixtieths of a second), both on the
     * files' own clocks. null = cannot tell (a still picture, or nothing fits). [wide]: up to 8 s either way, coarser.
     */
    suspend fun at(src: String, out: String, crop: Crop?, ms: Long, wide: Boolean = false): At? = look(src, out, crop, ms, wide) as? At
    /** [runUp]: the original is read from this much earlier and the time until then thrown away (ms). */
    suspend fun look(src: String, out: String, crop: Crop?, ms: Long, wide: Boolean = false, srcMs: Long = ms, runUp: Long = 0): Found? {
        val rate = if (wide) 15 else RATE; val len = if (wide) 3_000L else 1_200L; val room = minOf(if (wide) 8_000L else 700L, srcMs)
        val pre = crop?.let { "crop=${it.w}:${it.h}:${it.x}:${it.y}," } ?: ""
        val a = grab(out, ms, len, "", rate) ?: return null
        val s = grab(src, srcMs - room, len + room + (if (wide) 8_000L else 700L), pre, rate, minOf(runUp, srcMs - room)) ?: return null
        val m = minOf(a.size, (len * rate / 1000).toInt() - 2); val zero = (room * rate / 1000).toInt()
        val e = ArrayList<Double>()
        for (k in 0..(s.size - m)) { var sum = 0L; for (i in 0 until m) { val x = s[k + i]; val y = a[i]; for (q in x.indices) { val d = x[q] - y[q]; sum += d * d } }; e.add(sum.toDouble() / m / (W * H)) }
        if (zero >= e.size) return null
        val best = e.indices.minByOrNull { e[it] } ?: return null; val eb = e[best].coerceAtLeast(0.05)
        val r = At(Math.round((best - zero) * 1000.0 / rate), eb, e[zero], e.max())
        // a still picture fits everywhere; nothing like it anywhere fits nowhere
        if (eb > 400) {
            // 3.28: no shift fits. Two good films do that too (a good clip was called broken): a shaky 60 fps one made at 30 fps
            // shows every other picture, and one without colour notes comes out with other brightness numbers (it looks the
            // same on screen). So each picture is looked for by itself, by its shapes: half of them found = it is there.
            // A good one is alike to 0.98, a half green one to 0.57, another film to 0.2
            fun norm(x: IntArray): FloatArray { val m0 = x.average(); val sd = sqrt(x.sumOf { (it - m0) * (it - m0) } / x.size).coerceAtLeast(1.0); return FloatArray(x.size) { ((x[it] - m0) / sd).toFloat() } }
            val sn = s.map { norm(it) }; var found = 0
            for (i in 0 until m) { val y = norm(a[i]); if (sn.any { x -> var sum = 0f; for (q in x.indices) sum += x[q] * y[q]; sum > 0.9f * x.size }) found++ }
            lastSay.set("best %.0f, %d of %d pictures found".format(Locale.US, eb, found, m))
            if (found * 2 >= m) { com.goonightza.meconverter.core.Diag.count("align.one_by_one"); return Still }
            return Nowhere
        }
        if (r.worst < eb * 1.6) return Still
        return if (abs(best - zero) <= 1) At(0, eb, r.here, r.worst) else if (r.here < eb * 1.15) Still else r
    }
}

/** The new file's sound against the original's: is it there, the same, and in time? */
object Sound {
    class Look(val places: Int, val wrong: Int, val ms: Long, val text: String)
    private suspend fun loud(f: String, ms: Long): DoubleArray? {
        val out = File(appCtx.cacheDir, "sound_${System.nanoTime()}.mov"); out.delete()
        try {
            val r = Ff.run(listOf("-hide_banner", "-nostdin", "-nostats", "-y", "-ss", String.format(Locale.US, "%.3f", ms / 1000.0), "-t", "6", "-i", f, "-vn", "-sn", "-dn", "-map", "0:a:0",
                "-af", "aresample=8000:async=1:first_pts=0,aformat=sample_fmts=s16:channel_layouts=mono", "-c:a", "pcm_s16le", "-f", "mov", out.path), "sound")
            if (!r.ok) return null
            val (at, n) = Align.mdat(out) ?: return DoubleArray(0); val b = ByteArray(n.toInt().coerceAtMost(200_000)); java.io.RandomAccessFile(out, "r").use { it.seek(at); it.readFully(b) }
            // loudness every 10 ms
            return DoubleArray(b.size / 160) { i -> var s = 0.0; for (k in 0 until 80) { val o = i * 160 + k * 2; val v = ((b[o + 1].toInt() shl 8) or (b[o].toInt() and 255)).toDouble(); s += v * v }; Math.log10(sqrt(s / 80) + 10) }
        } finally { out.delete() }
    }
    private fun like(a: DoubleArray, b: DoubleArray, lag: Int): Double { var n = 0; var sa = 0.0; var sb = 0.0; var aa = 0.0; var bb = 0.0; var ab = 0.0
        for (i in a.indices) { val j = i + lag; if (j !in b.indices) continue; n++; sa += a[i]; sb += b[j]; aa += a[i] * a[i]; bb += b[j] * b[j]; ab += a[i] * b[j] }
        if (n < 100) return 0.0; val va = aa / n - sa * sa / n / n; val vb = bb / n - sb * sb / n / n
        return if (va < 1e-6 || vb < 1e-6) 0.0 else (ab / n - sa * sb / n / n) / sqrt(va * vb) }

    /** Three places of six seconds. A place says something only when the original's loudness moves there. */
    suspend fun check(src: String, out: String, durMs: Long): Look? {
        var said = 0; var wrong = 0; val lags = ArrayList<Long>(); val text = ArrayList<String>()
        for (ms in (if (durMs < 20_000) listOf(0L) else listOf(durMs / 8, durMs / 2, durMs * 7 / 8 - 6_000)).map { it.coerceAtLeast(0) }.distinct()) {
            val s = loud(src, ms) ?: continue; val o = loud(out, ms) ?: return Look(1, 1, 0, "cannot be read")
            if (s.size < 100) continue
            val m = s.average(); val sd = sqrt(s.sumOf { (it - m) * (it - m) } / s.size); if (sd < 0.08) {
                // even sound: only gone or not
                if (m > 1.8 && (o.size < s.size / 2 || o.average() < m - 1.0)) { said++; wrong++; text.add("${ms / 1000}s gone") }; continue }
            said++
            val best = (-60..60).maxByOrNull { like(o, s, it) } ?: 0; val c = like(o, s, best)
            if (c < 0.6 || o.size < s.size * 3 / 4) { wrong++; text.add("${ms / 1000}s not alike (%.2f)".format(Locale.US, c)) }
            else { lags.add(best * 10L); if (abs(best) > 6) wrong++; text.add("${ms / 1000}s ${best * 10} ms") }
        }
        return if (said == 0) null else Look(said, wrong, lags.sorted().getOrElse(lags.size / 2) { 0L }, text.joinToString(" · "))
    }
}
