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
     * After a file is done and its quality measured: should its original go to the trash now? Not while the quality is
     * still being measured (it needs the original), and never when the measured quality is clearly below the target.
     */
    fun wanted(it: Item) = Prefs.autoTrash && it.mediaId > 0 && it.origTrashed == 0 && it.status == "done" && it.vmaf != -1.0 &&
        !(it.vmaf > 0 && it.vmaf < Prefs.quality - 8) && !Over.dec(it.over).o.mute

    fun mark(it: Item) { if (wanted(it)) Db.save(it.copy(origTrashed = 2)) }

    /** Re-reads what Android did: trashed → 1; restored or never trashed → 0 (unless still pending). */
    fun refresh(ctx: Context) {
        for (it in Db.trashPending()) if (isTrashed(ctx, Uri.parse(it.uri))) Db.save(it.copy(origTrashed = 1))
    }

    /** From the service: only possible without a dialog (Media management). Tries a direct update, then Android's request. */
    fun trySilent(ctx: Context) {
        if (!canSilent(ctx) || Build.VERSION.SDK_INT < 30) return
        val list = Db.trashPending(); if (list.isEmpty()) return
        val uris = list.map { Uri.parse(it.uri) }
        try {
            for (u in uris) try { ctx.contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }, null, null) } catch (_: SecurityException) {}
            if (uris.any { !isTrashed(ctx, it) }) MediaStore.createTrashRequest(ctx.contentResolver, uris.filter { !isTrashed(ctx, it) }, true).send()
        } catch (e: Throwable) { CrashLog.record(e, "trash.silent"); Diag.count("trash.silent_fail") }
        Thread.sleep(800)
        refresh(ctx)
        Diag.count("trash.silent_done", Db.trashed().count { t -> list.any { it.id == t.id } })
    }
}
