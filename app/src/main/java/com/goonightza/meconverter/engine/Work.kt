package com.goonightza.meconverter.engine

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.t
import java.io.File

/**
 * Unfinished work lives where the user can see it: Android/media/com.goonightza.meconverter/งานค้าง/<id>_<name>/
 * (open it with the Files app). Android removes the whole folder when the app is uninstalled, and a .nomedia file
 * keeps the pieces out of the gallery.
 */
object Work {
    @Suppress("DEPRECATION")
    fun base(ctx: Context): File {
        val root = ctx.externalMediaDirs.firstOrNull { it != null && Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED } ?: ctx.cacheDir
        return File(root, "งานค้าง").apply { mkdirs(); File(this, ".nomedia").let { if (!it.exists()) try { it.createNewFile() } catch (_: Throwable) {} } }
    }
    private fun safe(n: String) = n.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").take(40).trim()
    fun dirFor(ctx: Context, item: Item): File = File(base(ctx), "${item.id}_${safe(item.name)}").apply { mkdirs() }
    fun size(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    fun idOf(dir: File): Long? = dir.name.substringBefore('_').toLongOrNull()

    /** Deletes one video's unfinished work (folder and record). */
    fun drop(ctx: Context, itemId: Long) {
        Db.job(itemId)?.let { File(it.dir).deleteRecursively() }
        base(ctx).listFiles()?.filter { it.isDirectory && idOf(it) == itemId }?.forEach { it.deleteRecursively() }
        Db.deleteJob(itemId)
    }

    /** At app start: folders whose video is no longer waiting in the queue are leftovers. */
    fun cleanup(ctx: Context) {
        val keep = Db.queued().map { it.id }.toSet()
        var n = 0
        base(ctx).listFiles()?.filter { it.isDirectory }?.forEach { d ->
            val id = idOf(d)
            if (id == null || id !in keep) { d.deleteRecursively(); id?.let { Db.deleteJob(it) }; n++ }
        }
        // also work from version 1 (AV1 pieces): cannot be continued by this version
        Db.jobs().filter { it.itemId !in keep || !File(it.dir).exists() || it.mode != "v2" }.forEach { j -> File(j.dir).deleteRecursively(); Db.deleteJob(j.itemId); n++ }
        // private copies kept for quality measuring whose entry is gone
        val qa = File(ctx.filesDir, "qa"); if (Db.qaCount() == 0) qa.deleteRecursively()
        if (n > 0) Diag.count("work.cleaned", n)
    }
}

/**
 * Originals: moved to Android's trash (restorable for 30 days) only after the new file passed every check and was saved.
 * With the "Media management" permission Android does it without asking; otherwise the app asks once for all of them
 * when it is open.
 */
object Originals {
    fun canSilent(ctx: Context) = Build.VERSION.SDK_INT >= 31 && MediaStore.canManageMedia(ctx)

