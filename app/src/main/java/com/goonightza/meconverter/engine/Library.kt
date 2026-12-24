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
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

/** A video found on the phone (from Android's media list: no file is opened for this). */
data class Vid(val id: Long, val uri: Uri, val name: String, val size: Long, val durMs: Long, val w: Int, val h: Int, val rel: String, val taken: Long, val added: Long = 0) {
    private val px get() = if (w > 0 && h > 0) w.toDouble() * h else 1920.0 * 1080
    /** Rough bits per pixel, assuming 30 fps (the real number is read when the video is analysed). */
    val bppQuick get() = if (durMs > 0) size * 8.0 * 1000 / durMs / (px * 30) else 0.0
    val short get() = if (w > 0 && h > 0) minOf(w, h) else 1080
    /** Rough new size before any frame is looked at (the same model as the planner, for an ordinary video at 30 fps). */
    fun estNew(): Long {
        val f = (minOf(short, Prefs.maxShort).toDouble() / short).coerceAtMost(1.0)
        val opx = px * f * f
        val resF = Math.pow(2_073_600.0 / opx, 0.35).coerceIn(0.55, 2.3)
        val qf = Planner.qf(Prefs.quality)
        val bpp = 0.06 * resF * qf * Learn.k("general", minOf(short, Prefs.maxShort)) * Planner.codecFactor(Caps.best())
        return ((opx * 30 * bpp + (if (Prefs.muteAll) 0 else 56_000)) * durMs / 8000).toLong().coerceAtMost(size)
    }
    fun estSave() = size - estNew()
    /** Added in the last 3 days (Home marks it "new"). */
    val isNew get() = added > 0 && System.currentTimeMillis() / 1000 - added < 3 * 86_400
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
    /** Videos queued again from Home since the last scan (left out of Home's list until then). */
    var redo by mutableStateOf<Set<Long>>(emptySet()); private set
    fun markRedo(id: Long) { redo = redo + id }
    /** Worth-converting videos added since the app last asked about new ones. */
    var fresh by mutableStateOf<List<Vid>>(emptyList()); private set
    /** "Not now" / "convert": new videos up to now are no longer offered as new. */
    fun seenNew() { val m = all.maxOfOrNull { it.added } ?: 0L; Prefs.putLong("lastAdded", m); fresh = emptyList() }

    fun isMine(v: Vid, outs: Set<String>) = v.rel.contains("MeConverter") || v.name.endsWith("_mc.mp4") || v.uri.toString() in outs

