package com.goonightza.meconverter.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.goonightza.meconverter.BuildConfig
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appScope
import com.goonightza.meconverter.core.launchSafe
import com.goonightza.meconverter.core.mb
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.engine.Ff
import com.goonightza.meconverter.engine.Library
import com.goonightza.meconverter.engine.Work
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SettingsScreen(act: Act) {
    var taps by remember { mutableIntStateOf(0) }
    val ctx = LocalContext.current
    var media by remember { mutableStateOf(com.goonightza.meconverter.engine.Originals.canSilent(ctx)) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) media = com.goonightza.meconverter.engine.Originals.canSilent(ctx) }
        owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
    }
    var reload by remember { mutableIntStateOf(0) }
    var jobs by remember { mutableStateOf<List<Triple<com.goonightza.meconverter.core.Job, String, Long>>>(emptyList()) }
    LaunchedEffect(reload, com.goonightza.meconverter.engine.Jobs.tick) { jobs = withContext(Dispatchers.IO) { Db.jobs().map { j -> Triple(j, Db.get(j.itemId)?.name ?: "?", Work.size(java.io.File(j.dir))) } } }
    Column(Modifier.fillMaxSize()) {
        Header(t("ตั้งค่า", "Settings"))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Card(pad = 16.dp) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Ico(Ic.moon, 22.dp, AC)
                    Column(Modifier.weight(1f)) { Txt(t("บีบรอบกลางคืน", "Night pass"), 15, w = FontWeight.SemiBold); Txt(t("บีบซ้ำจากต้นฉบับให้เล็กที่สุด", "Re-encode from the original at the smallest size"), 12, MUT) }
                    Switch(Prefs.night, t("บีบรอบกลางคืน", "Night pass")) { Prefs.set("night", it) }
                }
                if (Prefs.night) Txt(t("ทำเฉพาะตอนเสียบชาร์จและเครื่องไม่ร้อน · เก็บต้นฉบับไว้จนกว่ารอบนี้จะเสร็จ · เริ่มจากหน้าคิวงานแล้วเสียบชาร์จทิ้งไว้",
                    "Only while charging and cool · originals are kept until it is done · start it from the Queue tab and leave the phone charging"), 12, ACINK,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(ACBG).padding(horizontal = 12.dp, vertical = 8.dp))
                else Txt(t("ปิดอยู่ · เปิดภายหลังได้ แอปจะบีบซ้ำให้เฉพาะไฟล์ที่ต้นฉบับยังอยู่", "Off · you can turn it on later; only files whose original still exists are redone"), 12, MUT)
                SwitchRow(t("ทำเฉพาะตอนชาร์จ", "Only while charging"), t("ใช้กับทุกโหมด", "For every mode"), Prefs.chargingOnly) { Prefs.set("chargingOnly", it) }
            }
            Card(pad = 16.dp) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Ico(Ic.trash, 22.dp, AC)
                    Column(Modifier.weight(1f)) { Txt(t("ลบต้นฉบับเมื่อบีบเสร็จ", "Delete the original when done"), 15, w = FontWeight.SemiBold)
                        Txt(t("ย้ายไปถังขยะ กู้คืนได้ 30 วัน", "Moved to the trash, restorable for 30 days"), 12, MUT) }
                    Switch(Prefs.autoTrash, t("ลบต้นฉบับเมื่อบีบเสร็จ", "Delete the original when done")) { on -> Prefs.set("autoTrash", on); if (on && !media && Build.VERSION.SDK_INT >= 31) act.manageMedia() }
                }
                if (Prefs.autoTrash) {
                    Txt(t("ลบเฉพาะเมื่อไฟล์ใหม่ผ่านการตรวจครบ: เปิดได้ ยาวเท่าเดิม มีเสียง ผ่านเกณฑ์คุณภาพ และบันทึกแล้วอ่านกลับได้ · ไฟล์ที่ข้ามหรือทำไม่สำเร็จไม่ถูกลบ · ถ้าเปิดรอบกลางคืน จะลบหลังรอบกลางคืนเสร็จ",
                        "Only when the new file passed every check: it opens, same length, sound kept, quality target met, saved and read back · skipped or failed files are never touched · with the night pass on, after the night pass"), 12, ACINK,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(ACBG).padding(horizontal = 12.dp, vertical = 8.dp))
                    if (Build.VERSION.SDK_INT >= 31) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Txt(if (media) t("สิทธิ์จัดการสื่อ: อนุญาตแล้ว · ลบได้โดยไม่ต้องถาม", "Media management: allowed · no questions asked")
                            else t("สิทธิ์จัดการสื่อ: ยังไม่อนุญาต · แอปจะถามยืนยันครั้งเดียวเมื่อเปิดแอป", "Media management: not allowed · the app asks once when it is open"), 12, if (media) ACINK else WARNINK, modifier = Modifier.weight(1f))
                        if (!media) Ghost(t("อนุญาต", "Allow"), color = AC) { act.manageMedia() }
                    }
                }
            }
            if (jobs.isNotEmpty()) Card(pad = 16.dp) {
                Txt(t("งานค้าง", "Unfinished work"), 15, w = FontWeight.SemiBold)
                Txt(t("อยู่ที่ Android/media/com.goonightza.meconverter/งานค้าง · เปิดดูได้ด้วยแอปไฟล์ · ถูกลบเองเมื่อถอนแอป", "In Android/media/com.goonightza.meconverter/งานค้าง · visible in the Files app · removed with the app"), 12, MUT)
                jobs.forEach { (j, name, size) ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f)) { Txt(name, 13, maxLines = 1); Txt("${(j.pct * 100).toInt()}% · ${mb(size)}", 12, MUT) }
                        Txt(t("ลบ", "Delete"), 13, WARNINK, modifier = Modifier.clickable(role = Role.Button) { Work.drop(ctx, j.itemId); Db.delete(j.itemId); reload++ }.padding(10.dp))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Ghost(t("ทำต่อทั้งหมด", "Resume all"), Ic.play, AC, Modifier.weight(1f)) { act.startQueue(); act.go(Scr.Queue) }
                    Ghost(t("ลบทั้งหมด", "Delete all"), Ic.trash, WARNINK, Modifier.weight(1f)) { jobs.forEach { (j, _, _) -> Work.drop(ctx, j.itemId); Db.delete(j.itemId) }; reload++ }
                }
            }
            Card(pad = 16.dp) {
                Txt(t("เก็บไฟล์ที่บีบแล้วไว้ที่", "Save converted files to"), 15, w = FontWeight.SemiBold)
                RadioRow(t("โฟลเดอร์ MeConverter", "MeConverter folder"), t("Movies/MeConverter · แยกจากต้นฉบับ · แสดงในแกลเลอรี", "Movies/MeConverter · apart from originals · shows in the gallery"), Prefs.place == "folder") { Prefs.set("place", "folder") }
                RadioRow(t("ข้างต้นฉบับ (แทนที่)", "Next to the original (replace)"), t("โฟลเดอร์เดียวกับต้นฉบับ แล้วย้ายต้นฉบับไปถังขยะได้หลังตรวจไฟล์ผ่าน", "Same folder; move originals to trash after the check"), Prefs.place == "replace") { Prefs.set("place", "replace") }
                RadioRow(t("เลือกโฟลเดอร์เอง", "Choose a folder"), t("รวมถึง SD card", "SD card too"), Prefs.place == "custom") { if (Prefs.tree.isEmpty()) act.pickFolder() else Prefs.set("place", "custom") }
                if (Prefs.place == "custom") Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Ico(Ic.folder, 18.dp, MUT); Txt(Prefs.treeName.ifEmpty { "?" }, 12, SUB, modifier = Modifier.weight(1f), maxLines = 1)
                    Ghost(t("เปลี่ยน", "Change"), color = AC) { act.pickFolder() }
                }
            }
            Card(pad = 16.dp) {
                Txt(t("คุณภาพเป้าหมาย", "Quality target"), 15, w = FontWeight.SemiBold)
                RadioRow(t("สูง (VMAF 95)", "High (VMAF 95)"), t("แทบแยกไม่ออกจากต้นฉบับ", "Hard to tell from the original"), Prefs.quality == 95) { Prefs.set("quality", 95) }
                RadioRow(t("สมดุล (VMAF 93)", "Balanced (VMAF 93)"), t("แนะนำ", "Recommended"), Prefs.quality == 93) { Prefs.set("quality", 93) }
                RadioRow(t("ประหยัด (VMAF 90)", "Saver (VMAF 90)"), t("เล็กกว่า เห็นต่างได้ในบางฉาก", "Smaller; some scenes may look softer"), Prefs.quality == 90) { Prefs.set("quality", 90) }
                Txt(t("ความละเอียดสูงสุด", "Largest resolution"), 15, w = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(720, 1080, 1440, 4320).forEach { r -> val on = Prefs.maxShort == r
                        Chip(if (r == 4320) t("คงเดิม", "Keep") else "${r}p", if (on) ACBG else CARD, if (on) AC else SUB, if (on) AC else LINE) { Prefs.set("maxShort", r); appScope.launchSafe("rescan") { Library.scan(appCtxSafe()) } } }
                }
            }
            Card(pad = 16.dp) {
                Txt(t("ไฟล์ที่เคยบีบ", "Converted before"), 15, w = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Count(t("บีบแล้ว", "Converted"), "${Library.done.size}", true, Modifier.weight(1f)) { act.go(Scr.History) }
                    Count(t("ยังไม่บีบ", "Not yet"), "${Library.cand.size}", false, Modifier.weight(1f)) { act.go(Scr.Home) }
                }
                Txt(t("จำไฟล์จากเนื้อในไฟล์ ไม่ใช่ชื่อ จึงไม่บีบซ้ำแม้ย้ายหรือเปลี่ยนชื่อ · ไฟล์ที่แอปอื่นบีบมาแล้วจะถูกข้ามด้วย",
                    "Files are recognised by their content, not their name, so moving or renaming never makes the app redo them · files other apps already shrank are skipped"), 12, MUT)
            }
            Card(pad = 16.dp) {
                Txt(t("ภาษา", "Language"), 15, w = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip("ไทย", if (Prefs.lang == "th") ACBG else CARD, if (Prefs.lang == "th") AC else SUB, if (Prefs.lang == "th") AC else LINE) { Prefs.set("lang", "th") }
                    Chip("English", if (Prefs.lang == "en") ACBG else CARD, if (Prefs.lang == "en") AC else SUB, if (Prefs.lang == "en") AC else LINE) { Prefs.set("lang", "en") }
                }
            }
            Card(pad = 16.dp) {
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { act.go(Scr.Diag) }.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                    Txt(t("วินิจฉัยปัญหา", "Diagnostics"), 15, modifier = Modifier.weight(1f)); Ico(Ic.chev, 18.dp, MUT) }
                Txt("MeConverter ${BuildConfig.VERSION_NAME} · ${Ff.version()}", 12, MUT, modifier = Modifier.clickable { taps++ })
                Txt(t("ใช้ FFmpeg (LGPL 2.1), SVT-AV1 (BSD-3-Clause-Clear), Opus (BSD), dav1d (BSD) และ libvmaf (BSD-2-Clause-Patent) · ซอร์สโค้ดและสคริปต์บิลด์อยู่ที่ github.com/goonightza-coder/MeConverter",
                    "Uses FFmpeg (LGPL 2.1), SVT-AV1 (BSD-3-Clause-Clear), Opus (BSD), dav1d (BSD) and libvmaf (BSD-2-Clause-Patent) · source and build script at github.com/goonightza-coder/MeConverter"), 11, MUT)
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

