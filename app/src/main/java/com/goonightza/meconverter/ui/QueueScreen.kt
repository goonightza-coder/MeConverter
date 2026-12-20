package com.goonightza.meconverter.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.mb
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.engine.ConvertService
import com.goonightza.meconverter.engine.Jobs
import com.goonightza.meconverter.engine.Library
import com.goonightza.meconverter.engine.Stage
import com.goonightza.meconverter.engine.Work
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun QueueScreen(act: Act) {
    val ctx = LocalContext.current
    val tick = Jobs.tick
    var queued by remember { mutableStateOf<List<Item>>(emptyList()) }
    var recent by remember { mutableStateOf<List<Item>>(emptyList()) }
    var doneAll by remember { mutableIntStateOf(0) }
    var saved by remember { mutableLongStateOf(0L) }
    var work by remember { mutableStateOf<List<com.goonightza.meconverter.core.Job>>(emptyList()) }
    var askClear by remember { mutableStateOf(false) }
    LaunchedEffect(tick, Jobs.running, Jobs.paused) { withContext(Dispatchers.IO) { queued = Db.queued(); recent = Db.recent(30); doneAll = Db.count("done"); saved = Db.savedBytes(); work = Db.jobs() } }
    val old = if (!Jobs.running || Jobs.paused) work.filter { System.currentTimeMillis() - it.ts > 7 * 86_400_000L } else emptyList()
    val names = queued.associate { it.id to it.name }
    val left = queued.filter { it.status == "queued" }
    val total = Jobs.doneThisRun + queued.size
    val etaMs = (left.sumOf { it.durMs } * Library.speed(Prefs.mode)).toLong()

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Header(t("คิวงาน", "Queue")) {
                when {
                    Jobs.paused -> Ghost(t("ทำต่อ", "Resume"), Ic.play, AC) { act.startQueue() }
                    Jobs.running -> Ghost(t("พักชั่วคราว", "Pause"), Ic.pause) { ConvertService.start(ctx, "pause") }
                    left.isNotEmpty() -> Ghost(t("เริ่ม", "Start"), Ic.play, AC) { act.startQueue() }
                }
                if (Jobs.running || Jobs.paused) IconBtn(Ic.stop, t("หยุด", "Stop")) { ConvertService.start(ctx, "stop") }
            }
        }
        item {
            Card(Modifier.padding(horizontal = 20.dp)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Txt("${Jobs.doneThisRun}", 30, w = FontWeight.Bold); Txt(" / $total " + t("ไฟล์", "files"), 15, MUT, modifier = Modifier.padding(bottom = 5.dp).weight(1f))
                    if (left.isNotEmpty()) Txt(t("เหลือ ", "Left ") + hours(etaMs), 13, MUT, modifier = Modifier.padding(bottom = 6.dp))
                }
                Bar(if (total > 0) Jobs.doneThisRun.toFloat() / total else 0f)
                Txt(t("ได้พื้นที่คืนรอบนี้ ", "Freed this run ") + mb(Jobs.savedThisRun) + t(" · ทั้งหมด ", " · in total ") + mb(saved) + t(" · ไฟล์ใหญ่ทำก่อน", " · biggest first"), 13, SUB)
            }
        }
        item {
            FlowChips {
                Chip(t("ทำเฉพาะตอนชาร์จ", "Only while charging"), if (Prefs.chargingOnly) ACBG else CARD, if (Prefs.chargingOnly) ACINK else MUT, if (Prefs.chargingOnly) ACLINE else LINE, Ic.bolt) { Prefs.set("chargingOnly", !Prefs.chargingOnly) }
                if (Jobs.waiting == "charge") Chip(t("รอเสียบชาร์จ", "Waiting for the charger"), WARNBG, WARNINK, Color(0xFF4A3820))
                if (Jobs.waiting == "hot") Chip(t("เครื่องร้อน · พักรอ", "Phone is hot · resting"), WARNBG, WARNINK, Color(0xFF4A3820))
                if (Jobs.waiting == "space") Chip(t("พื้นที่ใกล้เต็ม · พักรอ", "Storage almost full · waiting"), WARNBG, WARNINK, Color(0xFF4A3820))
                if (Jobs.waiting == "battery") Chip(t("แบตต่ำ · รอชาร์จ", "Battery low · waiting"), WARNBG, WARNINK, Color(0xFF4A3820))
                if (Prefs.night) Chip(t("รอบกลางคืน: เปิด", "Night pass: on"), CARD, SUB, LINE, Ic.moon)
            }
        }
        if (old.isNotEmpty()) item {
            Card(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 14.dp), bg = WARNBG, line = Color(0xFF4A3820)) {
                Txt(t("งานค้าง ${old.size} รายการ พักไว้เกิน 7 วัน (${mb(old.sumOf { Work.size(java.io.File(it.dir)) })})", "${old.size} unfinished, paused over 7 days (${mb(old.sumOf { Work.size(java.io.File(it.dir)) })})"), 14, WARNINK)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Ghost(t("ทำต่อ", "Resume"), Ic.play, AC, Modifier.weight(1f)) { act.startQueue() }
                    Ghost(t("ลบงานค้าง", "Delete it"), Ic.trash, WARNINK, Modifier.weight(1f)) { old.forEach { j -> Work.drop(ctx, j.itemId); Db.delete(j.itemId) }; Jobs.tick++ }
                }
            }
        }
        if ((Jobs.running || Jobs.paused) && (Jobs.stage != null || Jobs.paused)) item {
            Card(Modifier.padding(horizontal = 20.dp), bg = if (Jobs.paused) Color(0xFF1B1F27) else CARD) {
                val pausedJob = if (Jobs.stage == null) work.firstOrNull() else null
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Txt((if (Jobs.paused) t("พักไว้ · ", "Paused · ") else "") + (if (Jobs.night) t("รอบกลางคืน · ", "Night pass · ") else "") + (Jobs.name.ifEmpty { pausedJob?.let { names[it.itemId] } ?: "" }), 14, w = FontWeight.Medium, maxLines = 1)
                        Txt(if (Jobs.paused) t("กดทำต่อแล้วไปต่อจากจุดเดิม ความคืบหน้าไม่หาย", "Resume carries on from here; nothing is lost") else Jobs.detail.ifEmpty { " " }, 12, MUT, maxLines = 2)
                    }
                    Txt("${((if (Jobs.stage != null) Jobs.stagePct else pausedJob?.pct ?: 0f) * 100).toInt()}%", 20, if (Jobs.paused) MUT else AC, FontWeight.Bold)
                }
                Bar(if (Jobs.stage != null) Jobs.stagePct else pausedJob?.pct ?: 0f, 6.dp, if (Jobs.paused) MUT else AC)
                Jobs.stage?.let { st -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(Stage.ANALYZE to t("วิเคราะห์", "Analyse"), Stage.TEST to t("ทดสอบ", "Test"), Stage.ENCODE to t("กำลังบีบ", "Convert"), Stage.VERIFY to t("ตรวจไฟล์", "Check")).forEach { (s, label) ->
                        val done = s.ordinal < st.ordinal; val now = s == st || (s == Stage.VERIFY && st == Stage.SAVE)
                        Box(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(if (now) AC else if (done) ACBG else Color(0xFF222934)).padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
                            Txt((if (done) "✓ " else "") + label, 11, if (now) BG else if (done) ACINK else MUT, if (now) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1) }
                    }
                } }
            }
        }
        if (!Jobs.running && left.isEmpty() && recent.isEmpty()) item { Txt(t("คิวว่าง · กลับไปหน้าหลักเพื่อเริ่มบีบ", "Queue is empty · start from Home"), 14, MUT, modifier = Modifier.padding(20.dp)) }
        if (left.isNotEmpty()) item {
            Row(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Txt(t("รอคิว ${left.size}", "Waiting ${left.size}"), 14, w = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (!Jobs.running) Txt(t("ล้างคิว", "Clear"), 13, MUT, modifier = Modifier.clickable { if (work.isEmpty()) { Db.clearQueue(true); Jobs.tick++ } else askClear = true }.padding(8.dp))
            }
        }
        items(left.take(5), key = { "q${it.id}" }) { ItemRow(it, null) }
        if (recent.isNotEmpty()) item { Txt(t("ล่าสุด", "Recent"), 14, w = FontWeight.SemiBold, modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 4.dp)) }
        items(recent, key = { "r${it.id}" }) { ItemRow(it) { if (it.status == "done") act.go(Scr.Compare(it.id)) } }
    }
    // clearing the queue: unfinished work is only deleted when the user says so
    if (askClear) androidx.compose.material3.AlertDialog(onDismissRequest = { askClear = false }, containerColor = CARD,
        title = { Txt(t("ล้างคิว", "Clear the queue"), 18, w = FontWeight.Bold) },
        text = { Txt(t("มีงานที่ทำค้างไว้ ${work.size} รายการ (${mb(work.sumOf { Work.size(java.io.File(it.dir)) })}) จะเก็บไว้ทำต่อ หรือลบทิ้งด้วย",
            "${work.size} videos are partly done (${mb(work.sumOf { Work.size(java.io.File(it.dir)) })}). Keep them to resume later, or delete them too?"), 14, SUB) },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { Db.clearQueue(false); askClear = false; Jobs.tick++ }) { Txt(t("เก็บงานค้างไว้", "Keep unfinished"), 14, AC) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = { work.forEach { Work.drop(ctx, it.itemId) }; Db.clearQueue(true); askClear = false; Jobs.tick++ }) { Txt(t("ลบทั้งหมด", "Delete all"), 14, WARNINK) } })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun FlowChips(content: @Composable () -> Unit) =
    FlowRow(Modifier.padding(horizontal = 20.dp, vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }

@Composable
fun ItemRow(it: Item, onClick: (() -> Unit)?) {
    val (icon, bg, fg) = when (it.status) {
        "done" -> Triple("✓", ACBG, AC); "skipped" -> Triple("–", Color(0xFF222934), MUT); "failed" -> Triple("!", Color(0xFF2E1A1A), RED)
        "dup" -> Triple("!", WARNBG, WARN); else -> Triple("·", Color(0xFF222934), MUT) }
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = 20.dp).heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (it.status == "queued" || it.status == "running") Thumb(Uri.parse(it.uri), Modifier.size(44.dp, 34.dp))
        else Box(Modifier.size(30.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) { Txt(icon, 14, fg, FontWeight.Bold) }
        Column(Modifier.weight(1f)) {
            Txt(it.name, 14, maxLines = 1)
            Txt(when (it.status) {
                "done" -> "${mb(it.size)} → ${mb(it.outSize)} · ${it.outCodec}" + (if (it.vmaf > 0) " · VMAF %.1f".format(it.vmaf) else "") + (if (it.nightDone == 1 && it.mode == "small") t(" · รอบกลางคืนแล้ว", " · night pass done") else "")
                "queued" -> mb(it.size) + " · " + when (it.mode) { "fast" -> t("ด่วน", "Fast"); "small" -> t("เล็กสุด", "Smallest"); else -> t("อัตโนมัติ", "Auto") }
                "running" -> t("กำลังทำ", "Working")
                else -> it.reason.ifEmpty { it.status }
            }, 12, MUT, maxLines = 1)
        }
        if (it.status == "done") Txt("−${((1 - it.outSize.toDouble() / it.size.coerceAtLeast(1)) * 100).toInt()}%", 13, AC, FontWeight.SemiBold)
        else if (it.status == "skipped") Txt(t("ข้าม", "Skip"), 13, MUT)
    }
}
