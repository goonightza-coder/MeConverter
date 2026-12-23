package com.goonightza.meconverter.engine

import android.net.Uri
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appCtx
import java.io.File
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
     * Parts to compare: the start, points on the 10-second keyframe grid (cheap to jump to), and for long videos the
     * start of a middle piece (where the encoder starts afresh; 2.4 on the OnePlus 10T: start 83.9, middle 99.7).
     */
    fun spots(durMs: Long, pieceStartsMs: List<Long> = emptyList()): List<Pair<Long, Long>> {
        if (durMs <= 6000) return listOf(0L to (durMs - 100).coerceAtLeast(500))
        val len = 2000L; val last = durMs - len - 200
        val grid = listOf(0L, durMs / 2, durMs * 4 / 5).map { (it / 10_000 * 10_000).coerceIn(0, last) }
        val piece = pieceStartsMs.filter { it > 0 }.let { l -> l.getOrNull(l.size / 2) }?.coerceIn(0, last)
        return (grid + listOfNotNull(piece)).distinct().sorted().map { it to len }
    }

    /** Lowest and average score of the parts compared. */
    /** low = the weakest spot that is trusted (a lone odd spot left out): what in-file control and learning go by. */
    data class Score(val min: Double, val mean: Double, val learn: Double = mean, val low: Double = min)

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

    suspend fun score(src: String, out: String, p: Plan, durMs: Long, pieceStartsMs: List<Long>, phone: Boolean = true, legacyRef: Boolean = false, mode: String = refMode, at: List<Pair<Long, Long>>? = null, onP: (Float) -> Unit = {}): Score? {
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
        fun chain(skipOut: Int, skipRef: Int, byTime: Boolean = false, log: String = ""): String {
            // byTime: frames paired by their time instead of their number (videos whose frame rate varies)
            val ts = if (byTime) "settb=AVTB,setpts=PTS-STARTPTS" else "settb=1/1000,setpts=N"
            val ref = buildList {
                p.crop?.let { add("crop=${it.w}:${it.h}:${it.x}:${it.y}") }
                addAll(scale); p.fps?.let { add("fps=" + String.format(Locale.US, "%.3f", it)) }
                add("format=yuv420p"); if (skipRef > 0) add("trim=start_frame=$skipRef"); add(ts)
            }.joinToString(",")
            val dis = (if (skipOut > 0) "trim=start_frame=$skipOut," else "") + "format=yuv420p,$ts"
            return "[0:v]$dis[d];[1:v]$ref[r];[d][r]libvmaf=${model}n_subsample=2:n_threads=2" + (if (log.isNotEmpty()) ":log_path=$log:log_fmt=csv" else "")
        }
        suspend fun vmAt(st: Long, len: Long, c: String) = Ff.run(listOf("-hide_banner", "-nostdin", "-threads", "2", "-ss", sec(st), "-t", sec(len), "-i", out,
            "-ss", sec(st), "-t", sec(len), "-i", src, "-an", "-sn", "-dn", "-lavfi", c, "-f", "null", "-"), "vmaf").vmaf
        val spotList = at ?: spots(durMs, pieceStartsMs)
        for ((st, len) in spotList) {
            suspend fun vm(c: String) = vmAt(st, len, c)
            var v = vm(chain(0, 0))
            if (v == null && model.isNotEmpty()) { phoneOk = false; Diag.count("vmaf.phone_model_failed"); return score(src, out, p, durMs, pieceStartsMs, false, legacyRef, mode, at, onP) }
            if (v == null) return null
            // frames out of step by one (container time rounding) look like bad quality: check both neighbours once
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
        return Score(worst.coerceAtMost(100.0), all.average(), learnV, if (odd) rest.min() else worst.coerceAtMost(100.0))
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

    /** One file at a time, whoever asks (the converter, or MeasureJob when the converter is gone). */
    private val one = kotlinx.coroutines.sync.Mutex()

    /**
     * What still has to be looked at for a finished file, kept with it (the app can be closed at any point):
     * the plan it was made with, where its pieces start (µs), the pieces already seen to be right, and the VMAF step's
     * result ("" = still to do, "vskip" = left out, "v<lowest>" = done).
     */
    class QaState(val plan: Plan?, val starts: List<Long>, val seen: Set<Int>, val vm: String) {
        fun enc() = (plan?.let { Planner.enc(it) } ?: "") + "|" + starts.joinToString(",") + "|" + seen.sorted().joinToString(".") + "|" + vm
        fun min(): Double? = if (vm.startsWith("v") && vm != "vskip") vm.drop(1).toDoubleOrNull() else null
        companion object { fun dec(s: String): QaState { val f = s.split('|')
            return QaState(Planner.dec(f[0]), f.getOrElse(1) { "" }.split(',').mapNotNull { it.toLongOrNull() }.ifEmpty { listOf(0L) },
                f.getOrElse(2) { "" }.split('.').mapNotNull { it.toIntOrNull() }.toSet(), f.getOrElse(3) { "" }) } }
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

    private suspend fun next(gated: Boolean, pictures: Boolean, stop: () -> Boolean, onDone: (Long) -> Unit): Boolean {
        val rows = Db.qaRows()
        val q = rows.firstOrNull { QaState.dec(it.plan).vm.isEmpty() } ?: (if (pictures) rows.firstOrNull() else null) ?: return false
        val st = QaState.dec(q.plan); val item = Db.get(q.itemId); val p = st.plan
        fun off() { Db.deleteQa(q.itemId); if (q.tmp) File(q.out).delete() }
        if (item == null) { off(); return true }
        if (p == null || !File(q.src).canRead() || !File(q.out).canRead()) {
            Db.save((Db.get(item.id) ?: item).copy(vmaf = st.min() ?: -2.0)); off(); Diag.count("vmaf.not_measured"); onDone(item.id); return true }
        return if (st.vm.isEmpty()) vmafStep(q, st, item, p, gated, onDone, ::off) else pictureStep(q, st, item, p, gated, stop, onDone, ::off)
    }

    private suspend fun vmafStep(q: Db.Qa, st: QaState, item: com.goonightza.meconverter.core.Item, p: Plan, gated: Boolean, onDone: (Long) -> Unit, off: () -> Unit): Boolean {
        Jobs.qaPct = 0f; Jobs.qaPart = ""; Jobs.qaId = q.itemId
        if (gated) Convert.gate(0)
        // 3.20: the file being finished first, and a warm phone rests (at most 10 minutes; only while the queue runs)
        if (gated) { var w = 0; while (w < 300 && Jobs.running) {
            val why = if (Jobs.finishing) "busy" else if (warmNow()) "cool" else break
            Jobs.qaWait = why; if (w == 0) Diag.count("vmaf.bg_waited"); kotlinx.coroutines.delay(2000); w++ }
            Jobs.qaWait = "" }
        val t0 = System.currentTimeMillis()
        val sc = try { score(q.src, q.out, p, item.durMs, st.starts.map { it / 1000 }) { f -> Jobs.qaPct = f } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { null }
        Diag.time("vmaf.file", System.currentTimeMillis() - t0)
        // 3.16: places under 30 mean the new picture does not match the original there (a cut in the wrong place),
        // not low quality: nothing learned from it; made again in one pass once (the original is kept meanwhile)
        val broken = sc != null && sc.min < 30
        if (broken) {
            Checks.reopen(Checks.JOIN, t("ไฟล์ผลลัพธ์ภาพไม่ตรงต้นฉบับ", "A new file did not match its original"))
            Diag.count("learn.skipped_broken"); note(p, sc!!); off()
            remake(item, sc.min, onePass = true); Diag.count("vmaf.measured"); onDone(item.id); return true
        }
        val spots = lastSpotTimes
        if (sc != null) {
            // shown and used to keep originals: the lowest part; used for learning bits: the average (one weak part
            // should not make the whole next file bigger)
            Learn.update(p.kind, minOf(p.w, p.h), p.k, sc.learn, Over.dec(item.over).q().toDouble()); note(p, sc)
            Prefs.putString("vavg_${item.id}", String.format(Locale.US, "%.1f", sc.mean))
            Prefs.putString("spots_${item.id}", spots.sortedBy { it.second }.joinToString(",") { "${it.first}" })
        }
        Diag.count(if (sc != null) "vmaf.measured" else "vmaf.not_measured")
        // the pieces these places lie in are seen; the result waits with the file until its pictures are checked too
        val seen = st.seen + (if (sc != null) spots.map { (at, _) -> st.starts.indexOfLast { it / 1000 <= at + 200 }.coerceAtLeast(0) } else emptyList())
        Db.setQaPlan(q.itemId, QaState(p, st.starts, seen, sc?.let { String.format(Locale.US, "v%.2f", it.min) } ?: "vskip").enc())
        return true
    }

    /**
     * 3.23: one frame of every piece nobody has measured yet, new file against original (~3 s each on one core), only
     * when nothing is being converted and the phone is cool. A frame far off is measured properly (VMAF) before anything
     * is made again. What is done is kept, so it carries on where it stopped.
     */
    private suspend fun pictureStep(q: Db.Qa, st0: QaState, item: com.goonightza.meconverter.core.Item, p: Plan, gated: Boolean, stop: () -> Boolean, onDone: (Long) -> Unit, off: () -> Unit): Boolean {
        var st = st0; val n = st.starts.size; val durMs = item.durMs
        Jobs.qaId = q.itemId
        fun show() { Jobs.qaPct = st.seen.size.toFloat() / n; Jobs.qaPart = "${st.seen.size}/$n" }
        show()
        if (gated) Convert.gate(0)
        val lows = ArrayList<Pair<Long, Double>>(); var warmed = 0; var found = -1; var foundV = 0.0
        for (k in 0 until n) {
            if (k in st.seen) continue
            while (true) {
                if (gated && (Db.nextQueued() != null || Jobs.slots.any { it.itemId != 0L })) { Diag.count("pic.left_for_queue"); return false }
                if (stop()) return false
                if (gated && Jobs.paused) { kotlinx.coroutines.delay(1000); continue }
                if (!gated || !warmNow()) break
                // the converter does not stay up for a warm phone longer than 10 minutes: MeasureJob carries on later
                if (warmed == 0) Diag.count("pic.waited_warm")
                if (warmed >= 300) { Diag.count("pic.left_for_job"); return false }
                Jobs.qaWait = "cool"; kotlinx.coroutines.delay(2000); warmed++
            }
            Jobs.qaWait = ""
            val a = st.starts[k] / 1000; val e = st.starts.getOrNull(k + 1)?.div(1000) ?: durMs
            // a keyframe of the new file (every 10 s from the piece's start), near the piece's middle
            val at = a + (if (e - a >= 20_000) (e - a) / 2 / 10_000 * 10_000 else 0L)
            val t0 = System.currentTimeMillis()
            var v = try { Convert.matchAt(q.src, q.out, at, p.crop) } catch (x: kotlinx.coroutines.CancellationException) { throw x } catch (_: Throwable) { null }
            if (testFarPiece == k) { testFarPiece = null; v = 5.0 }
            Diag.time("match.piece", System.currentTimeMillis() - t0)
            if (v != null) { lows.add(at to v)
                if (v < 18.0) { Diag.count("piece.match_confirm")
                    val last = (e - 2_200).coerceAtLeast(a)
                    val sc = try { score(q.src, q.out, p, durMs, emptyList(), at = listOf(at.coerceAtMost(last), (at + 4_000).coerceAtMost(last)).distinct().map { it to 2000L }) }
                        catch (x: kotlinx.coroutines.CancellationException) { throw x } catch (_: Throwable) { null }
                    val low = testFarVmaf?.also { testFarVmaf = null } ?: sc?.min
                    Diag.note("piece.match", String.format(Locale.US, "part %d of %d: %.1f dB, VMAF %.1f", k + 1, n, v, low ?: -1.0))
                    if (low != null && low < 30) { found = k; foundV = low; break } } }
            st = QaState(p, st.starts, st.seen + k, st.vm); Db.setQaPlan(q.itemId, st.enc()); show()
        }
        Prefs.putInt("picFiles", Prefs.int("picFiles", 0) + 1); Diag.count("pic.files")
        if (found >= 0) {
            Prefs.putInt("picFinds", Prefs.int("picFinds", 0) + 1); Diag.count("pic.broken")
            Checks.reopen(Checks.JOIN, t("ตรวจภาพเจอชิ้นเสีย", "The picture check found a faulty part"))
            off(); remake(item, foundV, onePass = false, minute = st.starts[found] / 60_000_000); onDone(item.id); return true
        }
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

    private fun note(p: Plan, sc: Score) {
        val line = String.format(Locale.US, "%dp %s lowest %.1f average %.1f (%s)", minOf(p.w, p.h), p.kind, sc.min, sc.mean, lastSpots)
        Diag.note("vmaf.files", (listOf(line) + Diag.noteOf("vmaf.files").split(" | ").filter { it.isNotBlank() }).take(5).joinToString(" | "))
    }

    /**
     * A finished file whose picture is not its original's. The new file goes and the video is queued again: a single
     * faulty piece (the chip) as before the first time, else in one pass. Found again after that: kept, with a warning.
     * The original is never touched.
     */
    private fun remake(item: com.goonightza.meconverter.core.Item, v: Double, onePass: Boolean, minute: Long = -1) {
        val now = Db.get(item.id) ?: item; val h = item.uri.hashCode()
        val once = "onePass_$h"; val again = "redoPic_$h"
        val key = if (!onePass && !Prefs.bool(again, false)) again else once
        if (now.origTrashed != 0 || now.outUri.isEmpty() || Prefs.bool(key, false)) {
            Diag.count("vmaf.broken_kept")
            Db.save(now.copy(vmaf = v, reason = t("⚠ ภาพไม่ตรงต้นฉบับบางช่วง · เก็บต้นฉบับไว้", "⚠ Picture off its original in places · original kept"))); return }
        Diag.count("vmaf.broken_redo"); Prefs.putBool(key, true)
        val why = if (key == once) t("ภาพไม่ตรงต้นฉบับบางช่วง · บีบใหม่แบบรอบเดียวให้เอง", "Picture off its original in places · made again in one pass")
            else t("เจอชิ้นภาพเสียที่นาที $minute · บีบใหม่ให้เอง", "A faulty part at minute $minute · made again")
        Prefs.putString("ai_${now.id}", why)
        try { appCtx.contentResolver.delete(Uri.parse(now.outUri), null, null) } catch (_: Throwable) {}
        Db.save(now.copy(vmaf = v, status = "failed", outUri = "", reason = why))
        Library.enqueueUri(appCtx, Uri.parse(item.uri), item.over)
    }
}
