package com.goonightza.meconverter.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appScope
import com.goonightza.meconverter.core.dur
import com.goonightza.meconverter.core.launchSafe
import com.goonightza.meconverter.core.mb
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.engine.Analyze
import com.goonightza.meconverter.engine.Feat
import com.goonightza.meconverter.engine.Ff
import com.goonightza.meconverter.engine.Info
import com.goonightza.meconverter.engine.Jobs
import com.goonightza.meconverter.engine.Library
import com.goonightza.meconverter.engine.Opts
import com.goonightza.meconverter.engine.Plan
import com.goonightza.meconverter.engine.Planner
import com.goonightza.meconverter.engine.Probe
import com.goonightza.meconverter.engine.Tuner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

fun kindName(k: String) = when (k) {
    "screen" -> t("สกรีน/สไลด์ · ภาพนิ่งมาก", "Screen/slides · mostly still"); "action" -> t("เคลื่อนไหวเร็ว", "Fast motion")
    "talk" -> t("ภาพนิ่ง/คนพูด", "Still/talking"); else -> t("วิดีโอทั่วไป", "General video") }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AnalysisScreen(uri: Uri, act: Act, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var info by remember { mutableStateOf<Info?>(null) }
    var feat by remember { mutableStateOf<Feat?>(null) }
    var has by remember { mutableStateOf<Set<String>>(emptySet()) }
    var err by remember { mutableStateOf<String?>(null) }
    var prog by remember { mutableFloatStateOf(0f) }
    var opts by remember { mutableStateOf(Opts()) }
    var test by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(uri) {
        try {
            val i = withContext(Dispatchers.IO) { Probe.read(ctx, uri) }; info = i
            has = withContext(Dispatchers.IO) { buildSet { for (n in listOf("deshake", "atadenoise", "libvmaf", "libsvtav1")) if (Ff.available() && Ff.has(n)) add(n) } }
            feat = withContext(Dispatchers.Default) { Analyze.run(ctx, i) { prog = it } }
        } catch (e: Throwable) { if (e is kotlinx.coroutines.CancellationException) throw e; CrashLog.record(e, "analysis"); err = t("วิเคราะห์ไฟล์นี้ไม่ได้", "Couldn't analyse this file") }
    }
    val mode = Prefs.mode
    val i = info; val f = feat
    val av1 = Planner.av1Possible() && "libsvtav1" in has
    val plan: Plan? = if (i != null && f != null) Planner.make(i, f, mode, opts, has, av1) else null
    fun without(o: Opts): Long = if (i != null && f != null) Planner.make(i, f, mode, o, has, av1).estBytes else 0
    fun pct(o: Opts) = plan?.let { p -> val w = without(o); if (w <= 0) 0 else ((1 - p.estBytes.toDouble() / w) * 100).toInt().coerceAtLeast(0) } ?: 0

    Column(Modifier.fillMaxSize()) {
        Header(t("AI วิเคราะห์", "AI analysis"), i?.name, onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.fillMaxWidth().height(190.dp)) {
                Thumb(uri, Modifier.fillMaxSize(), Color(0xFF1E3A24), 720, 405)
                f?.let { Box(Modifier.padding(12.dp).clip(RoundedCornerShape(999.dp)).background(BG).padding(horizontal = 10.dp, vertical = 4.dp)) { Txt(kindName(it.kind), 12, AC, FontWeight.SemiBold) } }
                i?.let { Box(Modifier.align(Alignment.BottomEnd).padding(12.dp).clip(RoundedCornerShape(999.dp)).background(BG).padding(horizontal = 10.dp, vertical = 4.dp)) { Txt(dur(it.durMs), 12) } }
            }
            err?.let { Card { Txt(it, 14, WARNINK) } }
            if (i != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                res(i.dw, i.dh)?.let { Tag(it) }; Tag("${i.fps.toInt()}fps"); Tag(i.codecName); Tag(String.format(Locale.US, "BPP %.3f", i.bppH264)); Tag(mb(i.size))
                if (i.hdr != 0) Tag("HDR", WARNBG, WARNINK, Color(0xFF4A3820))
                f?.let { ft ->
                    if (ft.shaky) Tag(t("กล้องสั่น", "Shaky"), WARNBG, WARNINK, Color(0xFF4A3820))
                    if (ft.noisy) Tag(t("noise สูง", "Noisy"), WARNBG, WARNINK, Color(0xFF4A3820))
                    if (ft.dark) Tag(t("แสงน้อย", "Low light"), WARNBG, WARNINK, Color(0xFF4A3820))
                    ft.crop?.let { Tag(t("มีขอบดำ", "Black bars"), WARNBG, WARNINK, Color(0xFF4A3820)) }
                }
            }
            if (f == null && err == null) Card { Txt(t("กำลังดูภาพในวิดีโอ… ${(prog * 100).toInt()}%", "Looking at the video… ${(prog * 100).toInt()}%"), 14, SUB); Bar(prog, 6.dp) }
            if (i != null && f != null && plan != null) {
                Card(pad = 14.dp) {
                    val all = Opts()
                    if (minOf(i.dw, i.dh) > minOf(plan.w, plan.h) || !opts.res) SwitchRow(t("ลด ${res(i.dw, i.dh)} → ${res(Planner.make(i, f, mode, all, has, av1).w, Planner.make(i, f, mode, all, has, av1).h)}", "Lower ${res(i.dw, i.dh)} → ${res(Planner.make(i, f, mode, all, has, av1).w, Planner.make(i, f, mode, all, has, av1).h)}"),
                        if (plan.effShort < minOf(i.dw, i.dh) && f.detail < 0.28) t("ภาพจริงมีรายละเอียดน้อยกว่าขนาดไฟล์", "The picture holds less detail than its size") else t("ดูบนมือถือแทบไม่ต่าง", "Looks the same on a phone"),
                        opts.res, "−${pct(opts.copy(res = false))}%") { opts = opts.copy(res = it) }
                    if (f.crop != null && plan.engine == "av1") SwitchRow(t("ตัดขอบดำ", "Cut black bars"), "", opts.crop, "−${pct(opts.copy(crop = false))}%") { opts = opts.copy(crop = it) }
                    if (i.fps > 32 && i.fps < 100 && f.kind != "action") SwitchRow(t("ลดเป็น 30fps", "Lower to 30 fps"), t("ภาพไม่ได้เคลื่อนไหวเร็ว", "Motion isn't fast"), opts.fps, "−${pct(opts.copy(fps = false))}%") { opts = opts.copy(fps = it) }
                    if (f.shaky && "deshake" in has && plan.engine == "av1") SwitchRow(t("กันสั่น", "Stabilise"), t("พบภาพสั่นจากการถือมือ", "Hand shake found"), opts.stab, null) { opts = opts.copy(stab = it) }
                    if ((f.noisy || f.noise >= 2.2) && plan.engine == "av1") SwitchRow(t("ลด noise", "Reduce noise"), if (f.noisy) t("noise มาก: ใช้ film grain ของ AV1", "Heavy noise: AV1 film grain") else t("noise เล็กน้อย", "Light noise"), opts.denoise, "−${pct(opts.copy(denoise = false))}%") { opts = opts.copy(denoise = it) }
                    if (i.aMime != null) SwitchRow(t("บีบเสียงใหม่", "Re-encode sound"), if (plan.audio == "copy") t("เก็บเสียงเดิม", "Keeps the original sound") else "${plan.audio.uppercase()} ${plan.aKbps} kbps", opts.audio, "−${pct(opts.copy(audio = false))}%") { opts = opts.copy(audio = it) }
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Ico(Ic.info, 18.dp, BLUE)
                        Txt(buildString {
                            append(if (plan.engine == "av1") t("AV1 10-bit แทน ${i.codecName}", "AV1 10-bit instead of ${i.codecName}") else t("HEVC ด้วยชิปเครื่อง", "HEVC on the phone's chip"))
                            if (i.fps >= 100) append(t(" · คง fps เดิม (slow motion)", " · frame rate kept (slow motion)"))
                            else if (i.fps > 32 && f.kind == "action") append(t(" · คง ${i.fps.toInt()}fps เพราะเคลื่อนไหวเร็ว", " · ${i.fps.toInt()} fps kept for fast motion"))
                            if (i.hdr != 0) append(t(" · คง HDR", " · HDR kept"))
                        }, 12, SUB, modifier = Modifier.weight(1f))
                    }
                }
                plan.skip?.let { Card(bg = WARNBG, line = Color(0xFF4A3820)) { Txt(t("ไม่แนะนำให้บีบ: ", "Not worth converting: ") + it, 14, WARNINK) } }
                Row(verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f)) {
                        Txt("${mb(i.size)} → " + t("คาดว่าเหลือ", "about"), 12, MUT)
                        Txt(test ?: mb(plan.estBytes), 32, INK, FontWeight.Bold)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Txt("−${((1 - plan.estBytes.toDouble() / i.size.coerceAtLeast(1)) * 100).toInt().coerceAtLeast(0)}%", 22, AC, FontWeight.Bold)
                        Txt(t("เป้าหมาย VMAF ${Prefs.quality}", "Target VMAF ${Prefs.quality}"), 12, MUT)
                    }
                }
                if (plan.engine == "av1" && "libvmaf" in has) Ghost(if (testing) t("กำลังทดสอบ…", "Testing…") else t("ทดสอบจริงก่อน (วัด VMAF)", "Test first (measure VMAF)"), Ic.check, modifier = Modifier.fillMaxWidth()) {
                    if (testing) return@Ghost; testing = true
                    scope.launch {
                        val work = File(ctx.cacheDir, ".test").apply { deleteRecursively(); mkdirs() }
                        try {
                            val src = i.path.takeIf { it.isNotEmpty() && File(it).canRead() }
                            if (src == null) { test = null; act.toast(t("ไฟล์นี้ทดสอบล่วงหน้าไม่ได้ แต่ยังบีบได้", "Can't test this file ahead, but it can be converted")) }
                            else { val r = Tuner.run(src, i, f, plan, work, 2, 4) { n, c, v -> test = t("ลองที่ $n · CRF $c", "Try $n · CRF $c") + (v?.let { String.format(Locale.US, " · %.1f", it) } ?: "") }
                                test = r?.let { mb((it.kbps * 1000 * i.durMs / 8000 + plan.aKbps * 125L * i.durMs / 1000).toLong()) + String.format(Locale.US, " · VMAF %.1f", it.vmaf) } ?: t("ทดสอบไม่สำเร็จ", "Test failed") }
                        } catch (e: Throwable) { if (e is kotlinx.coroutines.CancellationException) throw e; CrashLog.record(e, "test"); test = t("ทดสอบไม่สำเร็จ", "Test failed") }
                        finally { work.deleteRecursively(); testing = false }
                    }
                }
                Primary(t("บีบวิดีโอนี้", "Convert this video"), enabled = plan.skip == null) {
                    appScope.launchSafe("enqueue1") { Library.enqueueUri(ctx, uri, mode, opts.enc()); Jobs.tick++; withContext(Dispatchers.Main) { act.startQueue() } }
                    act.go(Scr.Queue)
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}
