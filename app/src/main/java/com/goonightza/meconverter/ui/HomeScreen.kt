package com.goonightza.meconverter.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appScope
import com.goonightza.meconverter.core.dur
import com.goonightza.meconverter.core.launchSafe
import com.goonightza.meconverter.core.mb
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.engine.Jobs
import com.goonightza.meconverter.engine.Library
import java.util.Locale

fun hours(ms: Long): String { val m = ms / 60000; return if (m >= 60) t("~${m / 60} ชม. ${m % 60} นาที", "~${m / 60} h ${m % 60} min") else t("~${m.coerceAtLeast(1)} นาที", "~${m.coerceAtLeast(1)} min") }

@Composable
fun HomeScreen(act: Act) {
    val ctx = LocalContext.current
    val cand = Library.cand
    val save = cand.sumOf { it.estSave() }
    val fresh = Library.fresh
    val dupExtra = Library.dups.sumOf { it.size - 1 }
    @Suppress("UNUSED_VARIABLE") val tick = Jobs.tick
    // originals of finished files that may go: every check passed, quality measured and not low, sound kept in the new file
    var keepers by remember { mutableStateOf<List<com.goonightza.meconverter.core.Item>>(emptyList()) }
    // originals this app put in the trash: still taking space until Android empties the trash (30 days)
    var inTrash by remember { mutableStateOf<List<com.goonightza.meconverter.core.Item>>(emptyList()) }
    var tab by remember { mutableStateOf(0) }; var more by remember { mutableStateOf(false) }; var sortOpen by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf(Prefs.string("homeSort", "save")) }
    var doneRows by remember { mutableStateOf<Map<Long, com.goonightza.meconverter.core.Item>>(emptyMap()) }
    LaunchedEffect(tick, Library.scannedAt) { doneRows = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        Db.done().filter { it.mediaId > 0 && !it.fp.startsWith("old:") }.groupBy { it.mediaId }.mapValues { it.value.first() } } }
    val candIds = cand.map { it.id }.toSet()
    val all = (cand + Library.done + Library.skipped + Library.dups.flatMap { it.drop(1) }).distinctBy { it.id }
    val base = when (tab) { 1 -> Library.done; 2 -> all; else -> cand }.filter { it.id !in Library.redo }
    fun saveOf(v: com.goonightza.meconverter.engine.Vid) = doneRows[v.id]?.let { it.size - it.outSize } ?: if (v.id in candIds) v.estSave() else 0L
    val shown = when (sort) { "size" -> base.sortedByDescending { it.size }; "new" -> base.sortedByDescending { if (it.added > 0) it.added else it.taken / 1000 }
        "old" -> base.sortedBy { if (it.added > 0) it.added else it.taken / 1000 }; "long" -> base.sortedByDescending { it.durMs }; else -> base.sortedByDescending { saveOf(it) } }
    var older by remember { mutableStateOf<List<com.goonightza.meconverter.core.Item>>(emptyList()) }
    LaunchedEffect(tick) { older = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Db.superseded().filter { o ->
        try { ctx.contentResolver.openFileDescriptor(android.net.Uri.parse(o.outUri), "r")?.use { true } ?: false } catch (_: Throwable) { Db.save(o.copy(outUri = "")); false } } } }
    LaunchedEffect(tick) { inTrash = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Db.history().filter { it.origTrashed == 1 && it.mediaId > 0 } } }
    LaunchedEffect(tick) { keepers = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Db.history().filter { i ->
        i.mediaId > 0 && i.origTrashed == 0 && i.vmaf != -1.0 && !(i.vmaf > 0 && i.vmaf < com.goonightza.meconverter.engine.Over.dec(i.over).q() - 8) && !com.goonightza.meconverter.engine.Over.dec(i.over).o.mute } } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(AC), contentAlignment = Alignment.Center) { Ico(Ic.logo, 20.dp, BG) }
                Spacer(Modifier.width(10.dp)); Txt("MeConverter", 22, w = FontWeight.Bold, modifier = Modifier.weight(1f))
                IconBtn(Ic.refresh, t("สแกนใหม่", "Scan again")) { appScope.launchSafe("scan") { Library.scan(ctx) } }
            }
        }
        item {
            Card(Modifier.padding(horizontal = 20.dp)) {
                Txt(t("ได้พื้นที่คืนประมาณ", "Space you can get back"), 14, MUT)
                Row(verticalAlignment = Alignment.Bottom) {
                    val gb = save / 1e9
                    Txt(if (gb >= 10) "${gb.toInt()}" else String.format(Locale.US, "%.1f", gb), 52, AC, FontWeight.Bold)
                    Txt(" GB", 22, INK, FontWeight.SemiBold, Modifier.padding(bottom = 8.dp))
                    Spacer(Modifier.weight(1f))
                    if (cand.isNotEmpty()) Txt(t("ใช้เวลา ", "Takes ") + hours(Library.estMs(cand)), 13, MUT, modifier = Modifier.padding(bottom = 10.dp))
                }
                if (Library.scanning) { Txt(t("กำลังสแกนวิดีโอ…", "Scanning videos…"), 13, SUB); Bar(Library.progress, 6.dp) }
                val total = (cand.size + dupExtra + Library.skipped.size).coerceAtLeast(1)
                Row(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(6.dp)), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    if (cand.isNotEmpty()) Box(Modifier.weight(cand.size.toFloat() / total).fillMaxHeight().background(AC))
                    if (dupExtra > 0) Box(Modifier.weight(dupExtra.toFloat() / total).fillMaxHeight().background(WARN))
                    if (Library.skipped.isNotEmpty()) Box(Modifier.weight(Library.skipped.size.toFloat() / total).fillMaxHeight().background(GREY))
                    if (total == 1 && cand.isEmpty() && dupExtra == 0 && Library.skipped.isEmpty()) Box(Modifier.weight(1f).fillMaxHeight().background(LINE))
                }
                Row(Modifier.fillMaxWidth()) {
                    Legend(t("บีบได้", "Can shrink"), "${cand.size}", AC, Modifier.weight(1f))
                    Legend(t("ไฟล์ซ้ำ", "Duplicates"), "$dupExtra", WARN, Modifier.weight(1f).clickable(enabled = dupExtra > 0) { act.go(Scr.Dups) })
                    Legend(t("ข้าม (เล็กแล้ว)", "Skip (small)"), "${Library.skipped.size}", Color(0xFF5A6575), Modifier.weight(1f))
                }
                if (Library.done.isNotEmpty()) Txt(t("บีบแล้ว ${Library.done.size} ไฟล์ · ได้คืนแล้ว ${mb(Db.savedBytes())}", "${Library.done.size} converted · ${mb(Db.savedBytes())} freed"), 13, ACINK)
                Primary(t("บีบด่วนทั้งเครื่อง · คุ้มที่สุดก่อน", "Convert everything · biggest wins first"), Ic.bolt, enabled = cand.isNotEmpty() && !Library.scanning) {
                    appScope.launchSafe("enqueue") { Library.enqueue(cand); Library.seenNew(); Jobs.tick++; kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { act.startQueue() } }
                    act.go(Scr.Queue)
                }
                Txt(t("ใช้ชิปบีบวิดีโอของเครื่อง · AI เลือกความละเอียด เฟรมเรต และ bitrate ให้แต่ละไฟล์ แล้ววัดคุณภาพทุกไฟล์",
                    "Uses the phone's video chip · the AI picks resolution, frame rate and bitrate per file, then measures the quality of every file"), 12, MUT)
            }
        }
        // the space really comes back when the originals go: one tap, to the trash (Android keeps them 30 days)
        if (keepers.isNotEmpty() && android.os.Build.VERSION.SDK_INT >= 30) item {
            Card(Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp)) {
                Txt(t("คืนพื้นที่ได้เลย ${mb(keepers.sumOf { it.size })}", "Get ${mb(keepers.sumOf { it.size })} back now"), 15, w = FontWeight.SemiBold)
                Txt(t("ต้นฉบับ ${keepers.size} ไฟล์ที่บีบแล้วและผ่านการตรวจครบ ย้ายไปถังขยะได้ กู้คืนได้ภายใน 30 วัน · ไฟล์ที่ตัดเสียงจะเก็บต้นฉบับไว้",
                    "${keepers.size} originals whose new files passed every check can go to the trash (restorable for 30 days) · picture-only files keep theirs"), 12, MUT)
                Primary(t("ย้ายต้นฉบับไปถังขยะ", "Move originals to the trash"), Ic.trash) {
                    val l = keepers
                    act.trash(l.map { android.net.Uri.parse(it.uri) }) { ok -> if (ok) appScope.launchSafe("home.trash") { l.forEach { Db.save(it.copy(origTrashed = 1)) }; Jobs.tick++ } }
                }
            }
        }
        // space comes back only when the trash is emptied: one tap (Android asks first), for the originals the app trashed
        if (inTrash.isNotEmpty() && android.os.Build.VERSION.SDK_INT >= 30) item {
            Card(Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp)) {
                Txt(t("ต้นฉบับในถังขยะ ${inTrash.size} ไฟล์ · ${mb(inTrash.sumOf { it.size })}", "${inTrash.size} originals in the trash · ${mb(inTrash.sumOf { it.size })}"), 15, w = FontWeight.SemiBold)
                Txt(t("ไฟล์ในถังขยะยังกินพื้นที่จนกว่า Android จะลบเองใน 30 วัน ลบถาวรเพื่อได้พื้นที่คืนทันที (กู้คืนไม่ได้)",
                    "Files in the trash still take space until Android empties it after 30 days. Delete them for good to get the space now (no undo)"), 12, MUT)
                Ghost(t("ลบถาวร ได้คืน ${mb(inTrash.sumOf { it.size })}", "Delete for good · get ${mb(inTrash.sumOf { it.size })} back"), Ic.trash, WARNINK, Modifier.fillMaxWidth()) {
                    val l = inTrash
                    val pi = com.goonightza.meconverter.engine.Library.deleteRequest(ctx, l.map { android.net.Uri.parse(it.uri) })
                    if (pi != null) act.ask(pi) { ok -> if (ok) appScope.launchSafe("home.delete") { l.forEach { Db.save(it.copy(origTrashed = 5)) }; com.goonightza.meconverter.core.Diag.count("trash.emptied"); Jobs.tick++ } }
                }
            }
        }
        // a video converted again: the file from the earlier run is now a second copy
        if (older.isNotEmpty() && android.os.Build.VERSION.SDK_INT >= 30) item {
            Card(Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp)) {
                Txt(t("ไฟล์ที่บีบรอบก่อน ${older.size} ไฟล์ · ${mb(older.sumOf { it.outSize })}", "${older.size} files from an earlier run · ${mb(older.sumOf { it.outSize })}"), 15, w = FontWeight.SemiBold)
                Txt(t("วิดีโอเหล่านี้บีบใหม่แล้ว ไฟล์จากรอบก่อนจึงซ้ำกัน ต้นฉบับไม่ถูกแตะ", "These videos were converted again, so the files from the earlier run are extra copies. Originals are not touched"), 12, MUT)
                Ghost(t("ลบไฟล์รอบก่อน ได้คืน ${mb(older.sumOf { it.outSize })}", "Delete the earlier files · get ${mb(older.sumOf { it.outSize })} back"), Ic.trash, WARNINK, Modifier.fillMaxWidth()) {
                    val l = older
                    val pi = com.goonightza.meconverter.engine.Library.deleteRequest(ctx, l.map { android.net.Uri.parse(it.outUri) })
                    if (pi != null) act.ask(pi) { ok -> if (ok) appScope.launchSafe("home.older") { l.forEach { Db.save(it.copy(outUri = "")) }; Db.hide(l.map { it.id }); com.goonightza.meconverter.core.Diag.count("older.deleted"); Jobs.tick++ } }
                }
            }
        }
        // videos added since the app was last opened
        if (fresh.isNotEmpty() && !Library.scanning) item {
            Card(Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp), bg = ACBG, line = ACLINE) {
                Txt(t("มีวิดีโอใหม่ ${fresh.size} คลิป บีบด่วนเลยไหม", "${fresh.size} new videos · convert them now?"), 15, ACINK, FontWeight.SemiBold)
                Txt(t("ได้คืนประมาณ ${mb(fresh.sumOf { it.estSave() })} · ${hours(Library.estMs(fresh))}", "About ${mb(fresh.sumOf { it.estSave() })} back · ${hours(Library.estMs(fresh))}"), 13, ACINK)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Primary(t("บีบเลย", "Convert"), Ic.bolt, modifier = Modifier.weight(1f)) {
                        val l = fresh
                        appScope.launchSafe("enqueue.new") { Library.enqueue(l); Library.seenNew(); Jobs.tick++; kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { act.startQueue() } }
                        act.go(Scr.Queue)
                    }
                    Ghost(t("ไม่ใช่ตอนนี้", "Not now"), modifier = Modifier.weight(1f)) { Library.seenNew() }
                }
            }
        }
        // the phone's videos (3.9): never converted / converted before / all, sorted as the user last chose
        item {
            Row(Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Txt(t("วิดีโอในเครื่อง", "Videos on this phone"), 14, w = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Txt(t("เลือกวิดีโอเอง", "Pick a video"), 13, AC, modifier = Modifier.clickable(role = Role.Button) { act.pickVideo() }.padding(vertical = 10.dp))
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                MiniChip(t("ไม่เคยบีบ ${cand.size}", "New ${cand.size}"), tab == 0) { tab = 0; more = false }
                MiniChip(t("เคยบีบ ${Library.done.size}", "Done ${Library.done.size}"), tab == 1) { tab = 1; more = false }
                MiniChip(t("ทั้งหมด ${all.size}", "All ${all.size}"), tab == 2) { tab = 2; more = false }
                Spacer(Modifier.weight(1f))
                Row(Modifier.clip(RoundedCornerShape(8.dp)).border(1.dp, if (sortOpen) AC else LINE, RoundedCornerShape(8.dp)).clickable(role = Role.Button) { sortOpen = !sortOpen }
                    .padding(horizontal = 7.dp, vertical = 5.dp)) { Txt("⇅ " + sortName(sort, true), 12, if (sortOpen) AC else INK, maxLines = 1) }
            }
            if (sortOpen) Column(Modifier.fillMaxWidth().padding(start = 120.dp, end = 16.dp, top = 6.dp).clip(RoundedCornerShape(10.dp)).background(CARD).border(1.dp, LINE, RoundedCornerShape(10.dp))) {
                listOf("save", "size", "new", "old", "long").forEach { k ->
                    Txt((if (k == sort) "✓ " else "   ") + sortName(k, false), 13, if (k == sort) AC else SUB,
                        modifier = Modifier.fillMaxWidth().clickable { sort = k; Prefs.putString("homeSort", k); sortOpen = false }.padding(horizontal = 12.dp, vertical = 9.dp)) }
            }
        }
        if (shown.isEmpty() && !Library.scanning) item {
            Txt(when { Library.all.isEmpty() -> t("ไม่พบวิดีโอในเครื่อง", "No videos found"); tab == 1 -> t("ยังไม่มีวิดีโอที่บีบแล้ว", "Nothing converted yet")
                else -> t("ไม่มีวิดีโอที่บีบแล้วคุ้ม", "Nothing worth shrinking right now") }, 14, MUT, modifier = Modifier.padding(20.dp))
        }
        items(if (more) shown else shown.take(8), key = { "v${it.id}" }) { v ->
            val row = doneRows[v.id]; val isCand = v.id in candIds
            Row(Modifier.fillMaxWidth().clickable { if (row != null) act.go(Scr.Compare(row.id)) else act.go(Scr.Analysis(v.uri)) }.padding(horizontal = 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Thumb(v.uri, Modifier.size(64.dp, 48.dp))
                Column(Modifier.weight(1f)) {
                    Txt(v.name, 14, w = FontWeight.Medium, maxLines = 1)
                    Txt(if (row != null) "${mb(row.size)} → ${mb(row.outSize)}" + (if (row.vmaf > 0) String.format(Locale.US, " · VMAF %.1f", row.vmaf) else "")
                        else listOfNotNull(res(v.w, v.h), dur(v.durMs), if (!isCand) mb(v.size) else null).joinToString(" · "), 12, MUT, maxLines = 1)
                }
                when {
                    row != null -> Txt(t("บีบอีกครั้ง", "Convert again"), 12, AC, modifier = Modifier.clip(RoundedCornerShape(8.dp)).border(1.dp, ACLINE, RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { appScope.launchSafe("home.again") { Db.forget(row.fp); Library.enqueue(listOf(v), prio = Long.MAX_VALUE / 4); Library.markRedo(v.id)
                            com.goonightza.meconverter.core.Diag.count("again"); Jobs.tick++; kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { act.startQueue() } }; act.go(Scr.Queue) }
                        .padding(horizontal = 8.dp, vertical = 5.dp))
                    isCand -> Column(horizontalAlignment = Alignment.End) {
                        Txt("−${(v.estSave() * 100 / v.size.coerceAtLeast(1))}%", 14, AC, FontWeight.SemiBold)
                        Txt("${mb(v.size)} → ~${mb(v.estNew())}", 12, MUT)
                    }
                    else -> Txt(t("ข้าม", "Skip"), 13, MUT)
                }
            }
        }
        if (!more && shown.size > 8) item {
            Txt(t("ดูทั้งหมด ${shown.size} ไฟล์", "Show all ${shown.size}"), 13, AC, modifier = Modifier.fillMaxWidth().clickable { more = true }.padding(horizontal = 20.dp, vertical = 14.dp))
        }
    }
}

private fun sortName(k: String, short: Boolean) = when (k) {
    "size" -> t("ใหญ่สุด", "Largest"); "new" -> t("ใหม่สุด", "Newest"); "old" -> t("เก่าสุด", "Oldest"); "long" -> t("ยาวสุด", "Longest")
    else -> if (short) t("คุ้มสุด", "Best") else t("คุ้มที่สุด (ได้คืนมากสุด)", "Biggest saving")
}

@Composable private fun MiniChip(text: String, on: Boolean, onClick: () -> Unit) =
    Txt(text, 12, if (on) AC else SUB, if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(if (on) ACBG else Color.Transparent)
        .border(1.dp, if (on) AC else LINE, RoundedCornerShape(16.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp, vertical = 5.dp))

fun res(w: Int, h: Int): String? { val s = minOf(w, h); return when { s <= 0 -> null; s >= 2000 -> "4K"; s >= 1400 -> "1440p"; s >= 1000 -> "1080p"; s >= 700 -> "720p"; else -> "${s}p" } }

@Composable private fun Legend(label: String, n: String, c: Color, m: Modifier) = Column(m) {
    Row(verticalAlignment = Alignment.CenterVertically) { Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(c)); Spacer(Modifier.width(6.dp)); Txt(label, 12, MUT, maxLines = 1) }
    Txt(n, 16, INK, FontWeight.SemiBold)
}
