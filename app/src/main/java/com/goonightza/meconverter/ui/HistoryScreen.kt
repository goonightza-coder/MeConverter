package com.goonightza.meconverter.ui

import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.mb
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.engine.Jobs
import com.goonightza.meconverter.core.launchSafe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun HistoryScreen(act: Act) {
    val tick = Jobs.tick
    var all by remember { mutableStateOf<List<Item>>(emptyList()) }
    var tab by remember { mutableIntStateOf(0) }   // 0 all, 1 done, 2 skipped, 3 failed
    val done = all.filter { it.status == "done" }
    var refresh by remember { mutableIntStateOf(0) }
    // totals of everything ever converted: they stay when entries are taken out of History
    var savedAll by remember { mutableLongStateOf(0L) }; var countAll by remember { mutableIntStateOf(0) }
    // read in the background, handed to the screen on the main thread (3.18: written from the background while the list
    // was being drawn, it crashed with "Index 3, size 3" after two entries were deleted)
    var qaLeft by remember { mutableIntStateOf(0) }   // still in the queue: their quality is being checked (3.22)
    LaunchedEffect(tick, refresh) { qaLeft = withContext(Dispatchers.IO) { Db.qaCount() }
        val r = withContext(Dispatchers.IO) { Triple(Db.finished(), Db.savedBytes(), Db.count("done")) }
        all = r.first; savedAll = r.second; countAll = r.third }
    val origs = done.filter { it.origTrashed == 0 && it.mediaId > 0 }
    val measuring = origs.filter { it.vmaf == -1.0 }
    // picture-only files keep their originals (the only place their sound is), and so do files whose quality came out low
    val canTrash = (origs - measuring.toSet()).filter { i -> !com.goonightza.meconverter.engine.Over.dec(i.over).o.mute && !(i.vmaf > 0 && i.vmaf < com.goonightza.meconverter.engine.Over.dec(i.over).q() - 8) }
    // entries still at work (quality being measured, original waiting to be trashed or replaced) stay until that is done
    fun busy(i: Item) = i.vmaf == -1.0 || i.origTrashed == 2 || i.origTrashed == 3
    var sel by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var askClear by remember { mutableStateOf(false) }
    var askRemove by remember { mutableStateOf(false) }
    fun hide(ids: Collection<Long>) { com.goonightza.meconverter.core.appScope.launchSafe("history.hide") { Db.hide(ids); sel = emptySet(); refresh++; Jobs.tick++ } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            if (sel.isEmpty()) Header(t("ประวัติ", "History")) {
                if (all.isNotEmpty()) IconBtn(Ic.trash, t("ล้างประวัติ", "Clear history")) { askClear = true }
            } else Header(t("เลือกแล้ว ${sel.size} รายการ", "${sel.size} selected")) {
                Ghost(t("ยกเลิก", "Cancel")) { sel = emptySet() }
                Primary(t("ลบ", "Remove"), Ic.trash, modifier = Modifier.width(104.dp)) { askRemove = true }
            }
        }
        item {
            Card(Modifier.padding(horizontal = 20.dp)) {
                Txt(t("ได้พื้นที่คืนแล้ว", "Space freed"), 14, MUT)
                Txt(mb(savedAll), 36, AC, FontWeight.Bold)
                Txt(t("$countAll ไฟล์ · ต้นฉบับยังอยู่ ${origs.size} ไฟล์ (${mb(origs.sumOf { it.size })})", "$countAll files · ${origs.size} originals still kept (${mb(origs.sumOf { it.size })})"), 13, SUB)
                if (qaLeft > 0) Txt(t("อีก $qaLeft ไฟล์กำลังตรวจคุณภาพ · ดูในหน้าคิวงาน", "$qaLeft more are having their quality checked · see Queue"), 12, MUT, modifier = Modifier.clickable { act.go(Scr.Queue) })
                val q = done.filter { it.vmaf > 0 }
                if (q.isNotEmpty()) Txt(t("คุณภาพเฉลี่ย VMAF %.1f (เป้าหมาย ${Prefs.quality}) จาก ${q.size} ไฟล์", "Average quality VMAF %.1f (target ${Prefs.quality}) over ${q.size} files").format(Locale.US, q.map { it.vmaf }.average()), 12, ACINK)
                if (canTrash.isNotEmpty() && Build.VERSION.SDK_INT >= 30)
                    Primary(t("ย้ายต้นฉบับ ${canTrash.size} ไฟล์ไปถังขยะ", "Move ${canTrash.size} originals to trash"), Ic.trash) {
                        act.trash(canTrash.map { Uri.parse(it.uri) }) { ok -> if (ok) { canTrash.forEach { Db.save(it.copy(origTrashed = 1)) }; refresh++ } }
                    }
                if (canTrash.isNotEmpty()) Txt(t("ไฟล์ในถังขยะกู้คืนได้ภายใน 30 วัน", "Files in the trash can be restored for 30 days"), 12, MUT)
                // originals in the trash (moved by the app) can come back within Android's 30 days
                val back = done.filter { it.origTrashed == 1 && System.currentTimeMillis() - it.ts < 30L * 86_400_000 }
                if (back.isNotEmpty() && Build.VERSION.SDK_INT >= 30) Ghost(t("กู้คืนต้นฉบับ ${back.size} ไฟล์จากถังขยะ", "Restore ${back.size} originals from the trash"), Ic.refresh, modifier = Modifier.fillMaxWidth()) {
                    act.restore(back.map { Uri.parse(it.uri) }) { ok -> if (ok) com.goonightza.meconverter.core.appScope.launchSafe("restore") { back.forEach { b -> if (!com.goonightza.meconverter.engine.Originals.isTrashed(appCtx(), Uri.parse(b.uri))) Db.save(b.copy(origTrashed = 0)) }; refresh++ } }
                }
            }
        }
        val skipped = all.filter { it.status == "skipped" || it.status == "dup" }; val failed = all.filter { it.status == "failed" }
        val shown = when (tab) { 1 -> done; 2 -> skipped; 3 -> failed; else -> all }
        if (all.isNotEmpty()) item {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                MiniChip(t("ทั้งหมด ${all.size}", "All ${all.size}"), tab == 0) { tab = 0 }
                MiniChip(t("เสร็จ ${done.size}", "Done ${done.size}"), tab == 1) { tab = 1 }
                MiniChip(t("ข้าม ${skipped.size}", "Skipped ${skipped.size}"), tab == 2) { tab = 2 }
                MiniChip(t("ไม่สำเร็จ ${failed.size}", "Failed ${failed.size}"), tab == 3) { tab = 3 }
            }
        }
        if (shown.isEmpty()) item { Txt(if (all.isEmpty()) t("ยังไม่มีไฟล์ที่บีบเสร็จ", "Nothing converted yet") else t("ไม่มีรายการ", "Nothing here"), 14, MUT, modifier = Modifier.padding(20.dp)) }
        else if (sel.isEmpty()) item { Txt(t("กดค้างที่รายการเพื่อลบออกจากประวัติ หรือให้แอปลืมเพื่อบีบใหม่ (วิดีโอไม่ถูกลบ)", "Long-press an entry to remove it from History, or to let the app convert it again (videos are not deleted)"), 12, MUT, modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 4.dp)) }
        items(shown, key = { it.id }) { item ->
            val on = item.id in sel
            // skipped as converted before: convert again; failed: try again; other skips open the analysis screen
            val again: (() -> Unit)? = if (sel.isNotEmpty()) null else when {
                com.goonightza.meconverter.engine.Library.convertedBefore(item) -> ({ com.goonightza.meconverter.core.appScope.launchSafe("again") {
                    com.goonightza.meconverter.engine.Library.again(item); Jobs.tick++; withContext(Dispatchers.Main) { act.startQueue() } } })
                item.status == "failed" && item.origTrashed == 0 -> ({ com.goonightza.meconverter.core.appScope.launchSafe("retry") {
                    Db.save(item.copy(status = "queued", reason = "", ts = System.currentTimeMillis(), prio = Long.MAX_VALUE / 4)); com.goonightza.meconverter.core.Diag.count("retry")
                    Jobs.tick++; withContext(Dispatchers.Main) { act.startQueue() } } })
                else -> null
            }
            Box(Modifier.fillMaxWidth().background(if (on) ACBG else Color.Transparent)
                .combinedClickable(
                    onClick = { if (sel.isEmpty()) { if (item.status == "done") act.go(Scr.Compare(item.id)) else if (item.origTrashed == 0 && item.uri.isNotEmpty()) act.go(Scr.Analysis(Uri.parse(item.uri))) }
                        else if (!busy(item)) sel = if (on) sel - item.id else sel + item.id },
                    onLongClick = { if (!busy(item)) sel = sel + item.id })) { ItemRow(item, null, again, if (item.status == "failed") t("ลองใหม่", "Try again") else t("บีบอีกครั้ง", "Convert again"),
                        com.goonightza.meconverter.core.Prefs.string("ai_${item.id}", "")) }
        }
    }
    if (askRemove) RemoveDialog(all.filter { it.id in sel }, act, { askRemove = false }) { sel = emptySet(); refresh++ }
    if (askClear) androidx.compose.material3.AlertDialog(onDismissRequest = { askClear = false }, containerColor = CARD,
        title = { Txt(t("ล้างประวัติ", "Clear history"), 18, w = FontWeight.Bold) },
        text = { Txt(t("ลบรายการออกจากประวัติทั้งหมด วิดีโอทุกไฟล์ยังอยู่ที่เดิม และแอปยังจำไว้ว่าบีบไฟล์ไหนไปแล้ว" +
            (all.count { busy(it) }.let { if (it > 0) " · $it รายการที่ยังทำงานไม่จบจะเก็บไว้ก่อน" else "" }),
            "Removes every entry from History. All videos stay where they are, and the app still remembers what it converted" +
            (all.count { busy(it) }.let { if (it > 0) " · $it entries still at work are kept for now" else "" })), 14, SUB) },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { askClear = false; hide(all.filter { !busy(it) }.map { it.id }) }) { Txt(t("ล้าง", "Clear"), 14, WARNINK) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = { askClear = false }) { Txt(t("ยกเลิก", "Cancel"), 14, SUB) } })
}