    suspend fun scan(ctx: Context) = withContext(Dispatchers.IO) {
        if (scanning) return@withContext
        scanning = true; progress = 0f
        try {
            val t0 = System.currentTimeMillis()
            val col = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            val proj = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT, MediaStore.Video.Media.RELATIVE_PATH, MediaStore.Video.Media.DATE_TAKEN, MediaStore.Video.Media.DATE_ADDED)
            val list = ArrayList<Vid>()
            ctx.contentResolver.query(col, proj, null, null, "${MediaStore.Video.Media.SIZE} DESC")?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    list.add(Vid(id, ContentUris.withAppendedId(col, id), c.getString(1) ?: "video", c.getLong(2), c.getLong(3), c.getInt(4), c.getInt(5), c.getString(6) ?: "", c.getLong(7), c.getLong(8)))
                }
            }
            // .mp4 files in fragments (downloads) can be listed with no length at all; FFmpeg reads it (only those files,
            // remembered by size so it is read once)
            for (k in list.indices) { val v = list[k]
                if (v.durMs < 1500 && v.size >= 3_000_000 && v.name.lowercase().endsWith(".mp4")) {
                    val key = "fragLen_${v.id}_${v.size}"
                    val known = Prefs.long(key, -1)
                    val d = if (known >= 0) known else {
                        val path = "/storage/emulated/0/" + v.rel + v.name
                        (if (Probe.fragmented(path)) Probe.ffDurMs(path) else 0L).also { Prefs.putLong(key, it) }
                    }
                    if (d > 1500) list[k] = v.copy(durMs = d)
                } }
            val outs = Db.outputUris()
            val mine = list.filter { isMine(it, outs) }.map { it.id }.toSet()
            val cd = ArrayList<Vid>(); val sk = ArrayList<Vid>(); val dn = ArrayList<Vid>()
            for (v in list) {
                if (v.id in mine) continue
                val row = Db.byMedia(v.id)
                when {
                    row != null && row.status == "done" && row.size == v.size && !row.fp.startsWith("old:") -> dn.add(v)
                    row != null && row.status in listOf("skipped", "dup") && row.size == v.size && !row.fp.startsWith("old:") -> sk.add(v)
                    v.durMs < 1500 || v.size < 3_000_000 -> sk.add(v)
                    v.bppQuick < 0.045 && v.short <= Prefs.maxShort -> sk.add(v)
                    v.estSave() < v.size * 0.15 -> sk.add(v)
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
            // the lists the screens draw are swapped on the main thread (3.18)
            val cand1 = cd.filter { it.id !in dupExtra }.sortedByDescending { it.estSave() }
            withContext(Dispatchers.Main) { all = list; cand = cand1; skipped = sk; done = dn; dups = dg }
            // the biggest candidates are looked at now (CPU, while nothing converts), so pressing "convert" starts the
            // encoder at once instead of after the analysis
            // (a file that took long once is not looked at again at every start)
            val slow = Prefs.string("slowAna", "").split(',').toSet()
            if (!Jobs.running && Convert.heatNow() < 2) cand.take(3).filter { "${it.id}" !in slow }.forEach { v -> if (!Convert.aheadByMedia.containsKey(v.id))
                Convert.aheadByMedia[v.id] = v.size to com.goonightza.meconverter.core.appScope.async(Dispatchers.Default) {
                    val t0 = System.currentTimeMillis()
                    try { Analyze.quick(ctx, Probe.read(ctx, v.uri)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { null }
                        .also { if (System.currentTimeMillis() - t0 > 9_000) Prefs.putString("slowAna", (slow + "${v.id}").filter { it.isNotEmpty() }.takeLast(50).joinToString(",")) } } }
            // first scan ever: nothing counts as new yet
            if (Prefs.long("lastAdded", -1) < 0) Prefs.putLong("lastAdded", list.maxOfOrNull { it.added } ?: 0L)
            val last = Prefs.long("lastAdded", 0); val queued = Db.queued().map { it.mediaId }.toSet()
            val fresh1 = cand1.filter { it.added > last && it.id !in queued }; val now = System.currentTimeMillis()
            withContext(Dispatchers.Main) { fresh = fresh1; scannedAt = now; redo = emptySet() }
            Diag.time("scan", scannedAt - t0); Diag.note("scan", "videos ${list.size} · candidates ${cand.size} · skip ${sk.size} · done ${dn.size} · dup groups ${dg.size}")
        } finally { scanning = false; progress = 1f }
    }

    /** Seconds of work per second of video, learned on this phone (start values are guesses). */
    fun speed(): Double = Prefs.long("speed_fast", 0L).takeIf { it > 0 }?.let { it / 1000.0 } ?: 0.25
    fun learnSpeed(workMs: Long, videoMs: Long) {
        if (videoMs <= 0) return
        val now = workMs.toDouble() / videoMs; val old = speed()
        Prefs.putLong("speed_fast", ((old * 0.7 + now * 0.3) * 1000).toLong())
    }
    fun estMs(vs: List<Vid>): Long = (vs.sumOf { it.durMs } * speed()).toLong()

    /** Adds videos to the queue, biggest saving first. Videos already queued or finished are left alone. */
    fun enqueue(vs: List<Vid>, over: String = "", prio: Long? = null) {
        val mode = "fast"
        for (v in vs) {
            val row = Db.byMedia(v.id)
            if (row != null && row.status in listOf("queued", "running") ) continue
            if (row != null && row.status in listOf("done", "skipped", "dup") && row.size == v.size && over.isEmpty() && !row.fp.startsWith("old:")) continue
            Db.save(Item(id = if (row != null && row.status in listOf("failed", "skipped")) row.id else 0, mediaId = v.id, uri = v.uri.toString(), name = v.name, relPath = v.rel,
                size = v.size, durMs = v.durMs, dateTaken = v.taken, status = "queued", mode = mode, over = over, estSave = v.estSave(),
                ts = System.currentTimeMillis(), prio = prio ?: (v.estSave() / 1_000_000)))
        }
    }
    /** True for a queue entry skipped only because the video was converted before. */
    fun convertedBefore(i: Item) = i.status == "skipped" && i.fp.isNotEmpty() && (i.reason == "เคยบีบแล้ว" || i.reason == "Converted before")
    /** Converts a video again that was converted before: the earlier entry stops matching, this one goes first in the queue. */
    fun again(i: Item) { Db.forget(i.fp, keep = i.id); Db.save(i.copy(status = "queued", reason = "", ts = System.currentTimeMillis(), prio = Long.MAX_VALUE / 4)); Diag.count("again") }
    /** A video picked from another app (not in the media list). */
    fun enqueueUri(ctx: Context, uri: Uri, over: String, prio: Long = 1_000_000) {
        val i = Probe.read(ctx, uri)
        if (i.mediaId > 0) { enqueue(listOf(Vid(i.mediaId, uri, i.name, i.size, i.durMs, i.dw, i.dh, i.relPath, i.dateTaken)), over, prio); return }
        val row = Db.byUri(uri.toString())
        if (row != null && row.status in listOf("queued", "running")) return
        Db.save(Item(id = row?.id ?: 0, uri = uri.toString(), name = i.name, size = i.size, durMs = i.durMs, status = "queued", mode = "fast", over = over,
            ts = System.currentTimeMillis(), prio = prio))
    }

    /** Android's own "move to trash" request (the user confirms once for the whole list). Android 11+. */
    /** Android's "permanently delete" request (no dialog with Media management). */
    fun deleteRequest(ctx: Context, uris: List<Uri>): android.app.PendingIntent? = try {
        if (Build.VERSION.SDK_INT >= 30 && uris.isNotEmpty()) MediaStore.createDeleteRequest(ctx.contentResolver, uris) else null
    } catch (e: Throwable) { CrashLog.record(e, "delete.request"); null }

    fun trashRequest(ctx: Context, uris: List<Uri>, trash: Boolean = true): PendingIntent? =
        if (Build.VERSION.SDK_INT >= 30 && uris.isNotEmpty()) MediaStore.createTrashRequest(ctx.contentResolver, uris, trash) else null
}
