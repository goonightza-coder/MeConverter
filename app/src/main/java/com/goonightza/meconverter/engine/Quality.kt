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

    suspend fun score(src: String, out: String, p: Plan, durMs: Long, pieceStartsMs: List<Long>, phone: Boolean = true, legacyRef: Boolean = false, mode: String = refMode, at: List<Pair<Long, Long>>? = null, refOffMs: Long = 0, places: Int = 4, onP: (Float) -> Unit = {}): Score? {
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
        fun chain(skipOut: Int, skipRef: Int, byTime: Boolean = false, log: String = "", runUp: Boolean = false): String {
            // byTime: frames paired by their time instead of their number (videos whose frame rate varies)
            val ts = if (byTime) "settb=AVTB,setpts=PTS-STARTPTS" else "settb=1/1000,setpts=N"
            val ref = buildList {
                if (runUp) add("trim=start=1,setpts=PTS-STARTPTS")
                p.crop?.let { add("crop=${it.w}:${it.h}:${it.x}:${it.y}") }
                addAll(scale); p.fps?.let { add("fps=" + String.format(Locale.US, "%.3f", it)) }
                add("format=yuv420p"); if (skipRef > 0) add("trim=start_frame=$skipRef"); add(ts)
            }.joinToString(",")
            val dis = (if (skipOut > 0) "trim=start_frame=$skipOut," else "") + "format=yuv420p,$ts"
            return "[0:v]$dis[d];[1:v]$ref[r];[d][r]libvmaf=${model}n_subsample=2:n_threads=2" + (if (log.isNotEmpty()) ":log_path=$log:log_fmt=csv" else "")
        }
        // a measuring process that dies once (not a refused model: that ends cleanly) is started once more
        suspend fun vmAt(st: Long, len: Long, c: String, more: Long = 0, runUp: Boolean = false): Double? {
            val up = if (runUp) minOf(1000L, st + refOffMs + more) else 0L; if (runUp && up < 1000) return null
            for (go in 0..1) { val r = Ff.run(listOf("-hide_banner", "-nostdin", "-threads", "2", "-ss", sec(st), "-t", sec(len), "-i", out,
            "-ss", sec((st + refOffMs + more - up + (if (up == 0L && refOffMs + st > 0) Clock.testHoldMs else 0L)).coerceAtLeast(0)), "-t", sec(len + up), "-i", src, "-an", "-sn", "-dn", "-lavfi", c, "-f", "null", "-"), "vmaf")
                if (r.vmaf != null || r.code < 128 || go == 1) return r.vmaf; Diag.count("vmaf.started_again") }
            return null }
        val spotList = at ?: spots(durMs, pieceStartsMs, places); val offs = LinkedHashMap<Long, Long>()
        for ((st, len) in spotList) {
            suspend fun vm(c: String) = vmAt(st, len, c)
            val v0 = vm(chain(0, 0))
            if (v0 == null && model.isNotEmpty()) { phoneOk = false; Diag.count("vmaf.phone_model_failed"); return score(src, out, p, durMs, pieceStartsMs, false, legacyRef, mode, at, refOffMs, places, onP) }
            var v: Double = v0 ?: return null
            // frames out of step by one (container time rounding) look like bad quality: check both neighbours once
            // 3.26: first of all, is it the same moment? (3.25 took a few frames early or late for a broken picture)
            if (v < Prefs.quality - 12 && refOffMs == 0L) {
                val al = try { Align.at(src, out, p.crop, st) ?: (if (v < 50) Align.at(src, out, p.crop, st, wide = true) else null) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { null }
                if (al != null) { offs[st] = al.ms; Diag.count(if (al.ms == 0L) "align.same" else "align.moved")
                    // 3.27: measured again at that moment, the original read from a second before (some hold their pictures
                    // back for a few frames after a jump: that alone made good places read 8 to 40)
                    run { var best = v
                        for (d in listOf(0L, -1L, 1L)) { val fr = (d * 1000 / si.fps.coerceAtLeast(1f)).toLong(); val v2 = vmAt(st, len, chain(0, 0, runUp = true), al.ms + fr, runUp = true) ?: continue; if (v2 > best) best = v2; if (best >= Prefs.quality - 12) break }
                        Diag.note("align", (Diag.noteOf("align").split(" | ").filter { it.isNotBlank() }.takeLast(5) + String.format(Locale.US, "%ds: %+d ms, VMAF %.1f -> %.1f", st / 1000, al.ms, v, best)).joinToString(" | "))
                        // another moment counts only when it really fits there
                        if (best > v + 3) v = best else if (al.ms != 0L) offs.remove(st) } } }
            if (v < Prefs.quality - 12) { val a = vm(chain(1, 0)) ?: 0.0; val b = vm(chain(0, 1)) ?: 0.0
                if (maxOf(a, b) > v) { Diag.count("vmaf.realigned"); v = maxOf(a, b) }
                // still low: pair the frames by time (2.7 on the OnePlus 10T: one spot of a 13-minute file read 28.8, the others 77–100)
                if (v < Prefs.quality - 12) { val c = vm(chain(0, 0, byTime = true)) ?: 0.0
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

    fun warmNow() = try { (com.goonightza.meconverter.core.appCtx.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager).currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_LIGHT } catch (_: Throwable) { false }

    /** 3.25: checks wait for a hot phone (it makes one piece at a time then), no longer for a merely warm one. */
    fun hotNow() = Care.heat() >= android.os.PowerManager.THERMAL_STATUS_MODERATE

    /** One file at a time, whoever asks (the converter, or MeasureJob when the converter is gone). */
    private val one = kotlinx.coroutines.sync.Mutex()

    /**
     * What still has to be looked at for a finished file, kept with it (the app can be closed at any point):
     * the plan it was made with, where its pieces start (µs), the pieces already seen to be right, the VMAF step's result
     * ("" = still to do, "vskip" = left out, "v<lowest>" = done), and what a repair and the learning need (3.24):
     * w = encoder way, c = frames per piece in the original, kb = video kbps asked on average, nf = pieces with their own
     * frame rate, p = pieces measured while converting ("index:average:lowest/…"), js = joins decoded, f = repairs made.
     */
    class QaState(val plan: Plan?, val starts: List<Long>, val seen: Set<Int>, val vm: String, val x: Map<String, String> = emptyMap()) {
        fun enc() = (plan?.let { Planner.enc(it) } ?: "") + "|" + starts.joinToString(",") + "|" + seen.sorted().joinToString(".") + "|" + vm + "|" + x.entries.joinToString("~") { "${it.key}=${it.value}" }
        fun min(): Double? = if (vm.startsWith("v") && vm != "vskip") vm.drop(1).toDoubleOrNull() else null
        fun joins(): Set<Int> = x["js"].orEmpty().split('.').mapNotNull { it.toIntOrNull() }.toSet()
        /** Pieces measured while converting: index, average, lowest. */
        fun pieces(): List<Triple<Int, Double, Double>> = x["p"].orEmpty().split('/').mapNotNull { e -> val f = e.split(':'); if (f.size < 3) null else Triple(f[0].toInt(), f[1].toDouble(), f[2].toDouble()) }
        /** Pieces with nothing left to look at. */
        fun done(): Int = joins().let { j -> starts.indices.count { it in seen && it in j } }
        companion object { fun dec(s: String): QaState { val f = s.split('|')
            return QaState(Planner.dec(f[0]), f.getOrElse(1) { "" }.split(',').mapNotNull { it.toLongOrNull() }.ifEmpty { listOf(0L) },
                f.getOrElse(2) { "" }.split('.').mapNotNull { it.toIntOrNull() }.toSet(), f.getOrElse(3) { "" },
                f.getOrElse(4) { "" }.split('~').filter { it.contains('=') }.associate { it.substringBefore('=') to it.substringAfter('=') }) } }
    }

    /**
     * Looks at every waiting file: first its quality (VMAF, next to the converters), then, only with [pictures] (nothing
     * is being converted), one frame of each piece not measured yet against the original. Returns when nothing is left
     * or it should be left for later: a new file is queued, the phone stays warm, or [stop] says so.
     * gated: waits while paused, for the charger, the battery, and a warm phone. MeasureJob looks at those itself.
     */
    suspend fun drain(gated: Boolean = true, pictures: Boolean = true, stop: () -> Boolean = { false }, onDone: (Long) -> Unit) {
        while (true) {
            one.lock()
            try { if (!next(gated, pictures, stop, onDone)) return } finally { Jobs.qaId = 0L; Jobs.qaPct = 0f; Jobs.qaWait = ""; Jobs.qaPart = ""; one.unlock() }
        }
    }

    @Volatile private var step: kotlinx.coroutines.Job? = null
    /** The user takes files off the check (3.27): stops at once, never comes back; the new file and the original stay. */
    fun cancel(ids: Collection<Long>) {
        for (id in ids) { val row = Db.qaRows().firstOrNull { it.itemId == id }
            Db.deleteQa(id); Diag.count("check.cancelled")
            Db.get(id)?.let { i -> if (i.vmaf == -1.0) Db.save(i.copy(vmaf = row?.let { QaState.dec(it.plan).min() } ?: -2.0)) }
            // not checked to the end: the app never removes its original by itself
            Prefs.putBool("warn_$id", true) }
        if (Jobs.qaId in ids) step?.cancel()
        Jobs.tick++
    }

    private suspend fun next(gated: Boolean, pictures: Boolean, stop: () -> Boolean, onDone: (Long) -> Unit): Boolean = kotlinx.coroutines.coroutineScope {
        var more = true
        val j = launch { more = nextStep(gated, pictures, stop, onDone) }; step = j; j.join(); step = null; more }
    private suspend fun nextStep(gated: Boolean, pictures: Boolean, stop: () -> Boolean, onDone: (Long) -> Unit): Boolean {
        val rows = Db.qaRows()
        val q = rows.firstOrNull { QaState.dec(it.plan).vm.isEmpty() } ?: (if (pictures) rows.firstOrNull() else null) ?: return false
        val st = QaState.dec(q.plan); val item = Db.get(q.itemId); val p = st.plan
        fun off() { Db.deleteQa(q.itemId); if (q.tmp) File(q.out).delete() }
        if (item == null) { off(); return true }
        // an original moved meanwhile is followed to its new place
        if (p != null && !File(q.src).canRead() && File(q.out).canRead()) try { val now = Probe.read(appCtx, Uri.parse(item.uri))
            if (now.path.isNotEmpty() && File(now.path).canRead() && now.size == item.size) { Db.putQa(q.copy(src = now.path)); Care.did("moved"); return true } } catch (_: Throwable) {}
        if (p == null || !File(q.src).canRead() || !File(q.out).canRead()) {
            Db.save((Db.get(item.id) ?: item).copy(vmaf = st.min() ?: -2.0)); off(); Diag.count("vmaf.not_measured"); onDone(item.id); return true }
        return if (st.vm.isEmpty()) vmafStep(q, st, item, p, gated, onDone, ::off) else pictureStep(q, st, item, p, gated, stop, onDone, ::off)
    }

    private suspend fun vmafStep(q: Db.Qa, st: QaState, item: com.goonightza.meconverter.core.Item, p: Plan, gated: Boolean, onDone: (Long) -> Unit, off: () -> Unit): Boolean {
        Jobs.qaPct = 0f; Jobs.qaPart = ""; Jobs.qaId = q.itemId
        if (gated) Convert.gate(0)
        // 3.20: the file being finished first, and a warm phone rests (at most 10 minutes; only while the queue runs)
        if (gated) { var w = 0; while (w < 300 && Jobs.running) {
            // 3.26: next to a conversion only while the phone is cool: converting comes first
            val why = if (Jobs.finishing) "busy" else if (hotNow() || (warmNow() && Jobs.slots.any { it.itemId != 0L })) "cool" else break
            Jobs.qaWait = why; if (w == 0) Diag.count("vmaf.bg_waited"); kotlinx.coroutines.delay(2000); w++ }
            Jobs.qaWait = "" }
        val t0 = System.currentTimeMillis()
        // more places when nothing else is going on and the phone is cool (3.24); next to a conversion four, as before
        val calm = Jobs.slots.none { it.itemId != 0L } && Db.nextQueued() == null && !hotNow()
        val sc = try { score(q.src, q.out, p, item.durMs, st.starts.map { it / 1000 }, places = if (calm) 8 else 4) { f -> Jobs.qaPct = f } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { null }
        val took = System.currentTimeMillis() - t0; Diag.time("vmaf.file", took)
        val spots = sc?.places ?: emptyList()
        fun pieceOf(at: Long) = st.starts.indexOfLast { it / 1000 <= at + 200 }.coerceAtLeast(0)
        // 3.16: places under 30 mean the new picture does not match the original there, not low quality: nothing learned
        // from them. One or a few pieces: repaired in the picture step (3.24); more than that: made again as a whole
        // 3.26: only when it is the same moment (or its moment is nowhere): a file whose timing is off is put in step instead
        val offs = sc?.offs ?: emptyMap(); val tried = st.x["t"]?.toIntOrNull() ?: 0
        val late = offs.filterValues { kotlin.math.abs(it) >= 25 }
        if (late.isNotEmpty() && tried < 2) {
            Diag.count("time.off"); Jobs.qaPart = t("แก้เวลาภาพ", "putting in step")
            val fixed = try { Repair.retime(appCtx, item, q, st, late, offs) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { com.goonightza.meconverter.core.CrashLog.record(e, "retime"); null }
            if (fixed != null) { Care.did("time"); Ai.say(item.id, t("แก้เวลาภาพให้ตรงต้นฉบับ (${late.values.first()} ms) โดยไม่บีบใหม่", "Put in step with the original (${late.values.first()} ms), nothing converted again")); Jobs.tick++; return true } }
        // still out of step: made again once, in one pass; after that kept, with the original
        // (a file made in one pass would come out the same again: only when it is far off)
        if (late.isNotEmpty() && late.values.any { kotlin.math.abs(it) >= (if (st.starts.size > 1 && tried == 0) 60 else 150) }) { note(p, sc!!, sc.mean)
            Diag.count("time.not_fixed"); off(); remake(item, sc.min, onePass = true, why = t("เวลาภาพไม่ตรงต้นฉบับ", "Out of step with the original")); Diag.count("vmaf.measured"); onDone(item.id); return true }
        // the same moment, and far from it in the picture: part of the piece is broken (30 to 50, all others fine)
        val mid = spots.map { it.second }.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
        fun broken(e: Pair<Long, Double>) = e.second < 30 || (e.second < 50 && offs[e.first] == 0L && mid > e.second + 35)
        val off30 = spots.filter { broken(it) }.map { pieceOf(it.first) }.toSet()
        for (k in off30) { val b0 = when (st.x["s"]?.getOrNull(k)) { 'o' -> "off"; 'b' -> "back"; else -> "front" }; Care.count(b0, false, 0, 1) }
        if (off30.isNotEmpty() && (st.starts.size < 2 || off30.size > 2)) {
            Checks.reopen(Checks.JOIN, t("ไฟล์ผลลัพธ์ภาพไม่ตรงต้นฉบับ", "A new file did not match its original"))
            Diag.count("learn.skipped_broken"); note(p, sc!!, sc.mean); off()
            remake(item, sc.min, onePass = true); Diag.count("vmaf.measured"); onDone(item.id); return true
        }
        val good = spots.filter { !broken(it) }; val pcs = st.pieces()
        var low = sc?.min; var avg = 0.0
        if (sc != null) {
            // the entry as it is now: read before the converter had saved it, it had no fingerprint and no size, and 3.24
            // remembered nothing
            val cur = Db.get(item.id) ?: item; val fp = cur.fp
            val short = minOf(p.w, p.h); val target = Over.dec(item.over).q()
            // what this same video read in earlier runs: places that do not answer to more bits are left out of the average
            val before = Runs.of(fp); val map = good.associate { it.first to it.second }
            val kb = st.x["kb"]?.toIntOrNull() ?: 0
            val here = Runs.Run(kb, File(q.out).length(), short, target, 0.0, 0.0, map)
            val stuck = Runs.stuck(before + here, short)
            avg = Runs.average(map, pcs.map { it.second }, stuck)
            low = (good.map { it.second } + pcs.map { it.third }).minOrNull() ?: sc.min
            // the weakest quarter counts too, a little: no video is made worse and worse because most of it is easy
            val weak = map.filterKeys { k -> stuck.none { kotlin.math.abs(it - k) < 1500 } }.values.sorted().let { l -> l.take((l.size + 3) / 4) }
            val learn = if (weak.isEmpty()) avg else minOf(avg, weak.average() + 8)
            if (off30.isNotEmpty()) Diag.count("learn.skipped_broken")
            // a video made before says nothing new about other videos (3.23: the same film three times moved the bits for all
            // of them); its own runs decide its next one
            else if (before.isNotEmpty() || st.x["again"] == "1") Diag.count("learn.same_video")
            else Learn.update(p.kind, short, p.k, learn, target.toDouble())
            if (off30.isEmpty() && kb > 0) Runs.add(fp, here.copy(mean = avg, low = low))
            if (stuck.isNotEmpty()) { Diag.note("runs.stuck", stuck.sorted().joinToString(" · ") { "${it / 1000}s" }); Diag.count("runs.stuck_places", stuck.size) }
            note(p, sc, avg)
            Diag.note("runs", (before + here.copy(mean = avg, low = low)).joinToString(" | ") { String.format(Locale.US, "%d kbps %.0f MB VMAF %.1f / %.1f (target %d)", it.kbps, it.size / 1e6, it.mean, it.low, it.q) })
            Prefs.putString("vavg_${item.id}", String.format(Locale.US, "%.1f", avg))
            Prefs.putString("spots_${item.id}", good.sortedBy { it.second }.take(5).joinToString(",") { "${it.first}" })
        }
        Diag.count(if (sc != null) "vmaf.measured" else "vmaf.not_measured")
        // the pieces these places lie in are seen; the result waits with the file until its pictures are checked too
        val seen = st.seen + good.map { pieceOf(it.first) } - off30
        Db.setQaPlan(q.itemId, QaState(p, st.starts, seen, low?.let { String.format(Locale.US, "v%.2f", it) } ?: "vskip",
            st.x + ("ct" to "${(st.x["ct"]?.toLongOrNull() ?: 0) + took}") + (if (off30.isEmpty()) emptyMap() else mapOf("b" to off30.sorted().joinToString("."), "rp" to spots.filter { broken(it) }.joinToString(".") { "${it.first}" }))).enc())
        return true
    }

    /**
     * 3.23: one frame of every piece nobody has measured yet, new file against original, and (3.24, it was part of
     * converting) the first 1.5 s after every join decoded: about 1.5 s a piece on one core, only when nothing is being
     * converted and the phone is cool. A frame far off is measured properly (VMAF) before anything is done about it.
     * What is done is kept, so it carries on where it stopped. Faulty pieces are repaired one by one (Repair).
     */
    private suspend fun pictureStep(q: Db.Qa, st0: QaState, item: com.goonightza.meconverter.core.Item, p: Plan, gated: Boolean, stop: () -> Boolean, onDone: (Long) -> Unit, off: () -> Unit): Boolean {
        var st = st0; val n = st.starts.size; val durMs = item.durMs
        Jobs.qaId = q.itemId
        fun show() { val d = st.done(); Jobs.qaPct = d.toFloat() / n; Jobs.qaPart = "$d/$n" }
        show()
        if (gated) Convert.gate(0)
        val lows = ArrayList<Pair<Long, Double>>(); var warmed = 0
        var spent = st.x["ct"]?.toLongOrNull() ?: 0L; val most = 30_000L + durMs / 40   // checks stay a small part of the video's length
        var toned = st.x["cl"]?.split('.')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 2 }?.let { it[0] to it[1] } ?: (0 to 0)   // pictures seen, with the colours off
        val bad = LinkedHashMap<Int, Double>(); val joinBad = LinkedHashSet<Int>()
        suspend fun low(k: Int, at: Long): Double? { val a = st.starts[k] / 1000; val e = st.starts.getOrNull(k + 1)?.div(1000) ?: durMs
            val last = (e - 2_200).coerceAtLeast(a)
            val sc = try { score(q.src, q.out, p, durMs, emptyList(), at = listOf(at.coerceAtMost(last), (at + 4_000).coerceAtMost(last)).distinct().map { it to 2000L }) }
                catch (x: kotlinx.coroutines.CancellationException) { throw x } catch (_: Throwable) { null }
            return testFarVmaf?.also { testFarVmaf = null } ?: sc?.min }
        // pieces the measuring found nothing like their original: no second look needed
        st.x["b"].orEmpty().split('.').mapNotNull { it.toIntOrNull() }.filter { it < n }.forEach { bad[it] = 0.0 }
        for (k in 0 until n) {
            if (k in bad) continue
            // over its share of time: the joins still left are not decoded any more (every picture still is looked at)
            val picture = k !in st.seen; val join = k !in st.joins() && (spent < most || n <= 8).also { if (!it) Diag.count("check.over_budget") }
            if (!picture && !join) continue
            while (true) {
                if (gated && (Db.nextQueued() != null || Jobs.slots.any { it.itemId != 0L })) { Diag.count("pic.left_for_queue"); return false }
                if (stop()) return false
                if (gated && Jobs.paused) { kotlinx.coroutines.delay(1000); continue }
                if (!gated || !hotNow()) { if (warmNow()) kotlinx.coroutines.delay(800); break }   // a warm phone gets a breath between pieces
                // the converter does not stay up for a warm phone longer than 10 minutes: MeasureJob carries on later
                if (warmed == 0) Diag.count("pic.waited_warm")
                if (warmed >= 300) { Diag.count("pic.left_for_job"); return false }
                Jobs.qaWait = "cool"; kotlinx.coroutines.delay(2000); warmed++
            }
            Jobs.qaWait = ""
            val a = st.starts[k] / 1000; val e = st.starts.getOrNull(k + 1)?.div(1000) ?: durMs
            if (picture) {
                // a keyframe of the new file (every 10 s from the piece's start), near the piece's middle
                val at = a + (if (e - a >= 20_000) (e - a) / 2 / 10_000 * 10_000 else 0L)
                val t0 = System.currentTimeMillis()
                val all = try { Convert.matchAll(q.src, q.out, at, p.crop) } catch (x: kotlinx.coroutines.CancellationException) { throw x } catch (_: Throwable) { null }
                var v = all?.get(0)
                if (all != null && all[1] >= 24) toned = (toned.first + 1) to (toned.second + (if (minOf(all[2], all[3]) < 20) 1 else 0))
                if (testFarPiece == k) { testFarPiece = null; v = 5.0 }
                (System.currentTimeMillis() - t0).let { Diag.time("match.piece", it); spent += it }
                if (v != null) { lows.add(at to v)
                    if (v < 18.0) { Diag.count("piece.match_confirm"); val lo = low(k, at)
                        Diag.note("piece.match", String.format(Locale.US, "part %d of %d: %.1f dB, VMAF %.1f", k + 1, n, v, lo ?: -1.0))
                        if (lo != null && lo < 30) { bad[k] = lo
                            val b0 = when (st.x["s"]?.getOrNull(k)) { 'o' -> "off"; 'b' -> "back"; else -> "front" }
                            Care.count(b0, false, 0, 1); Diag.note("care.broken_later", "part ${k + 1} of $n: made with ${if (b0 == "off") "the screen off" else if (b0 == "back") "the app in the background" else "the app in front"}") } } }
            }
            if (join && k !in bad) {
                val t0 = System.currentTimeMillis()
                val c = try { Convert.frameCheck(File(q.out), a / 1000.0 + 0.05, 1.5, step = "join") } catch (x: kotlinx.coroutines.CancellationException) { throw x } catch (_: Throwable) { 0 }
                (System.currentTimeMillis() - t0).let { Diag.time("join.piece", it); spent += it }
                // green or unreadable right after a join: a faulty piece if its picture is wrong too, else the joining itself
                if (c != 0) { Diag.count("join.faulty"); val lo = low(k, a); if (lo != null && lo < 30) bad[k] = lo else joinBad.add(k) }
            }
            // enough is wrong to stop looking: the whole video is made again
            if (bad.size > maxOf(3, n / 6)) break
            // a faulty piece stays unseen: if the app is closed before the repair, it is found again
            if (k !in bad) { st = QaState(p, st.starts, st.seen + k, st.vm, st.x + ("ct" to "$spent") + ("cl" to "${toned.first}.${toned.second}") + ("js" to (st.joins() + k).sorted().joinToString("."))); Db.setQaPlan(q.itemId, st.enc()); show() }
        }
        if (bad.isNotEmpty() || joinBad.isNotEmpty()) {
            val tries = st.x["f"]?.toIntOrNull() ?: 0
            Prefs.putInt("picFinds", Prefs.int("picFinds", 0) + bad.size); Diag.count("pic.broken", bad.size.coerceAtLeast(1))
            Diag.note("pic.found", "faulty parts ${bad.keys.map { it + 1 }} · joins ${joinBad.map { it + 1 }} · repairs before $tries")
            val minutes = bad.keys.joinToString(", ") { "${st.starts[it] / 60_000_000}" }
            // the joining again, the safest way, when only joins read badly
            val ts = joinBad.isNotEmpty()
            val fixed = if (tries >= 2 || bad.size > maxOf(3, n / 6)) null else { Jobs.qaPart = t("ซ่อม", "repairing"); Repair.run(appCtx, item, q, st, bad.keys, forceTs = ts) }
            if (fixed != null) {
                if (ts) { if (tries == 0) Prefs.putBool("joinTsTry", true) }
                if (bad.isNotEmpty()) Ai.say(item.id, t("ซ่อมเฉพาะชิ้นที่นาที $minutes", "Repaired only the part at minute $minutes"))
                Prefs.putInt("picFixed", Prefs.int("picFixed", 0) + bad.size); Jobs.tick++
                return true   // looked at again: the repaired pieces are not among those seen
            }
            if (bad.isNotEmpty()) {
                val m = bad.keys.first(); off(); remake(item, bad.values.min(), onePass = tries >= 2, minute = st.starts[m] / 60_000_000); onDone(item.id); return true }
            // only the joins, and joining again did not help: the picture is right there, so the file stays; noted
            Diag.count("join.kept"); Prefs.putBool("joinTsTry", false)
        } else if (Prefs.bool("joinTsTry", false)) { Prefs.putBool("joinTsTry", false); Prefs.putBool("joinTs", true); Diag.count("learn.join_ts") }
        // pictures seen by the quality measuring say nothing about colours (it goes by light only): three places at least
        for (f in listOf(0.2, 0.5, 0.8)) { if (toned.first >= 3) break
            val at = (durMs * f).toLong(); val t0 = System.currentTimeMillis()
            val all = try { Convert.matchAll(q.src, q.out, at, p.crop) } catch (x: kotlinx.coroutines.CancellationException) { throw x } catch (_: Throwable) { null }
            spent += System.currentTimeMillis() - t0
            if (all != null && all[1] >= 24) toned = (toned.first + 1) to (toned.second + (if (minOf(all[2], all[3]) < 20) 1 else 0)) }
        // ---- 3.26: colours, the same way off in most pictures: made again once, in one pass
        if (toned.first >= 3 && toned.second * 10 >= toned.first * 6) { Diag.count("colour.off"); Diag.note("colour", "${toned.second} of ${toned.first} pictures"); Care.did("colour")
            off(); remake(item, st.min() ?: -2.0, onePass = true, why = t("สีไม่ตรงต้นฉบับ", "Colours off its original")); onDone(item.id); return true }
        // ---- the sound: three places against the original's. Wrong: made again and put in, the picture untouched
        if (p.audio != "none" && st.x["so"] != "9") {
            val t0 = System.currentTimeMillis(); val had = try { Probe.read(appCtx, Uri.fromFile(File(q.src))).aMime != null } catch (_: Throwable) { false }
            val lk = if (had) try { Sound.check(q.src, q.out, durMs) } catch (x: kotlinx.coroutines.CancellationException) { throw x } catch (_: Throwable) { null } else null
            (System.currentTimeMillis() - t0).let { Diag.time("sound.file", it); spent += it }
            Diag.count(if (lk == null) "sound.nothing_to_say" else if (lk.wrong * 2 > lk.places) "sound.off" else "sound.right"); lk?.let { Diag.note("sound", it.text) }
            if (lk != null && lk.wrong * 2 > lk.places) {
                val again = st.x["so"] == "1"; val fixed = if (again) null else { Jobs.qaPart = t("ซ่อมเสียง", "repairing the sound"); Repair.run(appCtx, item, q, QaState(p, st.starts, st.seen, st.vm, st.x + ("so" to "1")), emptySet(), sound = true) }
                if (fixed != null) { Care.did("sound"); Ai.say(item.id, t("แก้เสียงให้ตรงต้นฉบับ", "Sound put right")); return true }
                warn(item, t("⚠ เสียงไม่ตรงต้นฉบับ · เก็บต้นฉบับไว้", "⚠ Sound off its original · original kept")) }
            st = QaState(p, st.starts, st.seen, st.vm, st.x + ("so" to "9") + ("ct" to "$spent")); Db.setQaPlan(q.itemId, st.enc())
        }
        // ---- what was faulty and repaired is measured again at the same places; the score in History is the file's now
        st.x["rp"]?.split('.')?.mapNotNull { it.toLongOrNull() }?.takeIf { it.isNotEmpty() && (st.x["f"]?.toIntOrNull() ?: 0) > 0 }?.let { at ->
            val sc = try { score(q.src, q.out, p, durMs, emptyList(), at = at.take(4).map { it to 2000L }) } catch (x: kotlinx.coroutines.CancellationException) { throw x } catch (_: Throwable) { null }
            if (sc != null) { Diag.count("repair.measured"); Diag.note("repair.after", at.joinToString(" · ") { "${it / 1000}s" } + String.format(Locale.US, ": lowest %.1f", sc.min))
                val low = minOf(st.min() ?: 100.0, sc.min); st = QaState(p, st.starts, st.seen, String.format(Locale.US, "v%.2f", low), st.x - "rp")
                Prefs.string("vavg_${item.id}", "").toDoubleOrNull()?.let { a -> Prefs.putString("vavg_${item.id}", String.format(Locale.US, "%.1f", (a * 7 + sc.mean) / 8)) }
                if (sc.min < 30) warn(item, t("⚠ ภาพไม่ตรงต้นฉบับบางช่วง · เก็บต้นฉบับไว้", "⚠ Picture off its original in places · original kept")) } }
        Diag.time("check.file", spent); Diag.note("check.files", (listOf(String.format(Locale.US, "%.0f s of checks for %.0f s of video, after converting", spent / 1000.0, durMs / 1000.0)) + Diag.noteOf("check.files").split(" | ").filter { it.isNotBlank() }).take(4).joinToString(" | "))
        Prefs.putInt("sixFiles", Prefs.int("sixFiles", 0) + 1)
        Prefs.putInt("picFiles", Prefs.int("picFiles", 0) + 1); Diag.count("pic.files")
        // places worth a look in the player: the weakest measured ones first, then the two frames furthest off
        val had = Prefs.string("spots_${item.id}", "").split(',').mapNotNull { it.toLongOrNull() }
        val more = lows.sortedBy { it.second }.map { it.first }.filter { c -> had.none { kotlin.math.abs(it - c) < 20_000 } }.take(2)
        Prefs.putString("spots_${item.id}", (had + more).joinToString(","))
        Db.save((Db.get(item.id) ?: item).copy(vmaf = st.min() ?: -2.0)); off(); onDone(item.id)
        return true
    }

    /** Emulator test only: this piece reads far off once, and the VMAF that then "confirms" it. */
    @Volatile var testFarPiece: Int? = null
    @Volatile var testFarVmaf: Double? = null

    private fun note(p: Plan, sc: Score, avg: Double) {
        val line = String.format(Locale.US, "%dp %s lowest %.1f average %.1f (%s)", minOf(p.w, p.h), p.kind, sc.min, avg, lastSpots)
        Diag.note("vmaf.files", (listOf(line) + Diag.noteOf("vmaf.files").split(" | ").filter { it.isNotBlank() }).take(5).joinToString(" | "))
    }

    /**
     * A finished file whose picture is not its original's. The new file goes and the video is queued again: a single
     * faulty piece (the chip) as before the first time, else in one pass. Found again after that: kept, with a warning.
     * The original is never touched.
     */
    /** Kept as it is, said so, and its original never removed by the app. */
    private fun warn(item: com.goonightza.meconverter.core.Item, text: String) { Prefs.putBool("warn_${item.id}", true); Diag.count("check.warned"); Db.save((Db.get(item.id) ?: item).copy(reason = text)) }

    /**
     * 3.26, once after the update: files made before whose measured quality is far below the target, original and new file
     * still here: looked at again, and put in step if that was all (3.25 took a shift of a few frames for low quality).
     * The pieces are worked out again the same way as when it was made.
     */
    suspend fun lookAgain(minMs: Long = 60_000) {
        for (i in Db.done().filter { it.status == "done" && it.vmaf in 0.5..(Over.dec(it.over).q() - 12.0) && it.origTrashed == 0 && it.outUri.isNotEmpty() && it.durMs > minMs }.take(3)) try {
            val info = Probe.read(appCtx, Uri.parse(i.uri)); val o = Probe.read(appCtx, Uri.parse(i.outUri)); if (info.path.isEmpty() || o.path.isEmpty() || !File(info.path).canRead() || !File(o.path).canRead() || info.hdr != 0) continue
            // cut to its picture (black bars): how is not known any more
            if (kotlin.math.abs(o.dw.toDouble() / o.dh / (info.dw.toDouble() / info.dh) - 1) > 0.02) continue
            val (b, c) = Convert.pieces(appCtx, info); if (b.size < 2) continue
            val p = Planner.make(info, null, Over.dec(i.over).o, 0, q = Over.dec(i.over).q(), maxShort = Over.dec(i.over).r()).copy(skip = null, w = o.w, h = o.h, crop = null, fps = null, denoise = 0f, hdr = "", target = 0, audio = if (o.aMime == null) "none" else "opus")
            // the bits it was asked for, when the last note still says so
            val kb = Regex("(\\d+) kbps .*?/ ([\\d.]+) \\(").findAll(Diag.noteOf("runs")).lastOrNull { r -> kotlin.math.abs(r.groupValues[2].toDouble() - i.vmaf) < 0.06 }?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val mime = when (i.outCodec) { "HEVC" -> "video/hevc"; "H.264" -> "video/avc"; "AV1" -> "video/av01"; else -> continue }
            Db.putQa(Db.Qa(i.id, QaState(p, b, emptySet(), "", mapOf("w" to "$mime,true", "c" to c.joinToString(","), "kb" to "$kb", "again" to "1")).enc(), info.path, o.path, false))
            Prefs.putBool("ask_${i.id}", true); Db.save(i.copy(vmaf = -1.0)); Diag.count("check.again")
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { com.goonightza.meconverter.core.CrashLog.record(e, "look.again") }
    }

    private fun remake(item: com.goonightza.meconverter.core.Item, v: Double, onePass: Boolean, minute: Long = -1, why: String? = null) {
        val now = Db.get(item.id) ?: item; val h = item.uri.hashCode()
        // looked at again after the update (lookAgain): making a file of an earlier day again is the user's choice
        if (Prefs.bool("ask_${item.id}", false)) { Db.save(now.copy(vmaf = v)); warn(now, "⚠ " + (why ?: t("ภาพไม่ตรงต้นฉบับบางช่วง", "Picture off its original in places")) + t(" · ต้นฉบับยังอยู่ กดบีบอีกครั้งได้", " · original kept, it can be made again")); return }
        val once = "onePass_$h"; val again = "redoPic_$h"
        val key = if (!onePass && !Prefs.bool(again, false)) again else once
        if (now.origTrashed != 0 || now.outUri.isEmpty() || Prefs.bool(key, false)) {
            Diag.count("vmaf.broken_kept"); Prefs.putBool("warn_${now.id}", true)
            Db.save(now.copy(vmaf = v, reason = why?.let { "⚠ $it" + t(" · เก็บต้นฉบับไว้", " · original kept") } ?: t("⚠ ภาพไม่ตรงต้นฉบับบางช่วง · เก็บต้นฉบับไว้", "⚠ Picture off its original in places · original kept"))); return }
        Diag.count("vmaf.broken_redo"); Prefs.putBool(key, true)
        val said = if (why != null) why + t(" · บีบใหม่แบบรอบเดียวให้เอง", " · made again in one pass") else if (key == once) t("ภาพไม่ตรงต้นฉบับบางช่วง · บีบใหม่แบบรอบเดียวให้เอง", "Picture off its original in places · made again in one pass")
            else t("เจอชิ้นภาพเสียที่นาที $minute · บีบใหม่ให้เอง", "A faulty part at minute $minute · made again")
        Ai.say(now.id, said)
        try { appCtx.contentResolver.delete(Uri.parse(now.outUri), null, null) } catch (_: Throwable) {}
        Db.save(now.copy(vmaf = v, status = "failed", outUri = "", reason = said))
        Library.enqueueUri(appCtx, Uri.parse(item.uri), item.over)
    }
}
