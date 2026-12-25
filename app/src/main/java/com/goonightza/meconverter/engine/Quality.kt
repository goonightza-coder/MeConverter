package com.goonightza.meconverter.engine

import android.net.Uri
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appCtx
import java.io.File
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Quality of a finished file (VMAF, 0–100), measured by the CPU while the encoder chip is busy with the next file, so
 * it adds no time. A few 2-second pieces are compared with the original, scaled the same way. The score is shown in
 * History and teaches Learn how many bits this kind of video needs on this phone.
 */
object Quality {
    /** Scores of the pieces compared for the last file (diagnostics). */
    @Volatile var lastSpots = ""
    /** Where (ms) and how good, for the last file. */
    @Volatile private var lastSpotTimes: List<Pair<Long, Double>> = emptyList()
    /** False once FFmpeg refused the phone model (then the standard model is used). */
    @Volatile var phoneOk = true
    @Volatile private var phoneFails = 0
    /** An original is read from this much earlier when what was read right after a jump does not fit (over a keyframe for sure). */
    private const val RUN_UP = 12_000L
    private fun sec(ms: Long) = String.format(Locale.US, "%.3f", ms / 1000.0)

    /**
     * Parts to compare. A piece on its own: its start, middle and four fifths. A whole file (3.24): [n] places spread
     * evenly over it, each on a keyframe of the piece it lies in (every 10 s from the piece's start: cheap to jump to).
     * Until 3.23 two of the four places lay 3 s apart in the middle of a long video, so one scene counted twice.
     */
    fun spots(durMs: Long, pieceStartsMs: List<Long> = emptyList(), n: Int = 4): List<Pair<Long, Long>> {
        if (durMs <= 6000) return listOf(0L to (durMs - 100).coerceAtLeast(500))
        val len = 2000L; val last = durMs - len - 200
        if (pieceStartsMs.isEmpty()) return listOf(0L, durMs / 2, durMs * 4 / 5).map { (it / 10_000 * 10_000).coerceIn(0, last) }.distinct().sorted().map { it to len }
        val s = (listOf(0L) + pieceStartsMs).distinct().sorted(); val c = minOf(n.toLong(), maxOf(3L, durMs / 5000)).toInt()
        return (0 until c).map { i -> val x = durMs * (2 * i + 1) / (2 * c); val a = s.last { it <= x }; (a + (x - a) / 10_000 * 10_000).coerceIn(0, last) }.distinct().sorted().map { it to len }
    }

    /** Lowest and average score of the parts compared. */
    /** low = the weakest spot that is trusted (a lone odd spot left out): what in-file control and learning go by. */
    data class Score(val min: Double, val mean: Double, val learn: Double = mean, val low: Double = min,
                     /** each place and its score; places that are another moment of the original (ms, 0 = the same one) */
                     val places: List<Pair<Long, Double>> = emptyList(), val offs: Map<Long, Long> = emptyMap())

    /** VMAF of out against src for one finished file, or null when it cannot be measured. */
    /**
     * The original made smaller for comparing, as close as possible to how the GPU does it, so VMAF sees only what the
     * encoder lost. 2.0–2.3 used a sharper (bicubic) reference: the difference in scaling alone read as lost quality,
     * and the learning kept adding bits.
     */
    fun refScale(srcW: Int, srcH: Int, crop: Crop?, w: Int, h: Int, mode: String = refMode): List<String> {
        if (mode == "bicubic" || mode == "bilinear" || mode == "lanczos" || mode == "area") return listOf("scale=$w:$h:flags=$mode")
        var cw = crop?.w ?: srcW; var ch = crop?.h ?: srcH
        val l = ArrayList<String>()
        while (cw > w * 2 + 2 && ch > h * 2 + 2) { cw = cw / 2 / 2 * 2; ch = ch / 2 / 2 * 2; l.add("scale=$cw:$ch:flags=area") }
        l.add("scale=$w:$h:flags=" + when (mode) { "halves_bicubic" -> "bicubic"; "halves_bilinear" -> "bilinear"; else -> "fast_bilinear" })
        return l
    }
    /**
     * How the original is scaled for comparing: plain bilinear, the closest to the GPU's own scaling (emulator test,
     * a near-perfect 1080p→288p file: bilinear 99.9, bicubic 96.8 (2.0–2.3), lanczos 96.5, area 96.1).
     */
    @Volatile var refMode = "bilinear"

