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

    /** Emulator test only: FFmpeg gives nothing (Android's readers then do it). */
    @Volatile var testNoFf = false
    private val names = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Pictures read by FFmpeg as brightness (0 to 255), all in one go (one process, one start): of every point of [times] its
     * keyframe and the two frames after it, small, and of three of them also the keyframe at full size for noise and detail
     * ([dw] x [dh] of its middle). FFmpeg is the first reader since 3.33: Android's hung or gave nothing for two files in
     * three on the OnePlus 10T, and what FFmpeg read instead was only brightness and bars, so nearly every video counted as
     * "general" without its motion being measured.
     */
    private suspend fun byFfmpeg(info: Info, times: List<Long>, sw: Int, sh: Int, got: MutableList<Sample>): DoubleArray? {
        val big = minOf(info.w, info.h) > 1200; val iw = (if (big) info.dw / 2 else info.dw) / 2 * 2; val ih = (if (big) info.dh / 2 else info.dh) / 2 * 2
        val dw = minOf(768, iw) / 2 * 2; val dh = minOf(768, ih) / 2 * 2; val wantD = dw >= 32 && dh >= 32
        val dir = com.goonightza.meconverter.core.appCtx.cacheDir; val tag = names.incrementAndGet()
        val outs = times.indices.map { File(dir, "ana_${tag}_$it.mov") }; val dt = listOf(times.size / 2, times.size / 4, times.size * 3 / 4).distinct().filter { it in times.indices }; val dets = dt.map { File(dir, "ana_${tag}_d$it.mov") }
        fun read(f: File, w: Int, h: Int, n: Int): List<IntArray> { if (f.length() < 100) return emptyList()
            val (at, len) = try { Align.mdat(f) } catch (_: Throwable) { null } ?: return emptyList(); val one = w * h * 3; val k = (len / one).toInt().coerceAtMost(n); if (k < 1) return emptyList()
            val b = ByteArray(k * one); java.io.RandomAccessFile(f, "r").use { it.seek(at); it.readFully(b) }
            return List(k) { i -> IntArray(w * h) { p -> b[i * one + p * 3].toInt() and 255 } } }
        try {
            val a = arrayListOf("-hide_banner", "-nostdin", "-nostats", "-y")
            for (t in times) a += listOf("-noaccurate_seek", "-threads", "1", "-ss", String.format(Locale.US, "%.3f", t / 1e6), "-i", info.path)
            fun to(k: Int, n: Int, vf: String, f: File) { a += listOf("-map", "$k:v:0", "-frames:v", "$n", "-fps_mode", "passthrough", "-vf", "$vf,format=gray,format=rgb24", "-c:v", "rawvideo", "-f", "mov", f.path) }
            for (k in times.indices) to(k, 3, "scale=$sw:$sh:flags=bilinear", outs[k])
            if (wantD) dt.forEachIndexed { x, k -> to(k, 1, (if (big || info.par != 1f) "scale=$iw:$ih:flags=bilinear," else "") + "crop=$dw:$dh", dets[x]) }
            // (whatever was written counts, also when one point failed)
            Ff.run(a, "analyze")
            for (k in times.indices) { val l = read(outs[k], sw, sh, 3); val p = l.firstOrNull() ?: continue
                got.add(Sample(times[k], p.average(), sw, sh, bars(p, sw, sh), if (l.size == 3) shift(p, l[2], sw, sh).third else null)) }
            if (!wantD) return null
            // three places: the sharpest says how much detail the video holds (one blurred or fading picture made it look enlarged
            // from a smaller one, and it would have been made smaller); noise and flat areas by the middle value
            val l = dets.mapNotNull { read(it, dw, dh, 1).firstOrNull() }.map { p -> doubleArrayOf(noise(p, dw, dh) * (if (big) 1.8 else 1.0), flatShare(p, dw, dh), detail(p, dw, dh)) }
            fun mid(k: Int) = l.map { it[k] }.sorted()[(l.size - 1) / 2]
            return if (l.isEmpty()) null else doubleArrayOf(mid(0), mid(1), l.maxOf { it[2] })
        } finally { outs.forEach { it.delete() }; dets.forEach { it.delete() } }
    }

    /**
     * 3.33: before black bars are cut off for good: every keyframe of the video is looked at (small, one pass), not only the
     * 4 to 6 pictures of the analysis: subtitles or a scene that fills the picture lie in the bars of some films, and what
     * the samples missed was cut away without a word. Returns what may be cut (less than asked, or null = nothing). Any
     * doubt (cannot be read, too long, keyframes far apart) = nothing is cut.
     */
    suspend fun sureCrop(info: Info, c: Crop): Crop? {
        val t0 = System.currentTimeMillis()
        if (info.path.isEmpty() || !File(info.path).canRead() || !Ff.has("bbox") || Probe.fragmented(info.path)) { Diag.count("crop.not_checked"); return null }
        val log = File(com.goonightza.meconverter.core.appCtx.cacheDir, "bars_${names.incrementAndGet()}.txt"); log.delete()
        try {
            val sw = minOf(640, info.dw) / 2 * 2; val sh = (sw.toDouble() * info.dh / info.dw.coerceAtLeast(1)).toInt() / 2 * 2
            val r = withTimeoutOrNull(testCropMs ?: 30_000L) { Ff.run(listOf("-hide_banner", "-nostdin", "-nostats", "-threads", "3", "-skip_frame", "nokey", "-i", info.path, "-an", "-sn", "-dn", "-map", "0:v:0",
                "-fps_mode", "passthrough", "-vf", "scale=$sw:$sh:flags=area,format=yuv420p,bbox=min_val=30,metadata=print:file=${log.path}", "-f", "null", "-"), "bars") }
            if (r == null || !r.ok) { Diag.count("crop.not_checked"); return null }
            var x1 = Int.MAX_VALUE; var y1 = Int.MAX_VALUE; var x2 = -1; var y2 = -1; var n = 0; var last = 0.0; var gap = 0.0
            log.forEachLine { l -> when {
                l.startsWith("frame:") -> { n++; val t = l.substringAfter("pts_time:", "").trim().toDoubleOrNull() ?: last; gap = maxOf(gap, t - last); last = t }
                l.startsWith("lavfi.bbox.") -> { val v = l.substringAfter('=').trim().toIntOrNull(); if (v != null) when (l.substringAfter("bbox.").substringBefore('=')) {
                    "x1" -> x1 = minOf(x1, v); "y1" -> y1 = minOf(y1, v); "x2" -> x2 = maxOf(x2, v); "y2" -> y2 = maxOf(y2, v) } } } }
            gap = maxOf(gap, info.durMs / 1000.0 - last)
            if (n == 0 || x2 < x1 || y2 < y1 || gap > 12.0) { Diag.count("crop.not_checked"); return null }
            // what every picture together fills, a pixel of room on each side, never more than was asked to be cut
            val sx = info.dw.toDouble() / sw; val sy = info.dh.toDouble() / sh
            val l = ((x1 - 1).coerceAtLeast(0) * sx).toInt(); val tp = ((y1 - 1).coerceAtLeast(0) * sy).toInt()
            val rt = minOf(info.dw.toDouble(), (x2 + 2) * sx).toInt(); val bt = minOf(info.dh.toDouble(), (y2 + 2) * sy).toInt()
            // inside the asked cut the samples decide (a soft edge line); outside it, what was seen stays
            val x = (if (l >= c.x - 2 * sx) c.x else l) / 2 * 2; val y = (if (tp >= c.y - 2 * sy) c.y else tp) / 2 * 2
            val ex = if (rt <= c.x + c.w + 2 * sx) c.x + c.w else rt; val ey = if (bt <= c.y + c.h + 2 * sy) c.y + c.h else bt
            val res = Crop(x, y, (ex - x) / 2 * 2, (ey - y) / 2 * 2)
            val worth = info.dw - res.w > info.dw * 0.04 || info.dh - res.h > info.dh * 0.04
            if (res != c) { Diag.count("crop.taken_back"); Diag.note("crop", "bars of ${info.dw}x${info.dh}: asked ${c.w}x${c.h}+${c.x}+${c.y}, all $n keyframes leave ${res.w}x${res.h}+${res.x}+${res.y}${if (worth) "" else " (nothing cut)"}") }
            return if (worth && res.w > 64 && res.h > 64) res else null
        } finally { log.delete(); Diag.time("crop.check", System.currentTimeMillis() - t0) }
    }
    /** Emulator test only: another time limit for that look. */
    @Volatile var testCropMs: Long? = null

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
        // for a 2-hour file): only FFmpeg reads it
        val frag = Probe.fragmented(info.path)
        val even = (0 until want).map { k -> (durUs * (k + 0.5) / want).toLong() }.filter { it < durUs - 2 * gapUs }.ifEmpty { listOf(0L) }
        val sw = 320; val sh = (320.0 * info.dh / info.dw.coerceAtLeast(1)).toInt().coerceAtLeast(16) and 1.inv()
        var done = 0
        fun one() { synchronized(this@Analyze) { done++; onP(done / (even.size + 1f)) } }
        val got = java.util.Collections.synchronizedList(ArrayList<Sample>()); var fd: DoubleArray? = null
        // hard limit 8 s for all of it (2.5/2.6 on the OnePlus 10T: one file took ~35 s)
        val budget = 8_000L; fun left() = budget - (System.currentTimeMillis() - t0)
        // ---- FFmpeg first
        val canFf = !testNoFf && Ff.available() && info.path.isNotEmpty() && File(info.path).canRead(); var viaFf = false
        if (canFf) {
            fd = withTimeoutOrNull(if (frag) left() else 6_000L) { try { byFfmpeg(info, even, sw, sh, got) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { null } }; onP(0.9f)
            viaFf = got.size >= minOf(2, even.size); Diag.count(if (viaFf) "analyze.via_ffmpeg" else "analyze.ffmpeg_gave_nothing")
        }
        if (frag) Diag.count("analyze.fragmented")
        // ---- Android's readers for what FFmpeg cannot read (no path, a codec it does not have)
        if (!viaFf && !frag && !testNoReader) {
            val more = java.util.Collections.synchronizedList(ArrayList<Sample>())
            val r = byAndroid(ctx, info, even, gapUs, sw, sh, more, needDetail = fd == null, left().coerceAtLeast(3_000L)) { one() }
            if (more.size > got.size) synchronized(got) { got.clear(); got.addAll(more) }
            if (r != null) fd = r
        }
        val all = synchronized(got) { got.toList() }.sortedBy { it.t }
        Diag.time("analyze.samples", System.currentTimeMillis() - t0)
        if (fd == null) Diag.count("analyze.detail_timeout")
        val nz = fd?.get(0) ?: 0.0; val fl = fd?.get(1) ?: 0.0; val dt = fd?.get(2) ?: 1.0
        val fw = all.firstOrNull()?.w ?: 0; val fh = all.firstOrNull()?.h ?: 0
        var crop: Crop? = null
        // (not for pixels that are not square: the cut is given in shown pixels, FFmpeg's checks count stored ones)
        if (fw > 0 && all.size >= 2 && info.par == 1f) {
            val top = all.minOf { it.bars[0] }; val bot = all.minOf { it.bars[1] }; val lf = all.minOf { it.bars[2] }; val rt = all.minOf { it.bars[3] }
            if ((top + bot > fh * 0.04 || lf + rt > fw * 0.04) && top + bot < fh / 2 && lf + rt < fw / 2) {
                val sx = info.dw.toDouble() / fw; val sy = info.dh.toDouble() / fh
                // (3.33: only where there is a bar: a film with bars above and below lost a strip of picture at both sides too)
                fun edge(n: Int, s: Double) = if (n == 0) 0.0 else (n + 1) * s
                val x = edge(lf, sx).toInt() and 1.inv(); val y = edge(top, sy).toInt() and 1.inv()
                val w = ((info.dw - x - edge(rt, sx)).toInt()) and 1.inv(); val h = ((info.dh - y - edge(bot, sy)).toInt()) and 1.inv()
                if (w > 64 && h > 64) crop = Crop(x, y, w, h)
            }
        }
        val motions = all.mapNotNull { s -> s.motion?.let { s.t / 1000 to it } }
        val mo = if (motions.isEmpty()) 5.0 else motions.map { it.second }.average()
        onP(1f)
        val took = System.currentTimeMillis() - t0
        Diag.time("analyze.quick", took)
        if (took > 5000) Diag.note("analyze.slow", String.format(Locale.US, "%d ms · %dx%d %.0f fps %s%s · %d s · %d of %d frames%s · detail frame %s",
            took, info.dw, info.dh, info.fps, info.vMime.substringAfter("/"), if (frag) " in fragments" else "", info.durMs / 1000, all.size, even.size, if (viaFf) " (FFmpeg)" else "",
            if (fd != null) "yes" else "no"))
        Feat(mo, 0.0, nz, if (all.isNotEmpty()) all.map { it.luma }.average() else 128.0, fl, dt, crop,
            motions.sortedByDescending { it.second }.map { it.first }.ifEmpty { listOf(info.durMs / 2) }, motions.sortedBy { it.first })
    }

    /**
     * The same by Android's frame readers, two at a time and one for the full-size picture. They run outside the caller's
     * scope: a read that hangs cannot be interrupted, and the analysis does not wait for it.
     */
    private suspend fun byAndroid(ctx: Context, info: Info, even: List<Long>, gapUs: Long, sw: Int, sh: Int, got: MutableList<Sample>, needDetail: Boolean, limit: Long, onOne: () -> Unit): DoubleArray? {
        val t0 = System.currentTimeMillis(); fun left() = (limit - (System.currentTimeMillis() - t0)).coerceAtLeast(0)
        val bg = com.goonightza.meconverter.core.appScope
        // each point moved to its keyframe (quick with the file's index), so the motion pair starts there (3.31: waited for 2 s
        // at most: opening a file can hang there)
        val syncs: List<Long> = withTimeoutOrNull(minOf(2_000L, limit / 2)) { bg.async(Dispatchers.IO) {
            val out = ArrayList<Long>(); if (testSyncStallMs > 0) Thread.sleep(testSyncStallMs)
            val ex = MediaExtractor()
            try { ex.setDataSource(ctx, info.uri, null)
                val vt = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                if (vt != null) { ex.selectTrack(vt)
                    for (t in even) { if (System.currentTimeMillis() - t0 > 2_000) break; ex.seekTo(t, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); val st = ex.sampleTime; if (st >= 0) out.add(st) } }
            } catch (_: Throwable) {} finally { try { ex.release() } catch (_: Throwable) {} }
            out }.await() } ?: emptyList<Long>().also { Diag.count("analyze.sync_timeout") }
        val times = if (syncs.size == even.size) syncs.distinct() else even
        val stopF = java.util.concurrent.atomic.AtomicBoolean(false)
        fun samples(ts: List<Long>) {
            if (ts.isEmpty()) return
            val mr = MediaMetadataRetriever()
            try {
                mr.setDataSource(ctx, info.uri)
                fun small(t: Long, opt: Int): Pair<IntArray, Int>? = try { mr.getScaledFrameAtTime(t, opt, sw, sh)?.let { b -> val r = luma(b); b.recycle(); r } } catch (_: Throwable) { null }
                for (t in ts) {
                    if (stopF.get()) break
                    val (a, w) = small(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                    if (stopF.get()) break
                    val h = a.size / w; val b = small(t + gapUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    val mo = if (b != null && b.first.size == a.size) shift(a, b.first, w, h).third else null
                    if (stopF.get()) break
                    got.add(Sample(t, a.average(), w, h, bars(a, w, h), mo)); onOne()
                }
            } catch (_: Throwable) {} finally { try { mr.release() } catch (_: Throwable) {} }
        }
        val half = (times.size + 1) / 2
        val s1 = bg.launch(Dispatchers.IO) { samples(times.take(half)) }; val s2 = bg.launch(Dispatchers.IO) { samples(times.drop(half)) }
        val full = if (!needDetail) null else bg.async(Dispatchers.IO) {
            val mr = MediaMetadataRetriever()
            try {
                mr.setDataSource(ctx, info.uri)
                // big pictures are read at half size; noise looks about half as strong there, so it is scaled back up
                val big = minOf(info.w, info.h) > 1200; val t = times[times.size / 2]
                val bmp = try { if (big) mr.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, info.dw / 2, info.dh / 2)
                    else mr.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) } catch (_: Throwable) { null } ?: return@async null
                val cw = minOf(768, bmp.width); val ch = minOf(768, bmp.height)
                val part = Bitmap.createBitmap(bmp, (bmp.width - cw) / 2, (bmp.height - ch) / 2, cw, ch); bmp.recycle()
                val (p, w) = luma(part); part.recycle(); val h = p.size / w
                doubleArrayOf(noise(p, w, h) * (if (big) 1.8 else 1.0), flatShare(p, w, h), detail(p, w, h))
            } catch (_: Throwable) { null } finally { try { mr.release() } catch (_: Throwable) {} }
        }
        withTimeoutOrNull(left()) { s1.join(); s2.join() }; stopF.set(true)
        return full?.let { f -> withTimeoutOrNull(left().coerceAtLeast(200)) { f.await() } }
    }
}
