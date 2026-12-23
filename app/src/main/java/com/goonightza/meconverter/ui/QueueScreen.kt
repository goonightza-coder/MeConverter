package com.goonightza.meconverter.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import com.goonightza.meconverter.core.launchSafe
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
    var doneAll by remember { mutableIntStateOf(0) }
    var saved by remember { mutableLongStateOf(0L) }
    var work by remember { mutableStateOf<List<com.goonightza.meconverter.core.Job>>(emptyList()) }
    // made, but their quality is still to be measured: they go to History when that is done (3.22)
    var qa by remember { mutableStateOf<List<Item>>(emptyList()) }
    var askClear by remember { mutableStateOf(false) }
    // long-press selection: waiting files (taken out of the queue) and recent entries (taken out of the list)
    var sel by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var askCancel by remember { mutableStateOf<Pair<Long, String>?>(null) }
    LaunchedEffect(tick, Jobs.running, Jobs.paused) { val q = withContext(Dispatchers.IO) { listOf(Db.queued(), Db.count("done"), Db.savedBytes(), Db.jobs(), Db.qaItems()) }
        @Suppress("UNCHECKED_CAST") run { queued = q[0] as List<Item>; doneAll = q[1] as Int; saved = q[2] as Long; work = q[3] as List<com.goonightza.meconverter.core.Job>; qa = q[4] as List<Item> } }
    // unfinished work while nothing runs (paused, stopped, or closed by the phone): one tap carries on
    val old = if (!Jobs.running || Jobs.paused) work else emptyList()
    val stale = old.any { System.currentTimeMillis() - it.ts > 7 * 86_400_000L }
    val names = queued.associate { it.id to it.name }
    val left = queued.filter { it.status == "queued" }
    val total = Jobs.doneThisRun + queued.size
    val etaMs = (left.sumOf { it.durMs } * Library.speed()).toLong()
    // entries still at work (quality being measured, original waiting to be trashed or replaced) stay until that is done
    fun busy(i: Item) = i.vmaf == -1.0 || i.origTrashed == 2 || i.origTrashed == 3

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        if (sel.isNotEmpty()) item {
            Header(t("เลือกแล้ว ${sel.size} รายการ", "${sel.size} selected")) {
                Ghost(t("ยกเลิก", "Cancel")) { sel = emptySet() }
                Primary(t("ลบ", "Remove"), Ic.trash, modifier = Modifier.width(104.dp)) {
                    val ids = sel; val q = left.filter { it.id in ids }
                    sel = emptySet()
                    com.goonightza.meconverter.core.appScope.launchSafe("queue.remove") { q.forEach { Work.drop(ctx, it.id); Db.delete(it.id) }; Jobs.tick++ }
                }
            }
        } else item {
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
                if (Jobs.waiting == "charge") Chip(t("รอเสียบชาร์จ", "Waiting for the charger"), WARNBG, WARNINK, Color(0xFF4A3820))
                if (Jobs.waiting == "cool") Chip(t("เครื่องอุ่น · พักให้เย็นสักครู่ (ไม่เกิน 1 นาที)", "Phone is warm · cooling down (up to a minute)"), WARNBG, WARNINK, Color(0xFF4A3820))
                if (Jobs.waiting == "hot") Chip(t("เครื่องร้อน · พักรอ", "Phone is hot · resting"), WARNBG, WARNINK, Color(0xFF4A3820))
                if (Jobs.waiting == "space") Chip(t("พื้นที่ใกล้เต็ม · พักรอ", "Storage almost full · waiting"), WARNBG, WARNINK, Color(0xFF4A3820))
                if (Jobs.waiting == "battery") Chip(t("แบตต่ำกว่า ${Prefs.batLow}% · พักรอ", "Battery under ${Prefs.batLow}% · waiting"), WARNBG, WARNINK, Color(0xFF4A3820))
            }
        }
        // waiting for the charger or a fuller battery: the user can say "go now"
        if (Jobs.waiting == "charge" || Jobs.waiting == "battery" || Jobs.waiting == "cool") item {
            Box(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 14.dp)) { Primary(t("บีบเลยตอนนี้", "Convert now"), Ic.bolt) { ConvertService.start(ctx, "now") } }
        }
        if (old.isNotEmpty()) item {
            Card(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 14.dp), bg = WARNBG, line = Color(0xFF4A3820)) {
                val first = old.first()
                Txt(t("งานค้าง: ${names[first.itemId] ?: ""} ทำไปแล้ว ${(first.pct * 100).toInt()}%", "Unfinished: ${names[first.itemId] ?: ""} ${(first.pct * 100).toInt()}% done") +
                    (if (old.size > 1) t(" และอีก ${old.size - 1} ไฟล์", " and ${old.size - 1} more") else ""), 14, WARNINK)
                Txt(t("ช่วงที่เสร็จแล้วเก็บไว้ครบ (${mb(old.sumOf { Work.size(java.io.File(it.dir)) })})", "Finished parts are kept (${mb(old.sumOf { Work.size(java.io.File(it.dir)) })})") +
                    (if (stale) t(" · บางงานพักไว้เกิน 7 วัน", " · some paused over 7 days") else ""), 12, WARNINK)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Primary(t("ทำต่อ", "Resume"), Ic.play, modifier = Modifier.weight(1f)) { act.startQueue() }
                    Ghost(t("ลบงานค้าง", "Delete it"), Ic.trash, WARNINK, Modifier.weight(1f)) { old.forEach { j -> Work.drop(ctx, j.itemId); Db.delete(j.itemId) }; Jobs.tick++ }
                }
            }
        }
        if ((Jobs.running || Jobs.paused) && (Jobs.stage != null || Jobs.paused)) item {
            Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val active = Jobs.slots.filter { it.stage != null }
                if (active.isEmpty()) {
                    val pausedJob = work.firstOrNull()
                    SlotCard(true, pausedJob?.let { names[it.itemId] } ?: "", t("กดทำต่อแล้วไปต่อจากช่วงที่เสร็จแล้ว", "Resume carries on from the finished parts"), pausedJob?.pct ?: 0f, null)
                } else active.forEach { sl ->
                    SlotCard(Jobs.paused, sl.name, if (Jobs.paused) t("กดทำต่อแล้วไปต่อจากช่วงที่เสร็จแล้ว", "Resume carries on from the finished parts") else sl.detail.ifEmpty { " " }, sl.pct, sl.stage,
                        onCancel = if (sl.itemId > 0) ({ askCancel = sl.itemId to sl.name }) else null)
                }
                if (active.size == 2) Txt(t("บีบ 2 ไฟล์พร้อมกัน (เครื่องนี้ทำแบบนี้ได้เร็วกว่า)", "2 files at once (faster on this phone)"), 12, MUT)
            }
        }
        if (qa.isNotEmpty()) {
            item { Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp)) {
                Txt(t("ตรวจคุณภาพ ${qa.size}", "Quality check ${qa.size}"), 14, w = FontWeight.SemiBold)
                Txt(t("ไฟล์ใหม่ดูได้แล้ว · ต้นฉบับยังอยู่จนกว่าจะตรวจเสร็จ · ปิดแอปได้ จะตรวจต่อเอง", "The new files are ready to watch · originals stay until this is done · you can close the app, it carries on by itself"), 12, MUT) } }
            items(qa, key = { "m${it.id}" }) { i ->
                val on = Jobs.qaId == i.id
                Card(Modifier.padding(horizontal = 20.dp, vertical = 5.dp).clickable { act.go(Scr.Compare(i.id)) }, pad = 14.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Txt(i.name, 14, w = FontWeight.Medium, maxLines = 1)
                            Txt("${mb(i.size)} → ${mb(i.outSize)} · " + when {
                                on && Jobs.qaWait == "cool" -> t("รอเครื่องเย็น", "waiting for the phone to cool")
                                on && Jobs.qaWait == "busy" -> t("รอไฟล์ที่กำลังบีบเสร็จก่อน", "after the file being finished")
                                on -> t("กำลังตรวจ", "checking")
                                Jobs.running -> t("รอตรวจ", "waiting its turn")
                                else -> t("จะตรวจต่อเอง", "carries on by itself") }, 12, if (on && Jobs.qaWait == "cool") WARNINK else MUT, maxLines = 2)
                        }
                        if (on && Jobs.qaWait.isEmpty()) Txt("${(Jobs.qaPct * 100).toInt()}%", 16, AC, FontWeight.Bold)
                    }
                    if (on && Jobs.qaWait.isEmpty()) Bar(Jobs.qaPct, 6.dp)
                }
            }
        }
        if (!Jobs.running && left.isEmpty() && qa.isEmpty() && Jobs.doneThisRun == 0) item { Txt(t("คิวว่าง · กลับไปหน้าหลักเพื่อเริ่มบีบ", "Queue is empty · start from Home"), 14, MUT, modifier = Modifier.padding(20.dp)) }
        if (left.isNotEmpty()) item {
            Row(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Txt(t("รอคิว ${left.size}", "Waiting ${left.size}"), 14, w = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                // the file being converted now is not affected (it has its own cancel button)
                Txt(t("ล้างคิว", "Clear"), 13, MUT, modifier = Modifier.clickable { if (work.none { w -> left.any { it.id == w.itemId } }) { Db.clearQueue(true); Jobs.tick++ } else askClear = true }.padding(8.dp))
            }
        }
        items(left, key = { "q${it.id}" }) { item -> Selectable(item.id in sel, { sel = if (item.id in sel) sel - item.id else sel + item.id }, { sel = sel + item.id }, sel.isNotEmpty(), null) { ItemRow(item, null) } }
        // 3.14: finished, skipped and failed files are in History only
        if (Jobs.doneThisRun > 0 && left.isEmpty() && qa.isEmpty() && !Jobs.running) item {
            Txt(t("เสร็จแล้ว ${Jobs.doneThisRun} ไฟล์ · ดูในหน้าประวัติ", "${Jobs.doneThisRun} done · see History"), 13, AC,
                modifier = Modifier.clickable { act.go(Scr.History) }.padding(20.dp))
        }
    }

    // clearing the queue: unfinished work is only deleted when the user says so
    if (askClear) androidx.compose.material3.AlertDialog(onDismissRequest = { askClear = false }, containerColor = CARD,
        title = { Txt(t("ล้างคิว", "Clear the queue"), 18, w = FontWeight.Bold) },
        text = { Txt(t("มีงานที่ทำค้างไว้ ${work.size} รายการ (${mb(work.sumOf { Work.size(java.io.File(it.dir)) })}) จะเก็บไว้ทำต่อ หรือลบทิ้งด้วย",
            "${work.size} videos are partly done (${mb(work.sumOf { Work.size(java.io.File(it.dir)) })}). Keep them to resume later, or delete them too?"), 14, SUB) },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { Db.clearQueue(false); askClear = false; Jobs.tick++ }) { Txt(t("เก็บงานค้างไว้", "Keep unfinished"), 14, AC) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = { work.filter { w -> left.any { it.id == w.itemId } }.forEach { Work.drop(ctx, it.itemId) }; Db.clearQueue(true); askClear = false; Jobs.tick++ }) { Txt(t("ลบทั้งหมด", "Delete all"), 14, WARNINK) } })
    askCancel?.let { (id, name) -> androidx.compose.material3.AlertDialog(onDismissRequest = { askCancel = null }, containerColor = CARD,
        title = { Txt(t("ยกเลิกไฟล์นี้", "Cancel this file"), 18, w = FontWeight.Bold) },
        text = { Txt(t("$name จะออกจากคิว และงานที่บีบไปแล้วของไฟล์นี้จะถูกลบ วิดีโอต้นฉบับไม่ถูกแตะ แอปจะไปทำไฟล์ถัดไป",
            "$name leaves the queue and its work so far is deleted. The original video is not touched; the next file starts."), 14, SUB) },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { ConvertService.cancelFile(ctx, id); askCancel = null }) { Txt(t("ยกเลิกไฟล์นี้", "Cancel it"), 14, WARNINK) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = { askCancel = null }) { Txt(t("ทำต่อ", "Keep going"), 14, SUB) } }) }
}

