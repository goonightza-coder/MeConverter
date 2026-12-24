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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** What became of an original, in a word or two. */
private fun origText(i: Item) = when (i.origTrashed) { 0 -> if (i.mediaId <= 0) "" else if (i.status == "done" && com.goonightza.meconverter.engine.Dest.fromPrefs() >= com.goonightza.meconverter.engine.Dest.REPLACE_TRASH) com.goonightza.meconverter.engine.Originals.whyText(i).let { if (it.isEmpty()) t("ต้นฉบับยังอยู่", "original kept") else t("เก็บต้นฉบับไว้ · ", "original kept · ") + it } else t("ต้นฉบับยังอยู่", "original kept")
    1 -> if (com.goonightza.meconverter.engine.Over.dec(i.over).dest() >= com.goonightza.meconverter.engine.Dest.REPLACE_TRASH) t("แทนที่แล้ว (กู้ได้)", "replaced (restorable)") else t("ต้นฉบับในถังขยะ", "original in the trash")
    2, 3 -> t("รอย้ายต้นฉบับ", "original waiting to go"); 4 -> t("แทนที่แล้ว", "replaced"); else -> t("ลบต้นฉบับแล้ว", "original deleted") }
/** The average quality measured (3.23 on); files from before only have their weakest spot. */
private fun avgOf(i: Item): Double? = Prefs.string("vavg_${i.id}", "").toDoubleOrNull()?.takeIf { i.vmaf > 0 }
private fun day(ts: Long): String { val c = java.util.Calendar.getInstance(); val n = c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR)
    c.add(java.util.Calendar.DAY_OF_YEAR, -1); val y = c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR)
    c.timeInMillis = ts; val d = c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR)
    return when (d) { n -> t("วันนี้", "Today"); y -> t("เมื่อวาน", "Yesterday"); else -> java.text.SimpleDateFormat("d MMM", if (Prefs.lang == "en") Locale.ENGLISH else Locale("th")).format(java.util.Date(ts)) } }

