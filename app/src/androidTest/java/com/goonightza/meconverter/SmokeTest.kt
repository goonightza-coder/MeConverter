package com.goonightza.meconverter

import android.Manifest
import android.content.ContentValues
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.engine.Analyze
import com.goonightza.meconverter.engine.Feat
import com.goonightza.meconverter.engine.Caps
import com.goonightza.meconverter.engine.Convert
import com.goonightza.meconverter.engine.ConvertService
import com.goonightza.meconverter.engine.Ff
import com.goonightza.meconverter.engine.Jobs
import com.goonightza.meconverter.engine.Learn
import com.goonightza.meconverter.engine.Library
import com.goonightza.meconverter.engine.Originals
import com.goonightza.meconverter.engine.Outcome
import com.goonightza.meconverter.engine.Over
import com.goonightza.meconverter.engine.Planner
import com.goonightza.meconverter.engine.Probe
import com.goonightza.meconverter.engine.Quality
import com.goonightza.meconverter.engine.Stage
import com.goonightza.meconverter.ui.MainActivity
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

/**
 * Emulator test in CI, two tiers: quick() (FFmpeg, one real conversion with quality measuring, screens) runs first;
 * full() runs only if it passes. Writes files/smoke/report.txt and screenshots. Fails if any check fails.
 * The emulator has no video chip: its software HEVC encoder stands in for the phone's, so speeds here mean nothing.
 */
@RunWith(AndroidJUnit4::class)
class SmokeTest {
    @get:Rule val perms: GrantPermissionRule = if (Build.VERSION.SDK_INT >= 33) GrantPermissionRule.grant(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.POST_NOTIFICATIONS)
        else GrantPermissionRule.grant(Manifest.permission.READ_EXTERNAL_STORAGE)
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val out = File(ctx.filesDir, "smoke").apply { deleteRecursively(); mkdirs() }
    private val rep = StringBuilder()
    private var fails = 0
    private fun log(s: String) { Log.i("MCTEST", s); rep.appendLine(s); File(out, "report.txt").writeText(rep.toString()) }
    private fun check(label: String, ok: Boolean, info: String = "") { log((if (ok) "PASS " else "FAIL ") + label + if (info.isNotEmpty()) " · $info" else ""); if (!ok) fails++ }
    private fun f1(d: Double) = String.format(Locale.US, "%.1f", d)

