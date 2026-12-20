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
    val mode = Prefs.mode
    val cand = Library.cand
    val save = cand.sumOf { it.estSave(mode) }
    val dupExtra = Library.dups.sumOf { it.size - 1 }
    @Suppress("UNUSED_VARIABLE") val tick = Jobs.tick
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
                    if (cand.isNotEmpty()) Txt(t("ใช้เวลา ", "Takes ") + hours(Library.estMs(cand, mode)), 13, MUT, modifier = Modifier.padding(bottom = 10.dp))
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
                Primary(t("เริ่มบีบไฟล์ที่คุ้มที่สุดก่อน", "Start with the biggest wins"), Ic.bolt, enabled = cand.isNotEmpty() && !Library.scanning) {
                    appScope.launchSafe("enqueue") { Library.enqueue(cand, mode); Jobs.tick++; kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { act.startQueue() } }
                    act.go(Scr.Queue)
                }
            }
        }
        item {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Txt(t("โหมด", "Mode"), 14, w = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ModeBox("fast", t("ด่วน", "Fast"), t("ใช้ชิปเครื่อง", "Phone chip"), Modifier.weight(1f))
                    ModeBox("auto", t("อัตโนมัติ", "Auto"), t("AI เลือกให้", "AI decides"), Modifier.weight(1f))
                    ModeBox("small", t("เล็กสุด", "Smallest"), t("ตอนชาร์จ", "When charging"), Modifier.weight(1f))
                }
                Txt(when (mode) {
                    "fast" -> t("HEVC ด้วยชิปของเครื่อง เร็วมาก ไฟล์ใหญ่กว่าโหมดอื่น", "HEVC on the phone's chip: very fast, bigger files")
                    "small" -> t("AV1 ช้าที่สุด ไฟล์เล็กที่สุด ทำเฉพาะตอนเสียบชาร์จ", "Slowest AV1, smallest files, only while charging")
                    else -> t("AV1 · AI ทดลองบีบฉากที่ยากที่สุดแล้ววัดคุณภาพจริงก่อนบีบทั้งไฟล์", "AV1 · the AI test-encodes the hardest scenes and measures quality before the whole file")
                }, 12, MUT)
            }
        }
        item {
            Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Txt(t("คุ้มที่สุด", "Biggest wins"), 14, w = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Txt(t("เลือกวิดีโอเอง", "Pick a video"), 13, AC, modifier = Modifier.clickable(role = Role.Button) { act.pickVideo() }.padding(vertical = 10.dp))
            }
        }
        if (cand.isEmpty() && !Library.scanning) item {
            Txt(if (Library.all.isEmpty()) t("ไม่พบวิดีโอในเครื่อง", "No videos found") else t("ไม่มีวิดีโอที่บีบแล้วคุ้ม", "Nothing worth shrinking right now"), 14, MUT, modifier = Modifier.padding(20.dp))
        }
        items(cand.take(8), key = { it.id }) { v ->
            Row(Modifier.fillMaxWidth().clickable { act.go(Scr.Analysis(v.uri)) }.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Thumb(v.uri, Modifier.size(64.dp, 48.dp))
                Column(Modifier.weight(1f)) {
                    Txt(v.name, 14, w = FontWeight.Medium, maxLines = 1)
                    Txt(listOfNotNull(res(v.w, v.h), dur(v.durMs)).joinToString(" · "), 12, MUT, maxLines = 1)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Txt("−${(v.estSave(mode) * 100 / v.size.coerceAtLeast(1))}%", 14, AC, FontWeight.SemiBold)
                    Txt("${mb(v.size)} → ~${mb(v.estNew(mode))}", 12, MUT)
                }
            }
        }
    }
}

fun res(w: Int, h: Int): String? { val s = minOf(w, h); return when { s <= 0 -> null; s >= 2000 -> "4K"; s >= 1400 -> "1440p"; s >= 1000 -> "1080p"; s >= 700 -> "720p"; else -> "${s}p" } }

@Composable private fun Legend(label: String, n: String, c: Color, m: Modifier) = Column(m) {
    Row(verticalAlignment = Alignment.CenterVertically) { Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(c)); Spacer(Modifier.width(6.dp)); Txt(label, 12, MUT, maxLines = 1) }
    Txt(n, 16, INK, FontWeight.SemiBold)
}

@Composable private fun ModeBox(id: String, title: String, sub: String, m: Modifier) {
    val on = Prefs.mode == id
    Column(m.height(64.dp).clip(RoundedCornerShape(14.dp)).background(if (on) ACBG else CARD).border(if (on) 2.dp else 1.dp, if (on) AC else LINE, RoundedCornerShape(14.dp))
        .selectable(on, role = Role.RadioButton) { Prefs.set("mode", id) }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Txt(title, 14, if (on) AC else INK, FontWeight.SemiBold); Txt(sub, 11, if (on) Color(0xFFC9D2BC) else MUT)
    }
}
