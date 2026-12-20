package com.goonightza.meconverter.engine

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.goonightza.meconverter.BuildConfig
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import com.goonightza.meconverter.core.Job
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** Stage shown on screen while one video is converted. */
enum class Stage { ANALYZE, TEST, ENCODE, VERIFY, SAVE }

data class Outcome(val status: String, val reason: String = "", val outUri: String = "", val outSize: Long = 0, val outFp: String = "",
              val crf: Int = 0, val vmaf: Double = 0.0, val codec: String = "", val w: Int = 0, val h: Int = 0, val mode: String = "",
              val srcW: Int = 0, val srcH: Int = 0, val srcCodec: String = "", val fp: String = "")

/**
 * One video, start to end: read it, look at it, decide, test, encode, check the result can really be played on this
 * phone, then save it where the user chose. Temporary files live in one work folder that is always removed.
 */
object Convert {
    var onStage: (Stage, Float, String) -> Unit = { _, _, _ -> }
    /**
     * Called before each step that takes time. Waits while the queue is paused; the service adds waits for free space
     * (need = bytes the next step may write), battery and heat.
     */
    var gate: suspend (Long) -> Unit = { while (Jobs.paused) delay(500) }

    private fun sizeOf(ctx: Context, u: Uri): Long = try { ctx.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize } ?: 0L } catch (_: Throwable) { 0L }
    fun freeBytes(dir: File) = try { StatFs(dir.path).availableBytes } catch (_: Throwable) { Long.MAX_VALUE }
    private fun us(v: Long) = String.format(Locale.US, "%.6f", v / 1e6)

    suspend fun run(ctx: Context, it: Item, mode: String, night: Boolean = false): Outcome = withContext(Dispatchers.IO) {
        val tmp = File(ctx.cacheDir, "work${it.id}").apply { deleteRecursively(); mkdirs() }
        // fingerprint of the source, stored with the result so the same content is never converted twice
        val fp = if (night) it.fp else it.fp.ifEmpty { try { Probe.fingerprint(ctx, Uri.parse(it.uri), it.size.takeIf { s -> s > 0 } ?: sizeOf(ctx, Uri.parse(it.uri)), it.durMs) } catch (_: Throwable) { "" } }
        try {
            val o = body(ctx, it.copy(fp = fp), mode, night, tmp).copy(fp = fp)
            // finished (done, skipped or failed): its unfinished-work folder is no longer needed
            Work.drop(ctx, it.id); o
        }
        catch (e: CancellationException) { throw e }   // paused, stopped or killed: the pieces stay for next time
        catch (e: Throwable) { CrashLog.record(e, "convert"); Diag.count("convert.fail"); Work.drop(ctx, it.id)
            Outcome("failed", t("เกิดข้อผิดพลาด: ", "Error: ") + (e.message ?: e.javaClass.simpleName).take(80), fp = fp) }
        finally { tmp.deleteRecursively() }
    }

    /** Where each piece starts (microseconds). Up to 90 s = one piece; longer = about one minute each, edges between frames. */
    private fun pieces(info: Info): List<Long> {
        if (info.durMs <= 90_000) return listOf(0L)
        val n = kotlin.math.ceil(info.durMs / 60_000.0).toInt(); val d = info.durMs * 1000; val f = info.fps.toDouble()
        return (0 until n).map { i -> if (i == 0) 0L else { val k = (d.toDouble() * i / n * f / 1e6).toLong(); ((k + 0.5) * 1e6 / f).toLong() } }
    }

    private suspend fun body(ctx: Context, item: Item, mode: String, night: Boolean, tmp: File): Outcome {
        val uri = Uri.parse(item.uri)
        onStage(Stage.ANALYZE, 0f, "")
        val info = try { Probe.read(ctx, uri) } catch (e: Throwable) { return Outcome("failed", t("เปิดไฟล์นี้ไม่ได้", "Can't open this file")) }
        if (!night) {
            val fp = item.fp
            if (Db.isOutput(fp)) return Outcome("skipped", t("เป็นไฟล์ที่แอปบีบแล้ว", "Already made by this app"))
            Db.doneFor(fp)?.let { d -> if (d.id != item.id) return Outcome("skipped", t("เคยบีบแล้ว", "Converted before")) }
        }
        gate(0)
        Tuner.svtExtra = ""
        val has = HashSet<String>().apply { for (n in listOf("deshake", "atadenoise", "libvmaf", "libsvtav1", "libopus")) if (Ff.available() && Ff.has(n)) add(n) }
        val av1 = Planner.av1Possible() && "libsvtav1" in has
        val runMode = if (night) "small" else mode
        // unfinished work from an earlier run of this same video and mode: continue it
        var job = Db.job(item.id)?.takeIf { j -> j.mode == runMode && (j.night == 1) == night && j.fp == item.fp && File(j.dir).isDirectory && Planner.dec(j.plan) != null && av1 }
        if (job == null) Work.drop(ctx, item.id)
        var feat: Feat? = null
        var plan: Plan
        if (job != null) {
            plan = Planner.dec(job.plan)!!; Diag.count("resume.job")
            onStage(Stage.ENCODE, job.pct, t("ทำต่อจาก ${(job.pct * 100).toInt()}%", "Resuming from ${(job.pct * 100).toInt()}%"))
        } else {
            feat = if (mode == "fast") null else Analyze.run(ctx, info) { p -> onStage(Stage.ANALYZE, p, "") }
            plan = Planner.make(info, feat, mode, Opts.dec(item.over), has, av1)
            if (plan.skip != null && !night) return Outcome("skipped", plan.skip)
        }
        // room for the new file and the test pieces; the service waits here for space, then the check is repeated
        val need = plan.estBytes * 2 + 300_000_000L
        gate(need)
        if (freeBytes(Work.base(ctx)) < need) return Outcome("failed", t("ที่ว่างในเครื่องไม่พอ", "Not enough free space"))
        var used = plan.engine; var crf = 0; var vmaf = 0.0
        var out = File(tmp, "out.mp4")
        var src = info.path.takeIf { it.isNotEmpty() && File(it).canRead() } ?: ""
        if (plan.engine == "av1") {
            val dir = job?.let { File(it.dir) } ?: Work.dirFor(ctx, item)
            if (src.isEmpty()) {
                // a file the app cannot read by path (picked from another app): copied once into the work folder
                val f = File(dir, "src.bin")
                if (!f.exists()) { val p = File(dir, "src.part"); ctx.contentResolver.openInputStream(uri)?.use { i -> p.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }; p.renameTo(f) }
                src = f.path
            }
            if (job == null) {
                var c0 = plan.crf; var v0 = 0.0
                val ft = feat
                if (ft != null) {
                    onStage(Stage.TEST, 0f, "")
                    val tries = if (mode == "small" || night) 6 else 5
                    val r = Tuner.run(src, info, ft, plan, dir, if (mode == "small" || night) 3 else 2, tries) { n, crfNow, v ->
                        onStage(Stage.TEST, (n - 1f + if (v == null) 0.3f else 1f) / tries, "CRF $crfNow" + (v?.let { String.format(Locale.US, " · VMAF %.1f", it) } ?: "")) }
                    if (r != null) { c0 = r.crf; v0 = r.vmaf
                        if (!night) Db.learn(ft.vector(info.bppH264, minOf(plan.w, plan.h)), r.crf, r.vmaf)
                        val est = (r.kbps * 1000 * info.durMs / 8000 + plan.aKbps * 125L * info.durMs / 1000).toLong()
                        if (est >= info.size * 0.9 && !night) return Outcome("skipped", t("ประหยัดได้น้อย (ทดสอบแล้ว)", "Little to gain (tested)"))
                    } else c0 = plan.crf - 4
                }
                plan = plan.copy(crf = c0)
                val b = pieces(info)
                job = Job(item.id, dir.path, Planner.enc(plan), c0, v0, b, List(b.size) { -1 }, List(b.size) { 0.0 }, emptySet(), 0f, System.currentTimeMillis(), runMode, if (night) 1 else 0, item.fp)
                Db.saveJob(job)
            }
            val r = pieceLoop(ctx, src, info, plan, feat, job!!, dir, mode, night)
            if (r != null) { out = r.first; crf = r.second; vmaf = r.third } else { Diag.count("encode.av1_failed_to_hevc"); used = "hevc"; Work.drop(ctx, item.id); out = File(tmp, "out.mp4") }
        }
        if (used == "hevc") {
            out.delete(); onStage(Stage.ENCODE, 0f, t("ชิปเครื่อง (HEVC)", "Phone chip (HEVC)"))
            Fast.encode(ctx, info, plan.copy(engine = "hevc"), out) { p -> onStage(Stage.ENCODE, p, "") }
        }
        onStage(Stage.VERIFY, 0f, "")
        val srcForFix = src.ifEmpty { File(tmp, "src").also { f -> if (!f.exists()) ctx.contentResolver.openInputStream(uri)?.use { i -> f.outputStream().use { o -> i.copyTo(o, 1 shl 20) } } }.path }
        when (verify(ctx, out, info, used)) {
            "ok" -> {}
            "no_av1" -> { Prefs.set("av1Ok", false); Diag.count("verify.no_av1_decoder"); used = "hevc"; out = File(tmp, "out_hevc.mp4")
                Fast.encode(ctx, info, plan.copy(engine = "hevc"), out) { p -> onStage(Stage.ENCODE, p, "") }
                if (verify(ctx, out, info, used) != "ok") return Outcome("failed", t("ตรวจไฟล์ใหม่ไม่ผ่าน", "New file failed the check")) }
            "no_audio" -> { Prefs.set("opusOk", false); Diag.count("verify.no_opus")
                // the phone cannot read Opus in MP4: put the source sound back in as AAC, picture untouched
                val fixed = File(tmp, "fix.mp4")
                val r = Ff.run(listOf("-hide_banner", "-nostdin", "-y", "-i", out.path, "-i", srcForFix, "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy",
                    "-c:a", "aac", "-b:a", "${plan.aKbps * 3 / 2 + 16}k", "-map_metadata", "1", "-movflags", "+faststart", fixed.path), "remux_aac")
                if (!r.ok || verify(ctx, fixed, info, used) != "ok") return Outcome("failed", t("ตรวจเสียงไม่ผ่าน", "Sound check failed"))
                out = fixed }
            else -> return Outcome("failed", t("ตรวจไฟล์ใหม่ไม่ผ่าน", "New file failed the check"))
        }
        if (out.length() >= info.size * 0.95 && !night) return Outcome("skipped", t("ไฟล์ใหม่ไม่เล็กลง เก็บไฟล์เดิมไว้", "New file isn't smaller; original kept"))
        onStage(Stage.SAVE, 0f, "")
        val outFp = Probe.fingerprintFile(out, info.durMs)
        val dest = save(ctx, out, info, night, item)
        // read the saved copy back: only a file that really landed counts as done (and may replace its original)
        val back = try { Probe.read(ctx, dest).size } catch (_: Throwable) { -1L }
        if (back != out.length()) { Diag.note("save.readback", "$back vs ${out.length()}"); return Outcome("failed", t("บันทึกไฟล์ใหม่ไม่สำเร็จ", "Saving the new file failed")) }
        Diag.count("convert.ok.$used")
        return Outcome("done", "", dest.toString(), out.length(), outFp, crf, vmaf, if (used == "av1") "AV1" else "HEVC", plan.w, plan.h, runMode, info.dw, info.dh, info.codecName)
    }

    /**
     * Encodes the pieces not done yet, each with its own tested CRF, then joins them with the sound. Every finished piece
     * is recorded at once, so a pause, a stop or a killed app loses at most the piece in progress.
     * Returns (file, lowest CRF used, lowest VMAF measured), or null when AV1 cannot be made (caller falls back to HEVC).
     */
    private suspend fun pieceLoop(ctx: Context, src: String, info: Info, plan: Plan, feat: Feat?, job0: Job, dir: File, mode: String, night: Boolean): Triple<File, Int, Double>? {
        var job = job0
        val b = job.bounds; val n = b.size; val durUs = info.durMs * 1000
        fun len(i: Int) = (b.getOrNull(i + 1) ?: durUs) - b[i]
        fun pct(i: Int, frac: Float) = ((job.done.sumOf { len(it) } + len(i) * frac) / durUs.toDouble()).toFloat().coerceIn(0f, 1f)
        val fr = plan.fps ?: info.fps
        // sound, once
        val audio = File(dir, "audio.mka")
        if (plan.audio != "none" && !audio.exists()) {
            gate(info.durMs * plan.aKbps.toLong() / 8 + 50_000_000)
            val part = File(dir, "audio.part")
            val a = listOf("-hide_banner", "-nostdin", "-y", "-ss", "0", "-i", src, "-vn", "-sn", "-dn", "-map", "0:a:0") +
                (when (plan.audio) { "opus" -> listOf("-c:a", "libopus", "-b:a", "${plan.aKbps}k"); "aac" -> listOf("-c:a", "aac", "-b:a", "${plan.aKbps}k"); else -> listOf("-c:a", "copy") }) +
                listOf("-f", "matroska", part.path)
            if (!Ff.run(a, "audio").ok || !part.renameTo(audio)) { part.delete(); Diag.count("audio.fail"); return null }
        }
        var minCrf = Int.MAX_VALUE; var minV = if (job.vmaf0 > 0) job.vmaf0 else 0.0
        for (i in 0 until n) {
            val done = File(dir, "piece_%03d.mkv".format(Locale.US, i))
            if (i in job.done && done.exists()) { Diag.count("resume.piece_skipped"); minCrf = minOf(minCrf, job.crfs[i].takeIf { it > 0 } ?: job.crf0); continue }
            val est = (plan.estBytes * len(i) / durUs.coerceAtLeast(1)).coerceAtLeast(5_000_000)
            gate(est * 3 + 200_000_000)
            // this part's own CRF (long videos only), tested once and remembered
            var c = job.crfs[i]
            if (c < 0) {
                c = job.crf0
                if (n > 1 && job.vmaf0 > 0) {
                    onStage(Stage.TEST, pct(i, 0f), t("ช่วง ${i + 1}/$n · ทดสอบ", "Part ${i + 1}/$n · testing"))
                    val r = Tuner.part(src, plan, feat, job.crf0, b[i] / 1000, (b[i] + len(i)) / 1000, dir, if (mode == "small" || night) 3 else 2) { _, cc, v ->
                        onStage(Stage.TEST, pct(i, 0f), t("ช่วง ${i + 1}/$n · CRF $cc", "Part ${i + 1}/$n · CRF $cc") + (v?.let { String.format(Locale.US, " · VMAF %.1f", it) } ?: "")) }
                    if (r != null) { c = r.crf; job = job.copy(vmafs = job.vmafs.toMutableList().also { it[i] = r.vmaf }) }
                }
                job = job.copy(crfs = job.crfs.toMutableList().also { it[i] = c }); Db.saveJob(job)
            }
            minCrf = minOf(minCrf, c)
            if (job.vmafs.getOrElse(i) { 0.0 } > 0) minV = if (minV > 0) minOf(minV, job.vmafs[i]) else job.vmafs[i]
            val label = (if (n > 1) t("ช่วง ${i + 1}/$n · ", "Part ${i + 1}/$n · ") else "") + "AV1 · CRF $c · preset ${plan.preset}"
            onStage(Stage.ENCODE, pct(i, 0f), label)
            var ok = encodePiece(src, info, plan, c, b[i], b.getOrNull(i + 1), fr, dir, i, full = true, label = label) { f -> onStage(Stage.ENCODE, pct(i, f), label) }
            if (!ok) { Diag.count("encode.retry_plain"); ok = encodePiece(src, info, plan, c, b[i], b.getOrNull(i + 1), fr, dir, i, full = false, label = label) { f -> onStage(Stage.ENCODE, pct(i, f), label) } }
            if (!ok) return null
            job = job.copy(done = job.done + i, pct = pct(i, 1f), ts = System.currentTimeMillis()); Db.saveJob(job)
        }
        if (n > 1) Diag.note("pieces", job.crfs.joinToString(","))
        // join: pieces in order + sound + the original's dates and place names
        onStage(Stage.VERIFY, 0f, t("รวมไฟล์", "Joining"))
        val list = File(dir, "list.txt"); list.writeText((0 until n).joinToString("\n") { "file '" + "piece_%03d.mkv".format(Locale.US, it) + "'" } + "\n")
        val out = File(dir, "out.mp4"); out.delete()
        val a = ArrayList<String>()
        a += listOf("-hide_banner", "-nostdin", "-y", "-f", "concat", "-safe", "0", "-i", list.path)
        val hasA = plan.audio != "none" && audio.exists()
        if (hasA) a += listOf("-i", audio.path)
        a += listOf("-i", src, "-map", "0:v:0"); if (hasA) a += listOf("-map", "1:a:0")
        a += listOf("-map_metadata", if (hasA) "2" else "1", "-c", "copy", "-movflags", "+faststart", "-metadata", "comment=MeConverter ${BuildConfig.VERSION_NAME} AV1 crf ${job.crfs.joinToString("/")}", out.path)
        if (!Ff.run(a, "join").ok || !out.exists()) { Diag.count("join.fail"); return null }
        return Triple(out, if (minCrf == Int.MAX_VALUE) job.crf0 else minCrf, minV)
    }

    /** One piece: [fromUs, toUs) of the source (to the end when toUs is null), written to a .part file then renamed. */
    private suspend fun encodePiece(src: String, info: Info, p: Plan, crf: Int, fromUs: Long, toUs: Long?, fr: Float, dir: File, i: Int, full: Boolean, @Suppress("UNUSED_PARAMETER") label: String, onP: (Float) -> Unit): Boolean {
        val sv = buildList { add("tune=0"); if (full && p.grain > 0) { add("film-grain=${p.grain}"); add("film-grain-denoise=1") } }.joinToString(":")
        // seek to 3 s before the piece (fast), then cut exactly on the source's own frame times
        val pre = (fromUs - 3_000_000).coerceAtLeast(0)
        // each piece starts at time 0 (else the join leaves a gap); setpts hides the frame rate from SVT-AV1, so a fixed
        // frame rate is set again right after (the plan's, or the source's own)
        val trim = "trim=start=${us(fromUs - pre)}" + (toUs?.let { ":end=${us(it - pre)}" } ?: "") + ",setpts=PTS-STARTPTS" +
            (if (p.fps == null) ",fps=${Tuner.fmt(info.fps)}" else "")
        val part = File(dir, "piece_%03d.part".format(Locale.US, i)); val done = File(dir, "piece_%03d.mkv".format(Locale.US, i))
        val a = ArrayList<String>()
        a += listOf("-hide_banner", "-nostdin", "-y", "-ss", us(pre), "-i", src, "-map", "0:v:0", "-an", "-sn", "-dn")
        a += listOf("-vf", trim + "," + Tuner.chain(p.copy(stab = p.stab && full, denoise = p.denoise && full), true))
        val svIdx = a.size + 9
        a += listOf("-c:v", "libsvtav1", "-preset", "${p.preset}", "-crf", "$crf", "-g", "${(fr * 10).toInt().coerceIn(30, 600)}", "-svtav1-params", Tuner.svt(sv))
        when (info.hdr) {
            MediaFormat.COLOR_TRANSFER_ST2084 -> a += listOf("-color_primaries", "bt2020", "-color_trc", "smpte2084", "-colorspace", "bt2020nc")
            MediaFormat.COLOR_TRANSFER_HLG -> a += listOf("-color_primaries", "bt2020", "-color_trc", "arib-std-b67", "-colorspace", "bt2020nc")
        }
        a += listOf("-progress", "pipe:1", "-nostats", "-f", "matroska", part.path)
        var r = Ff.run(a, "encode_svt", (toUs ?: (info.durMs * 1000)) - fromUs, onProgress = onP)
        if (Tuner.crashed(r) && Tuner.svtExtra.isEmpty()) {
            // SVT-AV1's fast code crashed on this picture size: same settings with its plain C code
            Tuner.svtExtra = "asm=c"; Diag.count("svt.crash_to_c"); part.delete(); a[svIdx] = Tuner.svt(sv)
            r = Ff.run(a, "encode_svt", (toUs ?: (info.durMs * 1000)) - fromUs, onProgress = onP)
        }
        if (!r.ok || !part.exists() || part.length() < 200) { part.delete(); return false }
        return part.renameTo(done)
    }

    /** The new file must open, be as long as the original, keep its sound, and be decodable by this phone. */
    fun verify(ctx: Context, f: File, src: Info, codec: String): String {
        if (!f.exists() || f.length() < 1000) return "bad"
        val ex = MediaExtractor(); var v: MediaFormat? = null; var a: MediaFormat? = null; var dur = 0L
        try {
            ex.setDataSource(f.path)
            for (i in 0 until ex.trackCount) { val fm = ex.getTrackFormat(i); val m = fm.getString(MediaFormat.KEY_MIME) ?: continue
                if (fm.containsKey(MediaFormat.KEY_DURATION)) dur = maxOf(dur, fm.getLong(MediaFormat.KEY_DURATION) / 1000)
                if (m.startsWith("video/") && v == null) v = fm else if (m.startsWith("audio/") && a == null) a = fm }
        } catch (_: Throwable) { return "bad" } finally { ex.release() }
        val vf = v ?: return "bad"
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        if (list.findDecoderForFormat(MediaFormat.createVideoFormat(vf.getString(MediaFormat.KEY_MIME)!!, vf.getInteger(MediaFormat.KEY_WIDTH), vf.getInteger(MediaFormat.KEY_HEIGHT))) == null)
            return if (codec == "av1") "no_av1" else "bad"
        if (src.aMime != null) {
            val af = a ?: return "no_audio"
            val m = af.getString(MediaFormat.KEY_MIME)!!
            val probe = MediaFormat.createAudioFormat(m, af.getInteger(MediaFormat.KEY_SAMPLE_RATE), af.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            if (list.findDecoderForFormat(probe) == null) return "no_audio"
        }
        if (src.durMs > 0 && kotlin.math.abs(dur - src.durMs) > 1500L + src.durMs * 3 / 1000) { Diag.note("verify.dur", "$dur vs ${src.durMs}"); return "bad" }
        val mr = MediaMetadataRetriever()
        try { mr.setDataSource(f.path); mr.getFrameAtTime(dur * 500, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.recycle() ?: return "bad" }
        catch (_: Throwable) { return "bad" } finally { try { mr.release() } catch (_: Throwable) {} }
        return "ok"
    }

    /** Puts the new file where the user chose. Returns its content address. */
    private fun save(ctx: Context, f: File, info: Info, night: Boolean, item: Item): Uri {
        val base = info.name.substringBeforeLast('.').removeSuffix("_mc")
        val name = "${base}_mc.mp4"
        val cr = ctx.contentResolver
        if (Prefs.place == "custom" && Prefs.tree.isNotEmpty()) try {
            val tree = Uri.parse(Prefs.tree)
            val dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val doc = DocumentsContract.createDocument(cr, dir, "video/mp4", name) ?: throw IllegalStateException("createDocument")
            cr.openOutputStream(doc)?.use { o -> f.inputStream().use { it.copyTo(o, 1 shl 20) } } ?: throw IllegalStateException("open")
            // night pass: the earlier output in the same folder is replaced, not kept twice
            if (night && item.outUri.isNotEmpty() && !item.outUri.startsWith("content://media")) try { DocumentsContract.deleteDocument(cr, Uri.parse(item.outUri)) } catch (_: Throwable) {}
            return doc
        } catch (e: Throwable) { CrashLog.record(e, "save.custom"); Diag.count("save.custom.fail") }
        // night pass of a file already saved in MediaStore: write over the earlier output in place
        if (night && item.outUri.startsWith("content://media")) try {
            val u = Uri.parse(item.outUri)
            cr.openOutputStream(u, "wt")?.use { o -> f.inputStream().use { it.copyTo(o, 1 shl 20) } } ?: throw IllegalStateException("open")
            return u
        } catch (e: Throwable) { CrashLog.record(e, "save.night"); Diag.count("save.night.fail") }
        val mine = Environment.DIRECTORY_MOVIES + "/MeConverter/"
        val rel = if (Prefs.place == "replace" && info.relPath.isNotEmpty()) info.relPath else mine
        return try { insert(ctx, f, info, name, rel) } catch (e: Throwable) {
            // Android lets apps add videos only under DCIM, Movies and Pictures: anything else goes to Movies/MeConverter
            if (rel == mine) throw e; Diag.count("save.replace_fallback"); insert(ctx, f, info, name, mine) }
    }

    private fun insert(ctx: Context, f: File, info: Info, name: String, rel: String): Uri {
        val cr = ctx.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, rel); put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (info.dateTaken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, info.dateTaken)
        }
        val col = if (Build.VERSION.SDK_INT >= 29) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val u = cr.insert(col, cv) ?: throw IllegalStateException("insert")
        try {
            cr.openOutputStream(u)?.use { o -> f.inputStream().use { it.copyTo(o, 1 shl 20) } } ?: throw IllegalStateException("open")
            cr.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) { try { cr.delete(u, null, null) } catch (_: Throwable) {}; throw e }
        return u
    }
}