private fun appCtxSafe(): Context = com.goonightza.meconverter.core.appCtx

@Composable private fun Count(label: String, n: String, on: Boolean, m: Modifier, onClick: () -> Unit) =
    Column(m.clip(RoundedCornerShape(12.dp)).background(if (on) ACBG else androidx.compose.ui.graphics.Color(0xFF222934)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp)) {
        Txt(label, 12, if (on) ACINK else SUB); Txt(n, 20, if (on) AC else INK, FontWeight.Bold) }

@Composable
fun DupsScreen(act: Act, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val groups = Library.dups
    val extra = groups.flatMap { it.drop(1) }
    Column(Modifier.fillMaxSize()) {
        Header(t("ไฟล์ซ้ำ", "Duplicates"), t("${groups.size} ชุด · ได้คืน ${mb(extra.sumOf { it.size })}", "${groups.size} sets · ${mb(extra.sumOf { it.size })} to free"), onBack)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Txt(t("เนื้อในไฟล์เหมือนกันทุกไบต์ที่ตรวจ เก็บไฟล์ที่ถ่ายก่อนสุดไว้ ที่เหลือเป็นสำเนา", "Same content; the earliest one is kept, the rest are copies"), 13, MUT) }
            items(groups.size) { gi -> val g = groups[gi]
                Card(pad = 14.dp) {
                    g.forEachIndexed { k, v ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Thumb(v.uri, Modifier.size(56.dp, 42.dp))
                            Column(Modifier.weight(1f)) {
                                Txt(v.name, 13, maxLines = 1)
                                Txt(v.rel.ifEmpty { "" } + (if (v.taken > 0) " · " + SimpleDateFormat("d MMM yy", Locale.getDefault()).format(Date(v.taken)) else ""), 11, MUT, maxLines = 1)
                            }
                            Tag(if (k == 0) t("เก็บ", "Keep") else t("สำเนา", "Copy"), if (k == 0) ACBG else WARNBG, if (k == 0) AC else WARNINK, if (k == 0) ACLINE else androidx.compose.ui.graphics.Color(0xFF4A3820))
                        }
                    }
                }
            }
        }
        if (extra.isNotEmpty()) Box(Modifier.padding(20.dp)) {
            Primary(t("ย้ายสำเนา ${extra.size} ไฟล์ไปถังขยะ", "Move ${extra.size} copies to trash"), Ic.trash) {
                act.trash(extra.map { it.uri }) { ok -> if (ok) { Diag.count("dups.trashed", extra.size); appScope.launchSafe("rescan") { Library.scan(ctx) } } }
            }
        }
    }
}