/** History (3.23): by day, a picture for every file, its quality and what became of its original; several can be picked. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun HistoryScreen(act: Act) {
    val tick = Jobs.tick
    var all by remember { mutableStateOf<List<Item>>(emptyList()) }
    var tab by remember { mutableIntStateOf(0) }   // 0 all, 1 done, 2 skipped, 3 failed
    var refresh by remember { mutableIntStateOf(0) }
    // totals of everything ever converted: they stay when entries are taken out of History
    var savedAll by remember { mutableLongStateOf(0L) }; var countAll by remember { mutableIntStateOf(0) }
    // read in the background, handed to the screen on the main thread (3.18: written from the background while the list
    // was being drawn, it crashed with "Index 3, size 3" after two entries were deleted)
    LaunchedEffect(tick, refresh) {
        val r = withContext(Dispatchers.IO) { Triple(Db.finished(), Db.savedBytes(), Db.count("done")) }
        all = r.first; savedAll = r.second; countAll = r.third }
    val done = all.filter { it.status == "done" }
    // entries still at work (being checked, original waiting to be trashed or replaced) stay until that is done
    fun busy(i: Item) = i.vmaf == -1.0 || i.origTrashed == 2 || i.origTrashed == 3
    var picking by remember { mutableStateOf(false) }
    var sel by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var askClear by remember { mutableStateOf(false) }
    var askRemove by remember { mutableStateOf(false) }
    fun end() { picking = false; sel = emptySet() }
    androidx.activity.compose.BackHandler(picking) { end() }
    fun hide(ids: Collection<Long>) { com.goonightza.meconverter.core.appScope.launchSafe("history.hide") { Db.hide(ids); withContext(Dispatchers.Main) { end(); refresh++; Jobs.tick++ } } }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
            item { Header(t("ประวัติ", "History")) {
                if (picking) Txt(t("ล้างประวัติ", "Clear history"), 13, MUT, modifier = Modifier.clickable { askClear = true }.padding(horizontal = 8.dp, vertical = 11.dp))
                if (all.isNotEmpty()) Txt(if (picking) t("ยกเลิก", "Cancel") else t("เลือก", "Select"), 14, AC, modifier = Modifier.clickable { if (picking) end() else picking = true }.padding(horizontal = 8.dp, vertical = 11.dp)) } }
            item { Column(Modifier.padding(horizontal = 20.dp)) {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Txt(mb(savedAll), 30, AC, FontWeight.Bold)
                    val q = done.mapNotNull { avgOf(it) }
                    Txt(t("เล็กลงแล้ว · $countAll ไฟล์", "smaller · $countAll files") + (if (q.isNotEmpty()) t(" · คุณภาพเฉลี่ย ", " · quality ") + "${Math.round(q.average())}" else ""), 13, MUT, modifier = Modifier.padding(bottom = 6.dp))
                }
            } }
            val skipped = all.filter { it.status == "skipped" || it.status == "dup" }; val failed = all.filter { it.status == "failed" }
            val shown = when (tab) { 1 -> done; 2 -> skipped; 3 -> failed; else -> all }
            // only the filters that have something
            if (all.isNotEmpty() && (skipped.isNotEmpty() || failed.isNotEmpty())) item {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    MiniChip(t("ทั้งหมด ${all.size}", "All ${all.size}"), tab == 0) { tab = 0 }
                    if (done.isNotEmpty()) MiniChip(t("เสร็จ ${done.size}", "Done ${done.size}"), tab == 1) { tab = 1 }
                    if (skipped.isNotEmpty()) MiniChip(t("ข้าม ${skipped.size}", "Skipped ${skipped.size}"), tab == 2) { tab = 2 }
                    if (failed.isNotEmpty()) MiniChip(t("ไม่สำเร็จ ${failed.size}", "Failed ${failed.size}"), tab == 3) { tab = 3 }
                }
            }
            if (shown.isEmpty()) item { Txt(if (all.isEmpty()) t("ยังไม่มีไฟล์ที่บีบเสร็จ", "Nothing converted yet") else t("ไม่มีรายการ", "Nothing here"), 14, MUT, modifier = Modifier.padding(20.dp)) }
            // a line with the day above the first file of each day
            val days = shown.map { day(it.ts) }
            itemsIndexed(shown, key = { _, it -> it.id }) { n, item ->
                val on = item.id in sel
                // skipped as converted before: convert again; failed: try again; other skips open the analysis screen
                val again: (() -> Unit)? = if (picking) null else when {
                    com.goonightza.meconverter.engine.Library.convertedBefore(item) -> ({ com.goonightza.meconverter.core.appScope.launchSafe("again") {
                        com.goonightza.meconverter.engine.Library.again(item); Jobs.tick++; withContext(Dispatchers.Main) { act.startQueue() } } })
                    item.status == "failed" && item.origTrashed == 0 -> ({ com.goonightza.meconverter.core.appScope.launchSafe("retry") {
                        Db.save(item.copy(status = "queued", reason = "", ts = System.currentTimeMillis(), prio = Long.MAX_VALUE / 4)); com.goonightza.meconverter.core.Diag.count("retry")
                        Jobs.tick++; withContext(Dispatchers.Main) { act.startQueue() } } })
                    else -> null
                }
                Column {
                    if (n == 0 || days.getOrNull(n) != days.getOrNull(n - 1)) Txt(day(item.ts), 13, MUT, FontWeight.SemiBold, Modifier.padding(start = 20.dp, top = 14.dp, bottom = 2.dp))
                    Row(Modifier.fillMaxWidth().background(if (on) ACBG else Color.Transparent).combinedClickable(
                        onClick = { if (picking) { if (!busy(item)) sel = if (on) sel - item.id else sel + item.id }
                            else if (item.status == "done") act.go(Scr.Compare(item.id)) else if (item.origTrashed == 0 && item.uri.isNotEmpty()) act.go(Scr.Analysis(Uri.parse(item.uri))) },
                        onLongClick = { if (!busy(item)) { picking = true; sel = sel + item.id } }).padding(horizontal = 20.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (picking) { if (busy(item)) Spacer(Modifier.width(22.dp)) else Tick(on) }
                        Thumb(if (item.status == "done" && item.outUri.isNotEmpty()) Uri.parse(item.outUri) else if (item.uri.isNotEmpty()) Uri.parse(item.uri) else null, Modifier.size(60.dp, 46.dp))
                        Column(Modifier.weight(1f)) {
                            Txt(item.name, 14, maxLines = 1)
                            Txt(if (item.status == "done") "${mb(item.size)} → ${mb(item.outSize)}" else item.reason.ifEmpty { item.status }, 12, if (item.status == "failed") WARNINK else MUT, maxLines = 2)
                            if (item.status == "done") Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                val avg = avgOf(item); val low = lowQuality(item) || item.reason.startsWith("⚠")
                                val q = if (avg != null) t("คุณภาพ ", "Quality ") + "${Math.round(avg)}" else if (item.vmaf > 0) t("คุณภาพต่ำสุด ", "Lowest ") + "${Math.round(item.vmaf)}" else ""
                                if (low) MiniTag((if (q.isEmpty()) "" else "$q · ") + t("ควรดู", "have a look"), WARNBG, WARNINK) else if (q.isNotEmpty()) MiniTag(q, ACBG, AC)
                                Txt(origText(item), 12, MUT, maxLines = 1)
                            }
                        }
                        if (item.status == "done") Txt("−${((1 - item.outSize.toDouble() / item.size.coerceAtLeast(1)) * 100).toInt()}%", 13, AC, FontWeight.SemiBold)
                        else if (again != null) Txt(if (item.status == "failed") t("ลองใหม่", "Try again") else t("บีบอีกครั้ง", "Convert again"), 12, AC, FontWeight.SemiBold, modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = again).padding(8.dp))
                        else if (item.status == "skipped" || item.status == "dup") Txt(t("ข้าม", "Skip"), 13, MUT)
                    }
                }
            }
        }
        if (picking && sel.isNotEmpty()) BottomBar {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val l = all.filter { it.id in sel }; val outs = l.filter { it.status == "done" && it.outUri.isNotEmpty() }
                if (outs.isNotEmpty()) Ghost(t("ส่งต่อ ${outs.size}", "Share ${outs.size}"), Ic.share, modifier = Modifier.weight(1f)) { act.shareAll(outs.map { Uri.parse(it.outUri) }) }
                Ghost(t("ลบ ${sel.size}…", "Remove ${sel.size}…"), Ic.trash, WARNINK, Modifier.weight(1f)) { askRemove = true }
            }
        }
    }
    if (askRemove) RemoveDialog(all.filter { it.id in sel }, act, { askRemove = false }) { end(); refresh++ }
    if (askClear) androidx.compose.material3.AlertDialog(onDismissRequest = { askClear = false }, containerColor = CARD,
        title = { Txt(t("ล้างประวัติ", "Clear history"), 18, w = FontWeight.Bold) },
        text = { Txt(t("ลบรายการออกจากประวัติทั้งหมด วิดีโอทุกไฟล์ยังอยู่ที่เดิม และแอปยังจำไว้ว่าบีบไฟล์ไหนไปแล้ว" +
            (all.count { busy(it) }.let { if (it > 0) " · $it รายการที่ยังทำงานไม่จบจะเก็บไว้ก่อน" else "" }),
            "Removes every entry from History. All videos stay where they are, and the app still remembers what it converted" +
            (all.count { busy(it) }.let { if (it > 0) " · $it entries still at work are kept for now" else "" })), 14, SUB) },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { askClear = false; hide(all.filter { !busy(it) }.map { it.id }) }) { Txt(t("ล้าง", "Clear"), 14, WARNINK) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = { askClear = false }) { Txt(t("ยกเลิก", "Cancel"), 14, SUB) } })
}

/** (3.33: the very moment asked for: the nearest keyframes of the two files lay seconds apart, so two moments were compared.) */
private fun frame(ctx: android.content.Context, uri: Uri, atMs: Long, cut: com.goonightza.meconverter.engine.Crop? = null, srcW: Int = 0): Bitmap? {
    val mr = MediaMetadataRetriever()
    return try { mr.setDataSource(ctx, uri); val b = mr.getScaledFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST, 1080, 1080) ?: mr.getScaledFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 1080, 1080)
        // black bars the new file no longer has
        if (b == null || cut == null || srcW <= 0) b else { val k = b.width.toDouble() / srcW; val x = (cut.x * k).toInt().coerceIn(0, b.width - 2); val y = (cut.y * k).toInt().coerceIn(0, b.height - 2)
            Bitmap.createBitmap(b, x, y, (cut.w * k).toInt().coerceIn(1, b.width - x), (cut.h * k).toInt().coerceIn(1, b.height - y)) } }
    catch (_: Throwable) { null } finally { try { mr.release() } catch (_: Throwable) {} }
}

