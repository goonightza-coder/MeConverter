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

    private fun sizeOf(ctx: Context, u: Uri): Long = try { ctx.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize } ?: 0L } catch (_: Throwable) { 0L }
    private fun freeBytes(dir: File) = try { StatFs(dir.path).availableBytes } catch (_: Throwable) { Long.MAX_VALUE }

    suspend fun run(ctx: Context, it: Item, mode: String, night: Boolean = false): Outcome = withContext(Dispatchers.IO) {
        val work = File(ctx.cacheDir, "work${it.id}").apply { deleteRecursively(); mkdirs() }
        // fingerprint of the source, stored with the result so the same content is never converted twice
        val fp = if (night) it.fp else it.fp.ifEmpty { try { Probe.fingerprint(ctx, Uri.parse(it.uri), it.size.takeIf { s -> s > 0 } ?: sizeOf(ctx, Uri.parse(it.uri)), it.durMs) } catch (_: Throwable) { "" } }
        try { body(ctx, it.copy(fp = fp), mode, night, work).copy(fp = fp) }
        catch (e: CancellationException) { throw e }
        catch (e: Throwable) { CrashLog.record(e, "convert"); Diag.count("convert.fail"); Outcome("failed", t("เกิดข้อผิดพลาด: ", "Error: ") + (e.message ?: e.javaClass.simpleName).take(80), fp = fp) }
        finally { work.deleteRecursively() }
    }

    private suspend fun body(ctx: Context, item: Item, mode: String, night: Boolean, work: File): Outcome {
        val uri = Uri.parse(item.uri)
        onStage(Stage.ANALYZE, 0f, "")
        val info = try { Probe.read(ctx, uri) } catch (e: Throwable) { return Outcome("failed", t("เปิดไฟล์นี้ไม่ได้", "Can't open this file")) }
        if (!night) {
            val fp = item.fp
            if (Db.isOutput(fp)) return Outcome("skipped", t("เป็นไฟล์ที่แอปบีบแล้ว", "Already made by this app"))
            Db.doneFor(fp)?.let { d -> if (d.id != item.id) return Outcome("skipped", t("เคยบีบแล้ว", "Converted before")) }
        }
        val has = HashSet<String>().apply { for (n in listOf("deshake", "atadenoise", "libvmaf", "libsvtav1", "libopus")) if (Ff.available() && Ff.has(n)) add(n) }
        val av1 = Planner.av1Possible() && "libsvtav1" in has
        val feat = if (mode == "fast") null else Analyze.run(ctx, info) { p -> onStage(Stage.ANALYZE, p, "") }
        val plan = Planner.make(info, feat, mode, com.goonightza.meconverter.engine.Opts.dec(item.over), has, av1)
        if (plan.skip != null && !night) return Outcome("skipped", plan.skip)
        // room for the new file and the test pieces
        if (freeBytes(ctx.cacheDir) < plan.estBytes * 2 + 300_000_000L) return Outcome("failed", t("ที่ว่างในเครื่องไม่พอ", "Not enough free space"))
        val src = info.path.takeIf { it.isNotEmpty() && File(it).canRead() } ?: run {
            // a file the app cannot read by path (picked from another app): copy it in first
            val f = File(work, "src"); ctx.contentResolver.openInputStream(uri)?.use { i -> f.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }; f.path }
        val out = File(work, "out.mp4")
        var used = plan.engine; var crf = 0; var vmaf = 0.0
        if (plan.engine == "av1") {
            var c = plan.crf
            if (feat != null) {
                onStage(Stage.TEST, 0f, "")
                val tries = if (mode == "small" || night) 6 else 5
                val r = Tuner.run(src, info, feat, plan, work, if (mode == "small" || night) 3 else 2, tries) { n, crfNow, v ->
                    onStage(Stage.TEST, (n - 1f + if (v == null) 0.3f else 1f) / tries, "CRF $crfNow" + (v?.let { String.format(Locale.US, " · VMAF %.1f", it) } ?: "")) }
                if (r != null) { c = r.crf; vmaf = r.vmaf
                    if (!night) Db.learn(feat.vector(info.bppH264, minOf(plan.w, plan.h)), r.crf, r.vmaf)
                    val est = (r.kbps * 1000 * info.durMs / 8000 + plan.aKbps * 125L * info.durMs / 1000).toLong()
                    if (est >= info.size * 0.9 && !night) return Outcome("skipped", t("ประหยัดได้น้อย (ทดสอบแล้ว)", "Little to gain (tested)"))
                } else c = plan.crf - 4
            }
            crf = c
            onStage(Stage.ENCODE, 0f, "")
            var ok = encodeAv1(src, info, plan, c, out, full = true)
            if (!ok) { Diag.count("encode.retry_plain"); out.delete(); ok = encodeAv1(src, info, plan, c, out, full = false) }
            if (!ok) { Diag.count("encode.av1_failed_to_hevc"); used = "hevc" }
        }
        if (used == "hevc") {
            out.delete(); onStage(Stage.ENCODE, 0f, t("ชิปเครื่อง (HEVC)", "Phone chip (HEVC)"))
            Fast.encode(ctx, info, plan.copy(engine = "hevc"), out) { p -> onStage(Stage.ENCODE, p, "") }
        }
        onStage(Stage.VERIFY, 0f, "")
        when (verify(ctx, out, info, used)) {
            "ok" -> {}
            "no_av1" -> { Prefs.set("av1Ok", false); Diag.count("verify.no_av1_decoder"); out.delete(); used = "hevc"
                Fast.encode(ctx, info, plan.copy(engine = "hevc"), out) { p -> onStage(Stage.ENCODE, p, "") }
                if (verify(ctx, out, info, used) != "ok") return Outcome("failed", t("ตรวจไฟล์ใหม่ไม่ผ่าน", "New file failed the check")) }
            "no_audio" -> { Prefs.set("opusOk", false); Diag.count("verify.no_opus")
                // the phone cannot read Opus in MP4: put the source sound back in as AAC, picture untouched
                val fixed = File(out.parentFile, "fix.mp4")
                val r = Ff.run(listOf("-hide_banner", "-nostdin", "-y", "-i", out.path, "-i", src, "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy",
                    "-c:a", "aac", "-b:a", "${plan.aKbps * 3 / 2 + 16}k", "-map_metadata", "1", "-movflags", "+faststart", fixed.path), "remux_aac")
                if (!r.ok || verify(ctx, fixed, info, used) != "ok") return Outcome("failed", t("ตรวจเสียงไม่ผ่าน", "Sound check failed"))
                out.delete(); fixed.renameTo(out) }
            else -> return Outcome("failed", t("ตรวจไฟล์ใหม่ไม่ผ่าน", "New file failed the check"))
        }
        if (out.length() >= info.size * 0.95 && !night) return Outcome("skipped", t("ไฟล์ใหม่ไม่เล็กลง เก็บไฟล์เดิมไว้", "New file isn't smaller; original kept"))
        onStage(Stage.SAVE, 0f, "")
        val outFp = Probe.fingerprintFile(out, info.durMs)
        val dest = save(ctx, out, info, night, item)
        Diag.count("convert.ok.$used")
        return Outcome("done", "", dest.toString(), out.length(), outFp, crf, vmaf, if (used == "av1") "AV1" else "HEVC", plan.w, plan.h, if (night) "small" else mode, info.dw, info.dh, info.codecName)
    }

    private suspend fun encodeAv1(src: String, info: Info, p: Plan, crf: Int, out: File, full: Boolean): Boolean {
        val sv = buildList { add("tune=0"); if (full && p.grain > 0) { add("film-grain=${p.grain}"); add("film-grain-denoise=1") } }.joinToString(":")
        val fr = p.fps ?: info.fps
        val a = ArrayList<String>()
        a += listOf("-hide_banner", "-nostdin", "-y", "-i", src, "-map", "0:v:0", "-map", "0:a:0?", "-sn", "-dn")
        a += listOf("-vf", Tuner.chain(p.copy(stab = p.stab && full, denoise = p.denoise && full), true))
        a += listOf("-c:v", "libsvtav1", "-preset", "${p.preset}", "-crf", "$crf", "-g", "${(fr * 10).toInt().coerceIn(30, 600)}", "-svtav1-params", sv)
        when (info.hdr) {
            MediaFormat.COLOR_TRANSFER_ST2084 -> a += listOf("-color_primaries", "bt2020", "-color_trc", "smpte2084", "-colorspace", "bt2020nc")
            MediaFormat.COLOR_TRANSFER_HLG -> a += listOf("-color_primaries", "bt2020", "-color_trc", "arib-std-b67", "-colorspace", "bt2020nc")
        }
        a += when (p.audio) { "opus" -> listOf("-c:a", "libopus", "-b:a", "${p.aKbps}k"); "aac" -> listOf("-c:a", "aac", "-b:a", "${p.aKbps}k"); "copy" -> listOf("-c:a", "copy"); else -> listOf("-an") }
        a += listOf("-map_metadata", "0", "-movflags", "+faststart", "-metadata", "comment=MeConverter ${BuildConfig.VERSION_NAME} AV1 crf $crf",
            "-progress", "pipe:1", "-nostats", out.path)
        val r = Ff.run(a, "encode_svt", info.durMs * 1000) { pr -> onStage(Stage.ENCODE, pr, "AV1 · CRF $crf · preset ${p.preset}") }
        return r.ok && out.exists() && out.length() > 1000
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
        if (src.durMs > 0 && kotlin.math.abs(dur - src.durMs) > maxOf(1500L, src.durMs * 3 / 100)) { Diag.note("verify.dur", "$dur vs ${src.durMs}"); return "bad" }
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
