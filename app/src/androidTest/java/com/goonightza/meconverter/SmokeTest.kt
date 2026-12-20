package com.goonightza.meconverter

import android.Manifest
import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.engine.Analyze
import com.goonightza.meconverter.engine.Convert
import com.goonightza.meconverter.engine.ConvertService
import com.goonightza.meconverter.engine.Ff
import com.goonightza.meconverter.engine.Library
import com.goonightza.meconverter.engine.Opts
import com.goonightza.meconverter.engine.Planner
import com.goonightza.meconverter.engine.Probe
import com.goonightza.meconverter.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

/**
 * Emulator test in CI: converts real test videos end to end (analyse, VMAF tuning, AV1 encode, check, save), the fast
 * HEVC path through the queue service, skip rules, duplicates, and opens every screen. Writes files/smoke/report.txt
 * and screenshots. Fails if any check fails.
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
    private fun tap(text: String) { val n = rule.onAllNodesWithText(text).onLast(); try { n.performScrollTo() } catch (_: Throwable) {}; n.performClick(); rule.waitForIdle(); Thread.sleep(600) }

    private fun convert(asset: String, mode: String, expect: String) = runBlocking {
        val name = "test_" + asset.substringBefore('.') + "_" + mode + ".mp4"
        val u = add(asset, name)
        val info = Probe.read(ctx, u)
        check("$asset size known", info.size > 0, "${info.size}")
        log("--- $asset ($mode): ${info.dw}x${info.dh} ${info.fps}fps ${info.codecName} ${info.size / 1000} KB bpp=${"%.3f".format(Locale.US, info.bppH264)} audio=${info.aMime} hdr=${info.hdr}")
        if (mode != "fast") {
            val f = Analyze.run(ctx, info)
            log("analyse: kind=${f.kind} motion=${"%.1f".format(Locale.US, f.motion)} shake=${"%.2f".format(Locale.US, f.shake)} noise=${"%.2f".format(Locale.US, f.noise)} flat=${"%.2f".format(Locale.US, f.flat)} detail=${"%.2f".format(Locale.US, f.detail)} crop=${f.crop}")
            val has = HashSet<String>().apply { for (n in listOf("deshake", "atadenoise", "libvmaf", "libsvtav1")) if (Ff.has(n)) add(n) }
            val p = Planner.make(info, f, mode, Opts(), has)
            log("plan: ${p.engine} ${p.w}x${p.h} fps=${p.fps} crf0=${p.crf} grain=${p.grain} denoise=${p.denoise} stab=${p.stab} audio=${p.audio} ${p.aKbps}k est=${p.estBytes / 1000} KB skip=${p.skip}")
        }
        var last = ""; Convert.onStage = { s, pr, d -> val k = "$s $d"; if (k != last) { last = k; log("  stage $s ${(pr * 100).toInt()}% $d") } }
        val id = Db.save(Item(mediaId = info.mediaId, uri = u.toString(), name = name, size = info.size, durMs = info.durMs, status = "running", mode = mode, ts = System.currentTimeMillis()))
        val t0 = System.currentTimeMillis()
        val o = Convert.run(ctx, Db.get(id)!!, mode)
        log("outcome: ${o.status} ${o.reason} · ${o.codec} ${o.w}x${o.h} crf=${o.crf} vmaf=${"%.2f".format(Locale.US, o.vmaf)} size ${info.size / 1000} KB -> ${o.outSize / 1000} KB · ${(System.currentTimeMillis() - t0) / 1000}s")
        Db.save(Db.get(id)!!.copy(status = o.status, reason = o.reason, fp = o.fp, outUri = o.outUri, outSize = o.outSize, outFp = o.outFp, crf = o.crf, vmaf = o.vmaf,
            outCodec = o.codec, outW = o.w, outH = o.h, srcW = o.srcW, srcH = o.srcH, srcCodec = o.srcCodec, ts = System.currentTimeMillis()))
        check("$asset $mode -> $expect", o.status == expect, o.reason)
        if (o.status == "done") {
            val oi = Probe.read(ctx, Uri.parse(o.outUri))
            if (o.vmaf > 0) check("$asset VMAF meets target", o.vmaf >= Prefs.quality - 0.5, "%.2f".format(Locale.US, o.vmaf))
            check("$asset output readable", oi.durMs > 0 && oi.size == o.outSize, "${oi.codecName} ${oi.dw}x${oi.dh} ${oi.fps}fps audio=${oi.aMime} dur ${oi.durMs} vs ${info.durMs}")
            check("$asset smaller", o.outSize < info.size, "${o.outSize * 100 / info.size.coerceAtLeast(1)}%")
        }
        o
    }

    @Test fun all() {
        Prefs.set("lang", "en")
        log("device ${Build.MODEL} API ${Build.VERSION.SDK_INT} abis ${Build.SUPPORTED_ABIS.joinToString()}")
        // 1. the FFmpeg program runs on Android (here through ARM translation)
        runBlocking {
            check("ffmpeg file present", Ff.available(), Ff.bin.path)
            val r = Ff.run(listOf("-hide_banner", "-version"), "t_version", keepLines = 400)
            check("ffmpeg runs", r.ok, "code ${r.code} · " + r.tail.lines().take(2).joinToString(" / "))
            for (n in listOf("libsvtav1", "libopus", "libvmaf", "libdav1d", "deshake", "atadenoise")) log("has $n = ${Ff.has(n)}")
            check("has libsvtav1 + libvmaf", Ff.has("libsvtav1") && Ff.has("libvmaf"))
        }
        shot("01_home")
        // 2. real conversions
        convert("a.mp4", "auto", "done")
        convert("b.mp4", "auto", "done")
        convert("e.mp4", "auto", "skipped")
        // the same content again under another name: recognised by fingerprint
        val again = runBlocking { val u = add("a.mp4", "copy_of_a.mp4"); val i = Probe.read(ctx, u)
            val id = Db.save(Item(mediaId = i.mediaId, uri = u.toString(), name = "copy_of_a.mp4", size = i.size, durMs = i.durMs, status = "running", mode = "auto"))
            Convert.run(ctx, Db.get(id)!!, "auto") }
        check("copy of a converted file is skipped", again.status == "skipped", again.reason)
        // 3. duplicates found by the library scan
        runBlocking { Library.scan(ctx) }
        check("duplicate set found", Library.dups.isNotEmpty(), "sets ${Library.dups.size} · videos ${Library.all.size} · candidates ${Library.cand.size} · skipped ${Library.skipped.size}")
        // 4. the queue service, fast mode (phone's HEVC encoder)
        val c = add("c.mp4", "test_c_service.mp4")
        Library.enqueueUri(ctx, c, "fast", "")
        rule.runOnUiThread { ConvertService.start(ctx) }
        var waited = 0
        while (waited < 600) { Thread.sleep(2000); waited += 2; val row = Db.byUri(c.toString()); if (row != null && row.status !in listOf("queued", "running")) break }
        val row = Db.byUri(c.toString())
        check("service converted c (fast)", row?.status == "done", "${row?.status} ${row?.reason} ${row?.outCodec} ${(row?.size ?: 0) / 1000} KB -> ${(row?.outSize ?: 0) / 1000} KB in ${waited}s")
        // 5. every screen opens
        runBlocking { Library.scan(ctx) }
        rule.waitForIdle(); shot("02_home_after")
        tap("Queue"); shot("03_queue")
        tap("History"); shot("04_history")
        try { rule.onAllNodesWithText("test_a_auto.mp4", substring = true).onLast().performClick(); rule.waitForIdle(); Thread.sleep(2500); shot("05_compare"); tap("Keep both") } catch (e: Throwable) { check("compare screen", false, e.toString()) }
        tap("Settings"); shot("06_settings")
        tap("Diagnostics"); Thread.sleep(1500); shot("07_diag")
        log("diag:\n" + com.goonightza.meconverter.core.Diag.report(ctx, "test").lines().filter { it.startsWith("  ") || it.contains("crash") }.joinToString("\n"))
        log("RESULT ${if (fails == 0) "ALL PASS" else "$fails FAILED"}")
        assertEquals("failed checks (see report)", 0, fails)
    }
}
