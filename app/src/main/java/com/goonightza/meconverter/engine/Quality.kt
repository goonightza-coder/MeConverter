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

    suspend fun score(src: String, out: String, p: Plan, durMs: Long, pieceStartsMs: List<Long>, phone: Boolean = true, legacyRef: Boolean = false, mode: String = refMode, onP: (Float) -> Unit = {}): Score? {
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
        val spotList = spots(durMs, pieceStartsMs)
        for ((st, len) in spotList) {
            suspend fun vm(c: String) = vmAt(st, len, c)
            var v = vm(chain(0, 0))
            if (v == null && model.isNotEmpty()) { phoneOk = false; Diag.count("vmaf.phone_model_failed"); return score(src, out, p, durMs, pieceStartsMs, false, legacyRef, mode, onP) }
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
        lastSpots = each.joinToString(" · ")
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
     * Measures every waiting file (called by the service next to the converters). Returns when none is left.
     * gated: waits while paused, for the charger, the battery, and a warm phone. MeasureJob looks at those itself.
     */
    suspend fun drain(gated: Boolean = true, onDone: (Long) -> Unit) {
        while (true) {
            one.lock()
            try { if (!next(gated, onDone)) return } finally { Jobs.qaId = 0L; Jobs.qaPct = 0f; Jobs.qaWait = ""; one.unlock() }
        }
    }

    private suspend fun next(gated: Boolean, onDone: (Long) -> Unit): Boolean {
        val q = Db.qaNext() ?: return false
        Jobs.qaPct = 0f; Jobs.qaId = q.itemId
        if (gated) Convert.gate(0)
        // 3.20: the file being finished first, and a warm phone rests (at most 10 minutes; only while the queue runs)
        if (gated) { var w = 0; while (w < 300 && Jobs.running) {
            val why = if (Jobs.finishing) "busy" else if (warmNow()) "cool" else break
            Jobs.qaWait = why; if (w == 0) Diag.count("vmaf.bg_waited"); kotlinx.coroutines.delay(2000); w++ }
            Jobs.qaWait = "" }
        val item = Db.get(q.itemId)
        val p = Planner.dec(q.plan.substringBefore('|'))
        val starts = q.plan.substringAfter('|', "").split(',').mapNotNull { it.toLongOrNull()?.div(1000) }
        var sc: Score? = null
        if (item != null && p != null && File(q.src).canRead() && File(q.out).canRead()) {
            val t0 = System.currentTimeMillis()
            sc = try { score(q.src, q.out, p, item.durMs, starts) { f -> Jobs.qaPct = f } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { null }
            Diag.time("vmaf.file", System.currentTimeMillis() - t0)
        }
        // shown and used to keep originals: the lowest part; used for learning bits: the average (one weak part
        // should not make the whole next file bigger)
        val v = sc?.min
        // taken off the list only once the result is saved (closed in between, a file stayed "being measured" for good)
        fun off() { Db.deleteQa(q.itemId); if (q.tmp) File(q.out).delete() }
        if (item == null) off() else {
            val now = Db.get(item.id) ?: item
            // 3.16: places under 30 mean the new picture does not match the original there (a cut in the wrong place),
            // not low quality: nothing learned from it; made again in one pass once (the original is kept meanwhile)
            val broken = sc != null && sc.min < 30
            if (broken) { Checks.reopen(Checks.JOIN, t("ไฟล์ผลลัพธ์ภาพไม่ตรงต้นฉบับ", "A new file did not match its original"))
                Checks.reopen(Checks.PICTURE, t("ไฟล์ผลลัพธ์ภาพไม่ตรงต้นฉบับ", "A new file did not match its original")) }
            val key = "onePass_" + item.uri.hashCode()
            if (broken && now.origTrashed == 0 && now.outUri.isNotEmpty() && !Prefs.bool(key, false)) {
                Diag.count("vmaf.broken_redo"); Prefs.putBool(key, true)
                Prefs.putString("ai_${now.id}", t("ภาพไม่ตรงต้นฉบับบางช่วง · บีบใหม่แบบรอบเดียวให้เอง", "Picture off its original in places · made again in one pass"))
                try { com.goonightza.meconverter.core.appCtx.contentResolver.delete(android.net.Uri.parse(now.outUri), null, null) } catch (_: Throwable) {}
                Db.save(now.copy(vmaf = v ?: -2.0, status = "failed", outUri = "", reason = t("ภาพไม่ตรงต้นฉบับบางช่วง · บีบใหม่แบบรอบเดียว", "Picture off its original in places · made again in one pass")))
                Library.enqueueUri(com.goonightza.meconverter.core.appCtx, android.net.Uri.parse(item.uri), item.over)
            } else if (broken) { Diag.count("vmaf.broken_kept")
                Db.save(now.copy(vmaf = v ?: -2.0, reason = t("⚠ ภาพไม่ตรงต้นฉบับบางช่วง · เก็บต้นฉบับไว้", "⚠ Picture off its original in places · original kept")))
            } else Db.save(now.copy(vmaf = v ?: -2.0))
            off()
            if (sc != null && p != null) {
                if (broken) Diag.count("learn.skipped_broken")
                else Learn.update(p.kind, minOf(p.w, p.h), p.k, sc.learn, Over.dec(item.over).q().toDouble())
                val line = String.format(Locale.US, "%dp %s lowest %.1f average %.1f (%s)", minOf(p.w, p.h), p.kind, sc.min, sc.mean, lastSpots)
                Diag.note("vmaf.files", (listOf(line) + Diag.noteOf("vmaf.files").split(" | ").filter { it.isNotBlank() }).take(5).joinToString(" | "))
            }
            Diag.count(if (v != null) "vmaf.measured" else "vmaf.not_measured")
            onDone(item.id)
        }
        return true
    }
}
