package com.goonightza.meconverter.ui

import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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

@Composable
fun HistoryScreen(act: Act) {
    val tick = Jobs.tick
    var done by remember { mutableStateOf<List<Item>>(emptyList()) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(tick, refresh) { done = withContext(Dispatchers.IO) { Db.done() } }
    val origs = done.filter { it.origTrashed == 0 && it.mediaId > 0 }
    val needNight = if (Prefs.night) origs.filter { it.nightDone == 0 && it.mode != "small" } else emptyList()
    val canTrash = origs - needNight.toSet()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item { Header(t("ประวัติ", "History")) }
        item {
            Card(Modifier.padding(horizontal = 20.dp)) {
                Txt(t("ได้พื้นที่คืนแล้ว", "Space freed"), 14, MUT)
                Txt(mb(done.sumOf { it.size - it.outSize }), 36, AC, FontWeight.Bold)
                Txt(t("${done.size} ไฟล์ · ต้นฉบับยังอยู่ ${origs.size} ไฟล์ (${mb(origs.sumOf { it.size })})", "${done.size} files · ${origs.size} originals still kept (${mb(origs.sumOf { it.size })})"), 13, SUB)
                if (needNight.isNotEmpty()) Txt(t("${needNight.size} ไฟล์รอรอบกลางคืน จึงยังเก็บต้นฉบับไว้", "${needNight.size} files wait for the night pass, so their originals stay"), 12, MUT)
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
        items(done, key = { it.id }) { ItemRow(it) { act.go(Scr.Compare(it.id)) } }
    }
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
                .semantics { contentDescription = t("ภาพเทียบต้นฉบับกับไฟล์ใหม่", "Original and new file compared") }
                .drawWithContent { drawContent(); if (a != null && b != null) drawLine(INK, Offset(size.width * pos, 0f), Offset(size.width * pos, size.height), 2.dp.toPx()) }) {
                b?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                a?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize().drawWithContent { clipRect(right = size.width * pos) { this@drawWithContent.drawContent() } }, contentScale = ContentScale.Fit) }
                Box(Modifier.padding(12.dp).clip(RoundedCornerShape(999.dp)).background(BG).padding(horizontal = 10.dp, vertical = 4.dp)) { Txt(t("ต้นฉบับ · ", "Original · ") + mb(it.size), 12) }
                Box(Modifier.align(Alignment.TopEnd).padding(12.dp).clip(RoundedCornerShape(999.dp)).background(AC).padding(horizontal = 10.dp, vertical = 4.dp)) { Txt(t("ใหม่ · ", "New · ") + mb(it.outSize), 12, BG, FontWeight.SemiBold) }
                if (a == null && it.origTrashed == 1) Txt(t("ต้นฉบับอยู่ในถังขยะแล้ว", "Original is in the trash"), 12, MUT, modifier = Modifier.align(Alignment.BottomStart).padding(12.dp))
            }
            if (a != null && b != null) Row(verticalAlignment = Alignment.CenterVertically) {
                Txt(t("เลื่อนเทียบ", "Compare"), 12, MUT)
                Slider(pos, { p -> pos = p.coerceIn(0.02f, 0.98f) }, Modifier.weight(1f).padding(start = 10.dp), colors = SliderDefaults.colors(thumbColor = AC, activeTrackColor = AC, inactiveTrackColor = LINE))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Stat(t("ขนาด", "Size"), "−${((1 - it.outSize.toDouble() / it.size.coerceAtLeast(1)) * 100).toInt()}%", Modifier.weight(1f))
                Stat(t("คุณภาพ (VMAF)", "Quality (VMAF)"), if (it.vmaf > 0) String.format(Locale.US, "%.1f", it.vmaf) else "–", Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Stat(t("ความละเอียด", "Resolution"), "${res(it.srcW, it.srcH) ?: "?"} → ${res(it.outW, it.outH) ?: "?"}", Modifier.weight(1f))
                Stat(t("รูปแบบ", "Format"), it.outCodec.ifEmpty { "?" } + if (it.crf > 0) " · CRF ${it.crf}" else "", Modifier.weight(1f))
            }
            Card(bg = ACBG, line = ACLINE, pad = 14.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { Ico(Ic.check, 18.dp, AC)
                    Txt(t("ตรวจไฟล์ใหม่แล้ว: เปิดได้บนเครื่องนี้ ความยาวตรงกัน มีเสียงครบ วันที่ถ่ายยังอยู่", "New file checked: plays on this phone, same length, sound kept, date kept"), 12, ACINK) }
            }
            Ghost(t("เปิดดูไฟล์ใหม่", "Open the new file"), Ic.play, modifier = Modifier.fillMaxWidth()) {
                try { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(it.outUri), "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                catch (_: Throwable) { act.toast(t("ไม่มีแอปเปิดวิดีโอ", "No app to play videos")) }
            }
            if (it.origTrashed == 1 && it.mediaId > 0 && Build.VERSION.SDK_INT >= 30) Ghost(t("กู้คืนต้นฉบับจากถังขยะ", "Restore the original from the trash"), Ic.refresh, modifier = Modifier.fillMaxWidth()) {
                act.restore(listOf(Uri.parse(it.uri))) { ok -> if (ok && !com.goonightza.meconverter.engine.Originals.isTrashed(ctx, Uri.parse(it.uri))) { Db.save(it.copy(origTrashed = 0)); item = it.copy(origTrashed = 0) } }
            }
            if (it.origTrashed == 0 && it.mediaId > 0 && Build.VERSION.SDK_INT >= 30) {
                val waitNight = Prefs.night && it.nightDone == 0 && it.mode != "small"
                if (waitNight) Txt(t("รอบกลางคืนยังต้องใช้ต้นฉบับของไฟล์นี้", "The night pass still needs this original"), 12, MUT)
                Primary(t("ใช้ไฟล์ใหม่ · ย้ายต้นฉบับไปถังขยะ", "Use the new file · original to trash"), enabled = !waitNight) {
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
