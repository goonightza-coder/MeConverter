package com.goonightza.meconverter.ui

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appScope
import com.goonightza.meconverter.core.launchSafe
import com.goonightza.meconverter.core.mb
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.engine.ConvertService
import com.goonightza.meconverter.engine.Jobs
import com.goonightza.meconverter.engine.Library
import com.goonightza.meconverter.engine.Over
import com.goonightza.meconverter.engine.Planner
import com.goonightza.meconverter.engine.Quality
import com.goonightza.meconverter.engine.Stage
import com.goonightza.meconverter.engine.Work
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/** The queue (3.23): one card for the file being made (or left half-way), the files waiting, and those being checked. */
@Composable
fun QueueScreen(act: Act) {
    val ctx = LocalContext.current
    val tick = Jobs.tick
    var queued by remember { mutableStateOf<List<Item>>(emptyList()) }
    var work by remember { mutableStateOf<List<com.goonightza.meconverter.core.Job>>(emptyList()) }
    // made, but still being checked: they go to History when that is done (3.22). Second: how far ("38/70")
    var qa by remember { mutableStateOf<List<Pair<Item, String>>>(emptyList()) }
    var askClear by remember { mutableStateOf(false) }
    var askCancel by remember { mutableStateOf<Pair<Long, String>?>(null) }
    LaunchedEffect(tick, Jobs.running, Jobs.paused, Jobs.stage, Jobs.qaId) {
        val r = withContext(Dispatchers.IO) { val rows = Db.qaRows().associate { it.itemId to Quality.QaState.dec(it.plan) }
            Triple(Db.queued(), Db.jobs(), Db.qaItems().map { it to (rows[it.id]?.takeIf { s -> s.vm.isNotEmpty() }?.let { s -> "${s.seen.size}/${s.starts.size}" } ?: "") }) }
        queued = r.first; work = r.second; qa = r.third }
    // the speed and time left move while a file is made
    var now by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Jobs.running) { while (Jobs.running) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(1000) } }
    @Suppress("UNUSED_EXPRESSION") now

    val slot = Jobs.slots.firstOrNull { it.stage != null }
    val waiting = queued.filter { it.status == "queued" }
    // nothing being made now (paused, stopped, or the app was closed): the file left half-way, else the first one waiting
    val head: Item? = if (slot != null) queued.firstOrNull { it.id == slot.itemId } else
        (work.firstNotNullOfOrNull { j -> queued.firstOrNull { it.id == j.itemId } } ?: waiting.firstOrNull())
    val rest = waiting.filter { it.id != head?.id }
    fun jobOf(i: Item) = work.firstOrNull { it.itemId == i.id }
    fun madeOf(i: Item): Long = jobOf(i)?.let { Planner.dec(it.plan.substringBefore('|'))?.estBytes } ?: if (i.estSave in 1 until i.size) i.size - i.estSave else 0L
    val pct = slot?.pct ?: head?.let { jobOf(it)?.pct } ?: 0f
    val speed = slot?.speed()
    val leftNow: Long = head?.let { i -> if (speed != null && speed > 0) (i.durMs * (1 - pct) / speed).toLong() else (i.durMs * (1 - pct) * Library.speed()).toLong() } ?: 0L
    val leftAll = leftNow + (rest.sumOf { it.durMs } * Library.speed()).toLong()
    fun remove(i: Item) { if (jobOf(i) != null) askCancel = i.id to i.name else appScope.launchSafe("queue.remove") { Db.delete(i.id); Jobs.tick++ } }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item { Header(t("คิวงาน", "Queue")) { if (head != null) Txt(t("เหลือทั้งหมด ", "Left in all ") + hours(leftAll), 12, MUT) } }
        if (head != null) item { Card(Modifier.padding(horizontal = 20.dp), pad = 14.dp) {
            val st = slot?.stage
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Thumb(Uri.parse(head.uri), Modifier.size(64.dp, 48.dp))
                Column(Modifier.weight(1f)) {
                    Txt(head.name, 14, w = FontWeight.Medium, maxLines = 1)
                    val warn = Jobs.running && Jobs.waiting.isNotEmpty() && !Jobs.paused
                    Txt(when {
                        Jobs.paused -> t("พักไว้ · ส่วนที่ทำแล้วเก็บไว้ครบ", "Paused · what is done is kept")
                        warn -> waitText()
                        slot == null && Jobs.running -> t("กำลังเริ่ม…", "Starting…")
                        slot == null -> if (pct > 0) t("ค้างอยู่ · ส่วนที่ทำแล้วเก็บไว้ครบ", "Unfinished · what is done is kept") else t("รอเริ่ม", "Not started")
                        st == Stage.ANALYZE -> t("กำลังวิเคราะห์", "Analysing")
                        st == Stage.ENCODE -> listOfNotNull(t("กำลังบีบ", "Converting"), speed?.let { String.format(Locale.US, "%.1fx", it) }, t("เหลือ ", "") + hours(leftNow) + t("", " left")).joinToString(" · ")
                        st == Stage.SAVE -> t("กำลังบันทึก", "Saving")
                        else -> slot.detail.ifEmpty { t("ตรวจไฟล์", "Checking the file") }
                    }, 12, if (warn) WARNINK else MUT, maxLines = 2)
                }
                Txt("${(pct * 100).toInt()}%", 22, if (slot == null || Jobs.paused) MUT else AC, FontWeight.Bold)
            }
            Bar(pct, 6.dp, if (slot == null || Jobs.paused) MUT else AC)
            Heat()
            val made = madeOf(head)
            Txt(mb(head.size) + (if (made > 0) t(" → คาดว่าเหลือ ", " → about ") + mb(made) else "") + (if (Over.dec(head.over).share) t(" · เสร็จแล้วเปิดหน้าส่งต่อ", " · opens the share sheet when done") else ""), 12, MUT)
            // waiting for the charger, a fuller battery or a cooler phone: the user can say "go now"
            if (Jobs.running && !Jobs.paused && (Jobs.waiting == "charge" || Jobs.waiting == "battery" || Jobs.waiting == "cool"))
                Primary(t("บีบเลยตอนนี้", "Convert now"), Ic.bolt) { ConvertService.start(ctx, "now") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (Jobs.paused || !Jobs.running) Primary(if (pct > 0) t("ทำต่อ", "Resume") else t("เริ่ม", "Start"), Ic.play, modifier = Modifier.weight(1f)) { act.startQueue() }
                else Ghost(t("พัก", "Pause"), Ic.pause, modifier = Modifier.weight(1f)) { ConvertService.start(ctx, "pause") }
                Ghost(t("ยกเลิกไฟล์นี้", "Cancel this file"), modifier = Modifier.weight(1f)) { if (slot != null || jobOf(head) != null) askCancel = head.id to head.name else remove(head) }
            }
        } }
        if (rest.isNotEmpty()) item {
            Row(Modifier.padding(start = 20.dp, end = 12.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Txt(t("รอคิว ${rest.size}", "Waiting ${rest.size}"), 14, w = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                // the file being converted now is not affected (it has its own cancel button)
                Txt(t("ล้างคิว", "Clear"), 13, MUT, modifier = Modifier.clickable(role = Role.Button) { askClear = true }.padding(horizontal = 8.dp, vertical = 11.dp))
            }
        }
        items(rest, key = { "q${it.id}" }) { i ->
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp).heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Thumb(Uri.parse(i.uri), Modifier.size(60.dp, 44.dp))
                Column(Modifier.weight(1f)) {
                    Txt(i.name, 14, maxLines = 1)
                    val j = jobOf(i); val made = madeOf(i)
                    Txt((if (j != null) t("ค้างที่ ${(j.pct * 100).toInt()}% · ", "At ${(j.pct * 100).toInt()}% · ") else "") + mb(i.size) + (if (made > 0) " → ~${mb(made)}" else "") + " · " + hours((i.durMs * Library.speed()).toLong()), 12, MUT, maxLines = 1)
                }
                if (i.id != rest.first().id) PlainIcon(Ic.toTop, t("ทำไฟล์นี้ก่อน", "Do this one next"), INK) { appScope.launchSafe("queue.first") { Db.first(i.id); Jobs.tick++ } }
                PlainIcon(Ic.close, t("เอาออกจากคิว", "Take out of the queue"), MUT) { remove(i) }
            }
        }
        if (qa.isNotEmpty()) {
            item { Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Txt(t("ตรวจคุณภาพ ${qa.size}", "Quality check ${qa.size}"), 14, w = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Txt(t("ยกเลิกทั้งหมด", "Cancel all"), 13, MUT, modifier = Modifier.clickable(role = Role.Button) { val ids = qa.map { it.first.id }; appScope.launchSafe("check.cancel") { Quality.cancel(ids) } }.padding(horizontal = 8.dp, vertical = 11.dp))
                }
                Txt(t("ไฟล์ใหม่ดูได้แล้ว · ปิดแอปได้ จะตรวจต่อเอง", "The new files are ready to watch · the app can be closed, it carries on by itself"), 12, MUT) } }
            items(qa, key = { "m${it.first.id}" }) { (i, part0) ->
                val on = Jobs.qaId == i.id; val part = if (on && Jobs.qaPart.isNotEmpty()) Jobs.qaPart else part0
                val pic = if (part.isEmpty()) "" else t("ตรวจภาพ $part ชิ้น", "pictures $part")
                Row(Modifier.fillMaxWidth().clickable { act.go(Scr.Compare(i.id)) }.padding(start = 20.dp, end = 12.dp).heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Thumb(if (i.outUri.isNotEmpty()) Uri.parse(i.outUri) else null, Modifier.size(60.dp, 44.dp))
                    Column(Modifier.weight(1f)) {
                        Txt(i.name, 14, maxLines = 1)
                        Txt(listOfNotNull("${mb(i.size)} → ${mb(i.outSize)}", pic.ifEmpty { null }, when {
                            on && Jobs.qaWait == "cool" -> t("รอเครื่องเย็น", "waiting for the phone to cool")
                            on && Jobs.qaWait == "busy" -> t("รอไฟล์ที่กำลังบีบเสร็จก่อน", "after the file being finished")
                            on -> if (pic.isEmpty()) t("กำลังวัดคุณภาพ", "measuring quality") else null
                            slot != null -> t("ตรวจต่อเมื่อคิวว่าง", "when the queue is done")
                            else -> t("จะตรวจต่อเอง", "carries on by itself") }).joinToString(" · "), 12, if (on && Jobs.qaWait == "cool") WARNINK else MUT, maxLines = 2)
                    }
                    if (on && Jobs.qaWait.isEmpty()) Txt("${(Jobs.qaPct * 100).toInt()}%", 14, AC, FontWeight.Bold)
                    // 3.27: only the check is given up; the new file and the original stay
                    PlainIcon(Ic.close, t("ยกเลิกการตรวจไฟล์นี้", "Cancel this check"), MUT) { appScope.launchSafe("check.cancel") { Quality.cancel(listOf(i.id)) }; act.toast(t("ยกเลิกการตรวจแล้ว · ไฟล์อยู่ครบ", "Check cancelled · the files stay")) }
                }
            }
        }
        if (head == null && qa.isEmpty()) item {
            if (Jobs.doneThisRun > 0) Txt(t("เสร็จแล้ว ${Jobs.doneThisRun} ไฟล์ · ดูในหน้าประวัติ", "${Jobs.doneThisRun} done · see History"), 13, AC, modifier = Modifier.clickable { act.go(Scr.History) }.padding(20.dp))
            else Txt(t("คิวว่าง · กลับไปหน้าหลักเพื่อเริ่มบีบ", "Queue is empty · start from Home"), 14, MUT, modifier = Modifier.padding(20.dp))
        }
    }

    // clearing the queue: unfinished work is only deleted when the user says so
    if (askClear) { val half = work.filter { w -> rest.any { it.id == w.itemId } }
        androidx.compose.material3.AlertDialog(onDismissRequest = { askClear = false }, containerColor = CARD,
        title = { Txt(t("ล้างคิว ${rest.size} ไฟล์?", "Clear ${rest.size} waiting files?"), 18, w = FontWeight.Bold) },
        text = { Txt(t("วิดีโอไม่ถูกลบ แค่เอาออกจากคิว", "No video is deleted, they only leave the queue") +
            (if (half.isNotEmpty()) t(" · มี ${half.size} ไฟล์ที่ทำค้างไว้ ส่วนที่ทำแล้วจะถูกทิ้ง", " · ${half.size} are partly done; that work is thrown away") else ""), 14, SUB) },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { askClear = false; val l = rest
            appScope.launchSafe("queue.clear") { l.forEach { Work.drop(ctx, it.id); Db.delete(it.id) }; Jobs.tick++ } }) { Txt(t("ล้างคิว", "Clear"), 14, WARNINK) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = { askClear = false }) { Txt(t("ไม่ล้าง", "Keep"), 14, SUB) } }) }
    askCancel?.let { (id, name) -> androidx.compose.material3.AlertDialog(onDismissRequest = { askCancel = null }, containerColor = CARD,
        title = { Txt(t("ยกเลิกไฟล์นี้?", "Cancel this file?"), 18, w = FontWeight.Bold) },
        text = { Txt(t("$name จะออกจากคิว และส่วนที่บีบไปแล้วของไฟล์นี้จะถูกลบ วิดีโอต้นฉบับไม่ถูกแตะ",
            "$name leaves the queue and its work so far is deleted. The original video is not touched."), 14, SUB) },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { askCancel = null
            if (Jobs.slots.any { it.itemId == id }) ConvertService.cancelFile(ctx, id)
            else appScope.launchSafe("queue.cancel") { Work.drop(ctx, id); Db.delete(id); Jobs.tick++ } }) { Txt(t("ยกเลิกไฟล์นี้", "Cancel it"), 14, WARNINK) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = { askCancel = null }) { Txt(t("ทำต่อ", "Keep going"), 14, SUB) } }) }
}