/**
 * Before / after (3.23): the picture with the player on it, three things to do with the new file, and one decision about
 * the original: keep both, let the new file take its place, or delete it, to the trash or for good. Nothing about the
 * original can be chosen before the new file is fully checked.
 */
@Composable
fun CompareScreen(id: Long, act: Act, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val D = com.goonightza.meconverter.engine.Dest; val Orig = com.goonightza.meconverter.engine.Originals
    var item by remember { mutableStateOf<Item?>(null) }
    var a by remember { mutableStateOf<Bitmap?>(null) }
    var b by remember { mutableStateOf<Bitmap?>(null) }
    var here by remember { mutableStateOf(true) }   // the original can still be opened
    var pos by remember { mutableFloatStateOf(0.5f) }
    var pick by remember { mutableIntStateOf(0) }       // 0 keep both, 1 replace, 2 delete the original
    var good by remember { mutableStateOf(false) }      // delete for good (else to the trash)
    var sure by remember { mutableStateOf(false) }
    LaunchedEffect(id, Jobs.tick) { item = withContext(Dispatchers.IO) { Db.get(id) } }
    // read again when the original goes or comes back
    LaunchedEffect(id, item?.origTrashed) {
        val it = item ?: return@LaunchedEffect
        here = withContext(Dispatchers.IO) { it.origTrashed == 0 && try { ctx.contentResolver.openFileDescriptor(Uri.parse(it.uri), "r")?.use { true } ?: false } catch (_: Throwable) { false } }
        val at = it.durMs / 2
        val fa = withContext(Dispatchers.IO) { if (it.origTrashed == 0) frame(ctx, Uri.parse(it.uri), at, cropOf(it), it.srcW) else null }
        val fb = withContext(Dispatchers.IO) { if (it.outUri.isNotEmpty()) frame(ctx, Uri.parse(it.outUri), at) else null }
        if (fa != null) a = fa; if (fb != null) b = fb
    }
    val it = item
    /** Android said yes and the original is out of the way: written down, and the new file moved when it takes the place. */
    fun apply(cur: Item, replace: Boolean, forGood: Boolean) {
        a = null; here = false
        com.goonightza.meconverter.core.appScope.launchSafe("compare.apply") {
            val now = Db.get(cur.id) ?: cur
            val d = if (!replace) D.MC else if (forGood) D.REPLACE_DELETE else D.REPLACE_TRASH
            val upd = now.copy(origTrashed = if (!forGood) 1 else if (replace) 4 else 5, over = com.goonightza.meconverter.engine.Over.dec(now.over).copy(dest = d).enc())
            Db.save(upd)
            val where = if (replace) Orig.takePlace(ctx, upd) else ""
            com.goonightza.meconverter.core.Diag.count(if (replace) "compare.replaced" else "compare.orig_deleted")
            Jobs.tick++
            withContext(Dispatchers.Main) { act.toast(when { !replace -> if (forGood) t("ลบต้นฉบับถาวรแล้ว", "Original deleted for good") else t("ย้ายต้นฉบับไปถังขยะแล้ว", "Original moved to the trash")
                where == "folder" -> t("แทนที่แล้ว ไฟล์ใหม่อยู่ที่เดิม ชื่อเดิม", "Replaced: same place, same name")
                where == "name" -> t("แทนที่แล้ว ไฟล์ใหม่ชื่อเดิม อยู่ใน Movies/MeConverter (Android ไม่ให้วางในโฟลเดอร์เดิม)", "Replaced: same name, in Movies/MeConverter (Android doesn't allow the original's folder)")
                else -> t("ต้นฉบับไปแล้ว แต่ย้ายไฟล์ใหม่ไม่ได้ ไฟล์ใหม่ยังอยู่ที่โฟลเดอร์ MeConverter", "The original is gone, but the new file could not be moved; it is still in the MeConverter folder") }) }
        }
    }
    // 3.33: the new file is looked for right before its original goes: deleted in the gallery meanwhile, the original is the only copy
    val scope = rememberCoroutineScope()
    fun run(cur: Item) { val rep = pick == 1; val forGood = good; scope.launch { val u = listOf(Uri.parse(cur.uri))
        if (!withContext(Dispatchers.IO) { Orig.newThere(ctx, Db.get(cur.id) ?: cur) }) { com.goonightza.meconverter.core.Diag.count("compare.no_new_file")
            act.toast(t("ไม่พบไฟล์ใหม่ หรือไฟล์ถูกแก้ไข จึงไม่ลบต้นฉบับ", "The new file is gone or was changed, so the original stays")); return@launch }
        if (forGood) com.goonightza.meconverter.engine.Library.deleteRequest(ctx, u)?.let { pi -> act.ask(pi) { ok -> if (ok) apply(cur, rep, true) } }
        else act.trash(u) { ok -> if (ok) apply(cur, rep, false) } } }
    Column(Modifier.fillMaxSize()) {
        Header(t("เทียบก่อน–หลัง", "Before / after"), it?.name, onBack)
        if (it == null) return@Column
        val muted = com.goonightza.meconverter.engine.Over.dec(it.over).o.mute
        val checking = it.vmaf == -1.0
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 10).clip(RoundedCornerShape(18.dp)).background(Color(0xFF24324A))
                .pointerInput(Unit) { detectHorizontalDragGestures { ch, _ -> pos = (ch.position.x / size.width).coerceIn(0.02f, 0.98f) } }
                .semantics { contentDescription = t("ภาพเทียบต้นฉบับกับไฟล์ใหม่", "Original and new file compared") }) {
                b?.let { bm -> Image(bm.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                a?.let { bm -> Image(bm.asImageBitmap(), null, Modifier.fillMaxSize().drawWithContent { clipRect(right = size.width * pos) { this@drawWithContent.drawContent() } }, contentScale = ContentScale.Fit) }
                if (a != null && b != null) Box(Modifier.fillMaxSize().drawWithContent { drawLine(INK, Offset(size.width * pos, 0f), Offset(size.width * pos, size.height), 2.dp.toPx()) })
                Box(Modifier.padding(12.dp).clip(RoundedCornerShape(999.dp)).background(BG).padding(horizontal = 10.dp, vertical = 4.dp)) { Txt(t("ต้นฉบับ · ", "Original · ") + mb(it.size), 12) }
                Box(Modifier.align(Alignment.TopEnd).padding(12.dp).clip(RoundedCornerShape(999.dp)).background(AC).padding(horizontal = 10.dp, vertical = 4.dp)) { Txt(t("ใหม่ · ", "New · ") + mb(it.outSize), 12, BG, FontWeight.SemiBold) }
                if (it.origTrashed == 0 && here) Row(Modifier.align(Alignment.BottomCenter).padding(12.dp).clip(RoundedCornerShape(999.dp)).background(AC).clickable { act.go(Scr.Full(it.id)) }
                    .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Ico(Ic.play, 16.dp, BG); Txt(t("เล่นเทียบเต็มจอ", "Play and compare full screen"), 14, BG, FontWeight.Bold) }
                else Txt(if (it.origTrashed == 1) t("ต้นฉบับอยู่ในถังขยะ", "The original is in the trash") else t("ไม่มีต้นฉบับแล้ว", "The original is gone"), 12, SUB,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp).clip(RoundedCornerShape(999.dp)).background(BG).padding(horizontal = 12.dp, vertical = 5.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Act3(t("เปิดดู", "Open"), Ic.play, Modifier.weight(1f)) {
                    try { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(it.outUri), "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                    catch (_: Throwable) { act.toast(t("ไม่มีแอปเปิดวิดีโอ", "No app to play videos")) } }
                Act3(t("ส่งต่อ", "Share"), Ic.share, Modifier.weight(1f)) { act.share(Uri.parse(it.outUri)) }
                Act3(t("บันทึกไปยัง", "Save to"), Ic.folder, Modifier.weight(1f)) { act.saveTo(Uri.parse(it.outUri), it.name.substringBeforeLast('.') + "_mc.mp4") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Stat(t("ขนาด", "Size"), "−${((1 - it.outSize.toDouble() / it.size.coerceAtLeast(1)) * 100).toInt()}%", Modifier.weight(1f))
                val avg = avgOf(it)
                Stat(if (avg != null) t("คุณภาพ · ต่ำสุด ", "Quality · lowest ") + "${Math.round(it.vmaf)}" else t("คุณภาพ (VMAF)", "Quality (VMAF)"),
                    when { avg != null -> String.format(Locale.US, "%.1f", avg); it.vmaf > 0 -> String.format(Locale.US, "%.1f", it.vmaf); checking -> t("กำลังตรวจ…", "Checking…"); else -> "–" }, Modifier.weight(1f))
            }
            // 3.28: measured only when asked for
            if (it.status == "done" && it.origTrashed == 0 && here) { val on = Jobs.qaId == it.id
                if (on) Ghost(t("กำลังวัด ${(Jobs.qaPct * 100).toInt()}% · แตะเพื่อหยุด", "Measuring ${(Jobs.qaPct * 100).toInt()}% · tap to stop"), modifier = Modifier.fillMaxWidth()) { com.goonightza.meconverter.engine.Quality.stopMeasuring() }
                else if (com.goonightza.meconverter.engine.Quality.cannot(it.id)) Txt(t("วัดคุณภาพไม่ได้: ต้นฉบับไฟล์นี้อ่านค่าได้ไม่แน่นอน", "Cannot be measured: this original does not read reliably"), 12, MUT)
                else Ghost(t("วัดคุณภาพ", "Measure quality"), modifier = Modifier.fillMaxWidth()) {
                    if (Jobs.running) act.toast(t("รอบีบเสร็จก่อน", "After the converting")) else com.goonightza.meconverter.engine.Quality.startMeasuring(it.id) } }
            Txt("${res(it.srcW, it.srcH) ?: "?"} → ${res(it.outW, it.outH) ?: "?"} · ${it.outCodec.ifEmpty { "?" }}" + (if (it.crf > 0) " · ${it.crf} kbps" else ""), 12, MUT)
            val ai = Prefs.string("ai_${it.id}", ""); if (ai.isNotEmpty()) Txt("AI · $ai", 12, ACINK)
            if (it.reason.startsWith("⚠")) Txt(it.reason, 13, WARNINK)

            if (it.origTrashed == 1 && it.mediaId > 0 && Build.VERSION.SDK_INT >= 30) Ghost(t("กู้คืนต้นฉบับจากถังขยะ", "Restore the original from the trash"), Ic.refresh, modifier = Modifier.fillMaxWidth()) {
                restoreOriginals(ctx, act, listOf(it)) { here = true } }
            // ---- the original: only while it is here
            if (it.origTrashed == 0 && here && it.mediaId > 0 && it.outUri.isNotEmpty() && Build.VERSION.SDK_INT >= 30) Card(pad = 14.dp) {
                Txt(t("ต้นฉบับ ${mb(it.size)} เอายังไงต่อ", "The original, ${mb(it.size)}: what now?"), 15, w = FontWeight.SemiBold)
                if (checking) Txt(t("กำลังตรวจไฟล์ใหม่ · แทนที่หรือลบได้หลังตรวจเสร็จ", "The new file is being checked · replacing or deleting comes after that"), 12, WARNINK)
                val can = Orig.canTakePlace(it)
                Column {
                    RadioRow(t("เก็บไว้ทั้งคู่", "Keep both"), t("ไม่ลบอะไร", "Nothing is deleted"), pick == 0) { pick = 0 }
                    if (!checking) RadioRow(t("แทนที่ต้นฉบับ", "Replace the original"), if (can) t("ไฟล์ใหม่ไปอยู่ที่เดิม ชื่อเดิม", "The new file takes its place and name")
                        else t("ทำไม่ได้: ไฟล์ใหม่อยู่ในโฟลเดอร์ที่เลือกเอง", "Not possible: the new file is in a folder you chose"), pick == 1) { if (can) pick = 1 }
                    if (!checking) RadioRow(t("ลบต้นฉบับ", "Delete the original"), t("ไฟล์ใหม่อยู่ที่เดิมของมัน ไม่ย้าย", "The new file stays where it is"), pick == 2) { pick = 2 }
                }
                if (!checking) {
                    if (pick != 0) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Opt(t("ถังขยะ · กู้ได้ 30 วัน", "Trash · 30 days"), !good, Modifier.weight(1f)) { good = false }
                            Opt(t("ลบถาวร · กู้ไม่ได้", "For good · no undo"), good, Modifier.weight(1f)) { good = true } }
                        if (muted) Txt(t("⚠ ไฟล์ใหม่ไม่มีเสียง ต้นฉบับเป็นที่เดียวที่มีเสียง", "⚠ The new file has no sound; the original is the only place it is"), 13, WARNINK)
                        Orig.whyText(it).let { w -> if (w.isNotEmpty()) Txt(t("⚠ $w · ควรดูไฟล์ใหม่ก่อน", "⚠ $w · have a look at the new file first"), 13, WARNINK) }
                    }
                }
                val label = when { pick == 0 || checking -> t("เสร็จ", "Done")
                    pick == 1 -> if (good) t("แทนที่ · ลบต้นฉบับถาวร", "Replace · delete original for good") else t("แทนที่ · ต้นฉบับไปถังขยะ", "Replace · original to the trash")
                    else -> if (good) t("ลบต้นฉบับถาวร", "Delete original for good") else t("ย้ายต้นฉบับไปถังขยะ", "Move original to the trash") }
                val red = pick != 0 && good && !checking
                Row(Modifier.fillMaxWidth().height(50.dp).clip(RoundedCornerShape(14.dp)).background(if (red) WARN else AC).clickable {
                    // Android asks by itself unless "Media management" is allowed: then this app asks before deleting for good
                    if (pick == 0 || checking) onBack() else if (red && Orig.canSilent(ctx)) sure = true else run(it) }, horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Txt(label, 15, BG, FontWeight.Bold) }
            }
            Spacer(Modifier.height(12.dp))
        }
        if (sure) androidx.compose.material3.AlertDialog(onDismissRequest = { sure = false }, containerColor = CARD,
            title = { Txt(t("ลบต้นฉบับถาวร?", "Delete the original for good?"), 17, w = FontWeight.SemiBold) },
            text = { Txt(t("กู้คืนไม่ได้", "This cannot be undone"), 14, SUB) },
            confirmButton = { Ghost(t("ลบถาวร", "Delete for good"), color = WARNINK) { sure = false; run(it) } },
            dismissButton = { Ghost(t("ยกเลิก", "Cancel")) { sure = false } })
    }
}

/** One of the three things to do with the new file: icon over its name. */
@Composable private fun Act3(label: String, icon: String, m: Modifier, onClick: () -> Unit) =
    Column(m.clip(RoundedCornerShape(14.dp)).background(CARD).clickable(onClick = onClick).padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Ico(icon, 20.dp, AC); Txt(label, 12, INK, maxLines = 1) }

@Composable private fun Stat(label: String, v: String, m: Modifier) =
    Column(m.clip(RoundedCornerShape(14.dp)).background(CARD).padding(horizontal = 14.dp, vertical = 12.dp)) { Txt(label, 12, MUT, maxLines = 1); Txt(v, 16, INK, FontWeight.Bold, maxLines = 1) }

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
    // 3.33: and one whose new file is no longer there (deleted in the gallery, changed): its original is the only copy
    var gone by remember { mutableStateOf<Set<Long>?>(null) }
    LaunchedEffect(items) { gone = withContext(Dispatchers.IO) { items.filter { it.status == "done" && !com.goonightza.meconverter.engine.Originals.newThere(ctx, it) }.map { it.id }.toSet() } }
    fun origOk(i: Item) = i.id !in gone.orEmpty() && i.mediaId > 0 && i.origTrashed == 0 && i.uri.isNotEmpty() && (i.status != "done" ||
        !(i.vmaf > 0 && i.vmaf < com.goonightza.meconverter.engine.Over.dec(i.over).q() - 8))
    fun soundless(i: Item) = i.status == "done" && com.goonightza.meconverter.engine.Over.dec(i.over).o.mute
    val outs = items.filter { it.outUri.isNotEmpty() && (what == 0 || what == 2) }
    val origs = items.filter { origOk(it) && (what == 1 || what == 2) }
    val kept = if (what == 0) 0 else items.count { !origOk(it) && it.origTrashed == 0 && it.mediaId > 0 }
    // after this, no copy of the video is left on the phone
    val lost = items.count { i -> val outGone = i.outUri.isEmpty() || i in outs || i.id in gone.orEmpty(); val origGone = i.origTrashed != 0 || i.mediaId <= 0 || i in origs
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
                if (kept > 0) Txt(t("ต้นฉบับ $kept ไฟล์จะไม่ถูกลบ: ไฟล์ใหม่คุณภาพต่ำหรือไม่อยู่แล้ว ต้นฉบับเป็นที่เดียวที่ยังครบ",
                    "$kept originals are kept: their new file came out low or is gone, so the original is the only full copy"), 12, MUT)
                origs.count { soundless(it) }.let { n -> if (n > 0) Txt(t("⚠ ต้นฉบับ $n ไฟล์เป็นที่เดียวที่มีเสียง เสียงจะหายถาวร", "⚠ $n originals are the only copy of their sound: it will be gone for good"), 13, WARNINK, FontWeight.SemiBold) }
                if (lost > 0) Txt(t("⚠ วิดีโอ $lost ไฟล์จะไม่เหลือในเครื่องเลย", "⚠ $lost videos will be gone from the phone completely"), 13, WARNINK, FontWeight.SemiBold)
                if (outs.isEmpty() && origs.isEmpty()) Txt(t("ไม่มีไฟล์ที่ลบได้ในรายการที่เลือก", "Nothing in the selection can be deleted this way"), 12, MUT)
            }
        } },
        confirmButton = { if (device && gone != null && (outs.isNotEmpty() || origs.isNotEmpty())) androidx.compose.material3.TextButton(onClick = {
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