    /** True when the video is in the trash or gone. */
    fun isTrashed(ctx: Context, uri: Uri): Boolean = try {
        if (Build.VERSION.SDK_INT >= 30) {
            val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
            ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_TRASHED), args, null)?.use { c -> if (!c.moveToFirst()) true else c.getInt(0) == 1 } ?: true
        } else ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { !it.moveToFirst() } ?: true
    } catch (_: SecurityException) { false } catch (_: Throwable) { false }

    /**
     * 3.29: may this file's original go? "" = yes, else why not: "low" (measured clearly below the target), "sound" (not as
     * in the original), "hdr" / "path" (its pictures cannot be compared), "doubt" (the check could not be trusted), "tracks" (subtitles or a second sound the new file lacks) or "pics"
     * (not every part was looked at). One rule for the app's own deleting, Manage space and what History says.
     */
    fun why(it: Item): String = when {
        it.vmaf > 0 && it.vmaf < Over.dec(it.over).q() - 8 -> "low"
        com.goonightza.meconverter.core.Prefs.bool("warn_${it.id}", false) -> com.goonightza.meconverter.core.Prefs.string("why_${it.id}", "").ifEmpty { "pics" }
        // made before 3.28 (nothing written down): those were measured after converting
        !com.goonightza.meconverter.core.Prefs.has("warn_${it.id}") && it.vmaf <= 0 -> "pics"
        else -> "" }
    /** The same in words. */
    fun whyText(it: Item): String = when (why(it)) { "" -> ""
        "low" -> t("คุณภาพบางช่วงต่ำ", "quality low in places"); "sound" -> t("เสียงไม่ตรงต้นฉบับ", "sound differs from the original")
        "hdr" -> t("HDR ตรวจภาพไม่ได้", "HDR cannot be compared"); "path" -> t("อ่านต้นฉบับเพื่อตรวจไม่ได้", "original not readable for the check")
        "doubt" -> t("ผลตรวจไม่น่าเชื่อ", "check not trustworthy"); "tracks" -> t("ต้นฉบับมีคำบรรยายหรือเสียงมากกว่าหนึ่งชุด", "the original has subtitles or more than one sound track"); else -> t("ตรวจภาพไม่ครบ", "not every part was checked") }

    /** After a file is done: does its original go now? Only when it was asked for and everything was seen to be right. */
    fun wanted(it: Item) = Over.dec(it.over).dest() >= Dest.REPLACE_TRASH && it.mediaId > 0 && it.origTrashed == 0 && it.status == "done" && it.vmaf != -1.0 && why(it).isEmpty()

    /** 3.29: the new file is still on the phone, whole (it may have been deleted or changed since it was made). */
    fun newThere(ctx: Context, it: Item): Boolean = try { val u = Uri.parse(it.outUri)
        it.outUri.isNotEmpty() && !(u.authority == MediaStore.AUTHORITY && isTrashed(ctx, u)) &&
            (ctx.contentResolver.openFileDescriptor(u, "r")?.use { fd -> fd.statSize > 0 && (it.outSize <= 0 || fd.statSize == it.outSize) } ?: false) } catch (_: Throwable) { false }
    /** Originals about to go: one whose new file is not there any more stays. Asked right before every removal. */
    fun sure(ctx: Context, l: List<Item>): List<Item> = l.filter { i -> newThere(ctx, i).also { ok -> if (!ok) { Db.save((Db.get(i.id) ?: i).copy(origTrashed = 0)); Diag.count("original.kept_no_new") } } }

    /** 3.34: this file's picture was measured from its beginning to its end before it was saved (Convert). */
    fun proven(it: Item) = it.vmaf > 0 && com.goonightza.meconverter.core.Prefs.bool("proof_${it.id}", false)
    /**
     * 2 = to the trash, 3 = delete for good and let the new file take its place (setting). 3.34: nothing goes for good unless
     * the new file was measured all along it; such an original goes to the trash instead, where it can be had back.
     */
    fun mark(it: Item) { if (!wanted(it)) return; val good = Over.dec(it.over).dest() == Dest.REPLACE_DELETE
        if (good && !proven(it)) { Diag.count("replace.to_trash"); Jobs.binnedThisRun++ }
        Db.save(it.copy(origTrashed = if (good && proven(it)) 3 else 2)) }
    /** Originals already waiting to go for good without that measuring (made by 3.33 and before): to the trash instead. */
    fun safer() { for (it in Db.replacePending()) if (!proven(it)) { Db.save(it.copy(origTrashed = 2)); Diag.count("replace.to_trash") } }

    /** True when the video no longer exists at all (deleted, not in the trash). */
    fun isGone(ctx: Context, uri: Uri): Boolean = try {
        val args = Bundle().apply { if (Build.VERSION.SDK_INT >= 30) putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { !it.moveToFirst() } ?: true
    } catch (_: SecurityException) { false } catch (_: Throwable) { false }

    /** The new file takes the original's name (when the original is out of the way). */
    private fun takeName(ctx: Context, it: Item): Boolean {
        if (Over.dec(it.over).dest() < Dest.REPLACE_TRASH || it.outUri.isEmpty()) return false
        val base = it.name.substringBeforeLast('.')
        for (n in listOf("$base.mp4", "${base}_1.mp4")) {
            if (try { ctx.contentResolver.update(Uri.parse(it.outUri), ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, n) }, null, null) > 0 } catch (_: Throwable) { false }) return true }
        return false
    }

    /** True when the new file can go to the original's place: a file of this app in Android's video list (not one in a
     *  folder the user chose, which Android hands out through another door). */
    fun canTakePlace(it: Item) = it.outUri.isNotEmpty() && Uri.parse(it.outUri).authority == MediaStore.AUTHORITY

    /**
     * 3.23, "replace" chosen on the compare screen, after the original is out of the way: the new file moves to the
     * original's folder and takes its name. Android lets apps keep videos only under DCIM, Movies and Pictures; from
     * anywhere else (Download) it stays in Movies/MeConverter, with the original's name. Returns "folder", "name" or "".
     */
    fun takePlace(ctx: Context, it: Item): String {
        if (!canTakePlace(it)) return ""
        val u = Uri.parse(it.outUri); val base = it.name.substringBeforeLast('.')
        val rel = it.relPath.ifEmpty { try { Probe.read(ctx, Uri.parse(it.uri)).relPath } catch (_: Throwable) { "" } }
        fun move(name: String, dir: String?): Boolean = try { ctx.contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            if (dir != null) put(MediaStore.MediaColumns.RELATIVE_PATH, dir) }, null, null) > 0 } catch (_: Throwable) { false }
        for (n in listOf("$base.mp4", "${base}_1.mp4")) if (rel.isNotEmpty() && move(n, rel)) { Diag.count("place.folder"); return "folder" }
        for (n in listOf("$base.mp4", "${base}_1.mp4")) if (move(n, null)) { Diag.count("place.name"); return "name" }
        Diag.count("place.failed"); return ""
    }

    /** Before an original comes back from the trash: a new file that took its name steps aside. */
    fun stepAside(ctx: Context, it: Item) {
        if (Over.dec(it.over).dest() < Dest.REPLACE_TRASH || !canTakePlace(it)) return
        try { ctx.contentResolver.update(Uri.parse(it.outUri), ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, it.name.substringBeforeLast('.') + "_mc.mp4") }, null, null) } catch (_: Throwable) {}
    }

    private fun finishReplace(ctx: Context, it: Item) {
        val base = it.name.substringBeforeLast('.')
        var named = false
        for (n in listOf("$base.mp4", "${base}_1.mp4")) {
            named = try { ctx.contentResolver.update(Uri.parse(it.outUri), ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, n) }, null, null) > 0 } catch (_: Throwable) { false }
            if (named) break
        }
        Db.save(it.copy(origTrashed = 4)); Diag.count("replace.done")
        if (!named) { Diag.count("replace.rename_failed"); Diag.note("replace", "renamed: no") } else Diag.note("replace", "renamed: yes")
    }

    /** Re-reads what Android did: trashed → 1; restored or never trashed → 0 (unless still pending); deleted for good → 4. */
    fun refresh(ctx: Context) {
        // in the trash: the new file (saved next to it) now takes the original's name
        for (it in Db.trashPending()) if (isTrashed(ctx, Uri.parse(it.uri))) { Db.save(it.copy(origTrashed = 1)); takeName(ctx, it) }
        for (it in Db.replacePending()) if (isGone(ctx, Uri.parse(it.uri))) finishReplace(ctx, it)
    }

    // ---- 3.33: originals can go while nobody is looking
    /** May this app change this video by itself (its own file, or allowed when the queue was started)? */
    fun mayTouch(ctx: Context, u: Uri): Boolean = (try { ctx.contentResolver.query(u, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME), null, null, null)?.use { it.moveToFirst() && it.getString(0) == ctx.packageName } == true } catch (_: Throwable) { false }) || ctx.checkUriPermission(u, android.os.Process.myPid(), android.os.Process.myUid(), android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * Android's one question before the queue starts: "allow MeConverter to change these videos?", for the originals that are
     * to be replaced. Other apps' videos could only be moved or deleted while this app was open on the screen: a night of
     * converting left every original where it was until morning, and the phone ran out of room. null = nothing to ask.
     */
    fun allowRequest(ctx: Context): android.app.PendingIntent? { if (Build.VERSION.SDK_INT < 30) return null
        val l = Db.queued().filter { it.mediaId > 0 && Over.dec(it.over).dest() >= Dest.REPLACE_TRASH }.map { Uri.parse(it.uri) }.distinct().filter { !mayTouch(ctx, it) }.take(2000)
        if (l.isEmpty()) return null
        return try { Diag.count("allow.asked", l.size); MediaStore.createWriteRequest(ctx.contentResolver, l) }
        catch (e: Throwable) {   // one that is gone meanwhile spoils the whole list: only those still there
            try { val there = l.filter { u -> ctx.contentResolver.query(u, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.moveToFirst() } == true }; if (there.isEmpty()) null else MediaStore.createWriteRequest(ctx.contentResolver, there) }
            catch (e2: Throwable) { CrashLog.record(e2, "allow.request"); null } } }
    fun report(ctx: Context): String = try { val l = Db.queued().filter { it.mediaId > 0 }; "media management ${canSilent(ctx)} · allowed ${l.count { mayTouch(ctx, Uri.parse(it.uri)) }} of ${l.size} waiting" } catch (_: Throwable) { "?" }

    /** From the service: what this app may do without a dialog, screen off or not. The rest waits until the app is opened. */
    @Synchronized fun trySilent(ctx: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        // delete for good (replace setting). Files this app may delete itself go now; for the others Android needs
        // its request started from the open app (no dialog with Media management), like the trash.
        safer(); val del = sure(ctx, Db.replacePending())
        if (del.isNotEmpty()) {
            for (it in del) try { if (ctx.contentResolver.delete(Uri.parse(it.uri), null, null) > 0) Diag.count("delete.direct") } catch (_: SecurityException) { Diag.count("delete.needs_app") } catch (e: Throwable) { CrashLog.record(e, "delete.direct") }
            refresh(ctx)
        }
        val list = sure(ctx, Db.trashPending()); if (list.isEmpty()) return
        val uris = list.map { Uri.parse(it.uri) }
        try {
            for (u in uris) try { if (ctx.contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }, null, null) > 0) Diag.count("trash.direct") } catch (_: SecurityException) { Diag.count("trash.needs_app") }
            if (canSilent(ctx) && Jobs.visible && uris.any { !isTrashed(ctx, it) }) MediaStore.createTrashRequest(ctx.contentResolver, uris.filter { !isTrashed(ctx, it) }, true).send()
        } catch (e: Throwable) { CrashLog.record(e, "trash.silent"); Diag.count("trash.silent_fail") }
        if (uris.any { !isTrashed(ctx, it) }) Thread.sleep(800)
        refresh(ctx)
        Diag.count("trash.silent_done", Db.trashed().count { t -> list.any { it.id == t.id } })
    }
}