private fun frame(ctx: android.content.Context, uri: Uri, atMs: Long): Bitmap? {
    val mr = MediaMetadataRetriever()
    return try { mr.setDataSource(ctx, uri); mr.getScaledFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 1080, 1080) }
    catch (_: Throwable) { null } finally { try { mr.release() } catch (_: Throwable) {} }
}

@Composable
fun CompareScreen(id: Long, act: Act, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var item by remember { mutableStateOf<Item?>(null) }
    var a by remember { mutableStateOf<Bitmap?>(null) }
    var b by remember { mutableStateOf<Bitmap?>(null) }
    var pos by remember { mutableFloatStateOf(0.5f) }
    LaunchedEffect(id) {
        val it = withContext(Dispatchers.IO) { Db.get(id) } ?: return@LaunchedEffect; item = it
        val at = it.durMs / 2
        val fa = withContext(Dispatchers.IO) { if (it.origTrashed == 0) frame(ctx, Uri.parse(it.uri), at) else null }
        val fb = withContext(Dispatchers.IO) { if (it.outUri.isNotEmpty()) frame(ctx, Uri.parse(it.outUri), at) else null }
        if (fa != null) a = fa; if (fb != null) b = fb
    }
    val it = item
    Column(Modifier.fillMaxSize()) {
        Header(t("เทียบก่อน–หลัง", "Before / after"), it?.name, onBack)
        if (it == null) return@Column
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 10).clip(RoundedCornerShape(18.dp)).background(Color(0xFF24324A))
                .pointerInput(Unit) { detectHorizontalDragGestures { ch, _ -> pos = (ch.position.x / size.width).coerceIn(0.02f, 0.98f) } }
                .pointerInput(Unit) { detectTapGestures(onDoubleTap = { _ -> if (it.origTrashed == 0) act.go(Scr.Full(it.id)) }) }
                .semantics { contentDescription = t("ภาพเทียบต้นฉบับกับไฟล์ใหม่", "Original and new file compared") }
                .drawWithContent { drawContent(); if (a != null && b != null) drawLine(INK, Offset(size.width * pos, 0f), Offset(size.width * pos, size.height), 2.dp.toPx()) }) {
                b?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                a?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize().drawWithContent { clipRect(right = size.width * pos) { this@drawWithContent.drawContent() } }, contentScale = ContentScale.Fit) }
                Box(Modifier.padding(12.dp).clip(RoundedCornerShape(999.dp)).background(BG).padding(horizontal = 10.dp, vertical = 4.dp)) { Txt(t("ต้นฉบับ · ", "Original · ") + mb(it.size), 12) }
                Box(Modifier.align(Alignment.TopEnd).padding(12.dp).clip(RoundedCornerShape(999.dp)).background(AC).padding(horizontal = 10.dp, vertical = 4.dp)) { Txt(t("ใหม่ · ", "New · ") + mb(it.outSize), 12, BG, FontWeight.SemiBold) }
                if (a == null && it.origTrashed >= 3) Txt(if (it.origTrashed == 5) t("ต้นฉบับถูกลบถาวรแล้ว", "Original deleted for good") else t("ต้นฉบับถูกแทนที่แล้ว (ลบถาวร)", "Original replaced (deleted for good)"), 12, MUT, modifier = Modifier.align(Alignment.Center))
                if (a == null && it.origTrashed == 1) Txt(t("ต้นฉบับอยู่ในถังขยะแล้ว", "Original is in the trash"), 12, MUT, modifier = Modifier.align(Alignment.BottomStart).padding(12.dp))
            }
            if (a != null && b != null) Row(verticalAlignment = Alignment.CenterVertically) {
                Txt(t("เลื่อนเทียบ", "Compare"), 12, MUT)
                Slider(pos, { p -> pos = p.coerceIn(0.02f, 0.98f) }, Modifier.weight(1f).padding(start = 10.dp), colors = SliderDefaults.colors(thumbColor = AC, activeTrackColor = AC, inactiveTrackColor = LINE))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Stat(t("ขนาด", "Size"), "−${((1 - it.outSize.toDouble() / it.size.coerceAtLeast(1)) * 100).toInt()}%", Modifier.weight(1f))
                Stat(t("คุณภาพ (VMAF)", "Quality (VMAF)"), when { it.vmaf > 0 -> String.format(Locale.US, "%.1f", it.vmaf); it.vmaf == -1.0 -> t("กำลังวัด…", "Measuring…"); else -> "–" }, Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Stat(t("ความละเอียด", "Resolution"), "${res(it.srcW, it.srcH) ?: "?"} → ${res(it.outW, it.outH) ?: "?"}", Modifier.weight(1f))
                Stat(t("รูปแบบ", "Format"), it.outCodec.ifEmpty { "?" } + if (it.crf > 0) " · ${it.crf} kbps" else "", Modifier.weight(1f))
            }
            Card(bg = ACBG, line = ACLINE, pad = 14.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { Ico(Ic.check, 18.dp, AC)
                    Txt(t("ตรวจไฟล์ใหม่แล้ว: เปิดได้บนเครื่องนี้ ความยาวตรงกัน มีเสียงครบ วันที่ถ่ายและตำแหน่งยังอยู่", "New file checked: plays on this phone, same length, sound kept, date and place kept"), 12, ACINK) }
            }
            if (it.origTrashed == 0) Primary(t("เล่นเทียบแบบเต็มจอ", "Play and compare full screen"), Ic.expand) { act.go(Scr.Full(it.id)) }
            Ghost(t("ส่งต่อไฟล์ใหม่", "Share the new file"), Ic.share, modifier = Modifier.fillMaxWidth()) { act.share(Uri.parse(it.outUri)) }
            Ghost(t("เปิดดูไฟล์ใหม่", "Open the new file"), Ic.play, modifier = Modifier.fillMaxWidth()) {
                try { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(it.outUri), "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                catch (_: Throwable) { act.toast(t("ไม่มีแอปเปิดวิดีโอ", "No app to play videos")) }
            }
            if (it.origTrashed == 1 && it.mediaId > 0 && Build.VERSION.SDK_INT >= 30) Ghost(t("กู้คืนต้นฉบับจากถังขยะ", "Restore the original from the trash"), Ic.refresh, modifier = Modifier.fillMaxWidth()) {
                act.restore(listOf(Uri.parse(it.uri))) { ok -> if (ok && !com.goonightza.meconverter.engine.Originals.isTrashed(ctx, Uri.parse(it.uri))) { Db.save(it.copy(origTrashed = 0)); item = it.copy(origTrashed = 0) } }
            }
            if (it.origTrashed == 0 && it.mediaId > 0 && Build.VERSION.SDK_INT >= 30) {
                Primary(t("ใช้ไฟล์ใหม่ · ย้ายต้นฉบับไปถังขยะ", "Use the new file · original to trash")) {
                    act.trash(listOf(Uri.parse(it.uri))) { ok -> if (ok) { Db.save(it.copy(origTrashed = 1)); item = it.copy(origTrashed = 1); a = null } }
                }
            }
            Ghost(t("เก็บไว้ทั้งสองไฟล์", "Keep both"), modifier = Modifier.fillMaxWidth(), onClick = onBack)
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable private fun Stat(label: String, v: String, m: Modifier) =
    Column(m.clip(RoundedCornerShape(14.dp)).background(CARD).padding(horizontal = 14.dp, vertical = 12.dp)) { Txt(label, 12, MUT, maxLines = 1); Txt(v, 16, INK, FontWeight.Bold, maxLines = 1) }

private fun appCtx() = com.goonightza.meconverter.core.appCtx

/**
 * Removing entries (History, the queue's recent list), 3.9: hide them, forget them (they can be converted again), or
 * delete files on the phone too: the new file, the original or both, to the trash or for good (Android asks first).
 * An original that is the only copy of something (the sound of a picture-only file, a file whose quality came out low)
 * is not offered; deleting the last copy of a video is said plainly.
 */
@Composable
fun RemoveDialog(items: List<Item>, act: Act, onDismiss: () -> Unit, onDone: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var device by remember { mutableStateOf(false) }
    var what by remember { mutableIntStateOf(0) }      // 0 new file, 1 original, 2 both
    var bin by remember { mutableStateOf(true) }        // to the trash (true) or for good
    // 3.10: a picture-only file's original can go too (said plainly below); one whose new file came out low stays
    fun origOk(i: Item) = i.mediaId > 0 && i.origTrashed == 0 && i.uri.isNotEmpty() && (i.status != "done" ||
        !(i.vmaf > 0 && i.vmaf < com.goonightza.meconverter.engine.Over.dec(i.over).q() - 8))
    fun soundless(i: Item) = i.status == "done" && com.goonightza.meconverter.engine.Over.dec(i.over).o.mute
    val outs = items.filter { it.outUri.isNotEmpty() && (what == 0 || what == 2) }
    val origs = items.filter { origOk(it) && (what == 1 || what == 2) }
    val kept = if (what == 0) 0 else items.count { !origOk(it) && it.origTrashed == 0 && it.mediaId > 0 }
    // after this, no copy of the video is left on the phone
    val lost = items.count { i -> val outGone = i.outUri.isEmpty() || i in outs; val origGone = i.origTrashed != 0 || i.mediaId <= 0 || i in origs
        outGone && origGone && (i in outs || i in origs) }
    fun close(ok: Boolean, apply: () -> Unit) { if (ok) com.goonightza.meconverter.core.appScope.launchSafe("remove.device") { apply(); Jobs.tick++ }; onDone(); onDismiss() }
    androidx.compose.material3.AlertDialog(onDismissRequest = onDismiss, containerColor = CARD,
        title = { Txt(t("ลบ ${items.size} รายการ", "Remove ${items.size} entries"), 18, w = FontWeight.Bold) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            RadioRow(t("ซ่อนจากประวัติ", "Hide from History"), t("ไฟล์ไม่ถูกลบ · แอปยังจำ ไม่บีบซ้ำ", "No file is deleted · the app won't convert them again"), false) {
                com.goonightza.meconverter.core.appScope.launchSafe("remove.hide") { Db.hide(items.map { it.id }); Jobs.tick++ }; onDone(); onDismiss() }
            RadioRow(t("ลบและลืมไฟล์นี้", "Remove and forget"), t("ไฟล์ไม่ถูกลบ · บีบใหม่ได้", "No file is deleted · they can be converted again"), false) {
                com.goonightza.meconverter.core.appScope.launchSafe("remove.forget") { Db.forgetIds(items.map { it.id }); com.goonightza.meconverter.core.Diag.count("history.forget"); Jobs.tick++ }; onDone(); onDismiss() }
            if (android.os.Build.VERSION.SDK_INT >= 30) RadioRow(t("ลบในเครื่องด้วย", "Delete on the phone too"), t("เลือกไฟล์และวิธีลบ", "Choose the files and how"), device, danger = true) { device = !device }
            if (device) Column(Modifier.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Txt(t("ลบไฟล์ไหน", "Which files"), 13, SUB, FontWeight.SemiBold)
                RadioRow(t("ไฟล์ที่บีบแล้ว", "The new files"), "", what == 0) { what = 0 }
                RadioRow(t("ต้นฉบับ", "The originals"), "", what == 1) { what = 1 }
                RadioRow(t("ทั้งสองไฟล์", "Both"), "", what == 2) { what = 2 }
                Txt(t("ลบอย่างไร", "How"), 13, SUB, FontWeight.SemiBold)
                RadioRow(t("ย้ายไปถังขยะ", "To the trash"), t("กู้คืนได้ภายใน 30 วัน", "Can be restored for 30 days"), bin) { bin = true }
                RadioRow(t("ลบถาวร", "Delete for good"), t("ได้พื้นที่คืนทันที · กู้คืนไม่ได้", "Space back now · no undo"), !bin, danger = true) { bin = false }
                if (kept > 0) Txt(t("ต้นฉบับ $kept ไฟล์จะไม่ถูกลบ: ไฟล์ใหม่คุณภาพต่ำ ต้นฉบับเป็นที่เดียวที่ยังครบ",
                    "$kept originals are kept: their new file came out low, so the original is the only full copy"), 12, MUT)
                origs.count { soundless(it) }.let { n -> if (n > 0) Txt(t("⚠ ต้นฉบับ $n ไฟล์เป็นที่เดียวที่มีเสียง เสียงจะหายถาวร", "⚠ $n originals are the only copy of their sound: it will be gone for good"), 13, WARNINK, FontWeight.SemiBold) }
                if (lost > 0) Txt(t("⚠ วิดีโอ $lost ไฟล์จะไม่เหลือในเครื่องเลย", "⚠ $lost videos will be gone from the phone completely"), 13, WARNINK, FontWeight.SemiBold)
                if (outs.isEmpty() && origs.isEmpty()) Txt(t("ไม่มีไฟล์ที่ลบได้ในรายการที่เลือก", "Nothing in the selection can be deleted this way"), 12, MUT)
            }
        } },
        confirmButton = { if (device && (outs.isNotEmpty() || origs.isNotEmpty())) androidx.compose.material3.TextButton(onClick = {
            val o = outs; val g = origs; val toBin = bin
            // 3.18: the app's own files go straight away (no system window: it hung on "Deleting videos…" on the
            // OnePlus 10T); originals still go through Android's window
            com.goonightza.meconverter.core.appScope.launchSafe("remove.own") {
                val gone = o.filter { i -> try { val u = Uri.parse(i.outUri)
                    if (u.authority == MediaStore.AUTHORITY) { if (toBin && android.os.Build.VERSION.SDK_INT >= 30)
                        ctx.contentResolver.update(u, android.content.ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }, null, null) > 0
                        else ctx.contentResolver.delete(u, null, null) > 0 }
                    else !toBin && android.provider.DocumentsContract.deleteDocument(ctx.contentResolver, u)
                } catch (e: Throwable) { com.goonightza.meconverter.core.CrashLog.record(e, "remove.own"); false } }.toSet()
                com.goonightza.meconverter.core.Diag.count("remove.own", gone.size)
                fun apply(origsGone: Boolean) {
                    items.forEach { i -> val now = Db.get(i.id) ?: i
                        val og = origsGone && i in g
                        Db.save(now.copy(outUri = if (i in gone) "" else now.outUri, origTrashed = if (og) (if (toBin) 1 else 5) else now.origTrashed))
                        // the new file gone, the original still here: the video can be converted again
                        if (i in gone && !og && i.origTrashed == 0 && i.mediaId > 0) Db.forget(i.fp) }
                    Db.hide(items.map { it.id }); com.goonightza.meconverter.core.Diag.count(if (toBin) "remove.trash" else "remove.delete"); Jobs.tick++
                }
                if (g.isEmpty()) { apply(false); withContext(Dispatchers.Main) { onDone(); onDismiss() } }
                else withContext(Dispatchers.Main) {
                    val uris = g.map { Uri.parse(it.uri) }
                    val done: (Boolean) -> Unit = { ok -> com.goonightza.meconverter.core.appScope.launchSafe("remove.apply") { apply(ok) }; onDone(); onDismiss() }
                    if (toBin) act.trash(uris, done)
                    else { val pi = com.goonightza.meconverter.engine.Library.deleteRequest(ctx, uris); if (pi != null) act.ask(pi, done) else done(false) }
                }
            }
        }) { Txt(t("ลบ", "Delete"), 14, WARNINK, FontWeight.SemiBold) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Txt(t("ยกเลิก", "Cancel"), 14, SUB) } })
}
