package com.goonightza.meconverter.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
    val ctx = LocalContext.current
    var media by remember { mutableStateOf(com.goonightza.meconverter.engine.Originals.canSilent(ctx)) }
    var free by remember { mutableStateOf(batteryFree(ctx)) }
    var askSound by remember { mutableStateOf(false) }
    var askReplace by remember { mutableStateOf(false) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) { media = com.goonightza.meconverter.engine.Originals.canSilent(ctx); free = batteryFree(ctx) } }
        owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
    }
    var destOpen by remember { mutableStateOf(false) }; var aiOpen by remember { mutableStateOf(false) }; var about by remember { mutableStateOf(false) }
    fun rescan() { appScope.launchSafe("rescan") { Library.scan(appCtxSafe()) } }
    // 3.23: four groups, one line each; a warning at the top only while something needs the user
    Column(Modifier.fillMaxSize()) {
        Header(t("ตั้งค่า", "Settings"))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!free) Notice(t("ระบบประหยัดแบตอาจปิดแอประหว่างบีบ", "Battery saving may close the app mid-run")) { askBattery(ctx) }
            if (Prefs.autoTrash) Txt(t("ก่อนเริ่มคิว Android จะถามครั้งเดียวว่าให้แอปแก้ไขวิดีโอในคิวได้ไหม กดอนุญาต แล้วต้นฉบับจะถูกแทนที่ให้แม้ปิดจอ", "Before the queue starts Android asks once whether the app may change the videos in it: say yes, and originals are replaced even with the screen off"), 12, MUT)
            if (Prefs.autoTrash && !media && Build.VERSION.SDK_INT >= 31) Notice(t("อนุญาตจัดการสื่อ แล้วแอปจะแทนที่ต้นฉบับให้โดยไม่ต้องถามทุกครั้ง", "Allow media management and originals are replaced without asking each time")) { act.manageMedia() }

            Group(t("คุณภาพและขนาด", "Quality and size"))
            Card(pad = 14.dp) {
                QualityPicker(Prefs.quality) { Prefs.set("quality", it) }
                Divider1()
                Txt(t("ความละเอียดสูงสุด", "Largest resolution"), 14, w = FontWeight.Medium)
                ChipRow { listOf(480, 720, 1080, 1440, 4320).forEach { r -> Opt(if (r == 4320) t("คงเดิม", "Keep") else "${r}p", Prefs.maxShort == r) { Prefs.set("maxShort", r); rescan() } } }
                Divider1()
                SwitchRow(t("แปลง HDR เป็นภาพปกติ", "Turn HDR into normal video"), "", Prefs.hdrSdr) { Prefs.set("hdrSdr", it) }
                Divider1()
                SwitchRow(t("ตัดเสียงออกทุกไฟล์", "Leave the sound out of every file"), if (!Prefs.muteAll || !Prefs.autoTrash) "" else if (Prefs.muteGone) t("ต้นฉบับถูกแทนที่ด้วย เสียงจะหายถาวร", "Originals are replaced too: their sound is gone for good") else t("ต้นฉบับของไฟล์เหล่านี้จะไม่ถูกลบเอง", "Their originals are never deleted by themselves"), Prefs.muteAll) {
                    Prefs.set("muteAll", it); Prefs.set("muteGone", false); rescan(); if (it && Prefs.autoTrash) askSound = true }
                if (askSound) androidx.compose.material3.AlertDialog(onDismissRequest = { askSound = false }, containerColor = CARD,
                    title = { Txt(t("แทนที่ต้นฉบับทั้งที่ตัดเสียง?", "Replace originals without sound?"), 17, w = FontWeight.SemiBold) },
                    text = { Txt(t("ตอนนี้ตั้งให้แทนที่ต้นฉบับ ถ้ายืนยัน เสียงของทุกวิดีโอที่บีบจะหายถาวร", "Originals are set to be replaced. If you say yes, the sound of every video converted is gone for good"), 14, SUB) },
                    confirmButton = { Ghost(t("ยืนยัน · ไม่เอาเสียง", "Yes · no sound"), color = WARNINK) { askSound = false; Prefs.set("muteGone", true) } },
                    dismissButton = { Ghost(t("เก็บต้นฉบับไว้", "Keep the originals")) { askSound = false } })
            }

            Group(t("เมื่อบีบเสร็จ", "When a file is done"))
            Card(pad = 14.dp) {
                GoRow(t("ต้นฉบับ", "The original"), when (Dest.fromPrefs()) { Dest.FOLDER -> t("เก็บทั้งคู่ · ", "Keep both · ") + Prefs.treeName; Dest.REPLACE_TRASH -> t("แทนที่ · ต้นฉบับไปถังขยะ", "Replace · original to the trash")
                    Dest.REPLACE_DELETE -> t("แทนที่ · ลบต้นฉบับถาวร", "Replace · original deleted for good"); else -> t("เก็บไว้ทั้งคู่", "Both are kept") }, arrow = if (destOpen) Ic.up else Ic.down) { destOpen = !destOpen }
                if (destOpen) {
                    DestPicker(Dest.fromPrefs(), muted = Prefs.muteAll, all = true, onFolder = { act.pickFolder() }) { d, soundless ->
                        // the question about the sound has said "for good" already: not asked twice
                        if (soundless) { Dest.setPrefs(d); Prefs.set("muteGone", true); com.goonightza.meconverter.core.Diag.count("replace.turned_on_mute"); if (!media && Build.VERSION.SDK_INT >= 31) act.manageMedia() }
                        else when (d) {
                            Dest.REPLACE_DELETE -> if (Dest.fromPrefs() != d) askReplace = true
                            Dest.FOLDER -> { Dest.setPrefs(d); if (Prefs.tree.isEmpty()) act.pickFolder() }
                            Dest.REPLACE_TRASH -> { Dest.setPrefs(d); if (!media && Build.VERSION.SDK_INT >= 31) act.manageMedia() }
                            else -> Dest.setPrefs(d)
                        } }
                    Txt(t("ไฟล์ที่ตรวจไม่ผ่านหรือตรวจไม่ครบ จะเก็บต้นฉบับไว้เสมอ เหตุผลอยู่ในประวัติ", "The original is always kept when a check failed or could not be done; History says why"), 12, MUT)
                }
                if (askReplace) androidx.compose.material3.AlertDialog(onDismissRequest = { askReplace = false }, containerColor = CARD,
                    title = { Txt(t("ลบต้นฉบับถาวร?", "Delete originals for good?"), 17, w = FontWeight.SemiBold) },
                    text = { Txt(t("ต้นฉบับจะถูกลบถาวรหลังไฟล์ใหม่ผ่านการตรวจครบ จากนั้นไฟล์ใหม่จะใช้ชื่อและที่อยู่เดิม · กู้คืนไม่ได้ ไม่เข้าถังขยะ · ไฟล์ที่ตัดเสียงออกจะเก็บต้นฉบับไว้เสมอ",
                        "Each original is deleted for good once its new file passed every check; the new file then takes its name and place · this cannot be undone, nothing goes to the trash · picture-only files always keep their original"), 14, SUB) },
                    confirmButton = { Ghost(t("ลบถาวร", "Delete for good"), color = WARNINK) { askReplace = false; Dest.setPrefs(Dest.REPLACE_DELETE)
                        com.goonightza.meconverter.core.Diag.count("replace.turned_on"); if (!media && Build.VERSION.SDK_INT >= 31) act.manageMedia() } },
                    dismissButton = { Ghost(t("ยกเลิก", "Cancel")) { askReplace = false } })
            }

            Group(t("การทำงาน", "Running"))
            Card(pad = 14.dp) {
                SwitchRow(t("บีบวิดีโอใหม่อัตโนมัติ", "Convert new videos by themselves"), "", Prefs.autoNew) {
                    // only videos added from now on (the ones already here are Home's)
                    if (it) Library.seenNew()
                    Prefs.set("autoNew", it); com.goonightza.meconverter.engine.NewVideos.schedule(appCtxSafe()) }
                Divider1()
                SwitchRow(t("ทำเฉพาะตอนชาร์จ", "Only while charging"), "", Prefs.chargingOnly) { Prefs.set("chargingOnly", it) }
                Divider1()
                Txt(t("พักเมื่อแบตต่ำกว่า (ไม่ได้ชาร์จ)", "Rest when the battery is below (not charging)"), 14, w = FontWeight.Medium)
                ChipRow { listOf(20, 10, 0).forEach { v -> Opt(if (v == 0) t("ไม่พัก", "Never") else "$v%", Prefs.batLow == v) { Prefs.set("batLow", v) } } }
                if (Build.MANUFACTURER.lowercase() in listOf("oneplus", "oppo", "realme")) { Divider1()
                    GoRow(t("อนุญาตกิจกรรมเบื้องหลัง", "Allow background activity"), t("ข้อมูลแอป → การใช้แบตเตอรี่", "App info → Battery usage")) { appInfo(ctx) } }
            }

            Group(t("แอป", "App"))
            Card(pad = 14.dp) {
                GoRow(t("AI บนเครื่องนี้", "The AI on this phone"), t("เรียนรู้จากไฟล์ที่บีบแล้ว · ดูสิ่งที่ตัดสินใจเอง", "Learns from every file · see what it decided"), arrow = if (aiOpen) Ic.up else Ic.down) { aiOpen = !aiOpen }
                if (aiOpen) {
                    var reset by remember { mutableStateOf(false) }; var tickAi by remember { mutableStateOf(0) }
                    key(tickAi) { com.goonightza.meconverter.engine.Checks.summary().forEach { Txt("· $it", 13, SUB) } }
                    Ghost(t("เริ่มเรียนรู้ใหม่", "Start these decisions over"), Ic.refresh, modifier = Modifier.fillMaxWidth()) { reset = true }
                    if (reset) androidx.compose.material3.AlertDialog(onDismissRequest = { reset = false }, containerColor = CARD,
                        title = { Txt(t("เริ่มเรียนรู้ใหม่?", "Start over?"), 17, w = FontWeight.SemiBold) },
                        text = { Txt(t("งานตรวจทุกอย่างกลับมาเปิด และ AI จะเก็บสถิติใหม่ · ค่าคุณภาพที่เรียนรู้ไว้ยังอยู่", "Every check comes back on and the AI counts again · the quality it learned stays"), 14, SUB) },
                        confirmButton = { Ghost(t("เริ่มใหม่", "Start over"), color = AC) { com.goonightza.meconverter.engine.Checks.reset(); reset = false; tickAi++ } },
                        dismissButton = { Ghost(t("ยกเลิก", "Cancel")) { reset = false } })
                }
                Divider1()
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Txt(t("ภาษา", "Language"), 14, w = FontWeight.Medium, modifier = Modifier.weight(1f))
                    Opt("ไทย", Prefs.lang == "th") { Prefs.set("lang", "th") }; Opt("English", Prefs.lang == "en") { Prefs.set("lang", "en") }
                }
                Divider1()
                GoRow(t("วินิจฉัยปัญหา", "Diagnostics")) { act.go(Scr.Diag) }
                Divider1()
                GoRow(t("เกี่ยวกับ", "About"), right = BuildConfig.VERSION_NAME, arrow = if (about) Ic.up else Ic.down) { about = !about }
                if (about) Txt("MeConverter ${BuildConfig.VERSION_NAME} · ${Ff.version()}\n" + t("ทุกอย่างทำในเครื่อง แอปไม่มีสิทธิ์ใช้อินเทอร์เน็ต\nใช้ Media3 (Apache 2.0), FFmpeg (LGPL 2.1), Opus (BSD), dav1d (BSD) และ libvmaf (BSD-2-Clause-Patent) · ซอร์สโค้ดและสคริปต์บิลด์อยู่ที่ github.com/goonightza-coder/MeConverter",
                    "Everything happens on the phone; the app has no internet permission\nUses Media3 (Apache 2.0), FFmpeg (LGPL 2.1), Opus (BSD), dav1d (BSD) and libvmaf (BSD-2-Clause-Patent) · source and build script at github.com/goonightza-coder/MeConverter"), 12, MUT)
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable private fun Group(name: String) = Txt(name, 13, MUT, modifier = Modifier.padding(start = 4.dp, top = 8.dp))

