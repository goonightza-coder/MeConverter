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
import com.goonightza.meconverter.engine.Dest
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
    var free by remember { mutableStateOf(batteryFree(ctx)) }
    var askReplace by remember { mutableStateOf(false) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) { media = com.goonightza.meconverter.engine.Originals.canSilent(ctx); free = batteryFree(ctx) } }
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
                    Ico(Ic.bolt, 22.dp, AC)
                    Column(Modifier.weight(1f)) { Txt(t("พลังงาน", "Power"), 15, w = FontWeight.SemiBold); Txt(t("บีบได้ทุกเวลา ไม่ต้องเสียบชาร์จ", "Converts any time, no charger needed"), 12, MUT) }
                }
                SwitchRow(t("ทำเฉพาะตอนชาร์จ", "Only while charging"), t("ปิดไว้ = บีบได้ทันทีแม้ไม่ได้เสียบชาร์จ", "Off = converts right away, charger or not"), Prefs.chargingOnly) { Prefs.set("chargingOnly", it) }
                Txt(t("พักเมื่อแบตต่ำกว่า (ไม่ได้ชาร์จ)", "Rest when the battery is below (not charging)"), 13, SUB)
                ChipRow {
                    listOf(20, 10, 0).forEach { v -> val on = Prefs.batLow == v
                        Chip(if (v == 0) t("ไม่พัก", "Never") else "$v%", if (on) ACBG else CARD, if (on) AC else SUB, if (on) AC else LINE) { Prefs.set("batLow", v) } }
                }
                Txt(t("ระหว่างรอ กด \"บีบเลยตอนนี้\" ในหน้าคิวงานได้ · เครื่องร้อนมากจะพักเสมอเพื่อความปลอดภัย", "While waiting, tap \"Convert now\" on the Queue tab · a very hot phone always rests, for safety"), 12, MUT)
                // phone makers' own battery savers can close the app in the middle of a run
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Txt(if (free) t("ทำงานเบื้องหลังได้เต็มที่", "Allowed to run in the background") else t("ระบบประหยัดแบตอาจปิดแอประหว่างบีบ", "Battery saving may close the app mid-run"), 12, if (free) ACINK else WARNINK, modifier = Modifier.weight(1f))
                    if (!free) Ghost(t("อนุญาต", "Allow"), color = AC) { askBattery(ctx) }
                }
                if (Build.MANUFACTURER.lowercase() in listOf("oneplus", "oppo", "realme")) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Txt(t("OnePlus/OPPO: ข้อมูลแอป → การใช้แบตเตอรี่ → เปิด \"อนุญาตกิจกรรมเบื้องหลัง\" · ถ้าแอปยังถูกปิด เปิดแอปอีกครั้งแล้วจะทำต่อเอง",
                        "OnePlus/OPPO: App info → Battery usage → turn on \"Allow background activity\" · if the app is still closed, open it again and it carries on"), 12, MUT, modifier = Modifier.weight(1f))
                    Ghost(t("เปิด", "Open"), color = AC) { appInfo(ctx) }
                }
            }
            Card(pad = 16.dp) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Ico(Ic.trash, 22.dp, AC)
                    Column(Modifier.weight(1f)) { Txt(t("เมื่อบีบเสร็จ", "When a file is done"), 15, w = FontWeight.SemiBold)
                        Txt(t("ต้นฉบับถูกแตะเฉพาะไฟล์ที่ผ่านการตรวจครบแล้ว · เปลี่ยนเฉพาะบางไฟล์ได้ในหน้าวิเคราะห์", "Originals are touched only after every check passed · can differ per file on the analysis screen"), 12, MUT) }
                }
                DestPicker(Dest.fromPrefs(), muted = false, onFolder = { act.pickFolder() }) { d, _ ->
                    when (d) {
                        Dest.REPLACE_DELETE -> if (Dest.fromPrefs() != d) askReplace = true
                        Dest.FOLDER -> { Dest.setPrefs(d); if (Prefs.tree.isEmpty()) act.pickFolder() }
                        Dest.REPLACE_TRASH -> { Dest.setPrefs(d); if (!media && Build.VERSION.SDK_INT >= 31) act.manageMedia() }
                        else -> Dest.setPrefs(d)
                    } }
                if (askReplace) androidx.compose.material3.AlertDialog(onDismissRequest = { askReplace = false }, containerColor = CARD,
                    title = { Txt(t("ลบต้นฉบับถาวร?", "Delete originals for good?"), 17, w = FontWeight.SemiBold) },
                    text = { Txt(t("ต้นฉบับจะถูกลบถาวรหลังไฟล์ใหม่ผ่านการตรวจครบและวัดคุณภาพแล้ว จากนั้นไฟล์ใหม่จะใช้ชื่อและที่อยู่เดิม · ลบแล้วกู้คืนไม่ได้ ไม่ผ่านถังขยะ · ไฟล์ที่ตัดเสียงจะเก็บต้นฉบับไว้เสมอ",
                        "Each original is deleted for good once its new file passed every check and its quality was measured; the new file then takes its name and place · this cannot be undone, nothing goes to the trash · picture-only files always keep their original"), 14, SUB) },
                    confirmButton = { Ghost(t("ลบถาวร", "Delete for good"), color = WARNINK) { askReplace = false; Dest.setPrefs(Dest.REPLACE_DELETE)
                        com.goonightza.meconverter.core.Diag.count("replace.turned_on"); if (!media && Build.VERSION.SDK_INT >= 31) act.manageMedia() } },
                    dismissButton = { Ghost(t("ยกเลิก", "Cancel")) { askReplace = false } })
                if (Prefs.autoTrash) {
                    Txt((if (Prefs.replaceOrig) t("ลบถาวรและแทนที่", "Deleted for good and replaced") + " · " else "") + t("ลบเฉพาะเมื่อไฟล์ใหม่ผ่านการตรวจครบ: เปิดได้ ยาวเท่าเดิม มีเสียง บันทึกแล้วอ่านกลับได้ และวัดคุณภาพแล้วไม่ต่ำกว่าเกณฑ์ · ไฟล์ที่ข้ามหรือทำไม่สำเร็จไม่ถูกลบ",
                        "Only when the new file passed every check: it opens, same length, sound kept, saved and read back, and its measured quality is not below the target · skipped or failed files are never touched"), 12, ACINK,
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
            // converted files read for what FFmpeg-based players show as green flashes (3.14): repaired in place, or made again
            Card(pad = 16.dp) {
                val R = com.goonightza.meconverter.engine.Recheck
                Txt(t("ตรวจไฟล์ที่บีบแล้ว", "Check converted files"), 15, w = FontWeight.SemiBold)
                Txt(t("หาไฟล์ที่บางแอปเล่นแล้วจอเขียวกระพริบ แล้วซ่อมทันที (ภาพไม่เปลี่ยน ไม่ต้องบีบใหม่) · ปิดแอปได้ระหว่างตรวจ",
                    "Finds files that flash green in some players and repairs them at once (pictures unchanged, nothing made again) · the app can be closed meanwhile"), 12, MUT)
                val fx = R.fixable
                when {
                    R.running -> { Txt(t("กำลังทำงาน… ${(R.progress * 100).toInt()}% · ${R.label}", "Working… ${(R.progress * 100).toInt()}% · ${R.label}"), 13, SUB, maxLines = 1)
                        Bar(R.progress, 6.dp) }
                    R.fixed >= 0 -> Txt(t("ซ่อมแล้ว ${R.fixed} ไฟล์ · เล่นได้ทุกแอป", "Repaired ${R.fixed} files · they play in every app"), 13, ACINK)
                    fx != null && fx.isEmpty() && R.remake.isEmpty() -> Txt(t("ไม่พบไฟล์ที่มีปัญหา", "No faulty files found"), 13, ACINK)
                    fx != null && fx.isNotEmpty() -> {
                        Txt(t("พบ ${fx.size} ไฟล์ที่บางแอปเล่นแล้วจอเขียว · ซ่อมได้", "${fx.size} files flash green in some players · repairable"), 13, WARNINK)
                        Primary(t("ซ่อม ${fx.size} ไฟล์", "Repair ${fx.size} files"), Ic.check) { com.goonightza.meconverter.engine.CheckService.start(ctx, "repair") }
                    }
                }
                if (!R.running && R.remake.isNotEmpty()) {
                    val can = R.remake.count { it.origTrashed == 0 }
                    Txt(t("${R.remake.size} ไฟล์ซ่อมไม่ได้ ต้องบีบใหม่", "${R.remake.size} files cannot be repaired and need making again") +
                        (if (can < R.remake.size) t(" · ${R.remake.size - can} ไฟล์ต้นฉบับไม่อยู่แล้ว", " · ${R.remake.size - can} originals are gone") else ""), 13, WARNINK)
                    if (can > 0) Ghost(t("บีบใหม่จากต้นฉบับ $can ไฟล์", "Make $can files again from their originals"), Ic.refresh, modifier = Modifier.fillMaxWidth()) {
                        com.goonightza.meconverter.core.appScope.launchSafe("recheck.redo") { R.redo(ctx)
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { act.startQueue() } }
                        act.go(Scr.Queue) }
                }
                if (!R.running) Ghost(t("ตรวจเลย", "Check now"), Ic.check, modifier = Modifier.fillMaxWidth()) { com.goonightza.meconverter.engine.CheckService.start(ctx, "scan") }
            }
            Card(pad = 16.dp) {
                Txt(t("คุณภาพเป้าหมาย", "Quality target"), 15, w = FontWeight.SemiBold)
                RadioRow(t("สูง (VMAF 95)", "High (VMAF 95)"), t("แทบแยกไม่ออกจากต้นฉบับ · ไฟล์ใหญ่กว่าสมดุลราว 30%", "Hard to tell from the original · files about 30% bigger than Balanced"), Prefs.quality == 95) { Prefs.set("quality", 95) }
                RadioRow(t("สมดุล (VMAF 93)", "Balanced (VMAF 93)"), t("แนะนำ · บนจอโทรศัพท์ดูไม่ออก", "Recommended · looks the same on a phone screen"), Prefs.quality == 93) { Prefs.set("quality", 93) }
                RadioRow(t("ประหยัด (VMAF 90)", "Saver (VMAF 90)"), t("ไฟล์เล็กกว่าสมดุลราว 20–25% · บางฉากนุ่มลงเล็กน้อย", "Files about 20–25% smaller than Balanced · some scenes a little softer"), Prefs.quality == 90) { Prefs.set("quality", 90) }
                Txt(t("ความละเอียดสูงสุด", "Largest resolution"), 15, w = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
                ChipRow {
                    listOf(480, 720, 1080, 1440, 4320).forEach { r -> val on = Prefs.maxShort == r
                        Chip(if (r == 4320) t("คงเดิม", "Keep") else "${r}p", if (on) ACBG else CARD, if (on) AC else SUB, if (on) AC else LINE) { Prefs.set("maxShort", r); appScope.launchSafe("rescan") { Library.scan(appCtxSafe()) } } }
                }
                Txt(t("720p ดูบนมือถือแทบไม่ต่างจาก 1080p แต่ไฟล์เล็กกว่าเกือบครึ่ง", "On a phone 720p looks almost the same as 1080p, at nearly half the size"), 12, MUT)
                SwitchRow(t("แปลง HDR เป็นภาพปกติ", "Turn HDR into normal video"), t("ไฟล์เล็กลงและเปิดได้ทุกเครื่อง · ปิดไว้ = เก็บ HDR", "Smaller and plays everywhere · off = HDR kept"), Prefs.hdrSdr) { Prefs.set("hdrSdr", it) }
                SwitchRow(t("บีบวิดีโอใหม่อัตโนมัติ", "Convert new videos by themselves"), t("คลิปใหม่ที่คุ้มจะบีบเข้าคิวเองราว 1 นาทีหลังถ่ายหรือบันทึก · ทำตามเงื่อนไขชาร์จ แบตเตอรี่ และความร้อนเหมือนเดิม",
                    "New clips worth it are queued about a minute after they are saved · charger, battery and heat rules still apply"), Prefs.autoNew) {
                    Prefs.set("autoNew", it); com.goonightza.meconverter.engine.NewVideos.schedule(appCtxSafe()) }
                SwitchRow(t("ตัดเสียงออกทุกไฟล์", "Leave the sound out of every file"), t("เหลือแค่ภาพ ไฟล์เล็กลงและเร็วขึ้น · ต้นฉบับของไฟล์เหล่านี้จะไม่ถูกลบ เพราะเสียงยังอยู่ในนั้นเท่านั้น",
                    "Picture only: smaller and faster · their originals are never deleted, the sound is only there"), Prefs.muteAll) { Prefs.set("muteAll", it); appScope.launchSafe("rescan") { Library.scan(appCtxSafe()) } }
            }
            Card(pad = 16.dp) {
                Txt(t("บีบแล้วส่งต่อ", "Convert and share"), 15, w = FontWeight.SemiBold)
                Txt(t("แชร์วิดีโอจากแกลเลอรีมาที่ MeConverter แอปจะบีบด่วนแล้วเปิดหน้าส่งต่อให้ · ขนาดไฟล์สูงสุด:", "Share a video from the gallery to MeConverter: it is converted at once and the share sheet opens · largest file:"), 12, MUT)
                ChipRow {
                    listOf(0L, 10_000_000L, 25_000_000L, 50_000_000L).forEach { v -> val on = Prefs.shareMax == v
                        Chip(if (v == 0L) t("ไม่จำกัด", "No limit") else "${v / 1_000_000} MB", if (on) ACBG else CARD, if (on) AC else SUB, if (on) AC else LINE) { Prefs.set("shareMax", v) } }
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
                ChipRow {
                    Chip("ไทย", if (Prefs.lang == "th") ACBG else CARD, if (Prefs.lang == "th") AC else SUB, if (Prefs.lang == "th") AC else LINE) { Prefs.set("lang", "th") }
                    Chip("English", if (Prefs.lang == "en") ACBG else CARD, if (Prefs.lang == "en") AC else SUB, if (Prefs.lang == "en") AC else LINE) { Prefs.set("lang", "en") }
                }
            }
            Card(pad = 16.dp) {
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { act.go(Scr.Diag) }.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                    Txt(t("วินิจฉัยปัญหา", "Diagnostics"), 15, modifier = Modifier.weight(1f)); Ico(Ic.chev, 18.dp, MUT) }
                Txt("MeConverter ${BuildConfig.VERSION_NAME} · ${Ff.version()}", 12, MUT, modifier = Modifier.clickable { taps++ })
                Txt(t("ใช้ Media3 (Apache 2.0), FFmpeg (LGPL 2.1), Opus (BSD), dav1d (BSD) และ libvmaf (BSD-2-Clause-Patent) · ซอร์สโค้ดและสคริปต์บิลด์อยู่ที่ github.com/goonightza-coder/MeConverter",
                    "Uses Media3 (Apache 2.0), FFmpeg (LGPL 2.1), Opus (BSD), dav1d (BSD) and libvmaf (BSD-2-Clause-Patent) · source and build script at github.com/goonightza-coder/MeConverter"), 11, MUT)
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable fun ChipRow(content: @Composable () -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }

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
        val caps = StringBuilder(); for (n in listOf("libopus", "libvmaf", "libdav1d")) caps.append("$n=${Ff.available() && try { Ff.has(n) } catch (_: Throwable) { false }} ")
        Diag.report(ctx, "ffmpeg: ${Ff.version()} · present=${Ff.available()} · $caps\nencoders: ${com.goonightza.meconverter.engine.Caps.summary()}\nlearned (480/720/1080/big): " +
            com.goonightza.meconverter.engine.Learn.summary() + "\nbackground allowed: ${batteryFree(ctx)} · ${Build.MANUFACTURER}" + "\nqueue: queued=${Db.count("queued")} done=${Db.count("done")} skipped=${Db.count("skipped")} failed=${Db.count("failed")} · library: videos=${Library.all.size} candidates=${Library.cand.size} dupSets=${Library.dups.size}")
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
