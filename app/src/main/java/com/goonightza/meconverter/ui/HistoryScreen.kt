package com.goonightza.meconverter.ui

import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
    var done by remember { mutableStateOf<List<Item>>(emptyList()) }
    var refresh by remember { mutableIntStateOf(0) }
    // totals of everything ever converted: they stay when entries are taken out of History
    var savedAll by remember { mutableLongStateOf(0L) }; var countAll by remember { mutableIntStateOf(0) }
    LaunchedEffect(tick, refresh) { withContext(Dispatchers.IO) { done = Db.history(); savedAll = Db.savedBytes(); countAll = Db.count("done") } }
    val origs = done.filter { it.origTrashed == 0 && it.mediaId > 0 }
    val measuring = origs.filter { it.vmaf == -1.0 }
    // picture-only files keep their originals (the only place their sound is), and so do files whose quality came out low
    val canTrash = (origs - measuring.toSet()).filter { i -> !com.goonightza.meconverter.engine.Over.dec(i.over).o.mute && !(i.vmaf > 0 && i.vmaf < Prefs.quality - 8) }
    // entries still at work (quality being measured, original waiting to be trashed or replaced) stay until that is done
    fun busy(i: Item) = i.vmaf == -1.0 || i.origTrashed == 2 || i.origTrashed == 3
    var sel by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var askClear by remember { mutableStateOf(false) }
    var askRemove by remember { mutableStateOf(false) }
    fun forget(ids: Collection<Long>) { com.goonightza.meconverter.core.appScope.launchSafe("history.forget") { Db.forgetIds(ids); com.goonightza.meconverter.core.Diag.count("history.forget"); sel = emptySet(); refresh++; Jobs.tick++ } }
    fun hide(ids: Collection<Long>) { com.goonightza.meconverter.core.appScope.launchSafe("history.hide") { Db.hide(ids); sel = emptySet(); refresh++; Jobs.tick++ } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            if (sel.isEmpty()) Header(t("ประวัติ", "History")) {
                if (done.isNotEmpty()) IconBtn(Ic.trash, t("ล้างประวัติ", "Clear history")) { askClear = true }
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
                if (measuring.isNotEmpty()) Txt(t("${measuring.size} ไฟล์กำลังวัดคุณภาพ ต้นฉบับยังต้องใช้", "${measuring.size} files are being measured; their originals are still needed"), 12, MUT)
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
        if (done.isEmpty()) item { Txt(t("ยังไม่มีไฟล์ที่บีบเสร็จ", "Nothing converted yet"), 14, MUT, modifier = Modifier.padding(20.dp)) }
        else if (sel.isEmpty()) item { Txt(t("กดค้างที่รายการเพื่อลบออกจากประวัติ หรือให้แอปลืมเพื่อบีบใหม่ (วิดีโอไม่ถูกลบ)", "Long-press an entry to remove it from History, or to let the app convert it again (videos are not deleted)"), 12, MUT, modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 4.dp)) }
        items(done, key = { it.id }) { item ->
            val on = item.id in sel
            Box(Modifier.fillMaxWidth().background(if (on) ACBG else Color.Transparent)
                .combinedClickable(
                    onClick = { if (sel.isEmpty()) act.go(Scr.Compare(item.id)) else if (!busy(item)) sel = if (on) sel - item.id else sel + item.id },
                    onLongClick = { if (!busy(item)) sel = sel + item.id })) { ItemRow(item, null) }
        }
    }
    if (askRemove) androidx.compose.material3.AlertDialog(onDismissRequest = { askRemove = false }, containerColor = CARD,
        title = { Txt(t("ลบ ${sel.size} รายการ", "Remove ${sel.size} entries"), 18, w = FontWeight.Bold) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Txt(t("วิดีโอทุกไฟล์ยังอยู่ที่เดิม", "All videos stay where they are"), 14, SUB)
            RadioRow(t("ซ่อนจากประวัติ", "Hide from History"), t("แอปยังจำ ไม่บีบไฟล์เหล่านี้ซ้ำ", "The app still remembers them and won't convert them again"), false) { askRemove = false; hide(sel) }
            RadioRow(t("ลบและลืมไฟล์นี้", "Remove and forget"), t("กลับไปอยู่ในรายการบีบได้ บีบใหม่ได้ (เช่น เพื่อทดสอบ)", "They go back to the list to convert and can be converted again (e.g. to test)"), false) { askRemove = false; forget(sel) }
        } },
        confirmButton = {},
        dismissButton = { androidx.compose.material3.TextButton(onClick = { askRemove = false }) { Txt(t("ยกเลิก", "Cancel"), 14, SUB) } })
    if (askClear) androidx.compose.material3.AlertDialog(onDismissRequest = { askClear = false }, containerColor = CARD,
        title = { Txt(t("ล้างประวัติ", "Clear history"), 18, w = FontWeight.Bold) },
        text = { Txt(t("ลบรายการออกจากประวัติทั้งหมด วิดีโอทุกไฟล์ยังอยู่ที่เดิม และแอปยังจำไว้ว่าบีบไฟล์ไหนไปแล้ว" +
            (done.count { busy(it) }.let { if (it > 0) " · $it รายการที่ยังทำงานไม่จบจะเก็บไว้ก่อน" else "" }),
            "Removes every entry from History. All videos stay where they are, and the app still remembers what it converted" +
            (done.count { busy(it) }.let { if (it > 0) " · $it entries still at work are kept for now" else "" })), 14, SUB) },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { askClear = false; hide(done.filter { !busy(it) }.map { it.id }) }) { Txt(t("ล้าง", "Clear"), 14, WARNINK) } },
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
        withContext(Dispatchers.IO) {
            val at = it.durMs / 2
            if (it.origTrashed == 0) a = frame(ctx, Uri.parse(it.uri), at)
            if (it.outUri.isNotEmpty()) b = frame(ctx, Uri.parse(it.outUri), at)
        }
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