@Composable
fun DiagScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var rep by remember { mutableStateOf("…") }
    LaunchedEffect(Unit) { rep = withContext(Dispatchers.IO) {
        val caps = StringBuilder(); for (n in listOf("libsvtav1", "libopus", "libvmaf", "deshake", "atadenoise")) caps.append("$n=${Ff.available() && try { Ff.has(n) } catch (_: Throwable) { false }} ")
        Diag.report(ctx, "ffmpeg: ${Ff.version()} · present=${Ff.available()} · $caps\nqueue: queued=${Db.count("queued")} done=${Db.count("done")} skipped=${Db.count("skipped")} failed=${Db.count("failed")} · library: videos=${Library.all.size} candidates=${Library.cand.size} dupSets=${Library.dups.size}")
    } }
    Column(Modifier.fillMaxSize()) {
        Header(t("วินิจฉัยปัญหา", "Diagnostics"), null, onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Txt(t("เมื่อแอปมีปัญหา กดคัดลอกรายงานแล้ววางในแชต รายงานมีแค่ตัวเลขและเหตุการณ์ ไม่มีชื่อไฟล์ ภาพ หรือข้อมูลส่วนตัว",
                "If something goes wrong, copy the report and paste it in the chat. It has only numbers and events: no file names, pictures or personal data."), 14, MUT)
            Primary(t("คัดลอกรายงาน", "Copy report"), Ic.copy) { (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("MeConverter report", rep)) }
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(CARD).padding(14.dp)) { Txt(rep, 12, SUB) }
        }
    }
}