/** Something the user has to allow; gone once it is. */
@Composable private fun Notice(text: String, onAllow: () -> Unit) =
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(WARNBG).border(1.dp, androidx.compose.ui.graphics.Color(0xFF4A3820), RoundedCornerShape(14.dp)).padding(start = 14.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Txt(text, 13, WARNINK, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
        Txt(t("อนุญาต", "Allow"), 14, AC, FontWeight.SemiBold, Modifier.clickable(role = Role.Button, onClick = onAllow).padding(horizontal = 8.dp, vertical = 12.dp)) }

@OptIn(ExperimentalLayoutApi::class)
@Composable fun ChipRow(content: @Composable () -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }

private fun appCtxSafe(): Context = com.goonightza.meconverter.core.appCtx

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
                // 3.33: only copies whose kept file is still there, right now
                appScope.launchSafe("dups") { fun there(u: android.net.Uri) = !com.goonightza.meconverter.engine.Originals.isTrashed(ctx, u) && try { ctx.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize > 0 } ?: false } catch (_: Throwable) { false }
                    val l = groups.filter { it.isNotEmpty() && there(it[0].uri) }.flatMap { it.drop(1) }
                    if (l.isEmpty()) { Library.scan(ctx); return@launchSafe }
                    withContext(Dispatchers.Main) { act.trash(l.map { it.uri }) { ok -> if (ok) { Diag.count("dups.trashed", l.size); appScope.launchSafe("rescan") { Library.scan(ctx) } } } } }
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
            com.goonightza.meconverter.engine.Learn.summary() + "\nbackground allowed: ${batteryFree(ctx)} · ${Build.MANUFACTURER}" + "\nqueue: running=${Db.count("running")} queued=${Db.count("queued")} done=${Db.count("done")} skipped=${Db.count("skipped")} failed=${Db.count("failed")} · library: videos=${Library.all.size} candidates=${Library.cand.size} dupSets=${Library.dups.size}" +
            "\nqueue now: ${when { com.goonightza.meconverter.engine.Jobs.paused -> "paused"; !com.goonightza.meconverter.engine.Jobs.running -> "not running"; com.goonightza.meconverter.engine.Jobs.waiting.isNotEmpty() -> "waits: ${com.goonightza.meconverter.engine.Jobs.waiting}"; else -> "${com.goonightza.meconverter.engine.Jobs.stage}" }} · battery ${ctx.getSystemService(android.os.BatteryManager::class.java).let { "${it.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)} %${if (it.isCharging) ", charging" else ""}" }}\nqueue log: ${com.goonightza.meconverter.engine.QueueLog.report()}")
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
