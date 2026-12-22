package com.goonightza.meconverter.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appScope
import com.goonightza.meconverter.core.dur
import com.goonightza.meconverter.core.launchSafe
import com.goonightza.meconverter.core.mb
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.engine.Analyze
import com.goonightza.meconverter.engine.Feat
import com.goonightza.meconverter.engine.Caps
import com.goonightza.meconverter.engine.Info
import com.goonightza.meconverter.engine.Jobs
import com.goonightza.meconverter.engine.Library
import com.goonightza.meconverter.engine.Opts
import com.goonightza.meconverter.engine.Plan
import com.goonightza.meconverter.engine.Planner
import com.goonightza.meconverter.engine.Probe
import com.goonightza.meconverter.engine.Over
import androidx.compose.runtime.mutableIntStateOf
import com.goonightza.meconverter.engine.Dest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
    var err by remember { mutableStateOf<String?>(null) }
    var prog by remember { mutableFloatStateOf(0f) }
    var opts by remember { mutableStateOf(Opts()) }
    var target by remember { mutableLongStateOf(0L) }
    var before by remember { mutableStateOf<com.goonightza.meconverter.core.Item?>(null) }
    LaunchedEffect(uri) { before = withContext(Dispatchers.IO) { try {
        val r = Probe.read(ctx, uri).let { i -> (if (i.mediaId > 0) Db.byMedia(i.mediaId) else null) ?: Db.byUri(uri.toString()) }
        r?.fp?.takeIf { it.isNotEmpty() && !it.startsWith("old:") }?.let { Db.doneFor(it) }?.takeIf { it.status == "done" }
    } catch (_: Throwable) { null } } }
    // a video converted before is converted again only from here, on purpose: the earlier run stops counting as done
    fun again() { before?.let { b -> Db.forget(b.fp) } }
    LaunchedEffect(uri) {
        try {
            val i = withContext(Dispatchers.IO) { Probe.read(ctx, uri) }; info = i
            feat = withContext(Dispatchers.Default) { Analyze.quick(ctx, i) { prog = it } }
        } catch (e: Throwable) { if (e is kotlinx.coroutines.CancellationException) throw e; CrashLog.record(e, "analysis"); err = t("วิเคราะห์ไฟล์นี้ไม่ได้", "Couldn't analyse this file") }
    }
    val i = info; val f = feat
    // what happens when done, for this file (starts from Settings)
    var dest by remember { mutableIntStateOf(Dest.fromPrefs()) }
    // quality target for this file (starts from Settings)
    var q by remember { mutableIntStateOf(Prefs.quality) }
    // largest resolution for this file (starts from Settings), and a replace without sound confirmed for this file
    var rs by remember { mutableIntStateOf(Prefs.maxShort) }
    var muteOk by remember { mutableStateOf(false) }
    var askDel by remember { mutableStateOf(false) }
    // without sound a replace counts only once confirmed for this file
    val destNow = if ((opts.mute || Prefs.muteAll) && !muteOk) minOf(dest, Dest.FOLDER) else dest
    val plan: Plan? = if (i != null && f != null) Planner.make(i, f, opts, target, q = q, maxShort = rs) else null
    fun without(o: Opts): Long = if (i != null && f != null) Planner.make(i, f, o, target, q = q, maxShort = rs).estBytes else 0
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
                    if (ft.noise >= 2.5) Tag(t("noise สูง", "Noisy"), WARNBG, WARNINK, Color(0xFF4A3820))
                    if (ft.dark) Tag(t("แสงน้อย", "Low light"), WARNBG, WARNINK, Color(0xFF4A3820))
                    ft.crop?.let { Tag(t("มีขอบดำ", "Black bars"), WARNBG, WARNINK, Color(0xFF4A3820)) }
                }
            }
            if (f == null && err == null) Card { Txt(t("กำลังดูภาพในวิดีโอ… ${(prog * 100).toInt()}%", "Looking at the video… ${(prog * 100).toInt()}%"), 14, SUB); Bar(prog, 6.dp) }
            if (i != null && f != null && plan != null) {
                Card(pad = 14.dp) {
                    val src = minOf(i.dw, i.dh).coerceAtLeast(1)
                    Txt(t("ความละเอียด", "Resolution"), 14, w = FontWeight.SemiBold)
                    Txt(t("ค่าเริ่มต้นมาจากหน้าตั้งค่า เปลี่ยนเฉพาะไฟล์นี้ได้ · ต้นฉบับ ${res(i.dw, i.dh)}", "Starts from Settings; this file only · original ${res(i.dw, i.dh)}"), 12, MUT)
                    // never larger than the original: "keep" stands for its own size
                    val sel = if (rs >= src) 4320 else rs
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        (listOf(480, 720, 1080, 1440).filter { it < src } + 4320).forEach { v -> val on = sel == v
                            val est = Planner.make(i, f, opts, target, q = q, maxShort = v).estBytes
                            Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (on) ACBG else CARD).border(1.dp, if (on) AC else LINE, RoundedCornerShape(10.dp))
                                .clickable { rs = v }.padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Txt(if (v == 4320) t("คงเดิม", "Keep") else "${v}p", 13, if (on) AC else INK, FontWeight.SemiBold, maxLines = 1); Txt("~${mb(est)}", 11, if (on) ACINK else MUT, maxLines = 1) } }
                    }
                    if (minOf(plan.w, plan.h) < minOf(sel, src)) Txt(t("ภาพจริงมีรายละเอียดน้อยกว่าขนาดไฟล์ AI จึงลดเหลือ ${res(plan.w, plan.h)}", "The picture holds less detail than its size, so the AI goes down to ${res(plan.w, plan.h)}"), 12, SUB)
                }
                Card(pad = 14.dp) {
                    if (f.crop != null) SwitchRow(t("ตัดขอบดำ", "Cut black bars"), "", opts.crop, "−${pct(opts.copy(crop = false))}%") { opts = opts.copy(crop = it) }
                    if (i.fps > 32 && i.fps < 100 && f.kind != "action") SwitchRow(t("ลดเป็น 30fps", "Lower to 30 fps"), t("ภาพไม่ได้เคลื่อนไหวเร็ว", "Motion isn't fast"), opts.fps, "−${pct(opts.copy(fps = false))}%") { opts = opts.copy(fps = it) }
                    if (f.noise >= 2.5 && i.hdr == 0) SwitchRow(t("ลด noise ด้วย GPU", "GPU noise filter"), t("ทำในรอบเดียวกับการย่อภาพ แทบไม่เพิ่มเวลา", "Done in the same pass as resizing: almost no extra time"), opts.denoise, "−${pct(opts.copy(denoise = false))}%") { opts = opts.copy(denoise = it) }
                    if (i.aMime != null) {
                        val withSound = Planner.make(i, f, opts.copy(mute = false), target, q = q, maxShort = rs).estBytes; val noSound = Planner.make(i, f, opts.copy(mute = true), target, q = q, maxShort = rs).estBytes
                        SwitchRow(t("ตัดเสียงออก", "Leave the sound out"), t("เหลือแค่ภาพ · ต้นฉบับจะไม่ถูกลบ", "Picture only · the original is never deleted"), opts.mute || Prefs.muteAll,
                            "−${((1 - noSound.toDouble() / withSound.coerceAtLeast(1)) * 100).toInt().coerceAtLeast(0)}%") { opts = opts.copy(mute = it) }
                    }
                    if (i.aMime != null && !opts.mute && !Prefs.muteAll) SwitchRow(t("บีบเสียงใหม่", "Re-encode sound"), if (plan.audio == "copy") t("เก็บเสียงเดิม", "Keeps the original sound") else "${plan.audio.uppercase()} ${plan.aKbps} kbps", opts.audio, "−${pct(opts.copy(audio = false))}%") { opts = opts.copy(audio = it) }
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Ico(Ic.info, 18.dp, BLUE)
                        Txt(buildString {
                            append(t("${Caps.name(plan.codec)} ด้วยชิปเครื่อง · ${plan.vBps / 1000} kbps", "${Caps.name(plan.codec)} on the phone's chip · ${plan.vBps / 1000} kbps"))
                            if (i.fps >= 100) append(t(" · คง fps เดิม (slow motion)", " · frame rate kept (slow motion)"))
                            else if (i.fps > 32 && f.kind == "action" && plan.fps == null) append(t(" · คง ${i.fps.toInt()}fps เพราะเคลื่อนไหวเร็ว", " · ${i.fps.toInt()} fps kept for fast motion"))
                            if (plan.hdr == "keep") append(t(" · คง HDR", " · HDR kept")) else if (plan.hdr == "sdr") append(t(" · HDR → ภาพปกติ", " · HDR → normal"))
                        }, 12, SUB, modifier = Modifier.weight(1f))
                    }
                }
                Card(pad = 14.dp) {
                    Txt(t("คุณภาพเป้าหมาย", "Quality target"), 14, w = FontWeight.SemiBold)
                    Txt(t("ค่าเริ่มต้นมาจากหน้าตั้งค่า เปลี่ยนเฉพาะไฟล์นี้ได้", "Starts from Settings; this file only"), 12, MUT)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(95 to t("สูง", "High"), 93 to t("สมดุล", "Balanced"), 90 to t("ประหยัด", "Saver")).forEach { (v, n) -> val on = q == v
                            val est = Planner.make(i, f, opts, target, q = v, maxShort = rs).estBytes
                            Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (on) ACBG else CARD).border(1.dp, if (on) AC else LINE, RoundedCornerShape(10.dp))
                                .clickable { q = v }.padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Txt("$n · $v", 13, if (on) AC else INK, FontWeight.SemiBold); Txt("~${mb(est)}", 12, if (on) ACINK else MUT) } }
                    }
                    Txt(when (q) { 95 -> t("แทบแยกไม่ออกจากต้นฉบับ", "Hard to tell from the original"); 90 -> t("ไฟล์เล็กที่สุด · บางฉากนุ่มลงเล็กน้อย", "Smallest file · some scenes a little softer"); else -> t("แนะนำ · บนจอโทรศัพท์ดูไม่ออก", "Recommended · looks the same on a phone screen") }, 12, SUB)
                }
                Card(pad = 14.dp) {
                    Txt(t("เมื่อบีบเสร็จ", "When it is done"), 14, w = FontWeight.SemiBold)
                    Txt(t("ค่าเริ่มต้นมาจากหน้าตั้งค่า เปลี่ยนเฉพาะไฟล์นี้ได้", "Starts from Settings; this file only"), 12, MUT)
                    DestPicker(destNow, muted = opts.mute || Prefs.muteAll, onFolder = { act.pickFolder() }) { d, ok ->
                        if (ok) { muteOk = true; dest = d }
                        else if (d == Dest.REPLACE_DELETE && dest != d) askDel = true else { dest = d; if (d == Dest.FOLDER && Prefs.tree.isEmpty()) act.pickFolder() } }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Ico(Ic.check, 16.dp, AC)
                        Txt(t("ต้นฉบับถูกแตะหลังไฟล์ใหม่ผ่านการตรวจและวัดคุณภาพแล้วเท่านั้น", "The original is touched only after the new file passed every check and its quality was measured"), 12, MUT, modifier = Modifier.weight(1f)) }
                }
                if (askDel) androidx.compose.material3.AlertDialog(onDismissRequest = { askDel = false }, containerColor = CARD,
                    title = { Txt(t("ลบต้นฉบับถาวร?", "Delete the original for good?"), 17, w = FontWeight.SemiBold) },
                    text = { Txt(t("ต้นฉบับของไฟล์นี้จะถูกลบถาวรหลังไฟล์ใหม่ผ่านการตรวจและวัดคุณภาพแล้ว ไฟล์ใหม่จะใช้ชื่อและที่อยู่เดิม · กู้คืนไม่ได้",
                        "This file's original is deleted for good once the new file passed every check and its quality was measured; the new file takes its name and place · no undo"), 14, SUB) },
                    confirmButton = { Ghost(t("ลบถาวร", "Delete for good"), color = WARNINK) { askDel = false; dest = Dest.REPLACE_DELETE } },
                    dismissButton = { Ghost(t("ยกเลิก", "Cancel")) { askDel = false } })
                before?.let { b -> Card(bg = ACBG, line = ACLINE) { Txt(t("เคยบีบไฟล์นี้แล้ว (${mb(b.outSize)}) · กดบีบจะบีบใหม่อีกครั้ง ไฟล์เดิมยังอยู่จนกว่าจะเลือกลบ",
                    "Converted before (${mb(b.outSize)}) · converting makes it again; the earlier file stays until you delete it"), 13, ACINK) } }
                plan.skip?.let { Card(bg = WARNBG, line = Color(0xFF4A3820)) { Txt(t("ไม่แนะนำให้บีบ: ", "Not worth converting: ") + it, 14, WARNINK) } }
                Row(verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f)) {
                        Txt("${mb(i.size)} → " + t("คาดว่าเหลือ", "about"), 12, MUT)
                        Txt(mb(plan.estBytes), 32, INK, FontWeight.Bold)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Txt("−${((1 - plan.estBytes.toDouble() / i.size.coerceAtLeast(1)) * 100).toInt().coerceAtLeast(0)}%", 22, AC, FontWeight.Bold)
                        Txt(t("เป้าหมาย VMAF $q", "Target VMAF $q"), 12, MUT)
                    }
                }
                Primary(t("บีบวิดีโอนี้", "Convert this video"), Ic.bolt, enabled = plan.skip == null) {
                    val ov = Over(opts, false, target, destNow, if (q == Prefs.quality) 0 else q, if (rs == Prefs.maxShort) 0 else rs).enc()
                    appScope.launchSafe("enqueue1") { again(); Library.enqueueUri(ctx, uri, ov); Jobs.tick++; withContext(Dispatchers.Main) { act.startQueue() } }
                    act.go(Scr.Queue)
                }
                Ghost(t("บีบแล้วส่งต่อ", "Convert and share"), Ic.share, modifier = Modifier.fillMaxWidth()) {
                    if (plan.skip != null) { act.share(uri); return@Ghost }
                    val ov = Over(opts, true, target, destNow, if (q == Prefs.quality) 0 else q, if (rs == Prefs.maxShort) 0 else rs).enc()
                    appScope.launchSafe("enqueue1s") { again(); Library.enqueueUri(ctx, uri, ov, prio = Long.MAX_VALUE / 2); Jobs.tick++; withContext(Dispatchers.Main) { act.startQueue() } }
                    act.go(Scr.Queue)
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}