    /**
     * VMAF of out against src for one finished file, or null when it cannot be measured.
     * phone = Netflix's model for phone screens (how these videos are watched); legacyRef = the 2.3 reference (tests only).
     */
    suspend fun measure(src: String, out: String, p: Plan, durMs: Long, phone: Boolean = true, legacyRef: Boolean = false, mode: String = refMode): Double? =
        score(src, out, p, durMs, emptyList(), phone, legacyRef, mode)?.min

    suspend fun score(src: String, out: String, p: Plan, durMs: Long, pieceStartsMs: List<Long>, phone: Boolean = true, legacyRef: Boolean = false, mode: String = refMode, at: List<Pair<Long, Long>>? = null, refOffMs: Long = 0, places: Int = 4, q: Int = Prefs.quality, quick: Boolean = false, onP: (Float) -> Unit = {}): Score? {
        if (!Ff.available() || !Ff.has("libvmaf")) return null
        if (p.hdr != "") return null   // HDR source vs its new file: VMAF is made for normal (SDR) pictures
        val oi = try { Probe.read(appCtx, Uri.fromFile(File(out))) } catch (_: Throwable) { return null }
        val si = try { Probe.read(appCtx, Uri.fromFile(File(src))) } catch (_: Throwable) { return null }
        val w = oi.dw; val h = oi.dh
        val scale = if (legacyRef) listOf("scale=$w:$h:flags=bicubic") else refScale(si.dw, si.dh, p.crop, w, h, mode)
        // two levels of FFmpeg escaping: the graph removes one backslash, the filter's options the other
        val model = if (phone && phoneOk) "model=version=vmaf_v0.6.1\\\\:enable_transform=true:" else ""
        var worst = 101.0; val all = ArrayList<Double>()
        val each = ArrayList<String>()
        val starts = pieceStartsMs.filter { it > 0 }.toSet()
        fun chain(skipOut: Int, skipRef: Int, byTime: Boolean = false, log: String = "", runUp: Long = 0): String {
            // byTime: frames paired by their time instead of their number (videos whose frame rate varies)
            val ts = if (byTime) "settb=AVTB,setpts=PTS-STARTPTS" else "settb=1/1000,setpts=N"
            val ref = buildList {
                if (runUp > 0) add("trim=start=${sec(runUp)},setpts=PTS-STARTPTS")
                p.crop?.let { add("crop=${it.w}:${it.h}:${it.x}:${it.y}") }
                addAll(scale); p.fps?.let { add("fps=" + String.format(Locale.US, "%.3f", it)) }
                add("format=yuv420p"); if (skipRef > 0) add("trim=start_frame=$skipRef"); add(ts)
            }.joinToString(",")
            val dis = (if (skipOut > 0) "trim=start_frame=$skipOut," else "") + "format=yuv420p,$ts"
            return "[0:v]$dis[d];[1:v]$ref[r];[d][r]libvmaf=${model}n_subsample=2:n_threads=2" + (if (log.isNotEmpty()) ":log_path=$log:log_fmt=csv" else "")
        }
        // a measuring process that dies once (not a refused model: that ends cleanly) is started once more
        suspend fun vmAt(st: Long, len: Long, c: String, more: Long = 0, runUp: Long = 0): Double? {
            val up = runUp
            for (go in 0..1) { val r = Ff.run(listOf("-hide_banner", "-nostdin", "-threads", "2", "-ss", sec(st), "-t", sec(len), "-i", out,
            "-ss", sec((st + refOffMs + more - up + Clock.held(st + refOffMs + more - up, st + refOffMs + more)).coerceAtLeast(0)), "-t", sec(len + up), "-i", src, "-an", "-sn", "-dn", "-lavfi", c, "-f", "null", "-"), "vmaf")
                if (r.vmaf != null || r.code < 128 || go == 1) return r.vmaf; Diag.count("vmaf.started_again") }
            return null }
        val spotList = at ?: spots(durMs, pieceStartsMs, places); val offs = LinkedHashMap<Long, Long>()
        for ((st, len) in spotList) {
            suspend fun vm(c: String) = vmAt(st, len, c)
            val v0 = vm(chain(0, 0))
            // 3.33: one failed run (the phone was short of memory, say) no longer means the stricter model, and more bits, until the
            // app is started anew: this file goes unmeasured, and only when the other model works where this one failed twice is it left
            if (v0 == null && model.isNotEmpty()) { Diag.count("vmaf.phone_model_failed"); if (++phoneFails < 2) return null
                val r = score(src, out, p, durMs, pieceStartsMs, false, legacyRef, mode, at, refOffMs, places, q, quick, onP); if (r != null) phoneOk = false; return r }
            if (model.isNotEmpty()) phoneFails = 0
            var v: Double = v0 ?: return null
            // frames out of step by one (container time rounding) look like bad quality: check both neighbours once
            // 3.26: first of all, is it the same moment? (3.25 took a few frames early or late for a broken picture)
            if (v < q - 12 && refOffMs == 0L) {
                val al = try { Align.at(src, out, p.crop, st) ?: (if (v < 50) Align.at(src, out, p.crop, st, wide = true) else null) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { null }
                if (al != null) { offs[st] = al.ms; Diag.count(if (al.ms == 0L) "align.same" else "align.moved")
                    // 3.27: measured again at that moment, the original read from a second before (some hold their pictures
                    // back for a few frames after a jump: that alone made good places read 8 to 40)
                    run { var best = v
                        // (3.36, quick: the same moment by its picture: once from a run-up is enough, not a frame to either side too)
                        for (d in if (quick && al.ms == 0L) listOf(0L) else listOf(0L, -1L, 1L)) { val fr = (d * 1000 / si.fps.coerceAtLeast(1f)).toLong(); val up = minOf(RUN_UP, st + al.ms + fr); if (up < 0) continue; val v2 = vmAt(st, len, chain(0, 0, runUp = up), al.ms + fr, runUp = up) ?: continue; if (v2 > best) best = v2; if (best >= q - 12) break }
                        Diag.note("align", (Diag.noteOf("align").split(" | ").filter { it.isNotBlank() }.takeLast(5) + String.format(Locale.US, "%ds: %+d ms, VMAF %.1f -> %.1f", st / 1000, al.ms, v, best)).joinToString(" | "))
                        // another moment counts only when it really fits there
                        if (best > v + 3) v = best else if (al.ms != 0L) offs.remove(st) } } }
            if (v < q - 12) { val a = vm(chain(1, 0)) ?: 0.0; val b = vm(chain(0, 1)) ?: 0.0
                if (maxOf(a, b) > v) { Diag.count("vmaf.realigned"); v = maxOf(a, b) }
                // still low: pair the frames by time (2.7 on the OnePlus 10T: one spot of a 13-minute file read 28.8, the others 77–100)
                if (v < q - 12) { val c = vm(chain(0, 0, byTime = true)) ?: 0.0
                    if (c > v + 3) { Diag.count("vmaf.by_time"); v = c } } }
            worst = minOf(worst, v); all.add(v.coerceAtMost(100.0))
            onP(all.size.toFloat() / spotList.size)
            each.add("${st / 1000}s" + (if (st in starts || (st == 0L && starts.isNotEmpty())) " piece start" else "") + " " + String.format(Locale.US, "%.1f", v))
        }
        if (at == null) { lastSpots = each.joinToString(" · "); lastSpotTimes = spotList.map { it.first }.zip(all) }
        if (worst > 100.5) return null
        // one spot far below all the others is more likely a measuring fault than the file (still shown as the lowest,
        // so originals stay safe), and is left out of what the learning uses
        // 3.1: also any spot 15+ below all the others (3.0 on the OnePlus 10T: 74.6 at one spot, 98–100 elsewhere, and by
        // eye hard to tell apart; it had made every later 720p file 19 % bigger)
        val rest = all.sorted().drop(1)
        val odd = all.size >= 3 && rest.min() >= 85 && all.min() <= rest.min() - 15
        if (odd) { Diag.count("vmaf.odd_spot"); Diag.note("vmaf.odd", "$lastSpots")
            try { oddDetail(spotList[all.indexOf(all.min())], out, src, p) { st, len, c -> vmAt(st, len, c) }.let { Diag.note("vmaf.odd_detail", it) } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) {} }
        // the learning hears about weak parts too: the average, but never more than 6 above the weakest spot it trusts
        val learnV = if (odd) minOf(rest.average(), rest.min() + 6) else minOf(all.average(), all.min() + 6)
        return Score(worst.coerceAtMost(100.0), all.average(), learnV, if (odd) rest.min() else worst.coerceAtMost(100.0), spotList.map { it.first }.zip(all), offs)
    }

    /**
     * What an odd spot looks like up close (numbers only): per-frame scores, frame counts of both files in that part,
     * the same part 1 s later, and the filters used. Tells a measuring fault from a real loss.
     */
    private suspend fun oddDetail(spot: Pair<Long, Long>, out: String, src: String, p: Plan, vmAt: suspend (Long, Long, String) -> Double?): String {
        val (st, len) = spot
        val log = File(appCtx.cacheDir, "vmaf_odd.csv").apply { delete() }
        // the chain is rebuilt with a per-frame log (same pairing as the first measurement)
        val model = if (phoneOk) "model=version=vmaf_v0.6.1\\\\:enable_transform=true:" else ""
        val oi = Probe.read(appCtx, Uri.fromFile(File(out))); val si = Probe.read(appCtx, Uri.fromFile(File(src)))
        val ref = buildList { p.crop?.let { add("crop=${it.w}:${it.h}:${it.x}:${it.y}") }; addAll(refScale(si.dw, si.dh, p.crop, oi.dw, oi.dh))
            p.fps?.let { add("fps=" + String.format(Locale.US, "%.3f", it)) }; add("format=yuv420p"); add("settb=1/1000,setpts=N") }.joinToString(",")
        vmAt(st, len, "[0:v]format=yuv420p,settb=1/1000,setpts=N[d];[1:v]$ref[r];[d][r]libvmaf=${model}n_subsample=1:n_threads=2:log_path=${log.path}:log_fmt=csv")
        val rows = try { log.readLines() } catch (_: Throwable) { emptyList() }; log.delete()
        val col = rows.firstOrNull()?.split(',')?.indexOfFirst { it.trim() == "vmaf" } ?: -1
        val fr = if (col < 0) emptyList() else rows.drop(1).mapNotNull { it.split(',').getOrNull(col)?.toDoubleOrNull() }
        fun count(f: String): Int { val ex = android.media.MediaExtractor(); return try { ex.setDataSource(f)
            val vt = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ex.selectTrack(vt); ex.seekTo(st * 1000, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC); var c = 0
            while (ex.sampleTime >= 0 && ex.sampleTime < (st + len) * 1000) { if (ex.sampleTime >= st * 1000) c++; if (!ex.advance()) break }; c } catch (_: Throwable) { -1 } finally { ex.release() } }
        // the original made smaller the way a plain GPU step does (no softening): if this scores much higher, the loss is in
        // the resizing, not the encoder
        val gpuRef = buildList { p.crop?.let { add("crop=${it.w}:${it.h}:${it.x}:${it.y}") }; add("scale=${oi.dw}:${oi.dh}:flags=fast_bilinear")
            p.fps?.let { add("fps=" + String.format(Locale.US, "%.3f", it)) }; add("format=yuv420p"); add("settb=1/1000,setpts=N") }.joinToString(",")
        val gpuLike = vmAt(st, len, "[0:v]format=yuv420p,settb=1/1000,setpts=N[d];[1:v]$gpuRef[r];[d][r]libvmaf=${model}n_subsample=2:n_threads=2")
        val later = vmAt(st + 1000, len, "[0:v]format=yuv420p,settb=1/1000,setpts=N[d];[1:v]$ref[r];[d][r]libvmaf=${model}n_subsample=2:n_threads=2")
        return String.format(Locale.US, "at %ds: per frame lowest %.1f average %.1f, %d of %d under 80 · frames new %d original %d · 1 s later %.1f · against a GPU-like resize %.1f · noise filter %s · fps %s · %dx%d from %dx%d",
            st / 1000, fr.minOrNull() ?: -1.0, if (fr.isEmpty()) -1.0 else fr.average(), fr.count { it < 80 }, fr.size, count(out), count(src), later ?: -1.0, gpuLike ?: -1.0,
            if (p.denoise > 0f) String.format(Locale.US, "%.2f", p.denoise) else "off", p.fps?.let { String.format(Locale.US, "%.0f", it) } ?: "as filmed", oi.dw, oi.dh, si.dw, si.dh)
    }

    /**
     * 3.28: nothing is measured by itself any more once a file is made. This is the button in History: eight places over the
     * film, one file at a time, only while nothing converts. Nothing is ever repaired, learned or removed because of it.
     * An original that reads oddly (its pictures are the same, the score says they are not) cannot be measured: said so
     * instead of showing a wrong number.
     */
    private val one = kotlinx.coroutines.sync.Mutex()
    @Volatile private var job: kotlinx.coroutines.Job? = null
    fun cannot(id: Long) = Prefs.bool("unm_$id", false)
    fun stopMeasuring() { job?.cancel() }
    fun startMeasuring(id: Long) { if (job?.isActive == true) return
        job = com.goonightza.meconverter.core.appScope.launch(kotlinx.coroutines.Dispatchers.IO) { try { measureNow(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { com.goonightza.meconverter.core.CrashLog.record(e, "measure") } } }

    suspend fun measureNow(id: Long): Boolean {
        one.lock()
        try {
            val i = Db.get(id) ?: return false
            Jobs.qaPct = 0f; Jobs.qaId = id; Jobs.tick++
            fun none(why: String): Boolean { Diag.count("measure.cannot"); Diag.note("measure.cannot", why); Prefs.putBool("unm_$id", true)
                Prefs.putString("vavg_$id", ""); Prefs.putString("spots_$id", ""); Db.get(id)?.let { Db.save(it.copy(vmaf = -2.0)) }; return false }
            val info = try { Probe.read(appCtx, Uri.parse(i.uri)) } catch (_: Throwable) { return none("original gone") }
            val o = try { Probe.read(appCtx, Uri.parse(i.outUri)) } catch (_: Throwable) { return none("new file gone") }
            if (info.path.isEmpty() || o.path.isEmpty() || !File(info.path).canRead() || !File(o.path).canRead()) return none("cannot be read by its path")
            if (info.hdr != 0) return none("HDR")
            val x = Prefs.string("made_$id", "").split(':')   // what cannot be seen from the file: its crop and frame rate
            val crop = if (x.size >= 5 && x[0].isNotEmpty()) Crop(x[2].toInt(), x[3].toInt(), x[0].toInt(), x[1].toInt()) else null   // (3.33: written as width, height, x, y; it was read as x, y, width, height)
            if (crop == null && kotlin.math.abs(o.dw.toDouble() / o.dh / (info.dw.toDouble() / info.dh) - 1) > 0.02) return none("cut to its picture by an earlier version")
            val p = Planner.make(info, null, Over.dec(i.over).o, 0, q = Over.dec(i.over).q()).copy(skip = null, w = o.w, h = o.h, crop = crop, fps = x.getOrNull(4)?.toFloatOrNull(), denoise = 0f, hdr = "", target = 0)
            val d = info.durMs; val t0 = System.currentTimeMillis()
            val at = if (d < 20_000) null else (0 until 8).map { k -> (d * (2 * k + 1) / 16).coerceAtMost(d - 2_500) to 2_000L }
            val sc = score(info.path, o.path, p, d, emptyList(), at = at, q = Over.dec(i.over).q()) { f -> Jobs.qaPct = f } ?: return none("no score")
            Diag.time("measure.file", System.currentTimeMillis() - t0)
            Diag.note("measure", sc.places.joinToString(" · ") { "${it.first / 1000}s ${String.format(Locale.US, "%.1f", it.second)}" })
            val odd = sc.places.filter { it.second < 50 && sc.offs[it.first] == 0L }
            // 3.33: an original whose times are uneven reads low where nothing is wrong: no number is better than a wrong one
            if (Prefs.bool("uneven_$id", false) && sc.min < Over.dec(i.over).q() - 12) return none("uneven original, lowest ${sc.min.toInt()}")
            if (odd.isNotEmpty()) return none("${odd.size} of ${sc.places.size} places look the same but score ${odd.joinToString { "%.0f".format(Locale.US, it.second) }}")
            Prefs.putBool("unm_$id", false); Prefs.putString("vavg_$id", String.format(Locale.US, "%.1f", sc.mean)); Prefs.putString("spots_$id", sc.places.sortedBy { it.second }.take(5).joinToString(",") { "${it.first}" })
            Db.get(id)?.let { Db.save(it.copy(vmaf = sc.min)) }; Diag.count("measure.done"); return true
        } finally { Jobs.qaId = 0L; Jobs.qaPct = 0f; Jobs.tick++; one.unlock() }
    }

    /**
     * What a file taught, from the pieces measured against their own part while converting (3.28; until then from places
     * measured afterwards). Three pieces at least.
     */
    fun learn(item: com.goonightza.meconverter.core.Item, fp: String, p: Plan, kb: Int, size: Long, starts: List<Long>, pieces: Map<Int, Pair<Double, Double>>) {
        if (pieces.size < 3) return
        val short = minOf(p.w, p.h); val target = Over.dec(item.over).q(); val map = pieces.entries.associate { (k, v) -> starts[k] / 1000 to v.first }
        val before = Runs.of(fp); val here = Runs.Run(kb, size, short, target, 0.0, 0.0, map); val stuck = Runs.stuck(before + here, short)
        val avg = Runs.average(map, emptyList(), stuck); val low = pieces.values.minOf { it.second }
        val weak = map.filterKeys { k -> stuck.none { kotlin.math.abs(it - k) < 1500 } }.values.sorted().let { l -> l.take((l.size + 3) / 4) }
        val v = if (weak.isEmpty()) avg else minOf(avg, weak.average() + 8)
        if (before.isNotEmpty()) Diag.count("learn.same_video") else Learn.update(p.kind, short, p.k, v, target.toDouble())
        if (kb > 0) Runs.add(fp, here.copy(mean = avg, low = low))
        Diag.note("runs", (before + here.copy(mean = avg, low = low)).joinToString(" | ") { String.format(Locale.US, "%d kbps %.0f MB VMAF %.1f / %.1f (target %d)", it.kbps, it.size / 1e6, it.mean, it.low, it.q) })
        Prefs.putString("vavg_${item.id}", String.format(Locale.US, "%.1f", avg)); Prefs.putString("spots_${item.id}", "")
    }

    /** 3.33: the same from a short file's three places (Convert, before it is saved). */
    fun learnShort(item: com.goonightza.meconverter.core.Item, fp: String, p: Plan, kb: Int, size: Long, sc: Score) {
        val short = minOf(p.w, p.h); val target = Over.dec(item.over).q(); val v = minOf(sc.learn, sc.min + 8); val before = Runs.of(fp)
        if (before.isNotEmpty()) Diag.count("learn.same_video") else Learn.update(p.kind, short, p.k, v, target.toDouble())
        if (kb > 0) Runs.add(fp, Runs.Run(kb, size, short, target, sc.mean, sc.min, sc.places.toMap()))
        Diag.count("learn.short"); Prefs.putString("vavg_${item.id}", String.format(Locale.US, "%.1f", sc.mean)); Prefs.putString("spots_${item.id}", "")
    }
}
