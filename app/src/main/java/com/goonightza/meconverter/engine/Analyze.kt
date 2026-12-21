package com.goonightza.meconverter.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import com.goonightza.meconverter.core.Diag
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
        val syncs = ArrayList<Long>()
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, info.uri, null)
            val vt = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            if (vt != null) { ex.selectTrack(vt)
                for (k in 0 until want) { val t = (durUs * (k + 0.5) / want).toLong(); ex.seekTo(t, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); val st = ex.sampleTime; if (st >= 0) syncs.add(st) } }
        } catch (_: Throwable) {} finally { ex.release() }
        val times = syncs.distinct().filter { it < durUs - 2 * gapUs }.ifEmpty { listOf(0L) }
        val sw = 320; val sh = (320.0 * info.dh / info.dw.coerceAtLeast(1)).toInt().coerceAtLeast(16)
        var done = 0
        // at most 8 s (2.5 on the OnePlus 10T: one file took ~35 s); what was read by then is enough to plan
        val budget = 8_000L
        suspend fun samples(ts: List<Long>): List<Sample> {
            if (ts.isEmpty()) return emptyList()
            val mr = MediaMetadataRetriever()
            return try {
                mr.setDataSource(ctx, info.uri)
                fun small(t: Long, opt: Int): Pair<IntArray, Int>? = try { mr.getScaledFrameAtTime(t, opt, sw, sh)?.let { b -> val r = luma(b); b.recycle(); r } } catch (_: Throwable) { null }
                ts.mapNotNull { t ->
                    currentCoroutineContext().ensureActive()
                    if (System.currentTimeMillis() - t0 > budget) return@mapNotNull null
                    val (a, w) = small(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return@mapNotNull null
                    val h = a.size / w
                    fun rowDark(y: Int) = (0 until w).all { a[y * w + it] < 28 }
                    fun colDark(x: Int) = (0 until h).all { a[it * w + x] < 28 }
                    val bars = intArrayOf((0 until h / 3).takeWhile { rowDark(it) }.count(), (0 until h / 3).takeWhile { rowDark(h - 1 - it) }.count(),
                        (0 until w / 3).takeWhile { colDark(it) }.count(), (0 until w / 3).takeWhile { colDark(w - 1 - it) }.count())
                    val b = small(t + gapUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    val mo = if (b != null && b.first.size == a.size) shift(a, b.first, w, h).third else null
                    synchronized(this@Analyze) { done++; onP(done / (times.size + 1f)) }
                    Sample(t, a.average(), w, h, bars, mo)
                }
            } finally { try { mr.release() } catch (_: Throwable) {} }
        }
        // two readers at once (each decodes on its own), plus the detail frame on a third
        val half = (times.size + 1) / 2
        val s1 = async(Dispatchers.Default) { samples(times.take(half)) }
        val s2 = async(Dispatchers.Default) { samples(times.drop(half)) }
        // outside this scope on purpose: a slow frame read cannot be interrupted, and the analysis must not wait for it
        val full = com.goonightza.meconverter.core.appScope.async(Dispatchers.Default) {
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
            } finally { try { mr.release() } catch (_: Throwable) {} }
        }
        val all = s1.await() + s2.await()
        Diag.time("analyze.samples", System.currentTimeMillis() - t0)
        // the detail frame: waited for only within the budget (else planned without it)
        val fd = kotlinx.coroutines.withTimeoutOrNull((budget - (System.currentTimeMillis() - t0)).coerceAtLeast(500)) { full.await() }
        if (fd == null) { full.cancel(); Diag.count("analyze.detail_timeout") }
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
        if (took > 5000) Diag.note("analyze.slow", String.format(Locale.US, "%d ms · %dx%d %.0f fps %s · %d s · %d of %d samples · keyframes %s",
            took, info.dw, info.dh, info.fps, info.vMime.substringAfter("/"), info.durMs / 1000, all.size, times.size,
            if (times.size > 1) "every ~" + ((times.zipWithNext { a, b -> b - a }.average()) / 1e6).toInt() + " s apart (sampled)" else "?"))
        Feat(mo, 0.0, nz, if (all.isNotEmpty()) all.map { it.luma }.average() else 128.0, fl, dt, crop,
            motions.sortedByDescending { it.second }.map { it.first }.ifEmpty { listOf(info.durMs / 2) }, motions.sortedBy { it.first })
    }
}
