package com.goonightza.meconverter.ui

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.appScope
import com.goonightza.meconverter.core.launchSafe
import com.goonightza.meconverter.core.mb
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.engine.Dest
import com.goonightza.meconverter.engine.Jobs
import com.goonightza.meconverter.engine.Library
import com.goonightza.meconverter.engine.Originals
import com.goonightza.meconverter.engine.Over
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A file whose quality came out clearly below its target: its original is not offered for deletion. */
fun lowQuality(i: Item) = i.vmaf > 0 && i.vmaf < Over.dec(i.over).q() - 8

/** Space that can still be had back: originals of finished files, originals in the trash, files of an earlier run. */
class Space(val keep: List<Item> = emptyList(), val held: List<Item> = emptyList(), val trash: List<Item> = emptyList(), val older: List<Item> = emptyList(),
    /** Originals in the trash whose new file is no longer there. */
    val lost: Set<Long> = emptySet()) {
    val total get() = keep.sumOf { it.size } + trash.sumOf { it.size } + older.sumOf { it.outSize }
    companion object {
        /** Off the main thread. */
        fun read(ctx: Context): Space {
            if (Build.VERSION.SDK_INT < 30) return Space()   // no trash or delete requests before Android 11
            val here = Library.all.map { it.id }.toSet()
            val h = Db.history()
            // 3.29: only files whose every part was seen to be right and that are still there; one without sound only when the
            // user said yes to that. The others are counted, with the reason in History
            val (ok, held) = h.filter { i -> i.mediaId > 0 && i.origTrashed == 0 && i.vmaf != -1.0 && !i.fp.startsWith("old:") && (here.isEmpty() || i.mediaId in here) }
                .partition { i -> Originals.why(i).isEmpty() && (!Over.dec(i.over).o.mute || (Prefs.muteAll && Prefs.muteGone)) && Originals.newThere(ctx, i) }
            // (one Android has emptied by now, after its 30 days, no longer takes space)
            val trash = h.filter { it.origTrashed == 1 && it.mediaId > 0 && !(System.currentTimeMillis() - it.ts > 31L * 86_400_000 && Originals.isGone(ctx, Uri.parse(it.uri))) }
            return Space(ok, held, trash, lost = trash.filter { !Originals.newThere(ctx, it) }.map { it.id }.toSet(), older =
                Db.superseded().filter { o -> try { ctx.contentResolver.openFileDescriptor(Uri.parse(o.outUri), "r")?.use { true } ?: false }
                    catch (_: Throwable) { Db.save(o.copy(outUri = "")); false } })
        }
    }
}

/** Puts originals back from the trash (Android asks once). A new file that took an original's name steps aside first. */
fun restoreOriginals(ctx: Context, act: Act, l: List<Item>, after: () -> Unit = {}) {
    appScope.launchSafe("restore.aside") {
        l.forEach { Originals.stepAside(ctx, it) }
        withContext(Dispatchers.Main) { act.restore(l.map { Uri.parse(it.uri) }) { ok -> appScope.launchSafe("restore") {
            l.forEach { b -> val now = Db.get(b.id) ?: b
                if (ok && !Originals.isTrashed(ctx, Uri.parse(b.uri)))
                    // back beside the new file: both are kept from now on
                    Db.save(now.copy(origTrashed = 0, over = Over.dec(now.over).let { o -> if (o.dest() >= Dest.REPLACE_TRASH) o.copy(dest = Dest.MC) else o }.enc()))
                else if (Over.dec(now.over).dest() >= Dest.REPLACE_TRASH) Originals.takePlace(ctx, now)   // said no: the name goes back
            }
            Jobs.tick++; withContext(Dispatchers.Main) { after() } } } }
    }
}

