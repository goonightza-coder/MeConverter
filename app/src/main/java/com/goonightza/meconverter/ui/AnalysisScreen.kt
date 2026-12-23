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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
    fun est(o: Opts): Long = if (i != null && f != null) Planner.make(i, f, o, target, q = q, maxShort = rs).estBytes else 0
    fun pct(o: Opts) = plan?.let { p -> val w = est(o); if (w <= 0) 0 else ((1 - p.estBytes.toDouble() / w) * 100).toInt().coerceAtLeast(0) } ?: 0
    var destOpen by remember { mutableStateOf(false) }; var more by remember { mutableStateOf(false) }
    val mutedNow = opts.mute || Prefs.muteAll

    // 3.23: the choices in short lines, what comes out and the button always in sight; the AI's own choices folded away
    Column(Modifier.fillMaxSize()) {
        Header(t("ก่อนบีบ", "Before converting"), i?.name, onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.fillMaxWidth().height(150.dp)) {
                Thumb(uri, Modifier.fillMaxSize(), Color(0xFF1E3A24), 720, 405)
                // plays in the phone's own video app; coming back finds this screen as it was
                Box(Modifier.align(Alignment.Center).size(56.dp).clip(RoundedCornerShape(28.dp)).background(AC).clickable(role = androidx.compose.ui.semantics.Role.Button) {
                    try { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(uri, "video/*").addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                    catch (_: Throwable) { act.toast(t("ไม่มีแอปเปิดวิดีโอ", "No app to play videos")) } }
                    .semantics { contentDescription = t("เล่นวิดีโอ", "Play the video") }, contentAlignment = Alignment.Center) { Ico(Ic.play, 24.dp, BG) }
                i?.let { v -> Box(Modifier.align(Alignment.BottomStart).padding(10.dp).clip(RoundedCornerShape(999.dp)).background(BG).padding(horizontal = 10.dp, vertical = 4.dp)) {
                    Txt(listOfNotNull(f?.let { kindName(it.kind) }, res(v.dw, v.dh), dur(v.durMs)).joinToString(" · "), 12) } }
            }
            err?.let { Card { Txt(it, 14, WARNINK) } }
            if (f == null && err == null) Card { Txt(t("กำลังดูภาพในวิดีโอ… ${(prog * 100).toInt()}%", "Looking at the video… ${(prog * 100).toInt()}%"), 14, SUB); Bar(prog, 6.dp) }
            if (i != null && f != null && plan != null) {
                Card(pad = 14.dp) {
                    val src = minOf(i.dw, i.dh).coerceAtLeast(1)
                    Row(verticalAlignment = Alignment.CenterVertically) { Txt(t("ความละเอียด", "Resolution"), 14, w = FontWeight.Medium, modifier = Modifier.weight(1f))
                        // the picture may hold less detail than its size: the AI then goes lower than asked
                        val got = minOf(plan.w, plan.h); if (got < minOf(rs, src)) Txt(t("AI ลดเหลือ ${res(plan.w, plan.h)}", "the AI goes to ${res(plan.w, plan.h)}"), 12, ACINK) }
                    // never larger than the original: "keep" stands for its own size
                    val sel = if (rs >= src) 4320 else rs
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        (listOf(480, 720, 1080, 1440).filter { it < src } + 4320).forEach { v -> Opt(if (v == 4320) t("คงเดิม", "Original") else "${v}p", sel == v) { rs = v } } }
                    Divider1()
                    QualityPicker(q) { q = it }
                    if (i.aMime != null) { Divider1(); SwitchRow(t("ตัดเสียงออก", "Leave the sound out"), "", mutedNow) { opts = opts.copy(mute = it) } }
                    Divider1()
                    GoRow(t("เมื่อบีบเสร็จ", "When it is done"), when (destNow) { Dest.FOLDER -> t("เก็บทั้งคู่ · โฟลเดอร์ที่เลือก", "Keep both · your folder"); Dest.REPLACE_TRASH -> t("แทนที่ · ต้นฉบับไปถังขยะ", "Replace · original to the trash")
                        Dest.REPLACE_DELETE -> t("แทนที่ · ลบต้นฉบับถาวร", "Replace · original deleted for good"); else -> t("เก็บไว้ทั้งคู่", "Both are kept") }, arrow = if (destOpen) Ic.up else Ic.down) { destOpen = !destOpen }
                    if (destOpen) DestPicker(destNow, muted = mutedNow, onFolder = { act.pickFolder() }) { d, ok ->
                        if (ok) { muteOk = true; dest = d }
                        else if (d == Dest.REPLACE_DELETE && dest != d) askDel = true else { dest = d; if (d == Dest.FOLDER && Prefs.tree.isEmpty()) act.pickFolder() } }
                    Divider1()
                    GoRow(t("ตัวเลือกเพิ่มเติม", "More options"), if (more) "" else t("AI เลือกให้แล้ว", "The AI has chosen"), arrow = if (more) Ic.up else Ic.down) { more = !more }
                    if (more) {
                        if (f.crop != null) SwitchRow(t("ตัดขอบดำ", "Cut black bars"), "", opts.crop, "−${pct(opts.copy(crop = false))}%") { opts = opts.copy(crop = it) }
                        if (i.fps > 32 && i.fps < 100 && f.kind != "action") SwitchRow(t("ลดเป็น 30fps", "Lower to 30 fps"), t("ภาพไม่ได้เคลื่อนไหวเร็ว", "Motion isn't fast"), opts.fps, "−${pct(opts.copy(fps = false))}%") { opts = opts.copy(fps = it) }
                        if (f.noise >= 2.5 && i.hdr == 0) SwitchRow(t("ลด noise", "Noise filter"), t("ทำพร้อมการย่อภาพ แทบไม่เพิ่มเวลา", "Done while resizing: almost no extra time"), opts.denoise, "−${pct(opts.copy(denoise = false))}%") { opts = opts.copy(denoise = it) }
                        if (i.aMime != null && !mutedNow) SwitchRow(t("บีบเสียงใหม่", "Re-encode sound"), if (plan.audio == "copy") t("เก็บเสียงเดิม", "Keeps the original sound") else "${plan.audio.uppercase()} ${plan.aKbps} kbps", opts.audio, "−${pct(opts.copy(audio = false))}%") { opts = opts.copy(audio = it) }
                        Txt(buildString {
                            append(t("ต้นฉบับ: ", "Original: ") + "${i.codecName} · ${i.fps.toInt()} fps · " + String.format(Locale.US, "BPP %.3f", i.bppH264) + (if (i.hdr != 0) " · HDR" else ""))
                            append(t("\nไฟล์ใหม่: ", "\nNew file: ") + "${Caps.name(plan.codec)} · ${plan.vBps / 1000} kbps")
                            if (i.fps >= 100) append(t(" · คง fps เดิม (slow motion)", " · frame rate kept (slow motion)"))
                            else if (i.fps > 32 && f.kind == "action" && plan.fps == null) append(t(" · คง ${i.fps.toInt()}fps เพราะเคลื่อนไหวเร็ว", " · ${i.fps.toInt()} fps kept for fast motion"))
                            if (plan.hdr == "keep") append(t(" · คง HDR", " · HDR kept")) else if (plan.hdr == "sdr") append(t(" · HDR → ภาพปกติ", " · HDR → normal"))
                        }, 12, MUT)
                    }
                }
                if (askDel) androidx.compose.material3.AlertDialog(onDismissRequest = { askDel = false }, containerColor = CARD,
                    title = { Txt(t("ลบต้นฉบับถาวร?", "Delete the original for good?"), 17, w = FontWeight.SemiBold) },
                    text = { Txt(t("ต้นฉบับของไฟล์นี้จะถูกลบถาวรหลังไฟล์ใหม่ผ่านการตรวจแล้ว ไฟล์ใหม่จะใช้ชื่อและที่อยู่เดิม · กู้คืนไม่ได้",
                        "This file's original is deleted for good once the new file passed every check; the new file takes its name and place · no undo"), 14, SUB) },
                    confirmButton = { Ghost(t("ลบถาวร", "Delete for good"), color = WARNINK) { askDel = false; dest = Dest.REPLACE_DELETE } },
                    dismissButton = { Ghost(t("ยกเลิก", "Cancel")) { askDel = false } })
            }
            Spacer(Modifier.height(8.dp))
        }
        if (i != null && f != null && plan != null) BottomBar {
            before?.let { b -> Txt(t("เคยบีบไฟล์นี้แล้ว (${mb(b.outSize)}) · กดบีบจะทำใหม่อีกไฟล์", "Converted before (${mb(b.outSize)}) · converting makes another file"), 12, ACINK) }
            plan.skip?.let { Txt(t("ไม่แนะนำให้บีบ: ", "Not worth converting: ") + it, 13, WARNINK) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Txt("${mb(i.size)} → " + t("คาดว่าเหลือ", "about"), 13, MUT); Txt(mb(plan.estBytes), 20, INK, FontWeight.Bold, Modifier.weight(1f))
                Txt("−${((1 - plan.estBytes.toDouble() / i.size.coerceAtLeast(1)) * 100).toInt().coerceAtLeast(0)}%", 18, AC, FontWeight.Bold)
            }
            Primary(t("บีบวิดีโอนี้", "Convert this video"), Ic.bolt, enabled = plan.skip == null) {
                val ov = Over(opts, false, target, destNow, if (q == Prefs.quality) 0 else q, if (rs == Prefs.maxShort) 0 else rs).enc()
                appScope.launchSafe("enqueue1") { again(); Library.enqueueUri(ctx, uri, ov); Jobs.tick++; withContext(Dispatchers.Main) { act.startQueue() } }
                act.go(Scr.Queue)
            }
        }
    }
}
