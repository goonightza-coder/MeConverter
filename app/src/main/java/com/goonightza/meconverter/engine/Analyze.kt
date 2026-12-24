package com.goonightza.meconverter.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import com.goonightza.meconverter.core.Diag
import java.io.File
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.math.abs
import kotlin.math.sqrt

/** Black bars to cut, in display pixels. */
data class Crop(val x: Int, val y: Int, val w: Int, val h: Int)

/** What the analyser saw in the picture (measured on frames, on the phone). */
data class Feat(
    /** Average change between frames 2 apart, after following the camera (0–255 scale). */
    val motion: Double,
    /** Camera jitter: how much the camera's movement changes from frame to frame (pixels at 320 px wide). */
    val shake: Double,
    /** Noise strength (sigma, 8-bit), measured in the flattest parts of the picture. */
    val noise: Double,
    val luma: Double,
    /** Share of the picture with perfectly flat areas: screen recordings, slides, cartoons. */
    val flat: Double,
    /** Real detail compared with the file's resolution (low = the video was enlarged from a smaller one). */
    val detail: Double,
    val crop: Crop?,
    /** Sample times, hardest (most motion) first. */
    val hardMs: List<Long>,
    /** (time ms, motion) of every sample, in time order: calm parts of long videos get fewer bits. */
    val samples: List<Pair<Long, Double>> = emptyList(),
) {
    val shaky get() = shake >= 1.0
    val noisy get() = noise >= 3.5
    val dark get() = luma < 55
    val kind: String get() = when { flat > 0.45 && noise < 1.2 -> "screen"; motion >= 10 -> "action"; motion < 3 -> "talk"; else -> "general" }
    /** Numbers the CRF predictor learns from. */
    fun vector(bppH264: Double, short: Int) = doubleArrayOf(kotlin.math.ln(bppH264.coerceAtLeast(0.005)), motion / 10, noise / 3, flat * 3, detail * 3, short / 1080.0)
}