    /** Puts a test video from the test APK into the phone's video list (owned by the app). */
    private fun add(asset: String, name: String): Uri {
        val cv = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/MCTest/") }
        val u = ctx.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv)!!
        InstrumentationRegistry.getInstrumentation().context.assets.open(asset).use { i -> ctx.contentResolver.openOutputStream(u)!!.use { i.copyTo(it) } }
        return u
    }
    private fun shot(name: String) { try { rule.waitForIdle(); val b = rule.onRoot().captureToImage().asAndroidBitmap()
        File(out, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } } catch (e: Throwable) { log("shot $name failed: $e") } }
    private fun tap(text: String, sub: Boolean = false) { val n = rule.onAllNodesWithText(text, substring = sub).onLast(); try { n.performScrollTo() } catch (_: Throwable) {}; n.performClick(); rule.waitForIdle(); Thread.sleep(600) }
    private fun meta(u: Uri): Pair<String?, String?> { val mr = MediaMetadataRetriever(); return try { mr.setDataSource(ctx, u)
        mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE) to mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION) } catch (_: Throwable) { null to null } finally { mr.release() } }

    private var lastLabels = ArrayList<String>()
    @Volatile private var curP = 0f
    @Volatile private var curS: Stage? = null
    private fun row(asset: String, name: String, over: String = ""): Pair<Long, Uri> {
        val u = add(asset, name); val info = Probe.read(ctx, u)
        val id = Db.save(Item(mediaId = info.mediaId, uri = u.toString(), name = name, size = info.size, durMs = info.durMs, status = "running", mode = "fast", over = over, ts = System.currentTimeMillis()))
        return id to u
    }
    private fun store(id: Long, o: Outcome) { Db.save(Db.get(id)!!.copy(status = o.status, reason = o.reason, fp = o.fp, outUri = o.outUri, outSize = o.outSize, outFp = o.outFp, crf = o.kbps, vmaf = o.vmaf,
        outCodec = o.codec, outW = o.w, outH = o.h, srcW = o.srcW, srcH = o.srcH, srcCodec = o.srcCodec, ts = System.currentTimeMillis())) }

    /** One conversion end to end, with the usual checks on the result. */
    private fun convert(asset: String, expect: String, over: String = "", name: String = "test_" + asset.substringBefore('.') + ".mp4"): Pair<Outcome, Long> = runBlocking {
        val (id, u) = row(asset, name, over)
        val info = Probe.read(ctx, u)
        check("$asset size known", info.size > 0, "${info.size}")
        log("--- $asset: ${info.dw}x${info.dh} ${info.fps}fps ${info.codecName} ${info.size / 1000} KB bpp=${"%.3f".format(Locale.US, info.bppH264)} audio=${info.aMime} hdr=${info.hdr} ${info.durMs} ms")
        val f = Analyze.quick(ctx, info)
        log("analyse: kind=${f.kind} motion=${f1(f.motion)} noise=${"%.2f".format(Locale.US, f.noise)} flat=${"%.2f".format(Locale.US, f.flat)} detail=${"%.2f".format(Locale.US, f.detail)} crop=${f.crop} samples=${f.samples.size}")
        val p = Planner.make(info, f, Over.dec(over).o, Over.dec(over).target)
        log("plan: ${Caps.name(p.codec)} ${p.w}x${p.h} fps=${p.fps} ${p.vBps / 1000} kbps k=${"%.2f".format(Locale.US, p.k)} denoise=${p.denoise} audio=${p.audio} ${p.aKbps}k hdr=${p.hdr} est=${p.estBytes / 1000} KB skip=${p.skip}")
        lastLabels = ArrayList(); var last = ""
        val t0 = System.currentTimeMillis()
        val o = Convert.run(ctx, Db.get(id)!!) { s, pr, d -> val k = "$s $d"; if (k != last) { last = k; lastLabels.add(d); log("  stage $s ${(pr * 100).toInt()}% $d") } }
        log("outcome: ${o.status} ${o.reason} · ${o.codec} ${o.w}x${o.h} ${o.kbps} kbps vmaf=${o.vmaf} size ${info.size / 1000} KB -> ${o.outSize / 1000} KB · ${(System.currentTimeMillis() - t0) / 1000}s · encoder ${Diag.noteOf("encoder")}")
        store(id, o)
        if (expect == "?") log("$asset -> ${o.status} ${o.reason}") else check("$asset -> $expect", o.status == expect, o.reason)
        if (o.status == "done") {
            val oi = Probe.read(ctx, Uri.parse(o.outUri))
            check("$asset output readable", oi.durMs > 0 && oi.size == o.outSize, "${oi.codecName} ${oi.dw}x${oi.dh} ${oi.fps}fps audio=${oi.aMime} dur ${oi.durMs} vs ${info.durMs}")
            check("$asset smaller", o.outSize < info.size, "${o.outSize * 100 / info.size.coerceAtLeast(1)}%")
            // a trimmed original (lt.mp4) says a longer length than its picture has: its picture is compared frame by frame below
            if (asset != "lt.mp4") check("$asset same length", kotlin.math.abs(oi.durMs - info.durMs) <= 700L, "${oi.durMs} vs ${info.durMs}")
            if (info.aMime != null && !Over.dec(over).o.mute) check("$asset sound kept", oi.aMime != null, "${oi.aMime}")
        }
        o to id
    }

    /** Frames in a file's picture, and decode errors (FFmpeg reading it to the end). */
    private fun frames(path: String): String = runBlocking {
        val r = Ff.run(listOf("-hide_banner", "-nostdin", "-i", path, "-map", "0:v:0", "-f", "null", "-"), "t_count", keepLines = 40)
        val n = Regex("frame=\\s*(\\d+)").findAll(r.tail).lastOrNull()?.groupValues?.get(1) ?: "?"
        "$n frames, ${r.tail.lines().count { it.contains("error", true) }} error lines"
    }
    /** Which activity is on top (for screen steps). */
    private fun top(): String = try { InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("dumpsys activity activities")
        .let { pfd -> android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readText() }.lines().firstOrNull { it.contains("mResumedActivity") || it.contains("topResumedActivity") }?.trim() ?: "?" } catch (e: Throwable) { "? $e" }
    private fun front() {
        // Android's share sheet can still lie over the app (one "back" came before it was ready)
        var g = 0; while (g++ < 6 && top().let { "intentresolver" in it || "Chooser" in it || "Resolver" in it }) { sh("input keyevent 4"); Thread.sleep(1500); if (g >= 2) { sh("am force-stop com.android.intentresolver"); Thread.sleep(1500) } }
        try { rule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED) } catch (e: Throwable) { log("front: $e") }; rule.waitForIdle(); Thread.sleep(500) }

    /** Quality of every waiting file, measured now (what the service does next to the converters). */
    /** The button in History, pressed for every finished file without a score. */
    private fun measureAll() = runBlocking { Db.done().filter { it.vmaf <= 0 && it.outUri.isNotEmpty() }.forEach { Quality.measureNow(it.id) } }

    private fun sh(cmd: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        .let { pfd -> android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readText() }

    private fun basics() = runBlocking {
        Prefs.set("lang", "en")
        log("device ${Build.MODEL} API ${Build.VERSION.SDK_INT} abis ${Build.SUPPORTED_ABIS.joinToString()}")
        check("ffmpeg file present", Ff.available(), Ff.bin.path)
        val r = Ff.run(listOf("-hide_banner", "-version"), "t_version", keepLines = 400)
        check("ffmpeg runs", r.ok, "code ${r.code} · " + r.tail.lines().take(1).joinToString())
        for (n in listOf("libopus", "libvmaf", "libdav1d", "libsvtav1")) log("has $n = ${Ff.has(n)}")
        check("has libvmaf + libopus", Ff.has("libvmaf") && Ff.has("libopus"))
        log("encoders: " + Caps.summary()); log("best: " + Caps.name(Caps.best()))
        check("a video encoder exists", Caps.encoder(Caps.best()) != null)
    }

    @Test fun quick() {
        basics()
        shot("01_home")
        val (a, aid) = convert("a.mp4", "done")
        if (a.status == "done") {
            val (d0, l0) = meta(add("a.mp4", "meta_probe.mp4")); val (d1, l1) = meta(Uri.parse(a.outUri))
            log("source date=$d0 place=$l0 · new date=$d1 place=$l1")
            if (d0 != null) check("date kept", d1 != null && d1.take(8) == d0.take(8), "$d0 -> $d1")
            if (l0 != null) check("place kept", l1 != null && l1.take(7) == l0.take(7), "$l0 -> $l1")
            check("made is done: nothing left to check or measure", a.vmaf != -1.0 && Db.qaCount() == 0 && Diag.get("done.all_seen") > 0, "vmaf ${a.vmaf} qa ${Db.qaCount()} · ${Diag.noteOf("extras")}")
            val k0 = Learn.summary()
            measureAll()
            val v = Db.get(aid)?.vmaf ?: 0.0
            check("quality measured (VMAF)", v > 40, f1(v) + " · " + Diag.noteOf("measure") + " · realigned ${Diag.get("vmaf.realigned")}")
            log("learned before: $k0 · after: ${Learn.summary()}")
            // the same video again: skipped as converted before; "convert again" makes it, and the earlier file is offered for deletion
            runBlocking {
                val (id2, _) = row("a.mp4", "test_a_again.mp4")
                val o1 = Convert.run(ctx, Db.get(id2)!!) { _, _, _ -> }; store(id2, o1)
                val skipped = Db.get(id2)!!
                com.goonightza.meconverter.engine.Library.again(skipped)
                val o2 = Convert.run(ctx, Db.get(id2)!!.copy(status = "running")) { _, _, _ -> }; store(id2, o2)
                val sup = Db.superseded().map { it.id }
                check("convert again: skipped first, made on request, earlier file offered", com.goonightza.meconverter.engine.Library.convertedBefore(skipped) && o2.status == "done" && aid in sup,
                    "${o1.status} ${o1.reason} → ${o2.status} ${o2.reason} · earlier $sup")
            }
        }
        rule.waitForIdle()
        tap("Queue"); shot("02_queue")
        tap("History"); shot("03_history")
        tap("Settings"); shot("04_settings")
        log("RESULT quick ${if (fails == 0) "ALL PASS" else "$fails FAILED"}")
        assertEquals("failed checks (see report)", 0, fails)
    }

    /** Sections of the full test: all by default; during a fix only some ([test:pieces,service] in the commit message). */
    private val only: Set<String>? = InstrumentationRegistry.getArguments().getString("only")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()?.ifEmpty { null }
    private fun want(s: String) = only == null || s in only!!

    /**
     * 3.30: every class of the app loaded and started, as the phone would (run alone, in a process of its own: a class
     * that fails to start stays broken for that process). 3.29 shipped a class Android refused ("failed to verify"), so
     * nothing could be converted on the phone although every test had passed on a build made another way.
     */
    @Test fun classes() {
        @Suppress("DEPRECATION") val names = dalvik.system.DexFile(ctx.applicationInfo.sourceDir).entries().toList().filter { it.startsWith("com.goonightza.meconverter.") }
        val bad = ArrayList<String>(); var ok = 0
        for (n in names) try { Class.forName(n, true, ctx.classLoader); ok++ }
            catch (e: ExceptionInInitializerError) { ok++ }   // it loaded; only its start needs the app running
            catch (e: VerifyError) { bad.add("$n: ${e.message?.take(300)}") }
            catch (e: LinkageError) { bad.add("$n: ${e.javaClass.simpleName} ${e.message?.take(300)} ${e.cause?.javaClass?.simpleName ?: ""}") }
            catch (_: Throwable) { ok++ }
        android.util.Log.i("MCTEST", "classes: $ok of ${names.size} loaded" + if (bad.isEmpty()) "" else " · refused: " + bad.joinToString(" | "))
        org.junit.Assert.assertTrue("classes: ${names.size} found, refused: ${bad.joinToString(" | ")}", names.size > 100 && bad.isEmpty())
    }

    @Test fun full() {
        basics(); Learn.testNoShort = true
        log("sections: ${only ?: "all"}")
        if (want("convert")) { convertSection(); 
            // the look: a different film and a green picture are nowhere in the original, a shaky 60 fps film made at 30 fps is there
            run { val b = Probe.read(ctx, add("b.mp4", "look_b.mp4")).path; val a = Probe.read(ctx, add("mv.mp4", "look_a.mp4")).path; val g = File(ctx.cacheDir, "look_green.mkv")
                val res = runBlocking { com.goonightza.meconverter.engine.Ff.run(listOf("-hide_banner", "-nostdin", "-y", "-i", a, "-t", "3", "-an", "-vf", "scale=160:-2,drawbox=c=0x00FF00:t=fill", "-c:v", "rawvideo", "-f", "matroska", g.path), "test")
                    listOf(com.goonightza.meconverter.engine.Align.look(b, a, null, 1_000), com.goonightza.meconverter.engine.Align.look(a, g.path, null, 1_000), com.goonightza.meconverter.engine.Align.look(a, b, null, 1_000), com.goonightza.meconverter.engine.Align.look(a, a, null, 1_000)) }
                check("a broken picture is called broken, a good one is not", res[0] === com.goonightza.meconverter.engine.Align.Nowhere && res[1] === com.goonightza.meconverter.engine.Align.Nowhere && res[2] === com.goonightza.meconverter.engine.Align.Nowhere && res[3] !== com.goonightza.meconverter.engine.Align.Nowhere && res[3] != null, res.joinToString { it?.javaClass?.simpleName ?: "null" }); g.delete() }
            check("no good short clip was called broken", Diag.get("piece.bad") == 0 && Diag.get("look.faulty") == 0, "looks ${Diag.get("look.each")} · faulty ${Diag.get("look.faulty")} · ${Diag.noteOf("piece.bad")} · ${Diag.noteOf("look.why")}") }
        if (want("pieces")) piecesSection()
        if (want("care")) careSection()
        if (only != null && "diag" in only!!) { val (o, id) = convert("mdk.mp4", "?"); if (o.status == "done") File(Probe.read(ctx, Uri.parse(o.outUri)).path).copyTo(File(out, "mdk_made.mp4"), true)
            log("diag: ${Db.get(id)?.reason} · ${Diag.noteOf("look.seen")} · ${Diag.noteOf("look.why")} · ${Diag.noteOf("speed.files")} · ${Diag.noteOf("encoder")}") }
        if (want("quality")) qualitySection()
        if (want("match")) matchSection()
        // one section stopping short must not hide what the next one would show
        if (want("replace")) try { replaceSection() } catch (e: Throwable) { check("replace section", false, e.toString()) }
        if (want("service")) serviceSection()
        log("RESULT full ${if (fails == 0) "ALL PASS" else "$fails FAILED"}")
        assertEquals("failed checks (see report)", 0, fails)
    }

    /** Conversions: 60 fps, small files, duplicates, portrait, HDR, size limit, picture only. */
    private fun convertSection() {
        // noisy 60 fps clip: 30 fps, GPU noise filter
        val (b, _) = convert("b.mp4", "done")
        if (b.status == "done") { val oi = Probe.read(ctx, Uri.parse(b.outUri)); File(oi.path).copyTo(File(out, "b_made.mp4"), true); check("60 fps -> 30 fps", oi.fps in 25f..35f, "${oi.fps}") }
        // already small: skipped from its numbers alone, no frames opened
        val e0 = Diag.get("skip.early")
        convert("e.mp4", "skipped")
        check("small file skipped early", Diag.get("skip.early") > e0)
        // the same content again under another name: recognised by fingerprint (a.mp4 was converted by quick())
        convert("a.mp4", "skipped", name = "copy_of_a.mp4")
        runBlocking { Library.scan(ctx) }
        check("duplicate set found", Library.dups.isNotEmpty(), "sets ${Library.dups.size} · videos ${Library.all.size} · candidates ${Library.cand.size}")
        // portrait (rotation 90) stays portrait
        val (po, _) = convert("p.mp4", "done")
        if (po.status == "done") { val oi = Probe.read(ctx, Uri.parse(po.outUri)); check("portrait stays portrait", oi.dw < oi.dh, "${oi.dw}x${oi.dh} rot ${oi.rot}") }
        // HDR (HLG): HDR kept when the encoder can, else made normal
        val (ho, _) = convert("h.mp4", if (Build.MODEL.contains("sdk_gphone")) "?" else "done")
        // the emulator's GPU cannot read 10-bit HDR frames at all: there HDR files fail cleanly (real phones can)
        if (ho.status == "done") { val oi = Probe.read(ctx, Uri.parse(ho.outUri)); log("HDR result: transfer ${oi.hdr} (7 = HLG kept, 0 = made normal) · keep ${Prefs.bool("hdrEncOk", true)} gpu ${Prefs.bool("glToneOk", true)} decoder ${Prefs.bool("mcToneOk", true)}") }
        // target size: no bigger than asked
        val (to, _) = convert("q1.mp4", "done", Over(target = 150_000).enc())
        if (to.status == "done") check("size limit kept", to.outSize <= 165_000, "${to.outSize / 1000} KB for 150 KB")
        // picture only: no sound in the new file, and its original is never deleted
        val (mo, mid) = convert("m.mp4", "done", Over(com.goonightza.meconverter.engine.Opts(mute = true)).enc())
        if (mo.status == "done") { val oi = Probe.read(ctx, Uri.parse(mo.outUri))
            check("sound left out", oi.aMime == null && mo.muted, "audio ${oi.aMime} · ${mo.reason}")
            Prefs.set("autoTrash", true); check("original of a picture-only file is kept", !Originals.wanted(Db.get(mid)!!.copy(vmaf = 95.0))); Prefs.set("autoTrash", false) }
    }

    /** Long videos in pieces: every frame kept, in step, own vs Media3 encoder settings, pause, kill and resume. */
    private fun piecesSection() {
        // long video in pieces (pieces of 6 s here), each with its own bitrate, joined
        Convert.pieceMaxMs = 8_000; Convert.pieceLenMs = 6_000
        Planner.calmFps = false   // frame counts are compared below
        Learn.lanesMin = 4   // l.mp4 (4 pieces): 2 alone, then 2 together, then decide
        Prefs.putBool("lanesOn", true)   // two at once is off by default since 3.13; its trial is still tested here
        val ts0 = Diag.get("join.via_ts")
        val (lo, _) = convert("l.mp4", "done")
        check("made in pieces", lastLabels.any { it.contains("Part 4/4") }, lastLabels.filter { it.startsWith("Part") }.distinct().joinToString(" | "))
        log("joined through MPEG-TS: ${Diag.get("join.via_ts") - ts0 > 0} · two pieces at once: ${Diag.noteOf("lanes")}")
        check("two-at-once trial ran on the long clip", Diag.noteOf("lanes").isNotEmpty())
        Prefs.putBool("lanesOn", false)
        // 3.16: a trimmed original (hidden start): the picture must match the original all the way (OnePlus 10T: a 2-hour
        // file read VMAF 0 in places, the cuts landed seconds away)
        run { val sm0 = Diag.get("pieces.seek_mismatch")
            val (lt, _) = convert("lt.mp4", "done", name = "test_lt.mp4")
            if (lt.status == "done") { val srcP = Probe.read(ctx, Uri.parse(Db.recent(5).first { it.name == "test_lt.mp4" }.uri)).path
                val outP = Probe.read(ctx, Uri.parse(lt.outUri)).path
                val vm = runBlocking { com.goonightza.meconverter.engine.Ff.run(listOf("-hide_banner", "-nostdin", "-i", outP, "-i", srcP, "-lavfi",
                    "[0:v]scale=320:180,setpts=PTS-STARTPTS[a];[1:v]scale=320:180,setpts=PTS-STARTPTS[b];[a][b]libvmaf", "-f", "null", "-"), "test") }.vmaf
                check("trimmed original: picture matches all the way, every frame", (vm ?: 0.0) > 60 && frames(outP).substringBefore(' ') == frames(srcP).substringBefore(' '), "VMAF $vm · seek mismatch ${Diag.get("pieces.seek_mismatch") - sm0} · ${Diag.noteOf("pieces.seek")} · frames new ${frames(outP)} source ${frames(srcP)}") }
        }
        if (lo.status == "done") { val src = Probe.read(ctx, Db.recent(5).first { it.name == "test_l.mp4" }.let { Uri.parse(it.uri) }).path
            val nf = frames(Probe.read(ctx, Uri.parse(lo.outUri)).path); val sf = frames(src)
            check("pieces keep every frame", nf.substringBefore(' ') == sf.substringBefore(' '), "new $nf · source $sf")
            // frames 150, 300, 450 (first frames of pieces 2–4 at 30 fps) must sit at 5, 10 and 15 s: pieces in step
            val t = runBlocking { Ff.run(listOf("-hide_banner", "-nostdin", "-i", Probe.read(ctx, Uri.parse(lo.outUri)).path, "-map", "0:v:0",
                "-vf", "select='eq(n,0)+eq(n,150)+eq(n,300)+eq(n,450)',showinfo", "-f", "null", "-"), "t_pts", keepLines = 80).tail }
                .lines().mapNotNull { Regex("pts_time:([0-9.]+)").find(it)?.groupValues?.get(1)?.toDoubleOrNull() }
            check("joined pieces line up in time", t.size == 4 && (1..3).all { kotlin.math.abs(t[it] - t[0] - 5.0 * it) < 0.02 }, "$t") }
        // the app's own encoder settings vs Media3's, same clip, one piece: frames and quality must match
        runBlocking {
            val u = add("l.mp4", "diag_l.mp4"); val info = Probe.read(ctx, u); val p = Planner.make(info, null)
            for (tuned in listOf(true, false)) {
                val f = File(ctx.cacheDir, "diag_$tuned.mp4")
                try { com.goonightza.meconverter.engine.Fast.piece(ctx, u, info, p, com.goonightza.meconverter.engine.Fast.Way(p.codec, tuned), p.vBps, f) { }
                    val v = Quality.measure(info.path, f.path, p, info.durMs)
                    log("diag ${if (tuned) "own settings" else "Media3 settings"}: ${f.length() / 1000} KB · ${frames(f.path)} · VMAF ${v?.let { f1(it) }} · ${Quality.lastSpots} · ${Diag.noteOf("encoder")}")
                } catch (e: Throwable) { log("diag tuned=$tuned failed: $e") }
            }
        }
        // from here two pieces at once (forced), so pause, kill and resume are checked on that path too
        Learn.lanesOverride = 2
        // pause in the middle of a piece: that piece is made again, finished pieces stay
        val (id2, _) = row("l2.mp4", "test_l2_pause.mp4")
        val d2 = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async { Convert.run(ctx, Db.get(id2)!!) { s, p, _ -> curS = s; curP = p } }
        var w = 0; while (w < 600 && !((Db.job(id2)?.done?.size ?: 0) >= 1 && curS == Stage.ENCODE) && !d2.isCompleted) { Thread.sleep(500); w++ }
        val redo0 = Diag.get("pause.piece_redo")
        Jobs.paused = true; Thread.sleep(3000); val p1 = curP; Thread.sleep(4000); val p2 = curP
        check("pause stops the work", p2 - p1 < 0.02f && Diag.get("pause.piece_redo") > redo0, "at ${(p1 * 100).toInt()}% -> ${(p2 * 100).toInt()}% · redo ${Diag.get("pause.piece_redo") - redo0} · done pieces ${Db.job(id2)?.done}")
        Jobs.paused = false
        val o2 = runBlocking { d2.await() }; store(id2, o2)
        check("resume after pause finishes", o2.status == "done", "${o2.reason} ${o2.outSize / 1000} KB")
        run { val sp = Diag.noteOf("speed.files").substringBefore(" | "); val s = Regex("paused (\\d+) s").find(sp)?.groupValues?.get(1)?.toInt() ?: -1
            check("report: the pause is told apart from the work, and the highest heat is told", s in 5..12 && Regex("heat \\d→\\d, highest \\d").containsMatchIn(sp), sp) }
        // killed in the middle: finished pieces are kept and reused (tried twice: on the emulator the timing of a kill
        // sometimes lands while the work folder is being written; logged when it does)
        var id3 = 0L; var u3: Uri = Uri.EMPTY; var j3: com.goonightza.meconverter.core.Job? = null
        for (attempt in 1..2) {
            val r3 = row("l3.mp4", "test_l3_kill$attempt.mp4"); id3 = r3.first; u3 = r3.second
            run { val i3 = Probe.read(ctx, u3); val fp = Probe.fingerprint(ctx, u3, i3.size, i3.durMs)
                var g = 0; while (g++ < 5) { val d = Db.doneFor(fp) ?: break; Db.save(d.copy(fp = "old_" + d.fp)) } }
            Convert.testPieceDelayMs = 4000   // the emulator is fast at this size: the kill must land before the last piece
            val d3 = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async { Convert.run(ctx, Db.get(id3)!!) }
            w = 0; while (w < 3000 && (Db.job(id3)?.done?.isEmpty() != false) && !d3.isCompleted) { Thread.sleep(100); w++ }
            val jb = Db.job(id3)?.done
            runBlocking { d3.cancelAndJoin() }
            Convert.testPieceDelayMs = 0
            j3 = Db.job(id3)
            if (j3 != null) break
            log("kill test attempt $attempt: work gone after the kill · done before the kill $jb · completed ${d3.isCompleted} cancelled ${d3.isCancelled} · ${w / 10.0} s")
        }
        check("unfinished work kept after a kill", j3 != null && j3.done.isNotEmpty() && j3.done.all { File(j3.dir, "piece_%03d.mp4".format(Locale.US, it)).exists() }, "done ${j3?.done} at ${((j3?.pct ?: 0f) * 100).toInt()}%")
        val before = Diag.get("resume.piece_skipped"); val kr0 = Diag.get("resume.keys_read")
        val o3 = runBlocking { Convert.run(ctx, Db.get(id3)!!) }; store(id3, o3)
        check("resumed: the original's keyframes and frame times read again for the pieces still to make", Diag.get("resume.keys_read") > kr0  , "read ${Diag.get("resume.keys_read") - kr0}")
        check("resumed without redoing finished pieces", o3.status == "done" && Diag.get("resume.piece_skipped") > before, "${o3.status} ${o3.reason} skipped ${Diag.get("resume.piece_skipped") - before}")
        if (o3.status == "done") { val oi = Probe.read(ctx, Uri.parse(o3.outUri)); val si = Probe.read(ctx, u3)
            check("resumed file has the full length", kotlin.math.abs(oi.durMs - si.durMs) <= 700, "${oi.durMs} vs ${si.durMs}")
            val nf = frames(oi.path); val sf = frames(si.path)
            check("two pieces at once keep every frame", nf.substringBefore(' ') == sf.substringBefore(' '), "new $nf · source $sf · used ${Diag.get("lanes.used")}") }
        // a piece of the wrong length is caught at once and made again the next way (2.5: a file came out 108 s too long)
        Learn.lanesOverride = 1
        val bad0 = Diag.get("piece.length_bad"); val tunedBefore = com.goonightza.meconverter.core.Prefs.bool("tunedOk", true)
        Convert.testBadPiece = 1
        val (id4, u4) = row("l2.mp4", "test_l2_badpiece.mp4")
        // the same clip was made above: hide that so this run is not skipped as "converted before"
        run { val i4 = Probe.read(ctx, u4); val fp = Probe.fingerprint(ctx, u4, i4.size, i4.durMs)
            var g = 0; while (g++ < 5) { val d = Db.doneFor(fp) ?: break; Db.save(d.copy(fp = "old_" + d.fp)) } }
        val o4 = runBlocking { Convert.run(ctx, Db.get(id4)!!) }; store(id4, o4); Convert.testBadPiece = null
        check("wrong-length piece is made again", o4.status == "done" && Diag.get("piece.length_bad") > bad0,
            "${o4.status} ${o4.reason} · caught ${Diag.get("piece.length_bad") - bad0} · ${Diag.noteOf("piece.length")}")
        if (o4.status == "done") { val oi = Probe.read(ctx, Uri.parse(o4.outUri)); val si = Probe.read(ctx, u4)
            check("made-again file has the full length", kotlin.math.abs(oi.durMs - si.durMs) <= 700, "${oi.durMs} vs ${si.durMs}") }
        com.goonightza.meconverter.core.Prefs.putBool("tunedOk", tunedBefore)
        // 3.24: a piece of an odd size is looked at before joining; one found faulty is made again alone
        run { val f0 = Diag.get("odd.faulty"); Learn.lanesOverride = 2; Convert.testOddPiece = 2
            val (ido, uo) = row("l3.mp4", "test_l3_odd.mp4")
            run { val i6 = Probe.read(ctx, uo); val fp = Probe.fingerprint(ctx, uo, i6.size, i6.durMs); var g = 0; while (g++ < 5) { val d = Db.doneFor(fp) ?: break; Db.save(d.copy(fp = "old_" + d.fp)) } }
            val oo = runBlocking { Convert.run(ctx, Db.get(ido)!!) }; store(ido, oo); Convert.testOddPiece = null; Learn.lanesOverride = 1
            val fr = if (oo.status == "done") frames(Probe.read(ctx, Uri.parse(oo.outUri)).path).substringBefore(' ') else "?"
            check("odd piece made again before joining, every frame kept", oo.status == "done" && Diag.get("odd.faulty") == f0 + 1 && fr == frames(Probe.read(ctx, uo).path).substringBefore(' '), "${oo.status} ${oo.reason} · looked ${Diag.get("odd.looked")} · frames $fr") }
        val oddMade = Diag.get("piece.bad"); log("pieces called broken so far: $oddMade · ${Diag.noteOf("piece.bad")}")
        // a part of the original that is itself too long (frames an editing app cut off, 2.6 on the OnePlus 10T): cut again
        // by time and made again with the same settings, and the encoder is not blamed
        val ct0 = Diag.get("piece.cut_by_time"); val way0 = Diag.get("encode.next_way")
        Convert.testLongSource = 2
        val (id5, u5) = row("l2.mp4", "test_l2_longsrc.mp4")
        run { val i5 = Probe.read(ctx, u5); val fp = Probe.fingerprint(ctx, u5, i5.size, i5.durMs)
            var g = 0; while (g++ < 5) { val d = Db.doneFor(fp) ?: break; Db.save(d.copy(fp = "old_" + d.fp)) } }
        val o5 = runBlocking { Convert.run(ctx, Db.get(id5)!!) }; store(id5, o5); Convert.testLongSource = null
        check("too-long part of the original is cut by time", o5.status == "done" && Diag.get("piece.cut_by_time") > ct0 && Diag.get("encode.next_way") == way0,
            "${o5.status} ${o5.reason} · cut by time ${Diag.get("piece.cut_by_time") - ct0} · next way ${Diag.get("encode.next_way") - way0} · ${Diag.noteOf("piece.length")}")
        if (o5.status == "done") { val oi = Probe.read(ctx, Uri.parse(o5.outUri)); val si = Probe.read(ctx, u5)
            check("cut-by-time file has the full length", kotlin.math.abs(oi.durMs - si.durMs) <= 700, "${oi.durMs} vs ${si.durMs}")
            val nf = frames(oi.path); val sf = frames(si.path)
            check("cut-by-time file keeps every frame", nf.substringBefore(' ') == sf.substringBefore(' '), "new $nf · source $sf") }
        log("source notes: ${Diag.noteOf("source.keyframes")} · beyond end: ${Diag.noteOf("source.beyond_end")}")
        // analysis when Android's frame reader gives nothing: FFmpeg reads keyframes instead, within the time limit
        runBlocking {
            val u = add("l.mp4", "an_l.mp4"); val info = Probe.read(ctx, u)
            val fa = try { Analyze.testNoFf = true; Analyze.quick(ctx, info) } finally { Analyze.testNoFf = false }
            val v0 = Diag.get("analyze.via_ffmpeg"); Analyze.testNoReader = true
            val t0 = System.currentTimeMillis(); val fb = try { Analyze.quick(ctx, info) } finally { Analyze.testNoReader = false }
            val ms = System.currentTimeMillis() - t0
            // 3.33: FFmpeg measures motion and detail too, and sees the same video as Android's readers
            val near = (3 downTo 1).any { fa.samples.size >= it } && fb.samples.size >= 2 && fb.kind != "?" && (fa.samples.size < 2 || (fa.kind == fb.kind && kotlin.math.abs(fa.motion - fb.motion) < 3)) && fb.detail != 1.0
            check("analysis: FFmpeg measures motion and detail like Android's readers", near, "Android ${fa.kind} motion ${f1(fa.motion)} flat ${f1(fa.flat)} detail ${f1(fa.detail)} n ${fa.samples.size} · FFmpeg ${fb.kind} motion ${f1(fb.motion)} flat ${f1(fb.flat)} detail ${f1(fb.detail)} n ${fb.samples.size}")
            check("analysis by FFmpeg alone", Diag.get("analyze.via_ffmpeg") > v0 && kotlin.math.abs(fb.luma - fa.luma) < 20 && ms < 9000,
                "luma ${f1(fb.luma)} vs ${f1(fa.luma)} · ${ms} ms · crop ${fb.crop} vs ${fa.crop}")
        }
        // a downloaded .mp4 in fragments: found as such, analysed by FFmpeg within the limit, cut into pieces in one pass
        run {
            val u = add("fr.mp4", "frag_fr.mp4"); val info = Probe.read(ctx, u)
            val t0 = System.currentTimeMillis(); val f = runBlocking { Analyze.quick(ctx, info) }; val ms = System.currentTimeMillis() - t0
            check("file in fragments found and analysed quickly", Probe.fragmented(info.path) && ms < 9000 && f.luma != 128.0, "fragmented ${Probe.fragmented(info.path)} · $ms ms · luma ${f1(f.luma)}")
            Learn.lanesOverride = 1
            val (id8, u8) = row("fr.mp4", "test_fr.mp4")
            val o8 = runBlocking { Convert.run(ctx, Db.get(id8)!!) }; store(id8, o8)
            if (o8.status == "done") { val oi = Probe.read(ctx, Uri.parse(o8.outUri)); val si = Probe.read(ctx, u8)
                check("file in fragments converted in pieces, every frame", frames(oi.path).substringBefore(' ') == frames(si.path).substringBefore(' ') && kotlin.math.abs(oi.durMs - 20_021) <= 700,
                    "${frames(oi.path)} vs ${frames(si.path)} · ${oi.durMs} ms (20021 real; Android reads the original as ${si.durMs})") }
            else check("file in fragments converted", false, "${o8.status} ${o8.reason}")
        }
        // the decode check: a good joined file passes, a damaged copy is caught (3.7: green flashes after joins on the phone)
        run {
            val good = Db.history().firstOrNull { it.name == "test_l.mp4" }?.let { Probe.read(ctx, Uri.parse(it.outUri)).path }
            if (good != null && File(good).canRead()) {
                val b = listOf(0L, 5_000_000L, 10_000_000L, 15_000_000L)
                val ok = runBlocking { Convert.decodeCheck(File(good), b, 20_021) }
                val bad = File(ctx.cacheDir, "damaged.mp4"); File(good).copyTo(bad, true)
                java.io.RandomAccessFile(bad, "rw").use { f -> var p = f.length() / 3; while (p < f.length() * 2 / 3) { f.seek(p); f.write(ByteArray(64)); p += 4096 } }
                val found = runBlocking { Convert.decodeCheck(bad, b, 20_021, quiet = true) }
                check("decode check: good file passes, damaged copy caught", ok.isEmpty() && found.isNotEmpty(), "good ${ok.size} faults · damaged ${found.size} faults · ${Diag.noteOf("check.decode")}")
                bad.delete()
                // green frames (3.11): a normal file has none; a copy painted green is caught
                val gm = File(ctx.cacheDir, "green.mkv")
                runBlocking { com.goonightza.meconverter.engine.Ff.run(listOf("-hide_banner", "-nostdin", "-y", "-i", good, "-t", "1", "-an", "-vf", "scale=160:-2,drawbox=c=0x00FF00:t=fill",
                    "-c:v", "rawvideo", "-f", "matroska", gm.path), "test") }
                val g0 = runBlocking { Convert.frameCheck(File(good), null, 1.5) }; val gk = runBlocking { Convert.frameCheck(File(good), keyOnly = true) }
                val g1 = if (gm.length() > 0) runBlocking { Convert.frameCheck(gm) } else -9
                check("green frames: none in a good file, found in a green copy", g0 == 0 && gk == 0 && g1 > 0, "good $g0 / keyframes $gk · green copy $g1")
                gm.delete()
                // 3.12: a window reads only its own seconds (green from 15 s on: not seen in the first 1.5 s, seen from 15 s)
                val gl = File(ctx.cacheDir, "green_late.mkv")
                runBlocking { com.goonightza.meconverter.engine.Ff.run(listOf("-hide_banner", "-nostdin", "-y", "-i", good, "-an", "-vf", "scale=160:-2,drawbox=c=0x00FF00:t=fill:enable='gte(t,15)'",
                    "-c:v", "rawvideo", "-f", "matroska", gl.path), "test") }
                val t0 = System.currentTimeMillis()
                val w0 = runBlocking { Convert.frameCheck(gl, null, 1.5) }; val tw = System.currentTimeMillis() - t0
                val w15 = runBlocking { Convert.frameCheck(gl, 15.5, 1.5) }
                check("check window reads only its own seconds", w0 == 0 && w15 > 0, "first 1.5 s: $w0 green in $tw ms · from 15.5 s: $w15 green")
                // 3.14: the structure read without decoding; parameter sets taken out leave a clean, playable file
                val nr = com.goonightza.meconverter.engine.Nal.scan(File(good))
                var stripOk = true; var stripLen = 0L
                if (nr?.hevc == true) { val so = File(ctx.cacheDir, "strip.mp4"); stripOk = runBlocking { com.goonightza.meconverter.engine.Nal.strip(File(good), so) }
                    stripLen = so.length(); if (stripOk) stripOk = frames(so.path).substringBefore(' ') == frames(good).substringBefore(' '); so.delete() }
                check("file structure read, parameter sets can be taken out", nr != null && nr.clean && stripOk, "${nr?.text()} · strip ok $stripOk (${stripLen / 1000} KB)")
                // 3.13: flashes in the middle of a piece, found frame by frame; a normal file has none
                val gf = File(ctx.cacheDir, "flash.mkv")
                runBlocking { com.goonightza.meconverter.engine.Ff.run(listOf("-hide_banner", "-nostdin", "-y", "-i", good, "-an", "-vf", "scale=160:-2,drawbox=c=0x20C020:t=fill:enable='between(t,10,10.05)'",
                    "-c:v", "rawvideo", "-f", "matroska", gf.path), "test") }
                val fGood = runBlocking { Convert.flashes(File(good)) }; val fBad = runBlocking { Convert.flashes(gf) }
                check("green flashes found frame by frame, none in a good file", fGood?.isEmpty() == true && fBad != null && fBad.isNotEmpty() && fBad.all { it in 9.9..10.2 },
                    "good ${fGood?.size} · flashed copy $fBad")
                gf.delete()
                gl.delete()
            } else log("decode check skipped: no joined file")
            // "when done" per file: stored with the queue entry; picture-only never replaces
            val o1 = com.goonightza.meconverter.engine.Over.dec(com.goonightza.meconverter.engine.Over(com.goonightza.meconverter.engine.Opts(), false, 0, 3).enc())
            // 3.10: without sound a replace chosen (and confirmed) for the file stands; Settings' replace never drops sound
            val o2 = com.goonightza.meconverter.engine.Over(com.goonightza.meconverter.engine.Opts(mute = true), false, 0, 3)
            val keepDest = com.goonightza.meconverter.engine.Dest.fromPrefs()
            com.goonightza.meconverter.engine.Dest.setPrefs(com.goonightza.meconverter.engine.Dest.REPLACE_TRASH)
            val o3 = com.goonightza.meconverter.engine.Over(com.goonightza.meconverter.engine.Opts(mute = true))
            val d3 = o3.dest(); val ma = Prefs.muteAll; Prefs.set("muteAll", true); Prefs.set("muteGone", true); val d4 = o3.dest(); Prefs.set("muteAll", false); val d5 = o3.dest(); Prefs.set("muteAll", ma); com.goonightza.meconverter.engine.Dest.setPrefs(keepDest)
            check("when-done choice kept per file; Settings' replace keeps a picture-only file's original", o1.dest() == 3 && o2.dest() == 3 && d3 == 0 && d4 == 2 && d5 == 0 && !Prefs.muteGone, "$d4 $d5 ${o1.dest()} · muted chosen ${o2.dest()} · muted by Settings $d3")
            // quality target per file (3.9): stored with the entry, old entries fall back to Settings, and it changes the plan
            val q1 = com.goonightza.meconverter.engine.Over.dec(com.goonightza.meconverter.engine.Over(q = 95).enc())
            val q0 = com.goonightza.meconverter.engine.Over.dec("v2;1101100;0;0;-1")
            val lu = Db.history().firstOrNull { it.name == "test_l.mp4" }?.outUri.orEmpty()
            val inf = if (lu.isNotEmpty()) Probe.read(ctx, Uri.parse(lu)) else null
            val e90 = inf?.let { com.goonightza.meconverter.engine.Planner.make(it, null, q = 90).estBytes } ?: 0L
            val e95 = inf?.let { com.goonightza.meconverter.engine.Planner.make(it, null, q = 95).estBytes } ?: 1L
            val r1 = com.goonightza.meconverter.engine.Over.dec(com.goonightza.meconverter.engine.Over(r = 480).enc())
            val w480 = inf?.let { com.goonightza.meconverter.engine.Planner.make(it, null, maxShort = 480) }
            check("resolution kept per file and used by the plan", r1.r() == 480 && q0.r() == Prefs.maxShort && (w480 == null || minOf(w480.w, w480.h) <= 480),
                "r ${r1.r()} · old ${q0.r()} · plan ${w480?.w}x${w480?.h}")
            // 3.20: a check that finds nothing in ten files while costing time switches itself off, and comes back on a problem
            run { val C = com.goonightza.meconverter.engine.Checks
                C.reset(); repeat(9) { C.record(C.JOIN, 20_000, 0, 600_000) }; val stillOn = C.on(C.JOIN)
                C.record(C.JOIN, 20_000, 0, 600_000); val off = !C.on(C.JOIN)
                repeat(12) { C.record(C.STRUCT, 100, 0, 600_000) }; val cheapStays = C.on(C.STRUCT)
                C.reopen(C.JOIN, "test"); val back = C.on(C.JOIN); val sum = C.summary()
                C.reset()
                // 3.21: size tests: a setting under test overrides the learned one only while it is tried
                val F = com.goonightza.meconverter.engine.Fast
                val d0 = F.qpMinAdd(); F.qpMinTry = d0 + 4; val tried = F.qpMinAdd(); F.qpMinTry = null
                check("size test setting applies only while tried", tried == d0 + 4 && F.qpMinAdd() == d0, "learned $d0 · tried $tried · after ${F.qpMinAdd()}")
                check("AI switches a costly quiet check off, keeps a cheap one, brings it back on a problem", stillOn && off && cheapStays && back && sum.size >= 3, sum.joinToString(" | ")) }
            log("picture check: off for slowness ${Diag.get("match.off_slow")} · confirmed with VMAF ${Diag.get("piece.match_confirm")} · skipped warm ${Diag.get("match.skipped_warm")}")
            check("no normal piece flagged by the piece checks", Diag.get("piece.bad") == oddMade && oddMade <= 1 && Diag.get("piece.check_systematic") == 0 && Diag.get("piece.match_low") == 0 && Diag.get("piece.match_systematic") == 0,
                "bad ${Diag.get("piece.bad")} · systematic ${Diag.get("piece.check_systematic")} · far ${Diag.get("piece.match_low")}/${Diag.get("piece.match_systematic")} · ${Diag.noteOf("piece.bad")} ${Diag.noteOf("piece.match")}")
            check("quality target kept per file and used by the plan", q1.q() == 95 && q0.q() == Prefs.quality && e95 > e90, "q ${q1.q()} · old ${q0.q()} · est 90: ${e90 / 1000} KB 95: ${e95 / 1000} KB")
        }
        // a 50 s clip with the real settings: two halves, made two at once, every frame kept
        run {
            val pm = Convert.pieceMaxMs; val pl = Convert.pieceLenMs
            Convert.pieceMaxMs = 40_000; Convert.pieceLenMs = 60_000; Learn.lanesOverride = 2
            val u0 = Diag.get("lanes.used_2")
            val (id9, u9) = row("md.mp4", "test_md.mp4")
            val o9 = try { runBlocking { Convert.run(ctx, Db.get(id9)!!) } } finally { Convert.pieceMaxMs = pm; Convert.pieceLenMs = pl }; store(id9, o9)
            if (o9.status == "done") { val oi = Probe.read(ctx, Uri.parse(o9.outUri)); val si = Probe.read(ctx, u9)
                check("50 s clip in two halves at once, every frame", Diag.get("lanes.used_2") > u0 && frames(oi.path).substringBefore(' ') == frames(si.path).substringBefore(' ') && kotlin.math.abs(oi.durMs - si.durMs) <= 700,
                    "two at once ${Diag.get("lanes.used_2") - u0} · ${frames(oi.path)} vs ${frames(si.path)} · ${oi.durMs} vs ${si.durMs}") }
            else check("50 s clip in two halves", false, "${o9.status} ${o9.reason}")
        }
        // three pieces at once (forced here): every frame kept, full length
        run {
            Learn.lanesOverride = 3
            val (id6, u6) = row("l3.mp4", "test_l3_three.mp4")
            run { val i6 = Probe.read(ctx, u6); val fp = Probe.fingerprint(ctx, u6, i6.size, i6.durMs)
                var g = 0; while (g++ < 5) { val d = Db.doneFor(fp) ?: break; Db.save(d.copy(fp = "old_" + d.fp)) } }
            val o6 = runBlocking { Convert.run(ctx, Db.get(id6)!!) }; store(id6, o6)
            if (o6.status == "done") { val oi = Probe.read(ctx, Uri.parse(o6.outUri)); val si = Probe.read(ctx, u6)
                check("three pieces at once keep every frame", frames(oi.path).substringBefore(' ') == frames(si.path).substringBefore(' ') && kotlin.math.abs(oi.durMs - si.durMs) <= 700,
                    "${frames(oi.path)} vs ${frames(si.path)} · ${oi.durMs} vs ${si.durMs} · used ${Diag.get("lanes.used_3")}") }
            else check("three pieces at once", false, "${o6.status} ${o6.reason}")
        }
        // a still screen: found from the stored frame sizes alone, and such pieces made with fewer frames at full length
        run {
            val u = add("st.mp4", "still_st.mp4"); val si = Probe.read(ctx, u)
            val f = Convert.staticFps(si.path, listOf(0L, 6_000_000L, 12_000_000L), si.durMs * 1000, 30f)
            check("still screen found from frame sizes", f.all { it != null && it <= 10f }, "$f")
            Learn.lanesOverride = 1; Convert.testStaticPieces = setOf(1, 2)
            val (id7, u7) = row("l.mp4", "test_l_still.mp4")
            run { val i7 = Probe.read(ctx, u7); val fp = Probe.fingerprint(ctx, u7, i7.size, i7.durMs)
                var g = 0; while (g++ < 5) { val d = Db.doneFor(fp) ?: break; Db.save(d.copy(fp = "old_" + d.fp)) } }
            val o7 = try { runBlocking { Convert.run(ctx, Db.get(id7)!!) } } finally { Convert.testStaticPieces = null }; store(id7, o7)
            if (o7.status == "done") { val oi = Probe.read(ctx, Uri.parse(o7.outUri))
                val nf = frames(oi.path).substringBefore(' ').toIntOrNull() ?: 0
                check("still pieces: fewer frames, full length", nf in 300..460 && kotlin.math.abs(oi.durMs - si.durMs.coerceAtLeast(1)) < 100_000 && kotlin.math.abs(oi.durMs - Probe.read(ctx, u7).durMs) <= 700,
                    "$nf frames (600 before) · ${oi.durMs} ms") }
            else check("still pieces", false, "${o7.status} ${o7.reason}")
        }
        log("first piece measured while the rest is made: ${Diag.noteOf("infile").ifEmpty { "not finished in time (dropped, never waited for)" }} · adjusted ${Diag.get("infile.adjusted")}")
        log("sound: ${Diag.noteOf("audio.channels")} · one channel ${Diag.get("audio.mono")} · speech ${Diag.get("audio.speech")}")
        // calm videos get fewer frames (decided from the analysis numbers)
        run {
            val info = Probe.read(ctx, add("l.mp4", "calm_l.mp4"))
            val still = Feat(0.5, 0.0, 0.5, 100.0, 0.8, 0.5, null, listOf(0L), listOf(0L to 0.4, 5000L to 0.9))
            val talk = Feat(1.0, 0.0, 2.0, 100.0, 0.1, 0.5, null, listOf(0L), listOf(0L to 1.2, 5000L to 1.6))
            val busy = Feat(6.0, 0.0, 2.0, 100.0, 0.1, 0.5, null, listOf(0L), listOf(0L to 5.0, 5000L to 7.0))
            Planner.calmFps = true
            val a = Planner.make(info, still).fps; val b = Planner.make(info, talk).fps; val c = Planner.make(info, busy).fps
            check("calm videos keep their frames", a == null && b == null && c == null, "still screen $a · calm talk $b · busy $c")
        }
        // History: an entry taken out is gone from the list only; the app still knows the video and the space freed
        run {
            val h = Db.history(); val d = h.firstOrNull { it.fp.isNotEmpty() }
            if (d != null) { val saved0 = Db.savedBytes()
                Db.hide(listOf(d.id))
                check("removed from History, still remembered", Db.history().none { it.id == d.id } && Db.doneFor(d.fp) != null && Db.savedBytes() == saved0 && Db.recent(100).none { it.id == d.id },
                    "history ${h.size} -> ${Db.history().size} · remembered ${Db.doneFor(d.fp) != null} · saved ${saved0} vs ${Db.savedBytes()}") }
        }
        // new videos by themselves: armed only while the setting is on
        run {
            val js = ctx.getSystemService(android.app.job.JobScheduler::class.java)
            com.goonightza.meconverter.core.Prefs.set("autoNew", true); com.goonightza.meconverter.engine.NewVideos.schedule(ctx); val on = js.getPendingJob(7301) != null
            com.goonightza.meconverter.core.Prefs.set("autoNew", false); com.goonightza.meconverter.engine.NewVideos.schedule(ctx); val off = js.getPendingJob(7301) == null
            check("new-video watcher on and off", on && off, "on $on off $off")
        }
        Learn.lanesOverride = null; Learn.lanesMin = 5
        Convert.pieceMaxMs = 40_000; Convert.pieceLenMs = 60_000
    }

    /** A file whose content was converted before, made to look new. */
    private fun fresh(asset: String, name: String): Pair<Long, Uri> { val x = row(asset, name); val i = Probe.read(ctx, x.second); val fp = Probe.fingerprint(ctx, x.second, i.size, i.durMs)
        var g = 0; while (g++ < 9) { val d = Db.doneFor(fp) ?: break; Db.save(d.copy(fp = "old_" + d.fp)) }; return x }
    private fun same(o: Outcome, u: Uri): Boolean = o.status == "done" && frames(Probe.read(ctx, Uri.parse(o.outUri)).path).substringBefore(' ') == frames(Probe.read(ctx, u).path).substringBefore(' ')

    /** 3.26: the new file is its original in six ways (picture, timing, sound, length, colours and shape, playing), whatever the cause. */
    private fun matchSection() {
        val A = com.goonightza.meconverter.engine.Align; val S = com.goonightza.meconverter.engine.Sound; val K = com.goonightza.meconverter.engine.Clock
        val pm = Convert.pieceMaxMs; val pl = Convert.pieceLenMs; Convert.pieceMaxMs = 8_000; Convert.pieceLenMs = 6_000; Planner.calmFps = false; Learn.lanesOverride = 2
        fun clean() { Db.queued().filter { it.name.startsWith("m6_") }.forEach { Db.delete(it.id) } }
        clean()
        fun offs(u: Uri, o: Uri) = runBlocking { val s = Probe.read(ctx, u).path; val f = Probe.read(ctx, o).path; listOf(2000L, 7500L, 10_000L, 13_000L, 17_000L).map { A.at(s, f, null, it)?.ms } }
        fun sound(u: Uri, o: Uri) = runBlocking { S.check(Probe.read(ctx, u).path, Probe.read(ctx, o).path, Probe.read(ctx, u).durMs) }
        // files with times of their own
        var lastMade = ""
        for ((asset, what) in listOf("mv.mp4" to "plain", "mvl.mp4" to "picture 0.2 s after the sound", "mva.mp4" to "sound 0.3 s after the picture", "mve.mp4" to "edits Android does not follow", "mvc.mp4" to "a part left out in the middle")) try {
            clean(); val edited = asset == "mve.mp4" || asset == "mvc.mp4"; val near = if (edited) 70 else 25; val c0 = Diag.get("clock.moved"); Diag.note("clock", ""); val (id, u) = fresh(asset, "m6_$asset"); val i = Probe.read(ctx, u)
            val (pb, _) = Convert.pieces(ctx, i); val keys = runBlocking { pb.map { K.keyAt(i.path, it, i.fps)?.div(1000) } }
            val o = runBlocking { Convert.run(ctx, Db.get(id)!!) }; store(id, o); lastMade = "${o.status} ${o.reason}"
            val of = offs(u, Uri.parse(o.outUri)); val sd = sound(u, Uri.parse(o.outUri))
            val now = Db.get(id)!!; val of2 = of; val sd2 = sd; val can = if (asset == "mv.mp4") runBlocking { Quality.measureNow(id) } else true
            val info = "Android's pieces ${pb.map { it / 1000 }}, their keyframes by the file's own time $keys · edits ${K.edits(i.path)} · clock ${Diag.get("clock.moved") - c0} ${Diag.noteOf("clock")} · rejoined ${Diag.noteOf("clock.rejoin")} · new file off by $of ms, sound ${sd?.text} · ${now.status} · AI ${com.goonightza.meconverter.engine.Ai.of(id)}"
            // edits in the middle: found and put right after converting; the seconds between an edit and the next keyframe may stay two frames off
            if (edited) { log("times: $what: $info"); try { log("its keyframes: " + runBlocking { Ff.run(listOf("-hide_banner", "-nostdin", "-skip_frame", "nokey", "-i", Probe.read(ctx, Uri.parse(o.outUri)).path, "-an", "-vf", "showinfo", "-f", "null", "-"), "test", keepLines = 150) }.tail.lines().mapNotNull { Regex("pts_time:([0-9.]+)").find(it)?.groupValues?.get(1) }) } catch (_: Throwable) {} } else check("times: $what: right as it is made", o.status == "done" && of.count { it != null } >= 3 && of.all { it == null || kotlin.math.abs(it) < 25 }, info)
            // parts left out in the middle: in step, or made again and said so; never quietly wrong
            if (asset == "mvc.mp4") check("times: $what: in step, or said so", (now.status == "done" && of2.all { it == null || kotlin.math.abs(it) <= near }) || com.goonightza.meconverter.engine.Ai.of(id).isNotEmpty(), "${now.status} $of2 · ${com.goonightza.meconverter.engine.Ai.of(id)}")
            else check("times: $what: right at the end, sound too", now.status == "done" && of2.count { it != null } >= 3 && of2.all { it == null || kotlin.math.abs(it) <= near } && (edited || of2.count { it == null || kotlin.math.abs(it) < 25 } >= 3) && sd2 != null && sd2.wrong == 0 && can && (asset != "mv.mp4" || Db.get(id)!!.vmaf > 75), "$of2 ${sd2?.text} vmaf ${Db.get(id)!!.vmaf} ${Diag.noteOf("measure")}")
        } catch (e: Throwable) { check("times: $what", false, "$e at ${e.stackTrace.firstOrNull { "SmokeTest" in it.className }?.lineNumber} · made: $lastMade · ${Diag.noteOf("clock")} · ${Diag.noteOf("prove")}") }
        fun made(name: String, asset: String = "mv.mp4"): Triple<Long, Uri, Outcome> { val (id, u) = fresh(asset, name); val o = runBlocking { Convert.run(ctx, Db.get(id)!!) }; store(id, o); return Triple(id, u, o) }
        val C0 = com.goonightza.meconverter.engine.Care
        // every piece is looked at once while converting, and what is really broken is made again before joining; nothing after
        try { clean(); val l0 = Diag.get("look.each"); val r0 = Diag.get("piece.redo_now"); val (id, u, o) = made("m6_each.mp4"); val n = Convert.pieces(ctx, Probe.read(ctx, u)).first.size
            check("every piece is looked at while converting, none made again", same(o, u) && Diag.noteOf("look.seen").startsWith("$n of $n") && Diag.get("piece.redo_now") == r0 && !Prefs.bool("warn_$id", true) && Db.qaCount() == 0, "looks ${Diag.get("look.each") - l0} of $n parts · ${Diag.noteOf("extras")} · before joining ${Diag.get("look.before_join")}")
            Convert.testFault.clear(); Convert.testFault[2] = "bad"; val (id2, u2, o2) = made("m6_bad.mp4")
            check("a broken piece is made again before joining", same(o2, u2) && Diag.get("piece.redo_now") + Diag.get("piece.bad") > r0 && !Prefs.bool("warn_$id2", true), "made again ${Diag.get("piece.redo_now") - r0} · ${Diag.noteOf("care.broken")} · AI ${com.goonightza.meconverter.engine.Ai.of(id2)}")
        } catch (e: Throwable) { check("every piece is looked at", false, e.toString()) } finally { Convert.testFault.clear() }
        // learned from the pieces measured while converting, not from anything afterwards
        try { clean(); Convert.testExtraMs = 300_000; val m0 = Diag.get("infile.measured"); val g0 = Diag.get("learn.updates") + Diag.get("learn.same_video"); val k0 = Diag.get("runs.kept"); val (id, _, o) = fresh("md.mp4", "m6_learn.mp4").let { (i, u) -> Convert.pieceLenMs = 2_500; Convert.pieceMaxMs = 4_000; val o = runBlocking { Convert.run(ctx, Db.get(i)!!) }; store(i, o); Convert.pieceLenMs = 6_000; Convert.pieceMaxMs = 8_000; Triple(i, u, o) }
            check("sizes are learned while converting", o.status == "done" && Diag.get("infile.measured") - m0 >= 3 && Diag.get("learn.updates") + Diag.get("learn.same_video") > g0 && Diag.get("runs.kept") > k0 && o.vmaf > 0, "measured ${Diag.get("infile.measured") - m0} · ${Diag.noteOf("infile").take(300)} · ${Diag.noteOf("runs")} · vmaf ${o.vmaf} · ${Diag.noteOf("extras")}")
        } catch (e: Throwable) { check("sizes are learned while converting", false, e.toString()) } finally { Convert.testExtraMs = null }
        // 3.34: out of time however often it is made: one piece is tried, no other; helped by it: the others too
        try { clean(); val s0 = Diag.get("care.time"); val a0 = Diag.get("time.same_again"); Convert.testLate = setOf(0, 1, 2, 3); val (_, u, o) = made("m6_late.mp4"); Convert.testLate = null
            check("always a frame off: made again once, not piece after piece", same(o, u) && Diag.get("care.time") == s0 + 1 && Diag.get("time.same_again") == a0 + 1, "made again ${Diag.get("care.time") - s0} · ${o.status} · ${Diag.noteOf("time.piece")}")
        } catch (e: Throwable) { check("always a frame off", false, e.toString()) } finally { Convert.testLate = null }
        try { clean(); val s0 = Diag.get("care.time"); val a0 = Diag.get("time.others_again"); Convert.testFault.clear(); Convert.testFault[0] = "time"; Convert.testFault[1] = "time"; val (_, u, o) = made("m6_late2.mp4")
            check("a frame off and put right by making it again: the other one too", same(o, u) && Diag.get("care.time") - s0 + Diag.get("time.others_again") - a0 == 2, "at once ${Diag.get("care.time") - s0} · later ${Diag.get("time.others_again") - a0} · ${o.status}")
        } catch (e: Throwable) { check("a frame off, the other one too", false, e.toString()) } finally { Convert.testFault.clear() }
        // 3.34: a byte more or less is not another picture: still made in pieces
        try { clean(); val s0 = Diag.get("pieces.seek_same"); val m0 = Diag.get("pieces.seek_mismatch"); Convert.testKeyOff = 1; val (_, u, o) = made("m6_byte.mp4"); Convert.testKeyOff = 0
            check("a size that differs by a byte: the picture decides, made in pieces", same(o, u) && Diag.get("pieces.seek_same") > s0 && Diag.get("pieces.seek_mismatch") == m0 && " parts)" in Diag.noteOf("speed.files").substringBefore(" | "), "${Diag.noteOf("pieces.seek")} · ${Diag.noteOf("speed.files").substringBefore(" | ")}")
        } catch (e: Throwable) { check("a size that differs by a byte", false, e.toString()) } finally { Convert.testKeyOff = 0 }
        run { val big = ByteArray(500) { (it % 200 + 5).toByte() }; val a = byteArrayOf(0, 0, 0, 1, 6, 9, 9, 0, 0, 1) + big + byteArrayOf(0); val b = byteArrayOf(0, 0, 1) + big; val c = byteArrayOf(0, 0, 1) + big.copyOf().also { it[250] = 1 }
            check("the picture in a frame's bytes", Convert.heart(a).contentEquals(big) && Convert.heart(b).contentEquals(big) && !Convert.heart(c).contentEquals(big)) }
        // 3.35: the work folder deleted from outside in the middle: made again, not taken for a fault of the chip
        try { clean(); val s0 = Diag.get("convert.safe_mode"); val h0 = Diag.get("work.folder_again"); val w0 = Diag.get("encode.next_way"); Convert.testPieceDelayMs = 1_500; val (id, u) = fresh("mv.mp4", "m6_folder.mp4")
            val d = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async { Convert.run(ctx, Db.get(id)!!) }; val had = waitFor(90) { (Db.job(id)?.done?.size ?: 0) >= 1 }; Db.job(id)?.let { File(it.dir).deleteRecursively() }
            val o = runBlocking { d.await() }; store(id, o); Convert.testPieceDelayMs = 0
            check("the work folder deleted in the middle: made again, same settings, all seen", had && same(o, u) && Diag.get("work.folder_again") > h0 && Diag.get("convert.safe_mode") == s0 && Diag.get("encode.next_way") == w0 && !Prefs.bool("warn_$id", true), "again ${Diag.get("work.folder_again") - h0} · safe ${Diag.get("convert.safe_mode") - s0} · ${o.status} ${o.reason} · ${Diag.noteOf("look.seen")}")
        } catch (e: Throwable) { check("the work folder deleted in the middle", false, e.toString()) } finally { Convert.testPieceDelayMs = 0 }
        // 3.36: the sizes far apart as well: only the picture's own bytes decide
        try { clean(); val s0 = Diag.get("pieces.seek_same"); val m0 = Diag.get("pieces.seek_mismatch"); Convert.testKeyOff = 5_000; val (_, u, o) = made("m6_bytes.mp4"); Convert.testKeyOff = 0
            check("a size that differs by thousands of bytes: the picture's bytes decide", same(o, u) && Diag.get("pieces.seek_same") > s0 && Diag.get("pieces.seek_mismatch") == m0 && "the same picture" in Diag.noteOf("pieces.seek").substringBefore(" | "), Diag.noteOf("pieces.seek").substringBefore(" | "))
        } catch (e: Throwable) { check("a size that differs by thousands of bytes", false, e.toString()) } finally { Convert.testKeyOff = 0 }
        run { val P = com.goonightza.meconverter.engine.Proof; fun S(vararg v: Pair<Long, Double>) = com.goonightza.meconverter.engine.Quality.Score(v.minOf { it.second }, v.map { it.second }.average(), places = v.toList())
            val rnd = java.util.Random(5); val x = ByteArray(5000).also { rnd.nextBytes(it) }; val y = ByteArray(5000).also { rnd.nextBytes(it) }; val x1 = x.copyOfRange(0, 2000) + byteArrayOf(7) + x.copyOfRange(2000, 5000)
            check("which cuts count as the same keyframe", P.sameKey(x, x, 900).isNotEmpty() && P.sameKey(x, x1, 1).isNotEmpty() && P.sameKey(null, x, 1).isNotEmpty() && P.sameKey(null, x, 900).isEmpty() && P.sameKey(x, y, 900).isEmpty() && P.sameKey(x, x1, 900).isNotEmpty())
            check("what a part made again says", P.verdict(80.0, 88.0, 100, 150, 85.0) == "ok" && P.verdict(65.0, 65.4, 100, 150, 85.0) == "same" && P.verdict(65.0, 70.0, 100, 150, 85.0) == "better" && P.verdict(65.0, 65.4, 100, 105, 85.0) == "small")
            check("which parts are measured", P.pick(81) { true } == listOf(0, 40, 80) && P.pick(2) { true } == listOf(0, 1) && P.pick(5) { it != 0 && it != 2 }.let { it.first() == 1 && it.last() == 4 } && P.more(80, setOf(0, 40, 79)) { true } == listOf(20, 60) && P.more(2, setOf(0, 1)) { true }.isEmpty() &&
                P.spots(120_000) == listOf(30_000L to 2_000L, 90_000L to 2_000L) && P.spots(4_000) == listOf(0L to 3_900L), "${P.pick(5) { it != 0 && it != 2 }}")
            val w = P.withoutStart(S(0L to 65.0, 60_000L to 95.0, 90_000L to 97.0))
            check("a weak start does not speak for the whole film", w != null && w.low == 95.0 && w.min == 65.0 && w.learn > 94 && P.withoutStart(S(0L to 90.0, 60_000L to 95.0, 90_000L to 97.0)) == null && P.withoutStart(S(0L to 65.0, 60_000L to 66.0, 90_000L to 70.0)) == null, "$w") }
        // 3.34: a film in one piece is looked at to its end
        run { val L = com.goonightza.meconverter.engine.Look; val p = L.places(9_016_000); val q = L.places(300_000); check("a film of two and a half hours is looked at to its end", p.last() >= 9_012_000 && p.zipWithNext().all { (x, y) -> y - x in 1..120_000 } && p.first() == 60_000L && q.last() == 297_000L, "${p.size} places, last ${p.last() / 1000} s · $q") }
        try { clean(); val L = com.goonightza.meconverter.engine.Look; L.everyMs = 4_000; val w0 = Diag.get("check.whole_film"); val (id, u) = fresh("mv.mp4", "m6_whole.mp4"); Prefs.putBool("onePass_" + u.toString().hashCode(), true)
            val o = runBlocking { Convert.run(ctx, Db.get(id)!!) }; store(id, o); val say = Diag.noteOf("look.whole")
            check("made in one piece: every place looked at and decoded", same(o, u) && say.startsWith("5 places, the last at 18 s of 20 s") && Diag.get("check.whole_film") == w0 + 1 && !Prefs.bool("warn_$id", true) && "1 part)" in Diag.noteOf("speed.files").substringBefore(" | "), "$say · ${Diag.noteOf("look.seen")}")
            val s = Probe.read(ctx, add("l.mp4", "m6_thr.mp4")); val alt = Probe.read(ctx, add("l_alt.mp4", "m6_thr2.mp4")).path; val pl = Planner.make(s, null)
            val (good, bad) = runBlocking { L.through(s.path, File(s.path), pl, 0, s.durMs) to L.through(s.path, File(alt), pl, 0, s.durMs) }
            check("wrong pictures late in a film in one piece are found", good.ok && !bad.ok, "good ${good.v} · bad ${bad.v} ${Diag.noteOf("look.whole")}")
        } catch (e: Throwable) { check("made in one piece", false, e.toString()) } finally { com.goonightza.meconverter.engine.Look.everyMs = 120_000 }
        // 3.34: a learned factor far above its neighbours is forgotten once; learned again as high, it stays
        run { val ks = listOf("talk", "screen", "general", "action").flatMap { a -> listOf("480", "720", "1080", "big").map { "${a}_$it" } }; val keep = ks.associateWith { Triple(Prefs.long("k3_$it", -1), Prefs.int("k3n_$it", 0), Prefs.bool("kodd_$it", false)) }
            ks.forEach { Prefs.putInt("k3n_$it", 0); Prefs.putBool("kodd_$it", false) }; fun put(k: String, v: Long, n: Int) { Prefs.putLong("k3_$k", v); Prefs.putInt("k3n_$k", n) }
            put("talk_480", 1200, 3); put("talk_720", 510, 4); put("general_480", 240, 6); put("general_720", 180, 20); Learn.doubtOdd()
            val n1 = Prefs.int("k3n_talk_480", -1); val k1 = Learn.k("talk", 480); val sm = Learn.summary(); val rest = listOf("talk_720", "general_480", "general_720").all { Prefs.int("k3n_$it", 0) > 0 }; put("talk_480", 1200, 3); Learn.doubtOdd(); val n2 = Prefs.int("k3n_talk_480", -1)
            ks.forEach { k -> val v = keep[k]!!; Prefs.putLong("k3_$k", if (v.first < 0) 1000 else v.first); Prefs.putInt("k3n_$k", v.second); Prefs.putBool("kodd_$k", v.third) }
            check("a learned factor far off its neighbours starts again, once", n1 == 0 && k1 < 0.7 && rest && n2 == 3 && sm.startsWith("talk=~0.59/0.51/~"), "$sm · n $n1 k $k1 others kept $rest · then $n2 · ${Diag.noteOf("learn.doubted")}") }
        // sound off: found and put right before saving
        try { clean(); val x0 = Diag.get("sound.fixed"); Convert.testSoundMs = 400; val (id, u, o) = made("m6_sound.mp4"); val sd = sound(u, Uri.parse(o.outUri))
            check("sound off: made again before saving", o.status == "done" && sd != null && sd.wrong == 0 && Diag.get("sound.fixed") == x0 + 1, "${Diag.noteOf("sound")} · AI ${com.goonightza.meconverter.engine.Ai.of(id)}")
        } catch (e: Throwable) { check("sound off", false, e.toString()) } finally { Convert.testSoundMs = 0 }
        // colours off: once more in safe mode; still off: not saved, the original stays
        try { clean(); val s0 = Diag.get("care.safe"); Convert.testColour = 999; val (_, u, o) = made("m6_col.mp4"); Convert.testColour = 0; val info = Probe.read(ctx, u)
            check("colours off: tried once more, then not saved", o.status == "failed" && o.reason.contains("colours") && Diag.get("care.safe") == s0 + 1 && File(info.path).exists(), "${o.status} ${o.reason} · ${Diag.noteOf("colour")}")
        } catch (e: Throwable) { check("colours off", false, e.toString()) } finally { Convert.testColour = 0 }
        for (w in listOf("length", "shape")) try { clean(); val s0 = Diag.get("care.safe"); Convert.testVerify = w; val (_, _, o) = made("m6_$w.mp4"); check("$w wrong: made again in safe mode, nothing bad saved", o.status == "done" && Diag.get("care.safe") == s0 + 1, "${o.status} ${o.reason} · ${Diag.noteOf("verify")}") } catch (e: Throwable) { check("$w wrong", false, e.toString()) }
        try { clean(); val s0 = Diag.get("time.piece_off"); val n0 = Diag.get("encode.next_way"); Convert.testFault.clear(); Convert.testFault[1] = "time"; val (_, u, o) = made("m6_piece.mp4"); check("a part out of time is made again at once", same(o, u) && Diag.get("time.piece_off") == s0 + 1 && Diag.get("encode.next_way") == n0, "${o.status} · ${Diag.noteOf("time.piece")}") } catch (e: Throwable) { check("a part out of time", false, e.toString()) }
        // ---- 3.27: an original whose readers hold pictures back after every jump: nothing good is taken for faulty, all in step
        val C = com.goonightza.meconverter.engine.Care; val F = com.goonightza.meconverter.engine.Fast
        fun watched(name: String, asset: String): Triple<Long, Uri, Outcome> { val (id, u) = fresh(asset, name); val d = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async { Convert.run(ctx, Db.get(id)!!) }
            while (!d.isCompleted) { C.moved(); Thread.sleep(200) }; val o = runBlocking { d.await() }; store(id, o); lastMade = "${o.status} ${o.reason}"; return Triple(id, u, o) }
        for (drop in listOf(0L, 167L)) try { clean(); F.testDropMs = drop; K.testHoldMs = 167; val ra0 = Diag.get("look.read_again"); val r0 = Diag.get("piece.redo_now"); val f0 = Diag.get("look.faulty"); val c0 = Diag.get("clock.moved"); Diag.note("prove", ""); val lk0 = Diag.get("look.moved") + Diag.get("look.careful"); val t0 = System.currentTimeMillis()
            val (id, u, o) = watched("m6_held$drop.mp4", "mv.mp4"); val took = System.currentTimeMillis() - t0; F.testDropMs = 0; val of = offs(u, Uri.parse(o.outUri)); val m = runBlocking { Quality.measureNow(id) }; val now = Db.get(id)!!; K.testHoldMs = 0
            check("held-back original: the right way of reading is learned (read twice at most twice)", Diag.get("look.read_again") - ra0 <= 2, "read again ${Diag.get("look.read_again") - ra0}")
            check("held-back original (chip drops $drop ms): in step, nothing good made again", o.status == "done" && Diag.get("clock.moved") > c0 && Diag.get("look.moved") + Diag.get("look.careful") > lk0 && Diag.get("look.faulty") == f0 && Diag.get("piece.redo_now") == r0 && of.count { it != null } >= 3 && of.all { it == null || kotlin.math.abs(it) < 25 } && !Prefs.bool("warn_$id", true),
                "$of · looks ${Diag.get("look.moved") + Diag.get("look.careful") - lk0}, faulty ${Diag.get("look.faulty") - f0}, made again ${Diag.get("piece.redo_now") - r0} · ${Diag.noteOf("clock")} · ${Diag.noteOf("prove")} · ${Diag.noteOf("time.piece")} · the button: $m vmaf ${now.vmaf} ${Diag.noteOf("measure")} ${if (m) "" else Diag.noteOf("measure.cannot")} · $took ms · AI ${com.goonightza.meconverter.engine.Ai.of(id)}")
        } catch (e: Throwable) { check("held-back original (chip drops $drop ms)", false, "$e · $lastMade · ${Diag.noteOf("prove")}") } finally { F.testDropMs = 0; K.testHoldMs = 0 }
        // the check itself is wrong: found out after one piece, and the converting goes on as if nothing had been said
        try { clean(); C.reset(); val r0 = Diag.get("piece.redo_now"); val a0 = Diag.get("piece.redo_after_doubt"); val d0 = Diag.get("look.distrusted"); Convert.testLookWrong = true; val (id, u, o) = watched("m6_doubt.mp4", "mv.mp4"); Convert.testLookWrong = false
            val badC = listOf("front", "back", "off").sumOf { Prefs.int("care_bad_$it", 0) }
            check("a check that is wrong is not believed twice", same(o, u) && Diag.get("look.distrusted") == d0 + 1 && Diag.get("piece.redo_after_doubt") == a0 && Diag.get("piece.redo_now") - r0 <= 4 && badC == 0 && Prefs.bool("warn_$id", false) && !Originals.wanted(Db.get(id)!!.copy(vmaf = 95.0, over = Over(dest = com.goonightza.meconverter.engine.Dest.REPLACE_TRASH).enc())), "made again ${Diag.get("piece.redo_now") - r0} · ${Diag.noteOf("look.distrusted")} · counted against the phone $badC · AI ${com.goonightza.meconverter.engine.Ai.of(id)}")
        } catch (e: Throwable) { check("a check that is wrong", false, e.toString()) } finally { Convert.testLookWrong = false }
        // (the clip is a little over 50 s: pieces of 26 s make two, of 24 and 26 s)
        // 3.31: pieces of 20 s and more are looked at just after a keyframe of the original, and all of them are right
        try { clean(); val k0 = Diag.get("look.at_key"); val f0 = Diag.get("look.faulty"); Convert.pieceLenMs = 26_000; Convert.pieceMaxMs = 30_000
            val (id, u, o) = made("m6_keys.mp4", "md.mp4"); val n = Convert.pieces(ctx, Probe.read(ctx, u)).first.size; Convert.pieceLenMs = 6_000; Convert.pieceMaxMs = 8_000
            check("looks just after keyframes: every piece seen right, none made again", same(o, u) && Diag.get("look.at_key") > k0 && Diag.get("look.faulty") == f0 && Diag.noteOf("look.seen").startsWith("$n of $n") && !Prefs.bool("warn_$id", true), "same ${same(o, u)} · faulty ${Diag.get("look.faulty") - f0} · warn ${Prefs.bool("warn_$id", true)} · ${o.status} ${o.reason} · at keys ${Diag.get("look.at_key") - k0} · ${Diag.noteOf("look.seen")} · ${Diag.noteOf("look.why")}")
        } catch (e: Throwable) { check("looks just after keyframes", false, e.toString()) } finally { Convert.pieceLenMs = 6_000; Convert.pieceMaxMs = 8_000 }
        // 3.32: two at once, and the phone getting hot: the queue's checks before every piece, one piece at a time for as long
        // as it is hot, and the looks resting while it is very hot (every piece still seen)
        run { val g0 = Convert.gate
            try { clean(); var calls = 0; Convert.gate = { calls++; g0(it) }
                val (_, u, o) = made("m6_gate.mp4", "md.mp4"); Convert.gate = g0; val n = Convert.pieces(ctx, Probe.read(ctx, u)).first.size
                check("two at once: the checks before every piece", same(o, u) && calls >= n, "$calls checks for $n parts · ${Diag.get("lanes.used_2")}")
                val p0 = Diag.get("lanes.paused_hot"); val t0 = Diag.get("lanes.two_while_hot"); Convert.testHeat = 2; val (id2, u2, o2) = made("m6_hot.mp4", "md.mp4"); Convert.testHeat = null
                check("hot all through: one piece at a time to the end, the file right", same(o2, u2) && Diag.get("lanes.paused_hot") > p0 && Diag.get("lanes.two_while_hot") == t0 && !Prefs.bool("warn_$id2", true), "paused ${Diag.get("lanes.paused_hot") - p0} · two while hot ${Diag.get("lanes.two_while_hot") - t0} · ${Diag.noteOf("look.seen")}")
                val r0 = Diag.get("look.rested"); Convert.testHeat = 3; Thread { Thread.sleep(12000); Convert.testHeat = null }.start(); val (id3, u3, o3) = made("m6_vhot.mp4", "md.mp4")
                check("very hot: the looks rest until it cools, every piece still seen", same(o3, u3) && Diag.get("look.rested") > r0 && !Prefs.bool("warn_$id3", true), "rested ${Diag.get("look.rested") - r0} · ${Diag.noteOf("look.seen")}")
            } catch (e: Throwable) { check("two at once and the heat", false, e.toString()) } finally { Convert.gate = g0; Convert.testHeat = null } }
        // 3.31: an analysis waits no longer than its limit, even when opening the file hangs (3.30 on the OnePlus 10T: 41 s)
        try { val info = Probe.read(ctx, add("a.mp4", "stall_a.mp4")); com.goonightza.meconverter.engine.Analyze.testSyncStallMs = 30_000; Analyze.testNoFf = true; val t0 = System.currentTimeMillis()
            val f = runBlocking { com.goonightza.meconverter.engine.Analyze.quick(ctx, info) }; val took = System.currentTimeMillis() - t0
            check("analysis keeps to its time limit when opening the file hangs", took < 12_000 && Diag.get("analyze.sync_timeout") > 0, "$took ms · ${f.kind}")
        } catch (e: Throwable) { check("analysis time limit", false, e.toString()) } finally { com.goonightza.meconverter.engine.Analyze.testSyncStallMs = 0; Analyze.testNoFf = false }
        // ---- 3.33
        // the 3.32 fault: long pieces of an original whose pictures are right only after a keyframe was read over: every piece seen right
        try { clean(); val f0 = Diag.get("look.faulty"); val r0 = Diag.get("piece.redo_now"); val d0 = Diag.get("look.distrusted"); K.testHoldMs = 167; Convert.pieceLenMs = 26_000; Convert.pieceMaxMs = 30_000
            val L0 = com.goonightza.meconverter.engine.Look; L0.testAfterMs = 1_250; val ra = Diag.get("look.read_again"); val (_, _, _) = made("m6_held332.mp4", "mdk.mp4"); val was = Diag.get("look.read_again") - ra; L0.testAfterMs = 250; val rb = Diag.get("look.read_again")
            val (id, u, o) = made("m6_heldlong.mp4", "mdk.mp4"); val now = Diag.get("look.read_again") - rb; K.testHoldMs = 0; Convert.pieceLenMs = 6_000; Convert.pieceMaxMs = 8_000
            check("held-back original in long pieces: every piece seen right at the first reading, none made again (3.32's place read wrong)", was > 0 && now == 0 && same(o, u) && Diag.get("look.faulty") == f0 && Diag.get("piece.redo_now") == r0 && Diag.get("look.distrusted") == d0 && !Prefs.bool("warn_$id", true), "3.32's place read again $was times, now $now · faulty ${Diag.get("look.faulty") - f0} · ${Diag.noteOf("look.seen")} · ${Diag.noteOf("look.why")} · sure reads ${Diag.get("look.sure_read")}")
        } catch (e: Throwable) { check("held-back original in long pieces", false, e.toString()) } finally { com.goonightza.meconverter.engine.Look.testAfterMs = 250; K.testHoldMs = 0; Convert.pieceLenMs = 6_000; Convert.pieceMaxMs = 8_000 }
        // a piece compared with another part of its original is still called faulty after the sure read; an original that cannot be read is not the piece's fault
        try { val src = Probe.read(ctx, add("mv.mp4", "look_src.mp4")).path; val other = File(Probe.read(ctx, add("b.mp4", "look_other.mp4")).path); val L = com.goonightza.meconverter.engine.Look; val p = Planner.make(Probe.read(ctx, Uri.fromFile(File(src))), null).copy(crop = null)
            val bad = runBlocking { L.at(src, other, p, 12_000, 4_900) }; val none = runBlocking { L.at("/nowhere.mp4", File(src), p, 0, 6_000) }; val self = runBlocking { L.at(src, File(src), p, 0, 20_000, 10_250) }
            check("looks: another picture is faulty, an unreadable original only unsure", !bad.ok && none.ok && !none.sure && self.ok && self.sure, "bad ${bad.ok} ${bad.why} · none ${none.ok}/${none.sure} · self ${self.v}")
        } catch (e: Throwable) { check("looks: whose fault", false, e.toString()) }
        // black bars: cut where they are black all the way, not where something shows in between the analysis's samples
        try { clean(); val A2 = Analyze; val i1 = Probe.read(ctx, add("barn.mp4", "bars_no.mp4")); val i2 = Probe.read(ctx, add("bars.mp4", "bars_sub.mp4"))
            val f1b = runBlocking { A2.quick(ctx, i1) }; val f2b = runBlocking { A2.quick(ctx, i2) }; val s1 = f1b.crop?.let { runBlocking { A2.sureCrop(i1, it) } }; val s2 = f2b.crop?.let { runBlocking { A2.sureCrop(i2, it) } }
            check("black bars: cut when black all through, kept where subtitles show", s1 != null && s1 == f1b.crop && s1.h in 256..272 && s1.x == 0 && s1.w == 640 && f2b.crop != null && s2 != null && s2.y >= 40 && s2.y + s2.h >= 342, "plain ${f1b.crop} -> $s1 · with subtitles ${f2b.crop} -> $s2 · ${Diag.noteOf("crop")} · ${Diag.report(ctx, "").lines().firstOrNull { "crop.check" in it }}")
            A2.testCropMs = 1; val s3 = f1b.crop?.let { runBlocking { A2.sureCrop(i1, it) } }; A2.testCropMs = null; check("black bars: not checked in time = nothing cut", s3 == null)
            val (id, u, o) = made("m6_bars.mp4", "barn.mp4"); val oi = Probe.read(ctx, Uri.parse(o.outUri)); val m = runBlocking { Quality.measureNow(id) }
            check("a file without its bars: right shape, measured right", o.status == "done" && oi.dw.toDouble() / oi.dh > 2.2 && !Prefs.bool("warn_$id", true) && m && Db.get(id)!!.vmaf > 75, "${oi.dw}x${oi.dh} · vmaf ${Db.get(id)?.vmaf} ${Diag.noteOf("measure")} ${if (m) "" else Diag.noteOf("measure.cannot")} · $u")
        } catch (e: Throwable) { check("black bars", false, e.toString()) } finally { Analyze.testCropMs = null }
        // pixels that are not square: shown as wide as the original, not squeezed between black bars
        try { clean(); val (id, u, o) = made("m6_sar.mp4", "sar.mp4"); val si = Probe.read(ctx, u); val oi = Probe.read(ctx, Uri.parse(o.outUri)); val m = runBlocking { Quality.measureNow(id) }
            check("pixels that are not square: the right shape, every piece seen right", o.status == "done" && si.dw in 520..528 && kotlin.math.abs(oi.dw.toDouble() / oi.dh - 1.818) < 0.04 && !Prefs.bool("warn_$id", true) && m && Db.get(id)!!.vmaf > 70, "original ${si.dw}x${si.dh} (${si.w}x${si.h}, ${si.par}) · new ${oi.dw}x${oi.dh} ${oi.par} · ${Diag.noteOf("look.seen")} · vmaf ${Db.get(id)?.vmaf} ${if (m) "" else Diag.noteOf("measure.cannot")}")
        } catch (e: Throwable) { check("pixels that are not square", false, e.toString()) }
        // the whole picture made again at the end: looked at again, all of it
        try { clean(); val a0 = Diag.get("again.seen"); val t0 = Prefs.bool("tunedOk", true); Prefs.putBool("tunedOk", true); Prefs.putBool("joinTs", true); val l0 = Diag.get("look.each"); Convert.testBadJoin = true; val (id, u, o) = made("m6_again.mp4"); Convert.testBadJoin = false
            val n = Convert.pieces(ctx, Probe.read(ctx, u)).first.size; Prefs.putBool("joinTs", false)
            check("a fault after joining: made again, and every new piece looked at again", same(o, u) && Diag.get("again.seen") == a0 + 1 && Diag.get("look.each") + Diag.get("look.careful") - l0 >= n && Diag.noteOf("look.seen").startsWith("$n of $n") && !Prefs.bool("warn_$id", true) && !com.goonightza.meconverter.core.Chance.ok("tunedOk"), "again ${Diag.get("again.seen") - a0} · ${Diag.noteOf("look.seen")}")
            com.goonightza.meconverter.core.Chance.worked("tunedOk"); Prefs.putBool("tunedOk", t0)
        } catch (e: Throwable) { check("a fault after joining", false, e.toString()) } finally { Convert.testBadJoin = false; Prefs.putBool("joinTs", false) }
        // a short clip that came out too low: made once more, learned from, and its kind starts lower or higher next time
        try { clean(); Learn.testNoShort = false; Convert.pieceMaxMs = 40_000; val s0 = Diag.get("short.made_again"); val g0 = Diag.get("learn.short"); Convert.testShortLow = 12.0; val (id, u, o) = made("m6_short.mp4", "r.mp4"); Convert.testShortLow = 0.0
            check("a short clip far below its target is made once more and learned from", same(o, u) && Diag.get("short.made_again") == s0 + 1 && Diag.get("learn.short") == g0 + 1 && Prefs.string("vavg_$id", "").isNotEmpty() && !Prefs.bool("warn_$id", true), "again ${Diag.get("short.made_again") - s0} · ${Diag.noteOf("short")} · ${Learn.summary()} · vmaf ${o.vmaf}")
        } catch (e: Throwable) { check("a short clip far below its target", false, e.toString()) } finally { Learn.testNoShort = true; Convert.testShortLow = 0.0; Convert.pieceMaxMs = 8_000 }
        // two sound tracks: the original is never removed by the app
        try { clean(); val (id, _, o) = made("m6_two.mp4", "two.mp4"); check("two sound tracks: the original stays, and why is told", o.status == "done" && Originals.why(Db.get(id)!!) == "tracks" && !Originals.wanted(Db.get(id)!!.copy(over = Over(dest = 3).enc())), Originals.whyText(Db.get(id)!!)) } catch (e: Throwable) { check("two sound tracks", false, e.toString()) }
        // stopped while saving: written down all the same; left half-saved by a kill: taken away at the next start
        try { clean(); val (id, u) = fresh("q1.mp4", "m6_stop.mp4"); var w: Outcome? = null; var dj: kotlinx.coroutines.Job? = null
            dj = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async { Convert.run(ctx, Db.get(id)!!, commit = { w = it; store(id, it) }) { s, _, _ -> if (s == Stage.SAVE) dj?.cancel() } }
            var c = 0; while (c++ < 240 && !(dj.isCompleted)) Thread.sleep(500); Thread.sleep(1000)
            val there = w?.let { o2 -> try { Probe.read(ctx, Uri.parse(o2.outUri)).size == o2.outSize } catch (_: Throwable) { false } }
            check("stopped in the last moment: the finished file is known", dj.isCancelled && w?.status == "done" && there == true && Db.get(id)?.status == "done" && Prefs.string("saving", "x").isEmpty(), "cancelled ${dj.isCancelled} · ${w?.status} · $there · $u")
            val half = add("e.mp4", "half_mc.mp4"); Prefs.putNow("saving", "987654|$half"); Convert.dropHalfSaved(ctx); val gone = Originals.isGone(ctx, half)
            Prefs.putNow("saving", "$id|${w?.outUri}"); Convert.dropHalfSaved(ctx); check("half saved by a kill: taken away; a known file stays", gone && !Originals.isGone(ctx, Uri.parse(w!!.outUri)) && Prefs.string("saving", "x").isEmpty(), "gone $gone")
        } catch (e: Throwable) { check("stopped in the last moment", false, e.toString()) }
        // left out once is not for ever
        run { val H = com.goonightza.meconverter.core.Chance; val k = "test_chance"; val a = H.ok(k); H.off(k); val b = H.ok(k); H.testDays = 4; val c = H.ok(k); H.off(k); val d = H.ok(k); H.testDays = 10; val e = H.ok(k); H.testDays = 17; val g = H.ok(k); H.worked(k); H.testDays = 0
            check("switched off once: another chance after days, back when it works", a && !b && c && !d && !e && g && H.ok(k), "$a $b $c $d $e $g") }
        run { val keep = listOf("general_720", "action_720", "general_1080").associateWith { Prefs.long("k3_$it", -1) to Prefs.int("k3n_$it", 0) }
            Prefs.putLong("k3_general_720", 180); Prefs.putInt("k3n_general_720", 5); Prefs.putInt("k3n_action_720", 0); Prefs.putInt("k3n_general_1080", 0); val act = Learn.k("action", 720); val big = Learn.k("general", 1080); val own = Learn.k("general", 720)
            keep.forEach { (k, v) -> Prefs.putLong("k3_$k", if (v.first < 0) 1000 else v.first); Prefs.putInt("k3n_$k", v.second) }
            check("a kind not learned yet starts from what others needed", own == 0.18 && act in 0.18..0.45 && big in 0.18..0.45, "general 720 $own · action 720 $act · general 1080 $big") }
        run { val t = com.goonightza.meconverter.core.CrashLog.clean("x: /storage/emulated/0/Movies/Trip with Somchai v1.20 end.mp4: open failed\n'/a/b c.mp4' content://media/9 name here"); check("report: no part of a file's name", listOf("Trip", "Somchai", "end", "b c", "name").none { it in t } && "open failed" in t, t) }
        run { val b0 = Convert.testBattery; Convert.testBattery = 300; val a = Convert.heatNow(); Convert.testBattery = 435; val b = Convert.heatNow(); Convert.testBattery = 465; val c = Convert.heatNow(); Convert.testBattery = 450; val d = Convert.heatNow(); Convert.testBattery = 430; val e = Convert.heatNow(); Convert.testBattery = b0
            check("a warm battery counts as heat, and rests until it is cooler", a == 0 && b == 2 && c == 3 && d == 3 && e == 2, "$a $b $c $d $e") }
        run { val C3 = com.goonightza.meconverter.engine.Checks; Prefs.putBool("chk_struct_off", true); Prefs.putInt("chk_struct_rest", 0); repeat(24) { C3.fileStarts() }; val off = !C3.on(C3.STRUCT); C3.fileStarts(); check("a check that went quiet looks again after 25 files", off && C3.on(C3.STRUCT)) }
        // hot for long: two at once again after a while, not very hot
        try { clean(); Convert.testHotMs = 1_000; val t0 = Diag.get("lanes.two_while_hot"); Convert.testHeat = 2; val (id, u, o) = made("m6_hotlong.mp4"); Convert.testHeat = null; check("hot for long: two at once come back", same(o, u) && Diag.get("lanes.two_while_hot") > t0 && !Prefs.bool("warn_$id", true)) } catch (e: Throwable) { check("hot for long", false, e.toString()) } finally { Convert.testHeat = null; Convert.testHotMs = 300_000 }
        // the button: a score that cannot be right is not shown, and it can be stopped
        try { clean(); val (id, u, o) = made("m6_button.mp4"); val d = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async { Quality.startMeasuring(id) }; runBlocking { d.await() }; var w = 0; while (w++ < 200 && Jobs.qaId != id) Thread.sleep(20); val ran = Jobs.qaId == id; Thread.sleep(500); Quality.stopMeasuring(); w = 0; while (w++ < 100 && Jobs.qaId != 0L) Thread.sleep(50)
            check("measuring stops when asked", ran && Jobs.qaId == 0L && Db.get(id)!!.vmaf == o.vmaf && !Quality.cannot(id), "running $ran · vmaf ${Db.get(id)!!.vmaf}")
            Prefs.putBool("uneven_$id", true); Prefs.putString("vavg_$id", "90.0"); Db.save(Db.get(id)!!.copy(vmaf = 11.2, reason = "⚠ wrong")); com.goonightza.meconverter.core.undoChecks(); val x = Db.get(id)!!
            check("wrong scores and warnings of earlier versions are taken back", x.vmaf == -2.0 && x.reason.isEmpty() && Prefs.string("vavg_$id", "").isEmpty() && com.goonightza.meconverter.engine.Runs.of(x.fp).isEmpty(), "${x.vmaf} ${x.reason}")
        } catch (e: Throwable) { check("the measuring button", false, e.toString()) }
        log("extras: ${Diag.noteOf("extras")}"); clean()
        Learn.lanesOverride = null; Convert.pieceMaxMs = pm; Convert.pieceLenMs = pl; Convert.testFault.clear()
    }

    /** 3.25: every trouble the playbook (Care) knows is made to happen, and the file still has to come out right. */
    private fun careSection() {
        val C = com.goonightza.meconverter.engine.Care; val pm = Convert.pieceMaxMs; val pl = Convert.pieceLenMs
        Convert.pieceMaxMs = 8_000; Convert.pieceLenMs = 6_000; Planner.calmFps = false; Learn.lanesOverride = 2
        fun one(label: String, asset: String, act: (Long, Uri) -> Unit = { _, _ -> }, verdict: (Outcome, Uri) -> Boolean, info: () -> String) {
            try { val (id, u) = fresh(asset, "care_${label.filter { it.isLetter() }.take(12)}.mp4")
                val d = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async { Convert.run(ctx, Db.get(id)!!) }
                act(id, u); val o = runBlocking { d.await() }; store(id, o)
                check("care: $label", verdict(o, u), "${o.status} ${o.reason} · ${info()} · AI ${com.goonightza.meconverter.engine.Ai.of(id)}")
            } catch (e: Throwable) { check("care: $label", false, e.toString()) } }
        fun waitPieces(id: Long, n: Int) { var w = 0; while (w < 600 && (Db.job(id)?.done?.size ?: 0) < n) { Thread.sleep(100); w++ } }
        run { val way0 = Diag.get("encode.next_way"); val s0 = Diag.get("care.stuck"); val t0 = Prefs.bool("tunedOk", true); Convert.testFault.clear(); Convert.testFault[1] = "stuck"
            one("the chip stands still at one piece", "l2.mp4", verdict = { o, u -> same(o, u) && Diag.get("care.stuck") == s0 + 1 && Diag.get("encode.next_way") == way0 && Prefs.bool("tunedOk", true) == t0 }) { "tried again ${Diag.get("care.stuck") - s0} · next way ${Diag.get("encode.next_way") - way0}" } }
        run { val s0 = Diag.get("chip.stood_still"); com.goonightza.meconverter.engine.Fast.testStill = true
            one("the chip gives nothing: given up and made again", "l3.mp4", verdict = { o, u -> same(o, u) && Diag.get("chip.stood_still") == s0 + 1 }) { "given up ${Diag.get("chip.stood_still") - s0}" } }
        // really switched off and on again while converting
        run { val m0 = Diag.get("look.moved"); val f0 = Diag.get("look.faulty"); C.reset(); var off = false
            one("the screen really goes off and on", "l2.mp4", act = { id, _ -> var q = 0; while (q++ < 100 && Db.job(id) == null) Thread.sleep(100); sh("input keyevent 223"); var w = 0; while (w < 50 && C.screen) { Thread.sleep(100); w++ }; off = !C.screen; Thread.sleep(3000); sh("input keyevent 224"); sh("wm dismiss-keyguard"); w = 0; while (w < 50 && !C.screen) { Thread.sleep(100); w++ } },
                verdict = { o, u -> same(o, u) && off && C.screen && Diag.get("look.moved") > m0 && Diag.get("look.faulty") == f0 }) { "off seen $off · looked at ${Diag.get("look.moved") - m0} · made while off ${Prefs.int("care_made_off", 0)}" } }
        // a long slow stretch: one piece at a time is tried, and kept when faster
        run { Convert.pieceMaxMs = 4_000; Convert.pieceLenMs = 2_500; val s0 = Diag.get("care.slow_one"); Convert.testRate = { k, alone -> if (k < 4) 10.0 else if (alone) 6.0 else 2.0 }
            one("slow for long: one at a time is tried and kept if faster", "md.mp4", verdict = { o, u -> same(o, u) && Diag.get("care.slow_one") == s0 + 1 }) { "${Diag.noteOf("care.slow")} · tried ${Diag.get("care.slow_trial")}" }
            Convert.testRate = null; Convert.pieceMaxMs = 8_000; Convert.pieceLenMs = 6_000 }
        run { val s0 = Diag.get("care.redo"); C.moved(); Convert.testFault.clear(); Convert.testFault[0] = "bad"
            one("a faulty piece is made again while converting", "l3.mp4", act = { _, _ -> var w = 0; while (w++ < 80 && Diag.get("care.redo") == s0) { C.moved(); Thread.sleep(250) } }, verdict = { o, u -> same(o, u) && Diag.get("care.redo") == s0 + 1 && Diag.noteOf("care.broken").contains("part 1") }) { "redone ${Diag.get("care.redo") - s0} · looks after a change ${Diag.get("look.moved")}, neighbours ${Diag.get("look.together")}, again ${Diag.get("look.again")} · ${Diag.noteOf("care.broken")}" } }
        run { val m0 = Diag.get("look.moved"); val f0 = Diag.get("look.faulty")
            one("screen off or another app: the pieces of that moment are looked at", "l2.mp4", act = { id, _ -> waitPieces(id, 1); C.moved() }, verdict = { o, u -> same(o, u) && Diag.get("look.moved") > m0 && Diag.get("look.faulty") == f0 }) { "looked at ${Diag.get("look.moved") - m0}, faulty ${Diag.get("look.faulty") - f0}" } }
        run { val s0 = Diag.get("care.safe"); Convert.testCrash = true
            one("an unknown error: once more in safe mode", "l3.mp4", verdict = { o, u -> same(o, u) && Diag.get("care.safe") == s0 + 1 && Diag.get("convert.safe_mode") > 0 }) { "safe mode ${Diag.get("care.safe") - s0} · looked at ${Diag.get("look.careful")}" } }
        run { Convert.testNoGain = true
            one("no smaller: stopped early, nothing left behind", "l2.mp4", verdict = { o, _ -> o.status == "skipped" && o.reason.contains("stopped early") }) { Diag.noteOf("care.no_gain") }; Convert.testNoGain = false }
        run { val m0 = Diag.get("care.moved"); Learn.lanesOverride = 1; Convert.testPieceDelayMs = 2500
            one("the original is renamed while converting", "l3.mp4", act = { id, u -> waitPieces(id, 1); ctx.contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, "care_renamed.mp4") }, null, null) },
                verdict = { o, u -> same(o, u) && Diag.get("care.moved") > m0 }) { "followed ${Diag.get("care.moved") - m0}" }
            one("the original is deleted while converting", "l2.mp4", act = { id, u -> waitPieces(id, 1); ctx.contentResolver.delete(u, null, null) }, verdict = { o, _ -> o.status == "failed" && o.reason.contains("moved or deleted") }) { "gone ${Diag.get("care.gone")}" }
            Convert.testPieceDelayMs = 0 }
        // a file that takes the app down again and again is left alone after three without progress; progress or an ordinary end starts over
        run { val u = "content://care/1"; C.clear(u); val a = (1..4).map { C.start(u, 2) }; C.clear(u); val b = listOf(C.start(u, 1), C.start(u, 2), C.start(u, 3), C.start(u, 4), C.start(u, 5)); C.ended(u); val c = C.start(u, 0); C.notAFault(); val d = (1..3).all { C.start(u, 0) }; C.ended(u)
            check("care: crash after crash is stopped, progress is not", a == listOf(true, true, true, false) && b.all { it } && c && d, "$a $b") }
        // conditions that break pieces on this phone are learned, and taken back when working one at a time does not help
        run { C.reset(); C.count("front", false, 200, 1); C.count("off", false, 60, 1); C.decide(); val no = !Prefs.bool("care_one_off", false); C.count("off", false, 40, 7); C.decide(); val yes = Prefs.bool("care_one_off", false)
            C.count("off", true, 60, 6); C.decide(); val back = !Prefs.bool("care_one_off", false) && Prefs.bool("care_one_off_no", false); val note = Diag.noteOf("care.when"); C.reset()
            check("care: learns what breaks pieces here, and lets go when it does not help", no && yes && back, note) }
        run { val q0 = Prefs.int("qpMinAdd", 0); val lb = Prefs.int("lanesBroken", 0); Prefs.putInt("lanesBroken", 0); C.changed("qpMinAdd", q0); Prefs.putInt("qpMinAdd", q0 + 4); C.afterFile(40, 1); val stays = Prefs.int("qpMinAdd", 0) == q0 + 4; val said = C.afterFile(40, 5); val taken = Prefs.int("qpMinAdd", 0) == q0; Prefs.putInt("qpMinAdd", q0); Prefs.putInt("lanesBroken", lb)
            check("care: its own chip setting is taken back when pieces break more often", stays && taken && said != null, "$said") }
        run { val t0 = System.currentTimeMillis(); C.moved(); val b = C.bucket(t0..System.currentTimeMillis()); check("care: knows what the phone was doing", b in listOf("front", "back", "off") && C.changedIn(t0..System.currentTimeMillis()) && !C.changedIn(1000L..2000L), b) }
        // 3.24's forgotten run, put into the memory from its notes
        run { val keepR = Diag.noteOf("runs"); val keepV = Diag.noteOf("vmaf.files"); val d = Db.done().firstOrNull { it.fp.isNotEmpty() && it.outW > 0 }
            if (d != null) { Db.save(d.copy(vmaf = 84.71)); Diag.note("runs", "378 kbps 0 MB VMAF 91.9 / 84.7 (target 92)"); Diag.note("vmaf.files", "720p general lowest 88.3 average 91.9 (520s 88.3 · 1568s 93.2) | older (0s 1.0)")
                val had = com.goonightza.meconverter.engine.Runs.of(d.fp).size; val ok = com.goonightza.meconverter.core.seedRuns(); val rr = com.goonightza.meconverter.engine.Runs.of(d.fp)
                check("the forgotten run is remembered", if (had > 0) !ok else ok && rr.size == 1 && rr[0].kbps == 378 && rr[0].size == d.outSize && rr[0].spots[520_000L] == 88.3, "$ok $rr"); Db.save(d); Diag.note("runs", keepR); Diag.note("vmaf.files", keepV) } }
        log("care: ${C.summary()}")
        Learn.lanesOverride = null; Convert.pieceMaxMs = pm; Convert.pieceLenMs = pl; Convert.testFault.clear()
    }

    /** Quality measured for every finished file, learning, speed numbers. */
    private fun qualitySection() {
        // the measuring itself: a 1080p clip made 512×288 by the GPU at a very high bitrate is nearly perfect, so VMAF must
        // say so. 2.3's sharper reference read the GPU's (softer) scaling as lost quality.
        runBlocking {
            val u = add("hd.mp4", "diag_hd.mp4"); val info = Probe.read(ctx, u)
            val p = Planner.make(info, null).copy(w = 512, h = 288, fps = null, crop = null, denoise = 0f)
            val f = File(ctx.cacheDir, "diag_hd_out.mp4")
            try {
                com.goonightza.meconverter.engine.Fast.piece(ctx, u, info, p, com.goonightza.meconverter.engine.Fast.Way(p.codec, false), 20_000_000, f) { }
                // which way of scaling the original comes closest to the GPU's own (highest score for a near-perfect file)
                // (2.4 compared 7 ways once: bilinear 99.9 was the closest; only the chosen one and 2.3's are kept here)
                val modes = listOf("bilinear", "bicubic")
                val r = modes.associateWith { m -> Quality.measure(info.path, f.path, p, info.durMs, phone = false, mode = m) }
                log("VMAF of a near-perfect 512x288 by reference scaling: " + r.entries.joinToString(" · ") { "${it.key} ${it.value?.let { v -> f1(v) }}" })
                val ph = Quality.measure(info.path, f.path, p, info.durMs, phone = true)
                log("phone model (default reference ${Quality.refMode}): ${ph?.let { f1(it) }} · used ${Quality.phoneOk}")
                // softening before a reduction that is not a clean half (here 960 → 512 after one half step): with and without
                val f2 = File(ctx.cacheDir, "diag_hd_noaa.mp4")
                com.goonightza.meconverter.engine.Fast.antiAlias = false
                try { com.goonightza.meconverter.engine.Fast.piece(ctx, u, info, p, com.goonightza.meconverter.engine.Fast.Way(p.codec, false), 20_000_000, f2) { } }
                finally { com.goonightza.meconverter.engine.Fast.antiAlias = true }
                val withAa = Quality.measure(info.path, f.path, p, info.durMs, phone = false); val noAa = Quality.measure(info.path, f2.path, p, info.durMs, phone = false)
                check("softening before an uneven resize is not worse", (withAa ?: 0.0) >= (noAa ?: 0.0) - 0.5, "with ${withAa?.let { f1(it) }} · without ${noAa?.let { f1(it) }}")
                f2.delete()
                val best = r.maxByOrNull { it.value ?: 0.0 }
                check("default reference is the closest to the GPU", (r[Quality.refMode] ?: 0.0) >= (best?.value ?: 0.0) - 0.5, "default ${Quality.refMode} ${r[Quality.refMode]} · best ${best?.key} ${best?.value}")
                check("phone model works", Quality.phoneOk && ph != null)
            } catch (e: Throwable) { check("VMAF calibration", false, e.toString()) }
        }
        measureAll()
        val vm = Db.recent(50).filter { it.status == "done" && it.name.startsWith("test_") }
        log("last spots: ${Quality.lastSpots}")
        log("quality: " + vm.joinToString(" · ") { "${it.name.removePrefix("test_").removeSuffix(".mp4")} ${if (it.vmaf > 0) f1(it.vmaf) else it.vmaf.toString()}" })
        check("quality measured for normal (SDR) files", vm.filter { it.name != "test_h.mp4" }.all { it.vmaf > 0 }, vm.filter { it.vmaf <= 0 }.joinToString { it.name } + " · ${Diag.noteOf("measure.cannot")}")
        check("quality near the target for every file", vm.filter { it.vmaf > 0 }.all { it.vmaf >= 60 }, vm.joinToString { "${it.name} ${f1(it.vmaf)}" })
        log("learned: " + Learn.summary())
        log("timings:" + Diag.report(ctx, "").lines().filter { it.contains("analyze") || it.contains("audio") || it.contains("encode.piece") }.joinToString(" ·"))
        log("speed: ${Diag.noteOf("speed.files")} · sound ${Diag.noteOf("audio.speed")}")
        // sound left out of every file in Settings, kept for one file
        run { val i = Probe.read(ctx, add("c.mp4", "keep_c.mp4")); Prefs.set("muteAll", true); val O = com.goonightza.meconverter.engine.Opts(keepSound = true)
            val m = Planner.make(i, null).audio; val k = Planner.make(i, null, Over.dec(Over(O).enc()).o).audio; Prefs.set("muteAll", false)
            check("one file can keep its sound when Settings leaves it out", m == "none" && k != "none", "$m / $k") }
        // the app's memory of a video's earlier runs, with the OnePlus 10T's own numbers of 23/12 (499 / 534 / 571 MB)
        run {
            val R = com.goonightza.meconverter.engine.Runs
            fun run3(kb: Int, m: Double, a: Double, b: Double, c: Double) = com.goonightza.meconverter.engine.Runs.Run(kb, kb * 1_000_000L, 720, 93, m, a, mapOf(0L to 99.7, 4_190_000L to a, 4_193_000L to b, 6_710_000L to c))
            val l = listOf(run3(364, 92.2, 88.2, 90.2, 90.6), run3(400, 92.4, 88.2, 90.1, 91.7), run3(436, 92.7, 88.1, 90.1, 93.0))
            val back = com.goonightza.meconverter.engine.Runs.Run.dec(l[1].enc())
            val stuck = R.stuck(l, 720)
            check("runs: places that do not answer to more bits are found", stuck == setOf(4_190_000L, 4_193_000L) && back == l[1], "$stuck")
            val ad = R.advice(l, 720, 93)
            check("runs: made again, the video starts from the smallest run that was good enough", ad?.kbps == 364, "$ad")
            val ng = R.advice(listOf(run3(400, 88.0, 80.0, 81.0, 82.0), run3(520, 88.2, 80.0, 81.0, 82.5)), 720, 93)
            check("runs: more bits without gain are taken back", ng?.kbps == 400 && ng.noGain, "$ng")
            // 3.31: the OnePlus 10T's two runs of the second film (24/12): 3.28 measured five pieces, 3.30 three of them
            run { fun r(kb: Int, m: Double, sp: Map<Long, Double>) = com.goonightza.meconverter.engine.Runs.Run(kb, kb * 1_160_000L, 720, 93, m, sp.values.min(), sp)
                val a = r(411, 91.9, mapOf(0L to 97.1, 359_490L to 92.4, 718_980L to 89.9, 3_714_730L to 90.7, 4_074_220L to 89.4)); val b = r(442, 94.1, mapOf(0L to 98.0, 359_490L to 92.5, 718_980L to 91.8))
                val ad = R.advice(listOf(a, b), 720, 93)
                check("runs: compared where both were measured (the smaller run had reached the target)", ad?.kbps == 411 && R.advice(listOf(a), 720, 93)!!.kbps > 411, "$ad") }
            // 3.31: a look is made just after a keyframe of the original (its reader starts there), near the middle
            run { val L = com.goonightza.meconverter.engine.Look; val keys = LongArray(1452) { it * 5_005_000L }; val start = keys[11]
                val r = L.pickRel(120_000, start, keys, 10_000); val k = r?.let { start + (it - 250) * 1000 }
                check("looks: just after a keyframe of the original, near the middle", r != null && r in 50_000..70_000 && k != null && keys.contains(k) && (r + 50) % 10_000 < 1_000 && L.pickRel(15_000, start, keys, 10_000) == null && L.pickRel(120_000, start, LongArray(0), 10_000) == null, "$r") }
            val up = R.advice(listOf(run3(300, 86.0, 80.0, 81.0, 82.0)), 720, 93); check("runs: below the target asks for more, another size is not mixed in", up != null && up.kbps in 301..360 && R.advice(l, 480, 93) == null, "$up")
            val k0 = Prefs.long("k3_action_720", 1000); val n0 = Prefs.int("k3n_action_720", 0)
            Prefs.putLong("k3_action_720", 200); Prefs.putInt("k3n_action_720", 9)
            val same = Learn.update("action", 720, 0.2, 92.4, 93.0); val more = Learn.update("action", 720, 0.2, 88.0, 93.0)
            check("learning: close enough stays, clearly short asks for more", same == 0.2 && more > 0.2, "$same $more"); Prefs.putLong("k3_action_720", k0); Prefs.putInt("k3n_action_720", n0)
            val starts = (0 until 70).map { it * 119_830L }; val s4 = Quality.spots(8_388_000, starts, 4).map { it.first }; val s8 = Quality.spots(8_388_000, starts, 8).map { it.first }
            check("measured places lie apart, all over the film", s4.size == 4 && s8.size == 8 && s8.zipWithNext().all { (a, b) -> b - a > 600_000 }, "$s4 · $s8")
            val O = com.goonightza.meconverter.engine.Odd
            val am = (0 until 12).associateWith { 400 to 500 } + (13 to (423 to 725)) + (5 to (350 to 370))
            check("a piece of an odd size stands out, its neighbour in time is looked at", O.sizes(am) == setOf(13) && O.together(setOf(12), mapOf(12 to 100L..200L, 13 to 110L..210L, 14 to 205L..300L)) == setOf(13), "${O.sizes(am)}")
        }
        // bits shared by how hard each part is: nothing before three measured, the total stays, learned from what was needed
        run {
            val S = com.goonightza.meconverter.engine.Scene; val keepXx = Prefs.long("sc_src_xx", 0); val keepXy = Prefs.long("sc_src_xy", 0); val keepN = Prefs.int("sc_src_n", 0)
            Prefs.putLong("sc_src_xx", 0); Prefs.putLong("sc_src_xy", 0); Prefs.putInt("sc_src_n", 0)
            val x = listOf(-0.7, -0.2, 0.3, 0.6); val len = listOf(100.0, 100.0, 100.0, 60.0)
            val a0 = S.alpha("src"); val sh = S.share(x, len, "src"); val mean = sh.indices.sumOf { sh[it] * len[it] } / len.sum()
            repeat(4) { S.learn("src", x.map { v -> v to 6.0 + 0.8 * v }) }
            val a1 = S.alpha("src")
            check("scenes: shares keep the total, learned towards what was needed", kotlin.math.abs(mean - 1) < 0.001 && sh[0] < 1 && sh[3] > 1 && a0 == 0.5 && a1 in 0.65..0.85, "start $a0 learned $a1 · ${sh.map { "%.2f".format(Locale.US, it) }}")
            check("in-file: nothing changes before three measured", S.rest(listOf(0.85, 0.85)) == null && kotlin.math.abs((S.rest(listOf(0.85, 1.0, 1.15)) ?: 0.0) - 0.992) < 0.01, "${S.rest(listOf(0.85, 1.0, 1.15))}")
            Prefs.putLong("sc_src_xx", keepXx); Prefs.putLong("sc_src_xy", keepXy); Prefs.putInt("sc_src_n", keepN)
            val qf = (85..97).map { Planner.qf(it) }
            check("every quality number changes the size", qf.zipWithNext().all { (p, n) -> n > p * 1.05 } && kotlin.math.abs(Planner.qf(93) - 1) < 1e-9 && Prefs.quality == 92, "92: ${"%.2f".format(Locale.US, Planner.qf(92))} · 95: ${"%.2f".format(Locale.US, Planner.qf(95))} · default ${Prefs.quality}")
        }

    }

    /** The queue service, share, new videos, screens, restore, full-screen compare, settings, a video of another app. */
    private fun serviceSection() {
        // the queue service: 4 files, delete-original (trash) on, "convert and share" for one, the 2-at-once trial
        Prefs.set("autoTrash", true)
        log("media management allowed: ${Originals.canSilent(ctx)}")
        val sh0 = Diag.get("share.ready"); val sheet0 = Diag.get("share.sheet")
        val svc = listOf("c.mp4", "q2.mp4", "q3.mp4", "q4.mp4").map { a -> add(a, "svc_$a") }
        svc.forEach { Library.enqueueUri(ctx, it, "") }
        val su = add("s.mp4", "svc_share.mp4"); Library.enqueueUri(ctx, su, Over(share = true).enc(), prio = Long.MAX_VALUE / 2)
        rule.runOnUiThread { ConvertService.start(ctx) }
        try { var qw = 0; while (qw < 40 && Jobs.stage != Stage.ENCODE) { Thread.sleep(200); qw++ }
            tap("Queue"); shot("05_queue_running"); check("queue: one card with pause and cancel", rule.onAllNodesWithText("Cancel this file").fetchSemanticsNodes().size == 1 && rule.onAllNodesWithText("Pause").fetchSemanticsNodes().size == 1)
            check("queue: how warm the phone is", rule.onAllNodesWithText("Phone normal").fetchSemanticsNodes().isNotEmpty() && rule.onAllNodesWithText("°C", substring = true).fetchSemanticsNodes().isNotEmpty())
        } catch (e: Throwable) { check("queue while converting", false, e.toString()) }
        var waited = 0
        while (waited < 900) { Thread.sleep(2000); waited += 2; if (!Jobs.running && waited > 6) break }
        val rows = (svc + su).map { Db.byUri(it.toString()) }
        check("service converted all 5", rows.all { it?.status == "done" }, rows.joinToString { "${it?.name} ${it?.status} ${it?.reason}" } + " · ${waited}s")
        check("made is done: the service ends with the last file, nothing waits", !Jobs.running && Db.qaCount() == 0 && Jobs.qaId == 0L && rows.all { it != null && it.vmaf != -1.0 }, rows.joinToString { f1(it?.vmaf ?: 0.0) })
        check("share notice posted", Diag.get("share.ready") > sh0)
        var tw = 0; while (tw < 40 && !Originals.isTrashed(ctx, svc[0])) { Thread.sleep(1000); tw++ }
        check("original moved to the trash after every piece was seen", Originals.isTrashed(ctx, svc[0]), "after ${tw}s · row ${Db.byUri(svc[0].toString())?.origTrashed}")
        // back in the app: the shared file's share sheet opens, then is closed
        // the test drives the screen's clock: let it run so the app can react to the finished file
        var sw0 = 0; while (sw0 < 10 && Diag.get("share.sheet") == sheet0) { rule.waitForIdle(); Thread.sleep(500); sw0++ }
        val sheets = Diag.get("share.sheet") - sheet0
        log("share sheet opened by the app: $sheets")
        log("on top: ${top()}")
        try { InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { b -> File(out, "05a_after_service.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } } } catch (_: Throwable) {}
        check("share sheet opened by the app", sheets > 0)
        if (sheets > 0) { InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("input keyevent 4").close(); Thread.sleep(1500) }
        front(); log("on top after: ${top()}")
        // 3.32: very hot: the queue rests, then carries on by itself
        try { val (hid, hu) = fresh("c.mp4", "svc_hot.mp4"); Db.delete(hid); val done0 = Db.done().firstOrNull { it.outUri.isNotEmpty() }
            done0?.let { Quality.startMeasuring(it.id) }; var mw = 0; while (done0 != null && mw++ < 50 && Jobs.qaId == 0L) Thread.sleep(100); val measuring = Jobs.qaId != 0L
            val h0 = Diag.get("queue.wait_hot"); val ms0 = Diag.get("measure.stopped_by_queue"); Convert.testHeat = 3; Library.enqueueUri(ctx, hu, ""); rule.runOnUiThread { ConvertService.start(ctx) }
            var w3 = 0; while (w3 < 300 && Jobs.waiting != "hot") { Thread.sleep(100); w3++ }; val rested = Jobs.waiting == "hot"; Thread.sleep(3000); val stillWaiting = Db.byUri(hu.toString())?.status != "done"
            Convert.testHeat = null; w3 = 0; while (w3 < 120 && Db.byUri(hu.toString())?.status != "done") { Thread.sleep(1000); w3++ }
            check("very hot: the queue rests, then carries on by itself", rested && stillWaiting && Diag.get("queue.wait_hot") > h0 && Db.byUri(hu.toString())?.status == "done", "rested $rested · ${Db.byUri(hu.toString())?.status}")
            check("measuring stops when converting starts", !measuring || (Diag.get("measure.stopped_by_queue") > ms0 && Jobs.qaId == 0L), "measuring $measuring · ${Diag.get("measure.stopped_by_queue") - ms0}")
            w3 = 0; while (w3 < 60 && Jobs.running) { Thread.sleep(1000); w3++ } } catch (e: Throwable) { check("very hot: the queue rests", false, e.toString()) } finally { Convert.testHeat = null }
        // 3.34: paused, and the last file cancelled: the service ends and nothing stays paused
        try { val (pid, pu) = fresh("md.mp4", "svc_pause.mp4"); Db.delete(pid); waitFor(60) { !Jobs.running }; Convert.testPieceDelayMs = 3_000; Library.enqueueUri(ctx, pu, "v2;1101100;0;0;0"); rule.runOnUiThread { ConvertService.start(ctx) }
            waitFor(60) { Jobs.running && Jobs.stage == Stage.ENCODE }; val p0 = Diag.get("queue.pause_over"); rule.runOnUiThread { ConvertService.start(ctx, "pause") }; Thread.sleep(3000); val held = Jobs.running && Prefs.paused; val qid = Db.byUri(pu.toString())!!.id
            rule.runOnUiThread { ConvertService.cancelFile(ctx, qid) }; val over = waitFor(45) { !Jobs.running }
            check("paused and the last file cancelled: the service ends, nothing stays paused", held && over && "paused by the user" in com.goonightza.meconverter.engine.QueueLog.report() && !Prefs.paused && !Jobs.paused && Diag.get("queue.pause_over") == p0 + 1 && Db.get(qid) == null, "paused $held · ended $over · ${Prefs.paused}")
        } catch (e: Throwable) { check("paused and the last file cancelled", false, e.toString()) } finally { Convert.testPieceDelayMs = 0; if (Jobs.paused) rule.runOnUiThread { ConvertService.start(ctx, "stop") } }
        // 3.35: started and cancelled again and again, at any moment: everything cancelled really ends, the last one is made and known
        try { front(); waitFor(60) { !Jobs.running }; val ff0 = Diag.get("encode.fail"); val sf0 = Diag.get("convert.safe_mode"); val dn0 = Diag.get("queue.done"); val oa0 = Diag.get("done.entry_again"); val before = Db.count("done"); Convert.testPieceDelayMs = 1_500
            val us = listOf("md.mp4" to "svc_c1.mp4", "l3.mp4" to "svc_c2.mp4").map { (a, n) -> fresh(a, n).let { (i, u) -> Db.delete(i); u } }; val ids = ArrayList<Long>(); var began = 0
            for ((k, ms) in listOf(0L, 120L, 500L, 1200L, 3000L, 6000L, 200L, 900L).withIndex()) { val u = us[k % 2]; waitFor(60) { Db.byUri(u.toString())?.status !in listOf("queued", "running") }
                Library.enqueueUri(ctx, u, "v2;1101100;0;0;0"); rule.runOnUiThread { ConvertService.start(ctx) }; Thread.sleep(ms); val r = Db.byUri(u.toString())!!; if (r.status == "running") began++; ids.add(r.id)
                // (what the screen shows must not matter)
                if (k % 3 == 1) rule.runOnUiThread { Jobs.slots.forEach { it.clear() } }; ConvertService.cancelFile(ctx, r.id) }
            waitFor(60) { ids.none { Db.get(it) != null } }; val left = ids.filter { Db.get(it) != null }
            Library.enqueueUri(ctx, us[0], "v2;1101100;0;0;0"); rule.runOnUiThread { ConvertService.start(ctx) }; val last = Db.byUri(us[0].toString())!!.id; Convert.testPieceDelayMs = 0
            waitFor(240) { Db.get(last)?.status in listOf("done", "failed") }; val r = Db.get(last); waitFor(60) { !Jobs.running }; Thread.sleep(1000)
            val dirs = com.goonightza.meconverter.engine.Work.base(ctx).listFiles()?.filter { it.isDirectory }?.map { it.name }.orEmpty()
            check("cancelled again and again: all of them end, the last one is made and known", left.isEmpty() && began >= 3 && r?.status == "done" && Originals.newThere(ctx, r) && Diag.get("queue.done") == dn0 + 1 && Db.count("done") == before + 1 && Diag.get("encode.fail") == ff0 && Diag.get("convert.safe_mode") == sf0 && Diag.get("done.entry_again") == oa0 && dirs.isEmpty(),
                "left $left · began $began of ${ids.size} · ${r?.status} ${r?.reason} · made ${Diag.get("queue.done") - dn0} · faults ${Diag.get("encode.fail") - ff0} safe ${Diag.get("convert.safe_mode") - sf0} · folders $dirs")
        } catch (e: Throwable) { check("cancelled again and again", false, "$e at ${e.stackTrace.firstOrNull { "SmokeTest" in it.className }?.lineNumber}") } finally { Convert.testPieceDelayMs = 0 }
        // its entry taken away behind its back: it ends by itself, nothing is saved
        try { waitFor(60) { !Jobs.running }; val (gid, gu) = fresh("md.mp4", "svc_gone.mp4"); Db.delete(gid); val dn0 = Diag.get("queue.done"); val g0 = Diag.get("queue.entry_gone"); Convert.testPieceDelayMs = 3_000; Library.enqueueUri(ctx, gu, "v2;1101100;0;0;0"); rule.runOnUiThread { ConvertService.start(ctx) }
            val on = waitFor(60) { Jobs.stage == Stage.ENCODE }; Db.delete(Db.byUri(gu.toString())!!.id); val ended = waitFor(30) { !Jobs.running }; Thread.sleep(500); val dirs = com.goonightza.meconverter.engine.Work.base(ctx).listFiles()?.count { it.isDirectory } ?: 0
            check("a file whose entry is gone ends by itself", on && ended && Diag.get("queue.entry_gone") == g0 + 1 && Diag.get("queue.done") == dn0 && dirs == 0, "encoding $on · ended $ended · folders $dirs")
        } catch (e: Throwable) { check("a file whose entry is gone", false, e.toString()) } finally { Convert.testPieceDelayMs = 0 }
        // started just as the last one is being put away: never lost
        try { waitFor(60) { !Jobs.running }; val st = ArrayList<String>()
            for ((k, a) in listOf("q1.mp4", "q2.mp4", "q3.mp4", "q4.mp4", "q1.mp4", "q2.mp4").withIndex()) { val (i, u) = fresh(a, "svc_edge$k.mp4"); Db.delete(i); Library.enqueueUri(ctx, u, "v2;1101100;0;0;0"); rule.runOnUiThread { ConvertService.start(ctx) }
                waitFor(90) { Db.byUri(u.toString())?.status in listOf("done", "failed") }; st.add(Db.byUri(u.toString())?.status ?: "?"); if (k > 0) Thread.sleep(k * 60L) }
            check("a start in the moment the queue ends is not lost", st.size == 6 && st.all { it == "done" }, "$st")
        } catch (e: Throwable) { check("a start in the moment the queue ends", false, e.toString()) }
        // 3.36: the very moment the service lets go: watched for without a pause
        try { waitFor(60) { !Jobs.running }; val st = ArrayList<String>()
            for ((k, a) in listOf("q1.mp4", "q2.mp4", "q3.mp4", "q4.mp4", "q3.mp4", "q4.mp4", "q1.mp4").withIndex()) { val (i, u) = fresh(a, "svc_edge_b$k.mp4"); Db.delete(i); Library.enqueueUri(ctx, u, "v2;1101100;0;0;0")
                if (k > 0) { val t0 = System.currentTimeMillis(); while (Jobs.running && System.currentTimeMillis() - t0 < 60_000) Thread.yield(); if (k % 2 == 0) Thread.sleep(k.toLong()) }
                ConvertService.start(ctx); waitFor(60) { Db.byUri(u.toString())?.status in listOf("done", "failed") }; st.add(Db.byUri(u.toString())?.status ?: "?") }
            check("a start in the very moment the service ends is not lost", st.size == 7 && st.all { it == "done" }, "$st") } catch (e: Throwable) { check("a start in the very moment the service ends", false, e.toString()) }
        run { val L = com.goonightza.meconverter.engine.QueueLog; val r = L.report(); val was = "started, " in r && "all done, " in r; L.put("stopped by the user"); val s1 = L.say(); L.put("started, 1 waiting"); val s2 = L.say()
            check("the queue's log: what happened and when, why it stands still", was && s1.isNotEmpty() && s2.isEmpty(), "$s1 · $r") }
        // (out of the way: the History steps below tap an entry that has to be on the screen)
        Db.hide(Db.done().filter { d -> listOf("svc_edge", "svc_c1", "svc_c2").any { d.name.startsWith(it) } }.map { it.id })
        // storage almost full: waits, then carries on by itself when there is room again
        try { val (sid, su2) = fresh("c.mp4", "svc_space.mp4"); Db.delete(sid); Convert.testFree = 1000; Library.enqueueUri(ctx, su2, "v2;1101100;0;0;-1"); rule.runOnUiThread { ConvertService.start(ctx) }
            var w2 = 0; val seen = ArrayList<String>(); val s0 = Diag.get("queue.wait_space")
            while (w2 < 900 && Jobs.waiting != "space") { val now = "${Db.byUri(su2.toString())?.status}/${Jobs.running}/${Jobs.stage}/${Jobs.waiting}/${Diag.get("queue.wait_space") - s0}"; if (seen.lastOrNull()?.endsWith(now) != true) seen.add("${w2 / 10}s $now"); Thread.sleep(100); w2++ }; val waited2 = Jobs.waiting; log("space wait after ${w2 / 10} s: $seen"); Convert.testFree = null
            w2 = 0; while (w2 < 120 && Db.byUri(su2.toString())?.status != "done") { Thread.sleep(1000); w2++ }
            check("storage almost full: waits, then carries on", waited2 == "space" && Db.byUri(su2.toString())?.status == "done", "$waited2 → ${Db.byUri(su2.toString())?.status} ${Db.byUri(su2.toString())?.reason}")
            w2 = 0; while (w2 < 60 && Jobs.running) { Thread.sleep(1000); w2++ } } catch (e: Throwable) { check("storage almost full", false, e.toString()) } finally { Convert.testFree = null }
        // a new video: Home offers to convert it
        Library.seenNew()
        add("n.mp4", "new_video.mp4")
        // Android reads the new file's length a moment after it is written
        var sw = 0; do { Thread.sleep(1000); runBlocking { Library.scan(ctx) }; sw++ } while (sw < 10 && Library.fresh.none { it.name == "new_video.mp4" })
        check("new video offered", Library.fresh.any { it.name == "new_video.mp4" }, "fresh ${Library.fresh.map { it.name }}")
        front(); rule.waitForIdle(); Thread.sleep(800)
        tap("Home"); shot("05_home_new")
        // Home (3.23): several videos picked at once; "all" asks first; the analysis screen's button and quality number
        try {
            check("home: time for everything told before asking", rule.onAllNodesWithText("videos · ~", substring = true).fetchSemanticsNodes().isNotEmpty())
            fun rowTop() = rule.onAllNodesWithText("new_video.mp4").onLast().fetchSemanticsNode().boundsInRoot.top
            val top0 = rowTop(); rule.onAllNodesWithContentDescription("Sort").onLast().performClick(); rule.waitForIdle(); Thread.sleep(500)
            try { InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { b -> File(out, "05f_home_sort.png").outputStream().use { o -> b.compress(Bitmap.CompressFormat.PNG, 100, o) } } } catch (_: Throwable) {}
            check("home: sort menu lies over the list", rule.onAllNodesWithText("Newest", substring = true).fetchSemanticsNodes().isNotEmpty() && rowTop() == top0, "row at $top0 then ${rowTop()}")
            rule.onAllNodesWithText("Biggest saving", substring = true).onLast().performClick(); rule.waitForIdle(); Thread.sleep(400)
            check("home: every picture can be played", rule.onAllNodesWithContentDescription("Play the video").fetchSemanticsNodes().isNotEmpty())
            tap("Select"); check("home: pick mode", rule.onAllNodesWithText("Select all").fetchSemanticsNodes().isNotEmpty())
            tap("Select all"); shot("05b_home_pick")
            check("home: picked files counted", rule.onAllNodesWithText("selected", substring = true).fetchSemanticsNodes().isNotEmpty())
            tap("Cancel")
            val q0 = Db.queued().size; tap("Convert all", sub = true); shot("05c_home_ask")
            check("home: all asks before starting", rule.onAllNodesWithText("Start now?", substring = true).fetchSemanticsNodes().isNotEmpty() && Db.queued().size == q0 && !Jobs.running)
            tap("Cancel")
            tap("new_video.mp4"); var aw = 0
            while (aw < 40 && rule.onAllNodesWithText("Convert this video").fetchSemanticsNodes().isEmpty()) { rule.waitForIdle(); Thread.sleep(500); aw++ }
            shot("05d_analysis")
            if (aw >= 40) { log("analysis stands still: ${Diag.report(ctx, "").lines().filter { "analy" in it }.joinToString(" ")}")
                Thread.getAllStackTraces().filter { (_, s) -> s.any { "meconverter" in it.className && "SmokeTest" !in it.className } }.forEach { (t, s) -> log("  ${t.name} ${t.state}: " + s.take(14).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }) }
                rule.mainClock.advanceTimeBy(500); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); rule.waitForIdle(); Thread.sleep(1000); log("after the clock was moved: ${rule.onAllNodesWithText("Convert this video").fetchSemanticsNodes().size}") }
            check("analysis: button in sight without scrolling", rule.onAllNodesWithText("Convert this video").fetchSemanticsNodes().firstOrNull()?.let { n -> n.boundsInRoot.height > 10 && n.boundsInRoot.bottom <= n.root!!.semanticsOwner.rootSemanticsNode.boundsInRoot.bottom } == true)
            // opened again and again: it never stays at "looking"
            run { var ok = 0; repeat(25) { rule.onAllNodesWithContentDescription("Back").onLast().performClick(); rule.waitForIdle(); Thread.sleep(300); tap("new_video.mp4"); var w8 = 0
                while (w8 < 40 && rule.onAllNodesWithText("Convert this video").fetchSemanticsNodes().isEmpty()) { rule.waitForIdle(); Thread.sleep(300); w8++ }; if (w8 < 40) ok++ }
                check("analysis: opened 25 times, ready 25 times", ok == 25, "$ok") }
            val before = Prefs.quality; rule.onAllNodesWithContentDescription("Higher quality").onLast().performClick(); rule.waitForIdle(); Thread.sleep(400)
            check("analysis: quality number goes up by one, for this file only", rule.onAllNodesWithText("${before + 1}").fetchSemanticsNodes().isNotEmpty() && Prefs.quality == before)
            check("analysis: sound saving in %, own size in the box, no more options", rule.onAllNodesWithText("−", substring = true).fetchSemanticsNodes().size >= 2 && rule.onAllNodesWithText("Original").fetchSemanticsNodes().size == 1 &&
                rule.onAllNodesWithText("540p").fetchSemanticsNodes().isNotEmpty() && rule.onAllNodesWithText("More options").fetchSemanticsNodes().isEmpty())
            tap("When it is done"); shot("05e_analysis_open")
            rule.onAllNodesWithContentDescription("Back").onLast().performClick(); rule.waitForIdle(); Thread.sleep(500)
        } catch (e: Throwable) { check("home and analysis screens", false, e.toString()) }
        tap("Queue"); shot("06_queue")
        tap("History"); shot("07_history")
        try { Thread.sleep(1000); tap("Home"); tap("Manage space"); shot("07b_space"); tap("Restore all"); var rw = 0
            while (rw < 30 && Originals.isTrashed(ctx, svc[0])) { Thread.sleep(1000); rw++ }
            check("original restored from the trash", !Originals.isTrashed(ctx, svc[0]), "after ${rw}s")
            rule.onAllNodesWithContentDescription("Back").onLast().performClick(); rule.waitForIdle(); Thread.sleep(500)
            tap("History"); tap("Select"); rule.onAllNodesWithText("svc_c.mp4", substring = true).onLast().performClick(); rule.waitForIdle(); shot("07c_history_pick")
            check("history: picked file can be shared or removed", rule.onAllNodesWithText("Share 1").fetchSemanticsNodes().isNotEmpty() && rule.onAllNodesWithText("Remove 1", substring = true).fetchSemanticsNodes().isNotEmpty())
            tap("Cancel")
        } catch (e: Throwable) { check("restore button", false, e.toString()) }
        Prefs.set("autoTrash", false)
        // only the service's files in History, so the one to open is on screen (the list grew with the piece tests)
        Db.hide(Db.history().filter { !it.name.startsWith("svc_") }.map { it.id }); Jobs.tick++; rule.waitForIdle(); Thread.sleep(800)
        try { runCatching { rule.onAllNodes(androidx.compose.ui.test.hasScrollAction()).onFirst()
                .performScrollToNode(androidx.compose.ui.test.hasText("svc_c.mp4", substring = true)) }; rule.waitForIdle()
            rule.onAllNodesWithText("svc_c.mp4", substring = true).onLast().performClick(); rule.waitForIdle(); Thread.sleep(2500); shot("08_compare")
            // full screen: both play in step, one frame forward, close
            val pl0 = Diag.get("compare.playing"); val st0 = Diag.get("compare.step")
            tap("Replace the original"); shot("08a_compare_replace")
            check("compare: replacing says what happens", rule.onAllNodesWithText("Replace · original to the trash").fetchSemanticsNodes().isNotEmpty())
            tap("For good · no undo"); check("compare: deleting for good says so", rule.onAllNodesWithText("Replace · delete original for good").fetchSemanticsNodes().isNotEmpty())
            // 3.28: measured only when asked for
            tap("Measure quality"); var mw = 0; while (mw++ < 120 && (Db.byUri(svc[0].toString())?.vmaf ?: 0.0) <= 0) { rule.mainClock.advanceTimeBy(300); Thread.sleep(500) }; Jobs.tick++; rule.waitForIdle(); Thread.sleep(500); shot("08d_measured")
            check("compare: the button measures the quality", (Db.byUri(svc[0].toString())?.vmaf ?: 0.0) > 40, "${Db.byUri(svc[0].toString())?.vmaf} · ${Diag.noteOf("measure")}")
            tap("Play and compare full screen"); var pw = 0
            // 3.23: plays by itself
            while (pw < 40 && Diag.get("compare.playing") == pl0) { rule.mainClock.advanceTimeBy(300); rule.waitForIdle(); Thread.sleep(300); pw++ }
            check("full-screen compare plays by itself", Diag.get("compare.playing") > pl0); shot("08b_full_compare")
            Diag.count("compare.jumped", 0); val cj = Diag.get("compare.jumped"); repeat(20) { rule.mainClock.advanceTimeBy(200); Thread.sleep(200) }; check("compare: the original follows without jumping", Diag.get("compare.jumped") - cj <= 1, "${Diag.get("compare.jumped") - cj} jumps in 4 s · waited ${Diag.get("compare.waited")}")
            val sp0 = Diag.get("compare.spot"); tap("Worth a look", sub = true); check("compare: goes to a place worth a look", Diag.get("compare.spot") > sp0)
            tap("Sound: new"); check("compare: sound switches", rule.onAllNodesWithText("Sound: original").fetchSemanticsNodes().isNotEmpty())
            rule.onAllNodesWithContentDescription("Next frame").onLast().performClick(); rule.waitForIdle(); Thread.sleep(800); shot("08c_full_step")
            check("frame step", Diag.get("compare.step") > st0)
            // 3.33: another app comes up while both play: both stop
            rule.onAllNodesWithContentDescription("Play").onLast().performClick(); rule.mainClock.advanceTimeBy(500); Thread.sleep(700); val un0 = Diag.get("compare.stopped_unseen"); rule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED); Thread.sleep(1500)
            val un1 = Diag.get("compare.stopped_unseen"); front(); check("compare: stops when the screen goes off or another app comes up", un1 == un0 + 1, "$un0 $un1"); shot("08e_back_again")
            rule.onAllNodesWithContentDescription("Close").onLast().performClick(); rule.waitForIdle(); Thread.sleep(800)
            tap("Keep both"); tap("Done")
            check("compare: keep both changes nothing", !Originals.isTrashed(ctx, svc[0]) && Db.byUri(svc[0].toString())?.origTrashed == 0) } catch (e: Throwable) { check("compare screen", false, e.toString()) }
        // 3.33: the new file deleted elsewhere: its original is the only copy, and stays whatever is tapped
        try { val r3 = Db.byUri(svc[2].toString())!!; val was = r3.origTrashed; check("(the third file's original is back)", was == 0, "$was"); ctx.contentResolver.delete(Uri.parse(r3.outUri), null, null); val c0 = Diag.get("compare.no_new_file"); tap("History")
            runCatching { rule.onAllNodes(androidx.compose.ui.test.hasScrollAction()).onFirst().performScrollToNode(androidx.compose.ui.test.hasText("svc_q3.mp4", substring = true)) }
            rule.onAllNodesWithText("svc_q3.mp4", substring = true).onLast().performClick(); rule.waitForIdle(); Thread.sleep(2000)
            tap("Delete the original"); tap("Move original to the trash"); Thread.sleep(1500); shot("08f_no_new_file")
            check("compare: the new file is gone, so the original stays", Diag.get("compare.no_new_file") == c0 + 1 && !Originals.isTrashed(ctx, svc[2]) && Db.byUri(svc[2].toString())?.origTrashed == 0, "${Diag.get("compare.no_new_file") - c0}")
            // (its message lies over the bottom of the screen until tapped: the test holds the screen's clock)
            runCatching { rule.onAllNodesWithText("The new file is gone", substring = true).onLast().performClick(); rule.waitForIdle() }
            rule.onAllNodesWithContentDescription("Back").onLast().performClick(); rule.waitForIdle(); Thread.sleep(500) } catch (e: Throwable) { check("compare: the new file is gone", false, e.toString()) }
        tap("Settings"); shot("09_settings")
        // the resolution chips wrap instead of squeezing the last one ("Keep" must lie flat)
        try { val k = rule.onAllNodesWithText("Keep").onLast(); k.performScrollTo(); rule.waitForIdle(); shot("09b_settings_chips")
            val r = k.fetchSemanticsNode().boundsInRoot; check("resolution chips not squeezed", r.width > r.height, "${r.width} x ${r.height}") } catch (e: Throwable) { check("resolution chips", false, e.toString()) }
        // 3.29: replacing originals while the sound is left out of every file: asked once, and nothing changes without a yes
        fun flip() { val n = rule.onAllNodesWithContentDescription("Leave the sound out of every file").onLast(); try { n.performScrollTo() } catch (_: Throwable) {}; n.performClick(); rule.waitForIdle(); Thread.sleep(600) }
        fun say(text: String) { rule.onAllNodesWithText(text).onLast().performClick(); rule.waitForIdle(); Thread.sleep(600) }
        // a dialog is a window of its own: the whole screen is photographed
        fun whole(n: String) { try { File(out, "$n.png").outputStream().use { InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) } } catch (e: Throwable) { log("shot $n failed: $e") } }
        try { Prefs.set("muteAll", true); rule.waitForIdle(); tap("The original"); tap("Replace the original · delete for good"); whole("09c_settings_sound"); say("Cancel")
            val kept = !Prefs.autoTrash && !Prefs.muteGone; Prefs.set("muteAll", false); com.goonightza.meconverter.engine.Dest.setPrefs(2); rule.waitForIdle()
            flip(); whole("09d_settings_sound"); say("Keep the originals"); val k2 = Prefs.muteAll && !Prefs.muteGone
            flip(); flip(); say("Yes · no sound"); shot("09e_settings_sound")
            check("settings: losing the sound of originals is asked for", kept && k2 && Prefs.muteAll && Prefs.muteGone, "$kept $k2 ${Prefs.muteAll} ${Prefs.muteGone}")
        } catch (e: Throwable) { check("settings: sound question", false, e.toString()) } finally { com.goonightza.meconverter.engine.Dest.setPrefs(0); Prefs.set("muteAll", false) }
        tap("Diagnostics"); Thread.sleep(1500); shot("10_diag")
        // the same screens in Thai (how the text fits)
        try { rule.onAllNodesWithContentDescription("Back").onLast().performClick(); rule.waitForIdle(); Thread.sleep(500)
            Prefs.set("lang", "th"); rule.waitForIdle(); Thread.sleep(500); shot("20_settings_th")
            tap("หน้าหลัก"); shot("21_home_th"); tap("ประวัติ"); shot("22_history_th")
            rule.onAllNodesWithText("svc_c.mp4", substring = true).onLast().performClick(); rule.waitForIdle(); Thread.sleep(2000); tap("แทนที่ต้นฉบับ"); shot("23_compare_th")
            tap("เล่นเทียบเต็มจอ"); rule.mainClock.advanceTimeBy(1000); Thread.sleep(3000); rule.mainClock.advanceTimeBy(1000); shot("24_player_th")
        } catch (e: Throwable) { check("Thai screens", false, e.toString()) } finally { Prefs.set("lang", "en") }
        // last (the app goes to the background): a video owned by another app, converted while the app is not on screen
        val owned = ctx.contentResolver.query(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf("owned_o.mp4"), null)?.use { cur2 -> if (cur2.moveToFirst()) android.content.ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), cur2.getLong(0)) else null }
        check("video from another app found", owned != null)
        if (owned != null) {
            Prefs.set("autoTrash", true)
            Library.enqueueUri(ctx, owned, "")
            rule.runOnUiThread { ConvertService.start(ctx) }
            Thread.sleep(300)
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("input keyevent 3").close()
            var ow = 0; while (ow < 300) { Thread.sleep(2000); ow += 2; if (!Jobs.running && ow > 6) break }
            val r = Db.byUri(owned.toString())
            check("background: other app's video converted", r?.status == "done", "${r?.status} ${r?.reason} vmaf ${r?.vmaf}")
            log("background trash: ${if (Originals.isTrashed(ctx, owned)) "DONE" else "waits until the app is opened"} · row ${r?.origTrashed}")
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("am start -n ${ctx.packageName}/.ui.MainActivity").close()
            var tw3 = 0; while (tw3 < 40 && !Originals.isTrashed(ctx, owned)) { Thread.sleep(1000); tw3++ }
            check("other app's original trashed once the app is open", Originals.isTrashed(ctx, owned), "after ${tw3}s · batch ok ${Diag.get("trash.batch_ok")}")
            Prefs.set("autoTrash", false)
        }
        try { nightSection() } catch (e: Throwable) { check("a night of converting", false, "$e at ${e.stackTrace.firstOrNull { "SmokeTest" in it.className }?.lineNumber}") }
        log("diag:\n" + Diag.report(ctx, "test").lines().filter { it.startsWith("  ") || it.contains("crash") }.joinToString("\n"))
    }

    private fun other(name: String): Uri? = ctx.contentResolver.query(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), arrayOf(MediaStore.MediaColumns._ID),
        "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(name), null)?.use { c -> if (c.moveToFirst()) android.content.ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), c.getLong(0)) else null }
    /** Taps a button of a window that is not this app's (Android's own question). */
    private fun tapOther(vararg labels: String): Boolean { val ua = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun find(n: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? { if (n == null) return null
            if (n.text?.toString()?.trim()?.lowercase() in labels.map { it.lowercase() }) return n; for (i in 0 until n.childCount) find(n.getChild(i))?.let { return it }; return null }
        repeat(20) { var n = find(ua.rootInActiveWindow); if (n != null) { while (n != null && !n.isClickable) n = n.parent; if (n?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true) return true }; Thread.sleep(500) }
        return false }
    private fun waitFor(s: Int, what: () -> Boolean): Boolean { var w = 0; while (w++ < s * 5) { if (what()) return true; Thread.sleep(200) }; return what() }

    /** 3.33: what a night of converting needs: originals of other apps replaced with the app not on the screen, more than one kind's
     *  time of background work, a queue that goes on after the app was closed, a file that stands still, a phone short of room. */
    private fun nightSection() {
        front(); waitFor(60) { !Jobs.running }; val S = ConvertService
        val u2 = other("owned_2.mp4"); val u3 = other("owned_3.mp4"); check("night: other app's videos found", u2 != null && u3 != null); if (u2 == null || u3 == null) return
        // Android asks once, for all of them
        Library.enqueueUri(ctx, u2, Over(dest = com.goonightza.meconverter.engine.Dest.REPLACE_DELETE).enc()); Library.enqueueUri(ctx, u3, Over(dest = com.goonightza.meconverter.engine.Dest.REPLACE_TRASH).enc())
        val before = Originals.mayTouch(ctx, u2); val pi = Originals.allowRequest(ctx); check("night: there is something to ask", pi != null && !before)
        if (pi != null) { rule.activityRule.scenario.onActivity { it.startIntentSenderForResult(pi.intentSender, 77, null, 0, 0, 0) }; Thread.sleep(1500)
            try { InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { b -> File(out, "30_allow.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } } } catch (_: Throwable) {}
            val t = if (waitFor(1) { Originals.mayTouch(ctx, u2) }) "no question" else "${tapOther("Allow", "Modify", "OK")}"; waitFor(10) { Originals.mayTouch(ctx, u3) }
            check("night: allowed with one tap", Originals.mayTouch(ctx, u2) && Originals.mayTouch(ctx, u3) && Originals.allowRequest(ctx) == null, "tapped $t") }
        // with something long after them, the app away from the screen, and Android's time for the first kind running out on the way
        val (lid, lu) = fresh("md.mp4", "night_long.mp4"); Db.delete(lid); val lim = Build.VERSION.SDK_INT >= 35
        if (lim) { sh("device_config put activity_manager media_processing_fgs_timeout_duration 25000"); log("limits: " + sh("device_config get activity_manager media_processing_fgs_timeout_duration").trim()) }
        val k0 = Diag.get("fgs.other_kind"); val o0 = Diag.get("fgs.timeout"); S.fgsMost = 12_000; Convert.testPieceDelayMs = 25_000
        Library.enqueueUri(ctx, lu, "v2;1101100;0;0;0", prio = -5)
        rule.runOnUiThread { ConvertService.start(ctx) }; Thread.sleep(500); sh("input keyevent 3")
        val js = ctx.getSystemService(android.app.job.JobScheduler::class.java); waitFor(10) { js.getPendingJob(7303) != null }; val watched = js.getPendingJob(7303) != null
        waitFor(240) { Db.byUri(u2.toString())?.status in listOf("done", "failed") && Db.byUri(u3.toString())?.status in listOf("done", "failed") }; Thread.sleep(1500); val r2 = Db.byUri(u2.toString())!!; val r3 = Db.byUri(u3.toString())!!; val hidden = !Jobs.visible
        check("night: other app's originals replaced with the app not on the screen", hidden && r2.status == "done" && r3.status == "done" && r2.origTrashed == 4 && Originals.isGone(ctx, u2) && r3.origTrashed == 1 && Originals.isTrashed(ctx, u3) && Originals.newThere(ctx, r2) && Originals.newThere(ctx, r3),
            "hidden $hidden · ${r2.status} ${r2.origTrashed} gone ${Originals.isGone(ctx, u2)} · ${r3.status} ${r3.origTrashed} trashed ${Originals.isTrashed(ctx, u3)} · ${Originals.whyText(r2)} · direct ${Diag.get("delete.direct")}/${Diag.get("trash.direct")} · refused ${Diag.get("delete.needs_app")}/${Diag.get("trash.needs_app")}")
        var kinds = ""; if (lim) { waitFor(60) { Diag.get("fgs.other_kind") > k0 }; Thread.sleep(500); kinds = sh("dumpsys activity services ${ctx.packageName}").lines().firstOrNull { "isForeground" in it }?.trim() ?: "?" }
        waitFor(300) { Db.byUri(lu.toString())?.status in listOf("done", "failed") }; Convert.testPieceDelayMs = 0; val rl = Db.byUri(lu.toString())
        check("night: goes on past Android's time for one kind of background work", rl?.status == "done" && (!lim || (Diag.get("fgs.other_kind") > k0 && Diag.get("fgs.timeout") == o0)), "${rl?.status} ${rl?.reason} · other kind ${Diag.get("fgs.other_kind") - k0} · timeouts ${Diag.get("fgs.timeout") - o0} · $kinds")
        waitFor(60) { !Jobs.running }; S.fgsMost = 19_800_000L; if (lim) sh("device_config delete activity_manager media_processing_fgs_timeout_duration")
        check("night: watched while the queue runs, not after", watched && js.getPendingJob(7303) == null, "$watched ${js.getPendingJob(7303) != null}")
        // closed in the middle by the phone: goes on without being opened
        val (gid, gu) = fresh("c.mp4", "night_goon.mp4"); Db.delete(gid); Library.enqueueUri(ctx, gu, "v2;1101100;0;0;0"); Prefs.putBool("queueActive", true); val w0 = Diag.get("queue.went_on"); runBlocking { com.goonightza.meconverter.engine.NewVideos.goOn(ctx) }
        waitFor(120) { Db.byUri(gu.toString())?.status in listOf("done", "failed") }; check("night: a queue cut short goes on by itself", Diag.get("queue.went_on") == w0 + 1 && Db.byUri(gu.toString())?.status == "done", "${Db.byUri(gu.toString())?.status} ${Db.byUri(gu.toString())?.reason}"); waitFor(60) { !Jobs.running }
        // one file stands still: left, and the next one is made
        val (aid, au) = fresh("q1.mp4", "night_stuck.mp4"); Db.delete(aid); val (bid, bu) = fresh("q2.mp4", "night_next.mp4"); Db.delete(bid); Library.enqueueUri(ctx, au, "v2;1101100;0;0;0", prio = 50); Library.enqueueUri(ctx, bu, "v2;1101100;0;0;0", prio = 1)
        S.stuckMost = 15_000; Convert.testPieceDelayMs = 90_000; rule.runOnUiThread { ConvertService.start(ctx) }; waitFor(150) { Db.byUri(au.toString())?.status == "failed" }; Convert.testPieceDelayMs = 0; val sa = Db.byUri(au.toString()); waitFor(150) { Db.byUri(bu.toString())?.status in listOf("done", "failed") }; S.stuckMost = 1_800_000L
        check("night: a file that stands still is left, the next one is made", sa?.status == "failed" && Db.byUri(bu.toString())?.status == "done" && File(Probe.read(ctx, au).path).exists(), "${sa?.status} ${sa?.reason} · ${Db.byUri(bu.toString())?.status}"); waitFor(60) { !Jobs.running }
        // short of room: the one that fits goes first, the big one waits for room and is made then
        val (cid, cu) = fresh("b.mp4", "night_big.mp4"); Db.delete(cid); val (did, du) = fresh("q3.mp4", "night_small.mp4"); Db.delete(did); Library.enqueueUri(ctx, cu, "v2;1101100;0;0;0", prio = 50); Library.enqueueUri(ctx, du, "v2;1101100;0;0;0", prio = 1)
        val sm0 = Diag.get("space.smaller_first"); val big = Db.byUri(cu.toString())!!; val small = Db.byUri(du.toString())!!; Convert.testFree = 200_000_000L + maxOf(small.size - small.estSave, small.size / 10) * 3 + 60_000; rule.runOnUiThread { ConvertService.start(ctx) }
        waitFor(180) { Db.byUri(du.toString())?.status in listOf("done", "failed") }; val stB = Db.byUri(cu.toString())?.status; val stS = Db.byUri(du.toString())?.status; Convert.testFree = null; waitFor(200) { Db.byUri(cu.toString())?.status in listOf("done", "failed") }
        check("night: short of room, the file that fits goes first", stS == "done" && stB in listOf("queued", "running") && Diag.get("space.smaller_first") == sm0 + 1 && Db.byUri(cu.toString())?.status == "done", "small $stS while big $stB · ${Diag.get("space.smaller_first") - sm0} · then ${Db.byUri(cu.toString())?.status} ${Db.byUri(cu.toString())?.reason} · est ${big.size - big.estSave} ${small.size - small.estSave}")
        waitFor(60) { !Jobs.running }
    }

    /** Replace the original: delete for good, new file takes its place and name. */
    private fun replaceSection() {
        // "replace the original": the new file lands next to the original, the original is deleted for good only after the
        // checks and the quality, and the new file then takes the original's name
        Prefs.set("autoTrash", true); Prefs.set("replaceOrig", true)
        val (ro, rid) = convert("r.mp4", "done")
        if (ro.status == "done") {
            val src = Db.get(rid)!!
            val before = Probe.read(ctx, Uri.parse(ro.outUri))
            check("measured to its end before the original goes for good", Prefs.bool("proof_$rid", false) && src.vmaf > 0 && Originals.proven(src), "vmaf ${src.vmaf} · ${Diag.noteOf("proof")}")
            check("new file saved next to the original", before.relPath == "Movies/MCTest/" && before.name == "test_r_mc.mp4", "${before.relPath}${before.name}")
            measureAll()
            Originals.mark(Db.get(rid)!!); Originals.trySilent(ctx)
            var w = 0; while (w < 20 && Db.get(rid)?.origTrashed != 4) { Thread.sleep(500); Originals.refresh(ctx); w++ }
            val after = try { Probe.read(ctx, Uri.parse(ro.outUri)) } catch (e: Throwable) { null }
            check("original deleted for good", Originals.isTrashed(ctx, Uri.parse(src.uri)) && Db.get(rid)?.origTrashed == 4, "state ${Db.get(rid)?.origTrashed} · ${Diag.noteOf("replace")}")
            check("new file took the original's name", after?.name == "test_r.mp4" && after.relPath == "Movies/MCTest/", "${after?.relPath}${after?.name}")
        }
        // 3.29: what keeps an original although it is set to go for good, one by one, and last what lets it go
        try { val (id, u) = fresh("r.mp4", "r_keep.mp4"); val o = runBlocking { Convert.run(ctx, Db.get(id)!!) }; store(id, o); val mute = Over(o = com.goonightza.meconverter.engine.Opts(mute = true)).enc()
            Db.save(Db.get(id)!!.copy(over = mute)); val good = Db.get(id)!!
            fun go(it: Item): Int { Db.save(it); Originals.mark(Db.get(id)!!); Originals.trySilent(ctx); return Db.get(id)!!.origTrashed }
            fun here() = !Originals.isTrashed(ctx, u)
            Prefs.set("muteAll", true); Prefs.set("muteGone", false); val a = go(good); val ha = here()
            Prefs.set("muteGone", true); Prefs.putBool("warn_$id", true); Prefs.putString("why_$id", "pics"); val b = go(good); val hb = here(); val say = Originals.whyText(Db.get(id)!!); val sp = com.goonightza.meconverter.ui.Space.read(ctx)
            check("not every part checked: original stays, the reason is told, not offered in Manage space", b == 0 && hb && say.isNotEmpty() && sp.keep.none { it.id == id }, "$b $hb '$say' held ${sp.held.size}")
            Prefs.putBool("warn_$id", false); val c = go(good.copy(vmaf = 60.0)); val hc = here()
            val gone = add("e.mp4", "gone_mc.mp4"); ctx.contentResolver.delete(gone, null, null); val d = go(good.copy(outUri = gone.toString(), origTrashed = 3)); val hd = here()
            val e = go(good.copy(outSize = good.outSize + 1, origTrashed = 3)); val he = here()
            check("original stays: sound not agreed, quality low, new file gone, new file changed", a == 0 && ha && c == 0 && hc && d == 0 && hd && e == 0 && he, "$a $ha · $c $hc · $d $hd · $e $he · ${Diag.get("original.kept_no_new")}")
            go(good); var w = 0; while (w++ < 20 && Db.get(id)?.origTrashed != 4) { Thread.sleep(500); Originals.refresh(ctx) }
            check("everything right and the sound agreed: the original goes", o.status == "done" && !here() && Db.get(id)?.origTrashed == 4 && Originals.newThere(ctx, Db.get(id)!!), "state ${Db.get(id)?.origTrashed} · seen ${Diag.noteOf("look.seen")}")
        } catch (e: Throwable) { check("what keeps an original", false, e.toString()) } finally { Prefs.set("muteAll", false); Prefs.set("muteGone", false) }
        // 3.34: set to go for good, but not measured: the trash; measured low: stays; waiting since an earlier version: the trash
        // (3.36: a short one that reads low is made again with more bits: "same" = no better for it, so the measuring is to blame: the trash; "mend" = good now: gone)
        for ((how, asset) in listOf("none" to "m.mp4", "low" to "s.mp4", "old" to "c.mp4", "same" to "m.mp4", "mend" to "c.mp4")) try { val (id, u) = fresh(asset, "r_proof_$how.mp4"); val mk0 = Diag.get("mend.ok"); val ms0 = Diag.get("mend.same"); Convert.testProof = if (how == "old") "none" else how
            val o = runBlocking { Convert.run(ctx, Db.get(id)!!) }; Convert.testProof = ""; store(id, o); if (how == "old") Db.save(Db.get(id)!!.copy(origTrashed = 3)) else Originals.mark(Db.get(id)!!)
            Originals.trySilent(ctx); var w = 0; while (w++ < 10 && Db.get(id)!!.origTrashed in 2..3) { Thread.sleep(500); Originals.refresh(ctx) }; val r = Db.get(id)!!; val gone = Originals.isGone(ctx, u); val bin = Originals.isTrashed(ctx, u)
            check("for good only when measured: $how", o.status == "done" && (if (how == "mend") gone && r.origTrashed == 4 && Diag.get("mend.ok") > mk0 else !gone && (if (how == "low") r.origTrashed == 0 && !bin && Originals.why(r) == "low" else r.origTrashed == 1 && bin && (how != "same" || Diag.get("mend.same") > ms0))), "${Diag.noteOf("mend").substringBefore(" | ")} · state ${r.origTrashed} gone $gone trashed $bin · vmaf ${r.vmaf} · ${Originals.whyText(r)} · AI ${com.goonightza.meconverter.engine.Ai.of(id)}")
            // (the sections after this one convert the same clips: not "converted before" for them)
            var g = 0; while (g++ < 5) { val x = Db.doneFor(r.fp) ?: break; Db.save(x.copy(fp = "old_" + x.fp)) }
        } catch (e: Throwable) { check("for good only when measured: $how", false, e.toString()) } finally { Convert.testProof = "" }
        // 3.36: the same for a film made in parts: measured part against part before they are joined; a weak part is made again
        run { val l0 = Convert.pieceLenMs; val x0 = Convert.pieceMaxMs; Convert.pieceLenMs = 6_000; Convert.pieceMaxMs = 8_000
            for (how in listOf("", "none", "same", "low", "mend")) try { val (id, u) = fresh("md.mp4", "r_parts_${how.ifEmpty { "ok" }}.mp4"); val c0 = listOf("proof.ok", "proof.none", "proof.low", "mend.ok", "mend.same", "mend.better").associateWith { Diag.get(it) }; fun d(k: String) = Diag.get(k) - c0[k]!!
                Convert.testProof = how; val o = runBlocking { Convert.run(ctx, Db.get(id)!!) }; Convert.testProof = ""; store(id, o); Originals.mark(Db.get(id)!!)
                Originals.trySilent(ctx); var w = 0; while (w++ < 10 && Db.get(id)!!.origTrashed in 2..3) { Thread.sleep(500); Originals.refresh(ctx) }; val r = Db.get(id)!!; val gone = Originals.isGone(ctx, u); val bin = Originals.isTrashed(ctx, u); val say = Diag.noteOf("proof").substringBefore(" | ")
                val right = when (how) { "" -> gone && r.origTrashed == 4 && d("proof.ok") == 1 && Prefs.bool("proof_$id", false); "none" -> !gone && bin && r.origTrashed == 1 && d("proof.none") == 1
                    "same" -> !gone && bin && r.origTrashed == 1 && d("proof.none") == 1 && d("mend.same") >= 1; "low" -> !gone && !bin && r.origTrashed == 0 && d("proof.low") == 1 && d("mend.better") == 1 && Originals.why(r) == "low"
                    else -> gone && r.origTrashed == 4 && d("proof.ok") == 1 && d("mend.ok") == 1 && say.split("part ").size - 1 >= 5 }
                check("a film in parts, original for good only when measured: ${how.ifEmpty { "good" }}", o.status == "done" && right && !Prefs.bool("warn_$id", true) && Originals.newThere(ctx, r), "$say · ${Diag.noteOf("mend").substringBefore(" | ")} · state ${r.origTrashed} gone $gone trashed $bin · vmaf ${r.vmaf} · ${Diag.noteOf("look.seen")} · ${o.reason}")
                var g = 0; while (g++ < 5) { val x = Db.doneFor(r.fp) ?: break; Db.save(x.copy(fp = "old_" + x.fp)) }
            } catch (e: Throwable) { check("a film in parts, original for good only when measured: $how", false, e.toString()) } finally { Convert.testProof = "" }
            Convert.pieceLenMs = l0; Convert.pieceMaxMs = x0 }
        Prefs.set("replaceOrig", false); Prefs.set("autoTrash", false)
        // 3.23, "replace" from the compare screen: the new file moves to the original's folder and takes its name; where
        // Android does not allow videos (Download) it only takes the name
        run {
            fun made(n: String) = add("e.mp4", n).toString()
            val i1 = Item(name = "holiday.mkv", relPath = "Movies/MCPlace/", outUri = made("holiday_mc.mp4")); val i2 = Item(name = "clip.mp4", relPath = "Download/", outUri = made("clip_mc.mp4"))
            // Android scans a file just written once more; in the app the new file is minutes old by then
            Thread.sleep(4000)
            val w1 = Originals.takePlace(ctx, i1); val w2 = Originals.takePlace(ctx, i2); Thread.sleep(1500)
            val r1 = Probe.read(ctx, Uri.parse(i1.outUri)); val r2 = Probe.read(ctx, Uri.parse(i2.outUri))
            check("compare replace: place and name", w1 == "folder" && r1.relPath == "Movies/MCPlace/" && r1.name == "holiday.mp4", "$w1 · ${r1.relPath}${r1.name}")
            check("compare replace: from Download, name only", w2 == "name" && r2.name == "clip.mp4", "$w2 · ${r2.relPath}${r2.name}")
        }
    }

}