/** Everything that frees space, in one place (3.23; it was spread over Home and History). Android asks before each. */
@Composable
fun SpaceScreen(act: Act, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var s by remember { mutableStateOf<Space?>(null) }
    LaunchedEffect(Jobs.tick, Library.scannedAt) { s = withContext(Dispatchers.IO) { Space.read(ctx) } }
    val dupes = Library.dups.flatMap { it.drop(1) }
    Column(Modifier.fillMaxSize()) {
        Header(t("จัดการพื้นที่", "Manage space"), null, onBack)
        val sp = s ?: return@Column
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (sp.total == 0L && dupes.isEmpty()) Txt(t("ไม่มีอะไรให้คืนพื้นที่ตอนนี้", "Nothing to free right now"), 14, MUT, modifier = Modifier.padding(vertical = 12.dp))
            if (sp.keep.isNotEmpty()) Card(pad = 16.dp) {
                Txt(t("ต้นฉบับที่บีบแล้ว ${sp.keep.size} ไฟล์ · ${mb(sp.keep.sumOf { it.size })}", "${sp.keep.size} originals already converted · ${mb(sp.keep.sumOf { it.size })}"), 15, w = FontWeight.SemiBold)
                Txt(t("ไฟล์ใหม่ผ่านการตรวจแล้ว · ย้ายไปถังขยะกู้คืนได้ใน 30 วัน (พื้นที่ยังไม่คืนจนกว่าจะล้างถังขยะ)", "Their new files passed the checks · in the trash they can be restored for 30 days (the space comes back when the trash is emptied)"), 12, MUT)
                sp.keep.count { Over.dec(it.over).o.mute }.let { m -> if (m > 0) Txt(t("⚠ $m ไฟล์ตัดเสียงออกแล้ว ต้นฉบับเป็นที่เดียวที่มีเสียง", "⚠ $m have no sound any more; the original is the only place it is"), 12, WARNINK) }
                Primary(t("ย้ายต้นฉบับไปถังขยะ", "Move originals to the trash"), Ic.trash) { val l = sp.keep
                        // (looked for once more: the list can be minutes old)
                    appScope.launchSafe("space.trash") { val now = l.filter { Originals.newThere(ctx, it) }; if (now.isNotEmpty()) withContext(Dispatchers.Main) {
                        act.trash(now.map { Uri.parse(it.uri) }) { ok -> if (ok) appScope.launchSafe("home.trash") { now.forEach { Db.save((Db.get(it.id) ?: it).copy(origTrashed = 1)) }; Jobs.tick++ } } } else Jobs.tick++ } }
            }
            if (sp.held.isNotEmpty()) Txt(t("อีก ${sp.held.size} ไฟล์เก็บต้นฉบับไว้ เพราะตรวจไม่ครบหรือไม่มีเสียง · เปิดดูแล้วลบเองได้ในประวัติ", "${sp.held.size} more originals are kept: not fully checked, or no sound in the new file · have a look and delete them from History"), 12, MUT)
            if (sp.trash.isNotEmpty()) Card(pad = 16.dp) {
                Txt(t("ต้นฉบับในถังขยะ ${sp.trash.size} ไฟล์ · ${mb(sp.trash.sumOf { it.size })}", "${sp.trash.size} originals in the trash · ${mb(sp.trash.sumOf { it.size })}"), 15, w = FontWeight.SemiBold)
                Txt(t("ยังกินพื้นที่จนกว่า Android จะลบเองใน 30 วัน", "Still takes space until Android empties it after 30 days"), 12, MUT)
                Ghost(t("กู้คืนทั้งหมด", "Restore all"), Ic.refresh, modifier = Modifier.fillMaxWidth()) { restoreOriginals(ctx, act, sp.trash) }
                // 3.33: an original in the trash whose new file is gone meanwhile is the last copy: not offered for deleting
                val last = sp.trash.filter { it.id in sp.lost }; if (last.isNotEmpty()) Txt(t("⚠ ${last.size} ไฟล์ไม่มีไฟล์ใหม่แล้ว ต้นฉบับในถังขยะเป็นสำเนาเดียว จะไม่ลบให้ กดกู้คืนได้", "⚠ ${last.size} have no new file any more: the original in the trash is the only copy and is left out here; restore it"), 12, WARNINK)
                if (last.size < sp.trash.size) Ghost(t("ลบถาวร · กู้ไม่ได้", "Delete for good · no undo"), Ic.trash, WARNINK, Modifier.fillMaxWidth()) { val l = sp.trash.filter { it.id !in sp.lost }
                    Library.deleteRequest(ctx, l.map { Uri.parse(it.uri) })?.let { pi -> act.ask(pi) { ok -> if (ok) appScope.launchSafe("home.delete") {
                        l.forEach { val n = Db.get(it.id) ?: it; Db.save(n.copy(origTrashed = if (Over.dec(n.over).dest() >= Dest.REPLACE_TRASH) 4 else 5)) }; Diag.count("trash.emptied"); Jobs.tick++ } } } }
            }
            if (sp.older.isNotEmpty()) Card(pad = 16.dp) {
                Txt(t("ไฟล์ที่บีบรอบก่อน ${sp.older.size} ไฟล์ · ${mb(sp.older.sumOf { it.outSize })}", "${sp.older.size} files from an earlier run · ${mb(sp.older.sumOf { it.outSize })}"), 15, w = FontWeight.SemiBold)
                Txt(t("วิดีโอเหล่านี้บีบใหม่แล้ว ไฟล์จากรอบก่อนจึงซ้ำ · ต้นฉบับไม่ถูกแตะ", "These videos were converted again, so the earlier files are extra copies · originals are not touched"), 12, MUT)
                Ghost(t("ลบไฟล์รอบก่อนถาวร", "Delete the earlier files for good"), Ic.trash, WARNINK, Modifier.fillMaxWidth()) { val l = sp.older
                    Library.deleteRequest(ctx, l.map { Uri.parse(it.outUri) })?.let { pi -> act.ask(pi) { ok -> if (ok) appScope.launchSafe("home.older") {
                        l.forEach { Db.save(it.copy(outUri = "")) }; Db.hide(l.map { it.id }); Diag.count("older.deleted"); Jobs.tick++ } } } }
            }
            if (dupes.isNotEmpty()) Card(pad = 16.dp) { GoRow(t("ไฟล์ซ้ำ ${dupes.size} ไฟล์", "${dupes.size} duplicates"), t("เนื้อในเหมือนกันทุกไบต์ที่ตรวจ", "Same content"), Ic.dup, mb(dupes.sumOf { it.size })) { act.go(Scr.Dups) } }
            Spacer(Modifier.height(8.dp))
        }
    }
}