object Analyze {
    private fun luma(b: Bitmap): Pair<IntArray, Int> {
        val w = b.width; val h = b.height; val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) { val c = px[i]; px[i] = (77 * (c shr 16 and 255) + 150 * (c shr 8 and 255) + 29 * (c and 255)) shr 8 }
        return px to w
    }

    /** Camera movement between two frames: best shift (dx, dy) and what is left after it (mean abs difference). */
    private fun shift(a: IntArray, b: IntArray, w: Int, h: Int): Triple<Int, Int, Double> {
        var best = Double.MAX_VALUE; var bx = 0; var by = 0; val r = 8
        for (dy in -r..r) for (dx in -r..r) {
            var s = 0L; var n = 0
            var y = r; while (y < h - r) { var x = r; while (x < w - r) { s += abs(a[y * w + x] - b[(y + dy) * w + x + dx]); n++; x += 4 }; y += 4 }
            val m = s.toDouble() / n.coerceAtLeast(1); if (m < best) { best = m; bx = dx; by = dy }
        }
        return Triple(bx, by, best)
    }

    /** Immerkær noise estimate per 16×16 block; the quietest tenth of blocks stands for the noise (texture is not noise). */
    private fun noise(p: IntArray, w: Int, h: Int): Double {
        val sig = ArrayList<Double>()
        var by = 1; while (by + 16 < h - 1) { var bx = 1; while (bx + 16 < w - 1) {
            var s = 0L
            for (y in by until by + 16) for (x in bx until bx + 16) {
                val i = y * w + x
                val v = p[i - w - 1] - 2 * p[i - w] + p[i - w + 1] - 2 * p[i - 1] + 4 * p[i] - 2 * p[i + 1] + p[i + w - 1] - 2 * p[i + w] + p[i + w + 1]
                s += abs(v)
            }
            sig.add(sqrt(Math.PI / 2) * s / (6.0 * 256)); bx += 16 }; by += 16 }
        if (sig.isEmpty()) return 0.0
        sig.sort(); return sig[(sig.size * 0.1).toInt().coerceIn(0, sig.size - 1)]
    }

    /** Detail at full resolution vs half resolution: enlarged videos have almost nothing at the finest scale. */
    private fun detail(p: IntArray, w: Int, h: Int): Double {
        var e2 = 0L; var e4 = 0L; var n = 0
        var y = 4; while (y < h - 4) { var x = 4; while (x < w - 4) {
            val c = p[y * w + x]
            val a2 = (p[y * w + x - 1] + p[y * w + x + 1] + p[(y - 1) * w + x] + p[(y + 1) * w + x]) / 4
            val a4 = (p[y * w + x - 3] + p[y * w + x + 3] + p[(y - 3) * w + x] + p[(y + 3) * w + x] + a2 * 4) / 8
            e2 += abs(c - a2); e4 += abs(c - a4); n++; x += 2 }; y += 2 }
        return if (e4 == 0L) 1.0 else e2.toDouble() / e4
    }

    private fun flatShare(p: IntArray, w: Int, h: Int): Double {
        var f = 0; var n = 0
        var y = 1; while (y < h - 1) { var x = 1; while (x < w - 1) { val i = y * w + x
            if (p[i] == p[i + 1] && p[i] == p[i + w]) f++; n++; x += 2 }; y += 2 }
        return f.toDouble() / n.coerceAtLeast(1)
    }

    /** One sample: luma of a keyframe and its motion to the frame 2 later, plus black-bar rows/columns. */
    private fun bars(a: IntArray, w: Int, h: Int): IntArray {
        fun rowDark(y: Int) = (0 until w).all { a[y * w + it] < 28 }
        fun colDark(x: Int) = (0 until h).all { a[it * w + x] < 28 }
        return intArrayOf((0 until h / 3).takeWhile { rowDark(it) }.count(), (0 until h / 3).takeWhile { rowDark(h - 1 - it) }.count(),
            (0 until w / 3).takeWhile { colDark(it) }.count(), (0 until w / 3).takeWhile { colDark(w - 1 - it) }.count())
    }

    /** Emulator test only: Android's frame reader returns nothing (as on the OnePlus 10T with one file in 2.6). */
    @Volatile var testNoReader = false
    /** Emulator test only: finding the keyframes hangs this long (3.30 on the OnePlus 10T: an analysis took 41 s). */
    @Volatile var testSyncStallMs = 0L

    /**
     * Brightness and black bars read by FFmpeg, for files where Android's frame reader hangs (OnePlus 10T, 2.6/2.7: first
     * frame after 13 s). FFmpeg jumps to each point and decodes one keyframe there: 2.7 read the whole file's keyframes,
     * which took long on a file with a keyframe every 0.2 s. No motion from these.
     */
    private suspend fun ffSamples(info: Info, times: List<Long>, sw: Int, sh0: Int, out: MutableList<Sample>) {
        val sh = sh0 and 1.inv()
        // cropdetect is GPL (left out of this build): black bars come from bbox, the box of pixels brighter than the bars
        if (!Ff.has("signalstats")) return
        val box = if (Ff.has("bbox")) ",bbox=min_val=28" else ""
        for (t in times) {
            val r = Ff.run(listOf("-hide_banner", "-nostdin", "-skip_frame", "nokey", "-ss", String.format(Locale.US, "%.3f", t / 1e6), "-i", info.path,
                "-an", "-sn", "-dn", "-map", "0:v:0", "-vf", String.format(Locale.US, "scale=%d:%d,format=yuv420p%s,signalstats,metadata=print", sw, sh, box),
                "-frames:v", "1", "-f", "null", "-"), "analyze", keepLines = 200)
            if (!r.ok) continue
            var y = Double.NaN; val c = IntArray(4) { -1 }
            for (l in r.tail.lines()) {
                fun v(k: String) = Regex("$k=([0-9.]+)").find(l)?.groupValues?.get(1)?.toDoubleOrNull()
                v("lavfi.signalstats.YAVG")?.let { y = it }
                v("lavfi.bbox.x1")?.let { c[0] = it.toInt() }; v("lavfi.bbox.y1")?.let { c[1] = it.toInt() }
                v("lavfi.bbox.x2")?.let { c[2] = it.toInt() }; v("lavfi.bbox.y2")?.let { c[3] = it.toInt() }
            }
            if (!y.isNaN()) out.add(Sample(t, y, sw, sh,
                if (c.all { it >= 0 }) intArrayOf(c[1], (sh - 1 - c[3]).coerceAtLeast(0), c[0], (sw - 1 - c[2]).coerceAtLeast(0)) else IntArray(4), null))
        }
    }

    private class Sample(val t: Long, val luma: Double, val w: Int, val h: Int, val bars: IntArray, val motion: Double?)

    /**
     * Quick look (fast mode): frames are taken at keyframes, so the phone decodes only a few frames per sample. At most
     * 6 samples, read by two readers at the same time, and one detail frame no bigger than 1080p (2.0 took 5.9 s a
     * file on the OnePlus 10T, slower than the encoder at 480p). Runs while the chip encodes the previous file.
     */
    suspend fun quick(ctx: Context, info: Info, onP: (Float) -> Unit = {}): Feat = coroutineScope {
        val t0 = System.currentTimeMillis()
        val durUs = info.durMs * 1000; val gapUs = (2_000_000 / info.fps.coerceAtLeast(1f)).toLong()
        val want = if (info.durMs < 6000) 3 else (info.durMs / 30_000).toInt().coerceIn(4, 6)
        // a downloaded .mp4 in fragments cannot be jumped into quickly by Android's readers (3.2 on the OnePlus 10T: 8 minutes
        // for a 2-hour file): its points are read by FFmpeg instead, and nothing here jumps into it
        val frag = Probe.fragmented(info.path)
        val even = (0 until want).map { k -> (durUs * (k + 0.5) / want).toLong() }
        // ordinary files: each point moved to its keyframe (quick with the file's index), so the motion pair starts there
        // (3.31: in the background, waited for 2 s at most: opening a file can hang there, and it is not interrupted)
        val syncs: List<Long> = if (frag) emptyList() else withTimeoutOrNull(2_000) { com.goonightza.meconverter.core.appScope.async(Dispatchers.IO) {
            val out = ArrayList<Long>(); if (testSyncStallMs > 0) Thread.sleep(testSyncStallMs)
            val ex = MediaExtractor()
            try { ex.setDataSource(ctx, info.uri, null)
                val vt = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                if (vt != null) { ex.selectTrack(vt)
                    for (t in even) { if (System.currentTimeMillis() - t0 > 2_000) break; ex.seekTo(t, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); val st = ex.sampleTime; if (st >= 0) out.add(st) } }
            } catch (_: Throwable) {} finally { try { ex.release() } catch (_: Throwable) {} }
            out }.await() } ?: emptyList<Long>().also { Diag.count("analyze.sync_timeout") }
        val times = (if (syncs.size == even.size) syncs.distinct() else even).filter { it < durUs - 2 * gapUs }.ifEmpty { listOf(0L) }
        val sw = 320; val sh = (320.0 * info.dh / info.dw.coerceAtLeast(1)).toInt().coerceAtLeast(16)
        var done = 0
        // hard limit 8 s (2.5/2.6 on the OnePlus 10T: one file took ~35 s, then ~12 s with 0 of 6 frames read). The readers
        // run outside this scope: a frame read that hangs cannot be interrupted, and the analysis does not wait for it.
        val budget = 8_000L
        val got = java.util.Collections.synchronizedList(ArrayList<Sample>())
        val stopF = java.util.concurrent.atomic.AtomicBoolean(false)
        val firstAt = java.util.concurrent.atomic.AtomicLong(-1L)
        fun samples(ts: List<Long>) {
            if (ts.isEmpty() || testNoReader || frag) return
            val mr = MediaMetadataRetriever()
            try {
                mr.setDataSource(ctx, info.uri)
                fun small(t: Long, opt: Int): Pair<IntArray, Int>? = try { mr.getScaledFrameAtTime(t, opt, sw, sh)?.let { b -> val r = luma(b); b.recycle(); r } } catch (_: Throwable) { null }
                for (t in ts) {
                    if (stopF.get()) break
                    val (a, w) = small(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                    firstAt.compareAndSet(-1L, System.currentTimeMillis() - t0)
                    if (stopF.get()) break
                    val h = a.size / w
                    val b = small(t + gapUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    val mo = if (b != null && b.first.size == a.size) shift(a, b.first, w, h).third else null
                    got.add(Sample(t, a.average(), w, h, bars(a, w, h), mo))
                    synchronized(this@Analyze) { done++; onP(done / (times.size + 1f)) }
                }
            } catch (_: Throwable) {} finally { try { mr.release() } catch (_: Throwable) {} }
        }
        // two readers at once (each decodes on its own), plus the detail frame on a third
        val half = (times.size + 1) / 2
        val bg = com.goonightza.meconverter.core.appScope
        // 3.32: on a phone whose frame reader keeps giving nothing (OnePlus 10T: FFmpeg read 2 of 3 analyses, after waiting
        // 2.5 s each), FFmpeg reads first; Android's reader is given another chance every fifth time
        val P = com.goonightza.meconverter.core.Prefs
        val canFf = !frag && info.path.isNotEmpty() && File(info.path).canRead()
        val nth = P.int("anaN", 0); P.putInt("anaN", nth + 1)
        val ffFirst = canFf && P.int("anaFf", 0) >= 2 && nth % 5 != 0
        if (ffFirst) Diag.count("analyze.ff_first")
        val s1 = if (ffFirst) null else bg.launch(Dispatchers.IO) { samples(times.take(half)) }
        val s2 = if (ffFirst) null else bg.launch(Dispatchers.IO) { samples(times.drop(half)) }
        val full = bg.async(Dispatchers.IO) {
            if (frag) return@async null
            val mr = MediaMetadataRetriever()
            try {
                mr.setDataSource(ctx, info.uri)
                // big pictures are read at half size; noise looks about half as strong there, so it is scaled back up
                val big = minOf(info.w, info.h) > 1200
                val t = times[times.size / 2]
                val bmp = try { if (big) mr.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, info.dw / 2, info.dh / 2)
                    else mr.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) } catch (_: Throwable) { null } ?: return@async null
                val cw = minOf(768, bmp.width); val ch = minOf(768, bmp.height)
                val part = Bitmap.createBitmap(bmp, (bmp.width - cw) / 2, (bmp.height - ch) / 2, cw, ch); bmp.recycle()
                val (p, w) = luma(part); part.recycle(); val h = p.size / w
                doubleArrayOf(noise(p, w, h) * (if (big) 1.8 else 1.0), flatShare(p, w, h), detail(p, w, h))
            } catch (_: Throwable) { null } finally { try { mr.release() } catch (_: Throwable) {} }
        }
        // Android's frame reader normally has its frames in 1–2 s; if it has (almost) nothing after 2.5 s, FFmpeg reads instead
        if (frag) Diag.count("analyze.fragmented") else if (!ffFirst) withTimeoutOrNull(2_500L - (System.currentTimeMillis() - t0)) { s1?.join(); s2?.join() }
        var viaFf = false
        if (got.size < minOf(2, times.size) && info.path.isNotEmpty() && File(info.path).canRead()) {
            val more = java.util.Collections.synchronizedList(ArrayList<Sample>())
            withTimeoutOrNull(budget - (System.currentTimeMillis() - t0) - 300) { ffSamples(info, times, sw, sh, more) }
            if (more.size > got.size) { viaFf = true; stopF.set(true); Diag.count("analyze.via_ffmpeg"); synchronized(got) { got.clear(); got.addAll(more) } }
        }
        if (!viaFf) withTimeoutOrNull((budget - (System.currentTimeMillis() - t0)).coerceAtLeast(0)) { s1?.join(); s2?.join() }
        stopF.set(true)
        val all = synchronized(got) { got.toList() }.sortedBy { it.t }
        // what this phone's readers did: FFmpeg needed (or failed while it went first) / Android's reader gave the frames
        if (canFf) { val k = P.int("anaFf", 0)
            P.putInt("anaFf", when { ffFirst && !viaFf -> 0; !ffFirst && viaFf -> (k + 1).coerceAtMost(5); !ffFirst && all.size >= 2 -> (k - 1).coerceAtLeast(0); else -> k }) }
        Diag.time("analyze.samples", System.currentTimeMillis() - t0)
        // the detail frame: waited for only within the limit (else planned without it)
        // (when Android's reader was too slow for the samples, it is not waited for here either)
        val fd = withTimeoutOrNull(if (viaFf) 300L else (budget - (System.currentTimeMillis() - t0)).coerceAtLeast(200)) { full.await() }
        if (fd == null) Diag.count("analyze.detail_timeout")
        val nz = fd?.get(0) ?: 0.0; val fl = fd?.get(1) ?: 0.0; val dt = fd?.get(2) ?: 1.0
        val fw = all.firstOrNull()?.w ?: 0; val fh = all.firstOrNull()?.h ?: 0
        var crop: Crop? = null
        if (fw > 0 && all.size >= 2) {
            val top = all.minOf { it.bars[0] }; val bot = all.minOf { it.bars[1] }; val lf = all.minOf { it.bars[2] }; val rt = all.minOf { it.bars[3] }
            if ((top + bot > fh * 0.04 || lf + rt > fw * 0.04) && top + bot < fh / 2 && lf + rt < fw / 2) {
                val sx = info.dw.toDouble() / fw; val sy = info.dh.toDouble() / fh
                val x = ((lf + 1) * sx).toInt() and 1.inv(); val y = ((top + 1) * sy).toInt() and 1.inv()
                val w = ((info.dw - x - (rt + 1) * sx).toInt()) and 1.inv(); val h = ((info.dh - y - (bot + 1) * sy).toInt()) and 1.inv()
                if (w > 64 && h > 64) crop = Crop(x, y, w, h)
            }
        }
        val motions = all.mapNotNull { s -> s.motion?.let { s.t / 1000 to it } }
        val mo = if (motions.isEmpty()) 5.0 else motions.map { it.second }.average()
        onP(1f)
        val took = System.currentTimeMillis() - t0
        Diag.time("analyze.quick", took)
        if (took > 5000) Diag.note("analyze.slow", String.format(Locale.US, "%d ms · %dx%d %.0f fps %s%s · %d s · %d of %d frames%s · first frame %s · detail frame %s",
            took, info.dw, info.dh, info.fps, info.vMime.substringAfter("/"), if (frag) " in fragments" else "", info.durMs / 1000, all.size, times.size, if (viaFf) " (FFmpeg keyframes)" else "",
            if (firstAt.get() >= 0) "${firstAt.get()} ms" else "none", if (fd != null) "yes" else "no"))
        Feat(mo, 0.0, nz, if (all.isNotEmpty()) all.map { it.luma }.average() else 128.0, fl, dt, crop,
            motions.sortedByDescending { it.second }.map { it.first }.ifEmpty { listOf(info.durMs / 2) }, motions.sortedBy { it.first })
    }
}
