package com.goonightza.meconverter.engine

import android.app.PendingIntent
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A video found on the phone (from Android's media list: no file is opened for this). */
data class Vid(val id: Long, val uri: Uri, val name: String, val size: Long, val durMs: Long, val w: Int, val h: Int, val rel: String, val taken: Long) {
    private val px get() = if (w > 0 && h > 0) w.toDouble() * h else 1920.0 * 1080
    /** Rough bits per pixel, assuming 30 fps (the real number is read when the video is analysed). */
    val bppQuick get() = if (durMs > 0) size * 8.0 * 1000 / durMs / (px * 30) else 0.0
    val short get() = if (w > 0 && h > 0) minOf(w, h) else 1080
    fun estNew(mode: String): Long {
        val f = (minOf(short, Prefs.maxShort).toDouble() / short).coerceAtMost(1.0)
        val bpp = if (mode == "fast") 0.065 else if (mode == "small") 0.024 else 0.03
        return ((px * f * f * 30 * bpp + 64_000) * durMs / 8000).toLong().coerceAtMost(size)
    }
    fun estSave(mode: String) = size - estNew(mode)
}

object Library {
    var all by mutableStateOf<List<Vid>>(emptyList()); private set
    var cand by mutableStateOf<List<Vid>>(emptyList()); private set
    var skipped by mutableStateOf<List<Vid>>(emptyList()); private set
    var done by mutableStateOf<List<Vid>>(emptyList()); private set
    var dups by mutableStateOf<List<List<Vid>>>(emptyList()); private set
    var scanning by mutableStateOf(false); private set
    var progress by mutableFloatStateOf(0f); private set
    var scannedAt by mutableStateOf(0L); private set

    fun isMine(v: Vid, outs: Set<String>) = v.rel.contains("MeConverter") || v.name.endsWith("_mc.mp4") || v.uri.toString() in outs

    suspend fun scan(ctx: Context) = withContext(Dispatchers.IO) {
        if (scanning) return@withContext
        scanning = true; progress = 0f
        try {
            val t0 = System.currentTimeMillis()
            val col = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            val proj = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT, MediaStore.Video.Media.RELATIVE_PATH, MediaStore.Video.Media.DATE_TAKEN)
            val list = ArrayList<Vid>()
            ctx.contentResolver.query(col, proj, null, null, "${MediaStore.Video.Media.SIZE} DESC")?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    list.add(Vid(id, ContentUris.withAppendedId(col, id), c.getString(1) ?: "video", c.getLong(2), c.getLong(3), c.getInt(4), c.getInt(5), c.getString(6) ?: "", c.getLong(7)))
                }
            }
            val outs = Db.outputUris()
            val mine = list.filter { isMine(it, outs) }.map { it.id }.toSet()
            val mode = Prefs.mode
            val cd = ArrayList<Vid>(); val sk = ArrayList<Vid>(); val dn = ArrayList<Vid>()
            for (v in list) {
                if (v.id in mine) continue
                val row = Db.byMedia(v.id)
                when {
                    row != null && row.status == "done" && row.size == v.size -> dn.add(v)
                    row != null && row.status in listOf("skipped", "dup") && row.size == v.size -> sk.add(v)
                    v.durMs < 1500 || v.size < 3_000_000 -> sk.add(v)
                    v.bppQuick < 0.045 && v.short <= Prefs.maxShort -> sk.add(v)
                    v.estSave(mode) < v.size * 0.15 -> sk.add(v)
                    else -> cd.add(v)
                }
            }
            // duplicates: same size and length first (cheap), then the same fingerprint (reads 128 KB of each)
            val groups = list.filter { it.id !in mine && it.size > 0 }.groupBy { it.size to it.durMs / 1000 }.values.filter { it.size >= 2 }
            val dg = ArrayList<List<Vid>>()
            for ((k, g) in groups.withIndex()) {
                progress = k.toFloat() / groups.size.coerceAtLeast(1)
                val byFp = g.groupBy { v -> Db.seen(v.id, v.size) ?: try { Probe.fingerprint(ctx, v.uri, v.size, v.durMs).also { Db.putSeen(v.id, v.size, it) } } catch (_: Throwable) { "x${v.id}" } }
                byFp.values.filter { it.size >= 2 }.forEach { dg.add(it.sortedBy { v -> if (v.taken > 0) v.taken else Long.MAX_VALUE }) }
            }
            val dupExtra = dg.flatMap { it.drop(1) }.map { it.id }.toSet()
            all = list; cand = cd.filter { it.id !in dupExtra }.sortedByDescending { it.estSave(mode) }; skipped = sk; done = dn; dups = dg
            scannedAt = System.currentTimeMillis()
            Diag.time("scan", scannedAt - t0); Diag.note("scan", "videos ${list.size} · candidates ${cand.size} · skip ${sk.size} · done ${dn.size} · dup groups ${dg.size}")
        } finally { scanning = false; progress = 1f }
    }

    /** Seconds of work per second of video, learned on this phone (start values are guesses). */
    fun speed(mode: String): Double = Prefs.long("speed_$mode", 0L).takeIf { it > 0 }?.let { it / 1000.0 } ?: when (mode) { "fast" -> 0.3; "small" -> 8.0; else -> 2.5 }
    fun learnSpeed(mode: String, workMs: Long, videoMs: Long) {
        if (videoMs <= 0) return
        val now = workMs.toDouble() / videoMs; val old = speed(mode)
        Prefs.putLong("speed_$mode", ((old * 0.7 + now * 0.3) * 1000).toLong())
    }
    fun estMs(vs: List<Vid>, mode: String): Long = (vs.sumOf { it.durMs } * speed(mode)).toLong()

    /** Adds videos to the queue, biggest saving first. Videos already queued or finished are left alone. */
    fun enqueue(vs: List<Vid>, mode: String, over: String = "") {
        for (v in vs) {
            val row = Db.byMedia(v.id)
            if (row != null && row.status in listOf("queued", "running") ) continue
            if (row != null && row.status in listOf("done", "skipped", "dup") && row.size == v.size && over.isEmpty()) continue
            Db.save(Item(id = if (row != null && row.status in listOf("failed", "skipped")) row.id else 0, mediaId = v.id, uri = v.uri.toString(), name = v.name, relPath = v.rel,
                size = v.size, durMs = v.durMs, dateTaken = v.taken, status = "queued", mode = mode, over = over, estSave = v.estSave(mode),
                ts = System.currentTimeMillis(), prio = v.estSave(mode) / 1_000_000))
        }
    }
    /** A video picked from another app (not in the media list). */
    fun enqueueUri(ctx: Context, uri: Uri, mode: String, over: String) {
        val i = Probe.read(ctx, uri)
        if (i.mediaId > 0) { enqueue(listOf(Vid(i.mediaId, uri, i.name, i.size, i.durMs, i.dw, i.dh, i.relPath, i.dateTaken)), mode, over); return }
        val row = Db.byUri(uri.toString())
        if (row != null && row.status in listOf("queued", "running")) return
        Db.save(Item(id = row?.id ?: 0, uri = uri.toString(), name = i.name, size = i.size, durMs = i.durMs, status = "queued", mode = mode, over = over,
            ts = System.currentTimeMillis(), prio = 1_000_000))
    }

    /** Android's own "move to trash" request (the user confirms once for the whole list). Android 11+. */
    fun trashRequest(ctx: Context, uris: List<Uri>, trash: Boolean = true): PendingIntent? =
        if (Build.VERSION.SDK_INT >= 30 && uris.isNotEmpty()) MediaStore.createTrashRequest(ctx.contentResolver, uris, trash) else null
}