/**
 * How warm the phone is and what the app does about it (3.24). The word is Android's own thermal level, which the app goes
 * by; the number is the battery's temperature (Android does not tell apps the chip's).
 */
@Composable private fun Heat() {
    val ctx = LocalContext.current
    var level by remember { mutableIntStateOf(0) }; var deg by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) {
        level = try { (ctx.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager).currentThermalStatus } catch (_: Throwable) { 0 }
        deg = try { ctx.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0 } catch (_: Throwable) { 0 }
        kotlinx.coroutines.delay(4000) } }
    val (word, does, c) = when {
        level >= 3 -> Triple(t("ร้อนมาก", "Very hot"), t("หยุดพักรอให้เย็น", "resting until it cools"), RED)
        level == 2 -> Triple(t("ร้อน", "Hot"), t("บีบทีละชิ้น · งานตรวจรอ", "one part at a time · checks wait"), WARN)
        level == 1 -> Triple(t("อุ่น", "Warm"), t("ลดงานตรวจลง", "fewer checks"), androidx.compose.ui.graphics.Color(0xFFFFD166))
        else -> Triple(t("เครื่องปกติ", "Phone normal"), "", AC) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Ico(Ic.temp, 16.dp, c); Txt(word, 13, c, FontWeight.SemiBold)
        Txt(listOfNotNull(if (deg > 0) t("แบต ", "battery ") + String.format(Locale.US, "%.1f°C", deg / 10.0) else null, does.ifEmpty { null }).joinToString(" · ", prefix = "· "), 12, MUT, maxLines = 1) }
}

private fun waitText() = when (Jobs.waiting) {
    "charge" -> t("รอเสียบชาร์จ", "Waiting for the charger")
    "cool" -> t("เครื่องอุ่น · พักให้เย็นไม่เกิน 1 นาที", "Phone is warm · cooling for up to a minute")
    "hot" -> t("เครื่องร้อน · พักรอ", "Phone is hot · resting")
    "space" -> t("พื้นที่ใกล้เต็ม · พักรอ", "Storage almost full · waiting")
    else -> t("แบตต่ำกว่า ${Prefs.batLow}% · พักรอ", "Battery under ${Prefs.batLow}% · waiting") }

/** An icon without a frame, still 44 dp to tap. */
@Composable fun PlainIcon(d: String, label: String, tint: androidx.compose.ui.graphics.Color, onClick: () -> Unit) =
    Box(Modifier.size(44.dp).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label }, contentAlignment = Alignment.Center) { Ico(d, 20.dp, tint) }