/** A row that can be selected by a long press (then by a tap), or opened by a tap when nothing is selected. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun Selectable(on: Boolean, toggle: () -> Unit, start: () -> Unit, selecting: Boolean, open: (() -> Unit)?, enabled: Boolean = true, content: @Composable () -> Unit) =
    Box(Modifier.fillMaxWidth().background(if (on) ACBG else Color.Transparent).combinedClickable(
        onClick = { if (selecting) { if (enabled) toggle() } else open?.invoke() }, onLongClick = { if (enabled) start() })) { content() }

@Composable private fun SlotCard(paused: Boolean, name: String, detail: String, pct: Float, st: Stage?, onCancel: (() -> Unit)? = null) {
    Card(bg = if (paused) Color(0xFF1B1F27) else CARD) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Txt((if (paused) t("พักไว้ · ", "Paused · ") else "") + name, 14, w = FontWeight.Medium, maxLines = 1)
                Txt(detail, 12, MUT, maxLines = 2)
            }
            Txt("${(pct * 100).toInt()}%", 20, if (paused) MUT else AC, FontWeight.Bold)
        }
        Bar(pct, 6.dp, if (paused) MUT else AC)
        st?.let { cur -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(Stage.ANALYZE to t("วิเคราะห์", "Analyse"), Stage.ENCODE to t("กำลังบีบ", "Convert"), Stage.VERIFY to t("ตรวจไฟล์", "Check")).forEach { (s, label) ->
                val done = s.ordinal < cur.ordinal; val now = s == cur || (s == Stage.VERIFY && cur == Stage.SAVE)
                Box(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(if (now) AC else if (done) ACBG else Color(0xFF222934)).padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
                    Txt((if (done) "✓ " else "") + label, 11, if (now) BG else if (done) ACINK else MUT, if (now) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1) }
            }
        } }
        onCancel?.let { c -> Txt(t("ยกเลิกไฟล์นี้", "Cancel this file"), 13, WARNINK, modifier = Modifier.clickable(onClick = c).padding(vertical = 6.dp)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun FlowChips(content: @Composable () -> Unit) =
    FlowRow(Modifier.padding(horizontal = 20.dp, vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }

@Composable
fun ItemRow(it: Item, onClick: (() -> Unit)?, onAgain: (() -> Unit)? = null, againText: String = t("บีบอีกครั้ง", "Convert again"), note: String = "") {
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
                "done" -> "${mb(it.size)} → ${mb(it.outSize)} · ${it.outCodec}" + (if (it.reason.isNotEmpty()) " · ${it.reason}" else "") + (if (it.origTrashed == 4) t(" · แทนที่ไฟล์เดิมแล้ว", " · replaced the original") else "") + when { it.vmaf > 0 -> " · VMAF %.1f".format(java.util.Locale.US, it.vmaf); it.vmaf == -1.0 -> t(" · กำลังวัดคุณภาพ", " · measuring quality"); else -> "" }
                "queued" -> mb(it.size) + (if (com.goonightza.meconverter.engine.Over.dec(it.over).share) t(" · บีบแล้วส่งต่อ", " · convert and share") else "")
                "running" -> t("กำลังทำ", "Working")
                else -> it.reason.ifEmpty { it.status }
            }, 12, MUT, maxLines = 1)
            // what the app's AI did for this file (3.19)
            if (note.isNotEmpty()) Txt("AI · $note", 11, ACINK, maxLines = 2)
        }
        if (it.status == "done") Txt("−${((1 - it.outSize.toDouble() / it.size.coerceAtLeast(1)) * 100).toInt()}%", 13, AC, FontWeight.SemiBold)
        else if (onAgain != null) Txt(againText, 13, AC, FontWeight.SemiBold, modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onAgain).padding(8.dp))
        else if (it.status == "skipped") Txt(t("ข้าม", "Skip"), 13, MUT)
    }
}
