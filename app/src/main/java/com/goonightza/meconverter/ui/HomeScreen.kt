package com.goonightza.meconverter.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import com.goonightza.meconverter.core.dur
import com.goonightza.meconverter.core.launchSafe
import com.goonightza.meconverter.core.mb
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.engine.Jobs
import com.goonightza.meconverter.engine.Library
import com.goonightza.meconverter.engine.Vid
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun hours(ms: Long): String { val m = ms / 60000; return if (m >= 60) t("~${m / 60} ชม. ${m % 60} นาที", "~${m / 60} h ${m % 60} min") else t("~${m.coerceAtLeast(1)} นาที", "~${m.coerceAtLeast(1)} min") }

/** Home (3.23): one line of numbers, what is running, the space that can be had back, and the videos. The button that
 *  converts stays at the bottom: everything (asked once more first) or only the ticked ones. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(act: Act) {
    val ctx = LocalContext.current
    val cand = Library.cand
    val tick = Jobs.tick
    var tab by remember { mutableStateOf(0) }; var more by remember { mutableStateOf(false) }; var sortOpen by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf(Prefs.string("homeSort", "save")) }
    var picking by remember { mutableStateOf(false) }; var picked by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var askAll by remember { mutableStateOf(false) }
    var doneRows by remember { mutableStateOf<Map<Long, Item>>(emptyMap()) }
    var waiting by remember { mutableIntStateOf(0) }
    var space by remember { mutableStateOf(Space()) }
    LaunchedEffect(tick, Library.scannedAt) { doneRows = withContext(Dispatchers.IO) {
        Db.done().filter { it.mediaId > 0 && !it.fp.startsWith("old:") }.groupBy { it.mediaId }.mapValues { it.value.first() } } }
    LaunchedEffect(tick, Jobs.running) { waiting = withContext(Dispatchers.IO) { Db.count("queued") } }
    LaunchedEffect(tick, Library.scannedAt) { space = withContext(Dispatchers.IO) { Space.read(ctx) } }
    val candIds = cand.map { it.id }.toSet()
    val all = (cand + Library.done + Library.skipped + Library.dups.flatMap { it.drop(1) }).distinctBy { it.id }
    val base = when (tab) { 1 -> Library.done; 2 -> all; else -> cand }.filter { it.id !in Library.redo }
    fun saveOf(v: Vid) = doneRows[v.id]?.let { it.size - it.outSize } ?: if (v.id in candIds) v.estSave() else 0L
    val shown = when (sort) { "size" -> base.sortedByDescending { it.size }; "new" -> base.sortedByDescending { if (it.added > 0) it.added else it.taken / 1000 }
        "old" -> base.sortedBy { if (it.added > 0) it.added else it.taken / 1000 }; "long" -> base.sortedByDescending { it.durMs }; else -> base.sortedByDescending { saveOf(it) } }
    // a video converted already is made again from its own row, not ticked
    fun canPick(v: Vid) = doneRows[v.id] == null
    fun endPick() { picking = false; picked = emptySet() }
    fun startPick(id: Long? = null) { picking = true; askAll = false; if (tab == 1) tab = 0; picked = setOfNotNull(id) }
    androidx.activity.compose.BackHandler(picking || askAll) { endPick(); askAll = false }
    fun convert(l: List<Vid>) {
        appScope.launchSafe("enqueue") {
            val (good, rest) = l.partition { it.id in candIds }
            Library.enqueue(good)
            // ticked although the app would skip it: tried because the user asked
            if (rest.isNotEmpty()) Library.enqueue(rest, com.goonightza.meconverter.engine.Over().enc())
            Library.seenNew(); Jobs.tick++
            withContext(Dispatchers.Main) { act.startQueue() } }
        endPick(); askAll = false; act.go(Scr.Queue)
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(AC), contentAlignment = Alignment.Center) { Ico(Ic.logo, 20.dp, BG) }
                    Spacer(Modifier.width(10.dp)); Txt("MeConverter", 22, w = FontWeight.Bold, modifier = Modifier.weight(1f))
                    IconBtn(Ic.refresh, t("สแกนใหม่", "Scan again")) { appScope.launchSafe("scan") { Library.scan(ctx) } }
                }
                Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Txt(mb(cand.sumOf { it.estSave() }), 34, AC, FontWeight.Bold)
                        Txt(t("ลดได้ประมาณ · ${cand.size} วิดีโอ", "can be saved · ${cand.size} videos"), 13, MUT, modifier = Modifier.padding(bottom = 7.dp))
                    }
                    if (Library.scanning) { Txt(t("กำลังสแกนวิดีโอ…", "Scanning videos…"), 13, SUB); Bar(Library.progress, 6.dp) }
                    if ((Jobs.running || Jobs.paused) && Jobs.stage != null) Boxed { GoRow(
                        (if (Jobs.paused) t("พักไว้ ", "Paused ") else t("กำลังบีบ ", "Converting ")) + "${(Jobs.stagePct * 100).toInt()}%",
                        Jobs.name + (if (waiting > 0) t(" · อีก $waiting ไฟล์ในคิว", " · $waiting more waiting") else ""), Ic.bolt) { act.go(Scr.Queue) } }
                    else if (waiting > 0 && !Jobs.running) Boxed { GoRow(t("คิวหยุดอยู่", "Queue stopped"), t("$waiting ไฟล์รอบีบ", "$waiting files waiting"), Ic.bolt) { act.go(Scr.Queue) } }
                    val back = space.total + Library.dups.sumOf { g -> g.drop(1).sumOf { it.size } }
                    if (back > 0) Boxed { GoRow(t("จัดการพื้นที่", "Manage space"), t("คืนได้อีก ${mb(back)}", "${mb(back)} more can be freed"), Ic.trash) { act.go(Scr.SpaceS) } }
                }
            }
            // the phone's videos (3.9): never converted / converted before / all, sorted as the user last chose
            item {
                Row(Modifier.padding(start = 20.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Txt(t("วิดีโอในเครื่อง", "Videos on this phone"), 14, w = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    if (cand.isNotEmpty() || picking) Txt(if (picking) t("ยกเลิก", "Cancel") else t("เลือก", "Select"), 14, AC,
                        modifier = Modifier.clickable(role = Role.Button) { if (picking) endPick() else startPick() }.padding(horizontal = 8.dp, vertical = 11.dp))
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    MiniChip(t("ไม่เคยบีบ ${cand.size}", "New ${cand.size}"), tab == 0) { tab = 0; more = false }
                    MiniChip(t("เคยบีบ ${Library.done.size}", "Done ${Library.done.size}"), tab == 1) { tab = 1; more = false; endPick() }
                    MiniChip(t("ทั้งหมด ${all.size}", "All ${all.size}"), tab == 2) { tab = 2; more = false }
                    Spacer(Modifier.weight(1f))
                    // the menu lies over the list (3.24; it was part of the list and pushed every video down)
                    Box {
                        Box(Modifier.size(40.dp, 34.dp).clip(RoundedCornerShape(8.dp)).border(1.dp, if (sortOpen) AC else LINE, RoundedCornerShape(8.dp)).clickable(role = Role.Button) { sortOpen = !sortOpen }
                            .semantics { contentDescription = t("เรียงลำดับ", "Sort") }, contentAlignment = Alignment.Center) { Ico(Ic.sort, 18.dp, if (sortOpen) AC else INK) }
                        if (sortOpen) androidx.compose.ui.window.Popup(alignment = Alignment.TopEnd, offset = androidx.compose.ui.unit.IntOffset(0, with(androidx.compose.ui.platform.LocalDensity.current) { 40.dp.roundToPx() }),
                            onDismissRequest = { sortOpen = false }, properties = androidx.compose.ui.window.PopupProperties(focusable = true)) {
                            Column(Modifier.width(250.dp).clip(RoundedCornerShape(12.dp)).background(CARD).border(1.dp, LINE, RoundedCornerShape(12.dp)).padding(vertical = 4.dp)) {
                                listOf("save", "size", "new", "old", "long").forEach { k ->
                                    Txt((if (k == sort) "✓ " else "    ") + sortName(k), 14, if (k == sort) AC else SUB,
                                        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) { sort = k; Prefs.putString("homeSort", k); sortOpen = false }.padding(horizontal = 14.dp, vertical = 11.dp)) }
                                Divider1()
                                Txt("    " + t("เลือกวิดีโอเองจากแกลเลอรี…", "Pick a video from the gallery…"), 14, AC, modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) { sortOpen = false; act.pickVideo() }.padding(horizontal = 14.dp, vertical = 11.dp))
                            }
                        }
                    }
                }
            }
            if (shown.isEmpty() && !Library.scanning) item {
                Txt(when { Library.all.isEmpty() -> t("ไม่พบวิดีโอในเครื่อง", "No videos found"); tab == 1 -> t("ยังไม่มีวิดีโอที่บีบแล้ว", "Nothing converted yet")
                    else -> t("ไม่มีวิดีโอที่บีบแล้วคุ้ม", "Nothing worth shrinking right now") }, 14, MUT, modifier = Modifier.padding(20.dp))
            }
            items(if (more || picking) shown else shown.take(12), key = { "v${it.id}" }) { v ->
                val row = doneRows[v.id]; val isCand = v.id in candIds; val on = v.id in picked
                fun flip() { if (canPick(v)) picked = if (on) picked - v.id else picked + v.id }
                Row(Modifier.fillMaxWidth().background(if (on) ACBG else Color.Transparent)
                    .combinedClickable(onClick = { if (picking) flip() else if (row != null) act.go(Scr.Compare(row.id)) else act.go(Scr.Analysis(v.uri)) },
                        onLongClick = { if (!picking && canPick(v)) startPick(v.id) }).padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (picking) { if (canPick(v)) Tick(on) else Spacer(Modifier.width(22.dp)) }
                    // the picture plays the video; the rest of the row opens it. While ticking, the picture ticks too
                    PlayThumb(v.uri, Modifier.size(64.dp, 48.dp), mark = !picking) { if (picking) flip() else act.play(if (row != null && row.origTrashed != 0 && row.outUri.isNotEmpty()) android.net.Uri.parse(row.outUri) else v.uri) }
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Txt(v.name, 14, w = FontWeight.Medium, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                            if (row == null && isCand && v.isNew) MiniTag(t("ใหม่", "New"), ACBG, AC) }
                        Txt(if (row != null) "${mb(row.size)} → ${mb(row.outSize)}" else listOfNotNull(res(v.w, v.h), dur(v.durMs), if (isCand) "${mb(v.size)} → ~${mb(v.estNew())}" else mb(v.size)).joinToString(" · "), 12, MUT, maxLines = 1)
                    }
                    when {
                        row != null && !picking -> Txt(t("บีบอีกครั้ง", "Convert again"), 12, AC, modifier = Modifier.clip(RoundedCornerShape(8.dp)).border(1.dp, ACLINE, RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button) { appScope.launchSafe("home.again") { Db.forget(row.fp); Library.enqueue(listOf(v), prio = Long.MAX_VALUE / 4); Library.markRedo(v.id)
                                com.goonightza.meconverter.core.Diag.count("again"); Jobs.tick++; withContext(Dispatchers.Main) { act.startQueue() } }; act.go(Scr.Queue) }
                            .padding(horizontal = 8.dp, vertical = 5.dp))
                        row != null -> Txt(t("บีบแล้ว", "Done"), 12, MUT)
                        // the sizes stand under the name (3.23): on the right they left no room for it
                        isCand -> Txt("−${(v.estSave() * 100 / v.size.coerceAtLeast(1))}%", 14, AC, FontWeight.SemiBold)
                        else -> Txt(t("ไม่คุ้มบีบ", "Not worth it"), 12, MUT)
                    }
                }
            }
            if (!more && !picking && shown.size > 12) item {
                Txt(t("ดูทั้งหมด ${shown.size} ไฟล์", "Show all ${shown.size}"), 13, AC, modifier = Modifier.fillMaxWidth().clickable { more = true }.padding(horizontal = 20.dp, vertical = 14.dp))
            }
        }
        if (cand.isNotEmpty() || picking) BottomBar {
            val sel = all.filter { it.id in picked }
            // 3.24: said before anything starts, not when the storage is full half-way
            if (askAll || sel.isNotEmpty()) SpaceWarning((if (askAll) cand else sel).let { l -> val most = l.maxOfOrNull { it.estNew() } ?: 0L
                // originals deleted for good make room as the queue goes on: only the work on the largest one has to fit
                if (com.goonightza.meconverter.engine.Dest.fromPrefs() == com.goonightza.meconverter.engine.Dest.REPLACE_DELETE && !(Prefs.muteAll && !Prefs.muteGone)) most * 3 + 200_000_000L else l.sumOf { it.estNew() } + most * 2 })
            when {
                picking && sel.isEmpty() -> { Txt(t("ติ๊กวิดีโอที่ต้องการ", "Tick the videos you want"), 13, MUT)
                    Ghost(t("เลือกทั้งหมด", "Select all"), modifier = Modifier.fillMaxWidth()) { picked = shown.filter { canPick(it) }.map { it.id }.toSet() } }
                picking -> { Txt(t("เลือก ${sel.size} ไฟล์ · ", "${sel.size} selected · ") + "${mb(sel.sumOf { it.size })} → ~${mb(sel.sumOf { it.estNew() })} · ${hours(Library.estMs(sel))}", 13, SUB)
                    Primary(t("บีบ ${sel.size} ไฟล์", "Convert ${sel.size}"), Ic.bolt) { convert(sel) } }
                askAll -> { Txt(t("จะบีบ ${cand.size} ไฟล์ ใช้เวลา ${hours(Library.estMs(cand))} เริ่มเลยไหม", "Convert ${cand.size} videos, ${hours(Library.estMs(cand))}. Start now?"), 13, SUB)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Ghost(t("ยกเลิก", "Cancel"), modifier = Modifier.weight(1f)) { askAll = false }
                        Primary(t("เริ่มบีบ", "Start"), Ic.bolt, modifier = Modifier.weight(1f)) { convert(cand) } } }
                else -> { Txt(t("${cand.size} ไฟล์ · ใช้เวลา ${hours(Library.estMs(cand))}", "${cand.size} videos · ${hours(Library.estMs(cand))}"), 13, SUB)
                    Primary(t("บีบทั้งหมด ${cand.size} ไฟล์", "Convert all ${cand.size}"), Ic.bolt, enabled = !Library.scanning) { askAll = true } }
            }
        }
    }
}

private fun sortName(k: String) = when (k) {
    "size" -> t("ใหญ่สุด", "Largest"); "new" -> t("ใหม่สุด", "Newest"); "old" -> t("เก่าสุด", "Oldest"); "long" -> t("ยาวสุด", "Longest")
    else -> t("คุ้มที่สุด (ลดได้มากสุด)", "Biggest saving")
}

@Composable fun MiniChip(text: String, on: Boolean, onClick: () -> Unit) =
    Txt(text, 12, if (on) AC else SUB, if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(if (on) ACBG else Color.Transparent)
        .border(1.dp, if (on) AC else LINE, RoundedCornerShape(16.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp, vertical = 5.dp))

@Composable fun MiniTag(text: String, bg: Color, fg: Color) = Txt(text, 11, fg, maxLines = 1, modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(bg).padding(horizontal = 6.dp, vertical = 1.dp))

fun res(w: Int, h: Int): String? { val s = minOf(w, h); return when { s <= 0 -> null; s >= 2000 -> "4K"; s >= 1400 -> "1440p"; s >= 1000 -> "1080p"; s >= 700 -> "720p"; else -> "${s}p" } }

/** Shown when the new files (and the work on the largest one) may not fit on the phone. */
@Composable fun SpaceWarning(need: Long) {
    val trash = com.goonightza.meconverter.engine.Dest.fromPrefs() == com.goonightza.meconverter.engine.Dest.REPLACE_TRASH
    val free = androidx.compose.runtime.remember(need) { com.goonightza.meconverter.engine.Convert.freeBytes(android.os.Environment.getExternalStorageDirectory()) }
    if (need + 500_000_000L > free) Txt(t("⚠ พื้นที่อาจไม่พอ: ต้องใช้ราว ${mb(need)} ว่าง ${mb(free)}", "⚠ Storage may run out: about ${mb(need)} needed, ${mb(free)} free") +
        (if (trash) t(" · ต้นฉบับในถังขยะยังกินพื้นที่จนกว่าจะล้าง", " · originals in the trash take space until it is emptied") else ""), 13, WARNINK)
}
