package com.goonightza.meconverter.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import com.goonightza.meconverter.core.Diag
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

    /**
     * Quick look (fast mode): frames are taken at keyframes, so the phone decodes only a few frames per sample instead of
     * up to a second of video. Runs on the CPU while the encoder chip works on the previous file.
     */
    suspend fun quick(ctx: Context, info: Info, onP: (Float) -> Unit = {}): Feat {
        val t0 = System.currentTimeMillis()
        val durUs = info.durMs * 1000; val gapUs = (2_000_000 / info.fps.coerceAtLeast(1f)).toLong()
        val want = if (info.durMs < 6000) 3 else (info.durMs / 20_000).toInt().coerceIn(4, 12)
        // keyframe times near evenly spread points
        val syncs = ArrayList<Long>()
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, info.uri, null)
            val vt = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            if (vt != null) { ex.selectTrack(vt)
                for (k in 0 until want) { val t = (durUs * (k + 0.5) / want).toLong(); ex.seekTo(t, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); val st = ex.sampleTime; if (st >= 0) syncs.add(st) } }
        } catch (_: Throwable) {} finally { ex.release() }
        val times = syncs.distinct().filter { it < durUs - 2 * gapUs }.ifEmpty { listOf(0L) }
        val mr = MediaMetadataRetriever()
        try {
            mr.setDataSource(ctx, info.uri)
            val sw = 320; val sh = (320.0 * info.dh / info.dw.coerceAtLeast(1)).toInt().coerceAtLeast(16)
            fun small(t: Long, opt: Int): Pair<IntArray, Int>? = try { mr.getScaledFrameAtTime(t, opt, sw, sh)?.let { b -> val r = luma(b); b.recycle(); r } } catch (_: Throwable) { null }
            val n = times.size
            val motions = ArrayList<Pair<Long, Double>>(); var lumaSum = 0.0; var lumaN = 0
            val tops = IntArray(n) { Int.MAX_VALUE }; val bots = IntArray(n) { Int.MAX_VALUE }; val lefts = IntArray(n) { Int.MAX_VALUE }; val rights = IntArray(n) { Int.MAX_VALUE }
            var fw = 0; var fh = 0
            for ((k, t) in times.withIndex()) {
                currentCoroutineContext().ensureActive(); onP(k / (n + 2f))
                val (a, w) = small(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                val h = a.size / w; fw = w; fh = h
                lumaSum += a.average(); lumaN++
                fun rowDark(y: Int) = (0 until w).all { a[y * w + it] < 28 }
                fun colDark(x: Int) = (0 until h).all { a[it * w + x] < 28 }
                tops[k] = (0 until h / 3).takeWhile { rowDark(it) }.count(); bots[k] = (0 until h / 3).takeWhile { rowDark(h - 1 - it) }.count()
                lefts[k] = (0 until w / 3).takeWhile { colDark(it) }.count(); rights[k] = (0 until w / 3).takeWhile { colDark(w - 1 - it) }.count()
                val b = small(t + gapUs, MediaMetadataRetriever.OPTION_CLOSEST) ?: continue
                if (b.first.size != a.size) continue
                motions.add(t / 1000 to shift(a, b.first, w, h).third)
            }
            var nz = 0.0; var fl = 0.0; var dt = 0.0; var m = 0
            for (t in listOf(times.first(), times[times.size / 2]).distinct()) {
                currentCoroutineContext().ensureActive(); onP((n + 1f) / (n + 2f))
                val bmp = try { mr.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) } catch (_: Throwable) { null } ?: continue
                val cw = minOf(768, bmp.width); val ch = minOf(768, bmp.height)
                val part = Bitmap.createBitmap(bmp, (bmp.width - cw) / 2, (bmp.height - ch) / 2, cw, ch); bmp.recycle()
                val (p, w) = luma(part); part.recycle(); val h = p.size / w
                nz += noise(p, w, h); fl += flatShare(p, w, h); dt += detail(p, w, h); m++
            }
            if (m > 0) { nz /= m; fl /= m; dt /= m } else dt = 1.0
            var crop: Crop? = null
            if (fw > 0 && lumaN > 0 && n >= 2) {
                val top = tops.min(); val bot = bots.min(); val lf = lefts.min(); val rt = rights.min()
                if (top != Int.MAX_VALUE && (top + bot > fh * 0.04 || lf + rt > fw * 0.04) && top + bot < fh / 2 && lf + rt < fw / 2) {
                    val sx = info.dw.toDouble() / fw; val sy = info.dh.toDouble() / fh
                    val x = ((lf + 1) * sx).toInt() and 1.inv(); val y = ((top + 1) * sy).toInt() and 1.inv()
                    val w = ((info.dw - x - (rt + 1) * sx).toInt()) and 1.inv(); val h = ((info.dh - y - (bot + 1) * sy).toInt()) and 1.inv()
                    if (w > 64 && h > 64) crop = Crop(x, y, w, h)
                }
            }
            val mo = if (motions.isEmpty()) 5.0 else motions.map { it.second }.average()
            onP(1f)
            Diag.time("analyze.quick", System.currentTimeMillis() - t0)
            return Feat(mo, 0.0, nz, if (lumaN > 0) lumaSum / lumaN else 128.0, fl, dt, crop,
                motions.sortedByDescending { it.second }.map { it.first }.ifEmpty { listOf(info.durMs / 2) }, motions.sortedBy { it.first })
        } finally { try { mr.release() } catch (_: Throwable) {} }
    }
}
