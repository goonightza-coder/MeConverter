package com.goonightza.meconverter.engine

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.t
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * "Check converted files" (3.14): every converted file's structure is read (no decoding, seconds a file) for parameter
 * sets between the slices of a picture, which FFmpeg-based players show as green flashes. Files whose sets are copies
 * of the header's are repaired in place (the sets taken out, no picture changes); others can be made again.
 * Runs in [CheckService], so it carries on when the app is swiped away (3.13: it stopped there).
 */
object Recheck {
    var running by mutableStateOf(false); private set
    var progress by mutableFloatStateOf(0f); private set
    var label by mutableStateOf(""); private set
    /** Repairable files (null: not checked yet). */
    var fixable by mutableStateOf<List<Item>?>(null); private set
    /** Files that need making again. */
    var remake by mutableStateOf<List<Item>>(emptyList()); private set
    var fixed by mutableIntStateOf(-1); private set

    suspend fun scan(ctx: Context, onP: (Float, String) -> Unit = { _, _ -> }) {
        if (running) return
        running = true; progress = 0f; fixed = -1
        try {
            val rows = withContext(Dispatchers.IO) { Db.history().filter { it.outUri.isNotEmpty() } }
            val fx = ArrayList<Item>(); val rm = ArrayList<Item>(); val notes = ArrayList<String>()
            val t0 = System.currentTimeMillis()
            rows.forEachIndexed { k, it ->
                currentCoroutineContext().ensureActive()
                label = it.name; onP(progress, it.name)
                val rep = withContext(Dispatchers.IO) { Nal.scan(ctx, Uri.parse(it.outUri)) }
                if (rep != null && rep.hevc && !rep.clean) { if (rep.strippable) fx.add(it) else rm.add(it); notes.add("${it.name}: ${rep.text()}") }
                progress = (k + 1f) / rows.size.coerceAtLeast(1)
            }
            fixable = fx; remake = rm
            Diag.count("recheck.files", rows.size); Diag.count("recheck.fixable", fx.size); Diag.count("recheck.remake", rm.size)
            Diag.time("recheck.all", System.currentTimeMillis() - t0)
            Diag.note("recheck.found", if (notes.isEmpty()) "${rows.size} files, all clean" else notes.takeLast(4).joinToString(" | "))
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "recheck") }
        finally { running = false; label = "" }
    }

    /** Takes the in-band parameter sets out of each repairable file and writes it back in place (its picture unchanged). */
    suspend fun repair(ctx: Context, onP: (Float, String) -> Unit = { _, _ -> }) {
        val list = fixable ?: return
        if (running || list.isEmpty()) return
        running = true; progress = 0f; var ok = 0
        try {
            list.forEachIndexed { k, it ->
                currentCoroutineContext().ensureActive()
                label = it.name; onP(progress, it.name)
                if (withContext(Dispatchers.IO) { fixOne(ctx, it) }) ok++
                progress = (k + 1f) / list.size
            }
            Diag.count("recheck.repaired", ok)
            fixed = ok; fixable = emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "repair") }
        finally { running = false; label = "" }
    }

    private suspend fun fixOne(ctx: Context, it: Item): Boolean {
        val uri = Uri.parse(it.outUri)
        val dir = File(ctx.cacheDir, "repair").apply { mkdirs() }
        val inCopy = File(dir, "in.mp4"); val out = File(dir, "out.mp4")
        try {
            var src = try { File(Probe.read(ctx, uri).path) } catch (_: Throwable) { null }
            val need = it.outSize.coerceAtLeast(1) * (if (src != null && src.canRead()) 11 else 22) / 10
            if (dir.usableSpace < need) { Diag.count("repair.no_space"); return false }
            if (src == null || !src.canRead()) {
                ctx.contentResolver.openInputStream(uri)?.use { ins -> inCopy.outputStream().use { ins.copyTo(it, 1 shl 20) } } ?: return false
                src = inCopy
            }
            if (!Nal.strip(src, out, "ps_repair")) return false
            // written back over the same file (the app made it); fingerprint and size follow
            ctx.contentResolver.openOutputStream(uri, "wt")?.use { os -> out.inputStream().use { it.copyTo(os, 1 shl 20) } } ?: return false
            val size = out.length()
            val fp = try { Probe.fingerprint(ctx, uri, size, it.durMs) } catch (_: Throwable) { it.outFp }
            Db.get(it.id)?.let { now -> Db.save(now.copy(outSize = size, outFp = fp)) }
            return true
        } catch (e: Throwable) { CrashLog.record(e, "repair.file"); Diag.count("repair.fail"); return false }
        finally { inCopy.delete(); out.delete() }
    }

    /** Files that cannot be repaired: their new file deleted, their original queued again (if it is still there). */
    fun redo(ctx: Context) {
        val list = remake.filter { it.origTrashed == 0 }
        list.forEach {
            try { ctx.contentResolver.delete(Uri.parse(it.outUri), null, null) } catch (_: Throwable) {}
            Db.save(it.copy(status = "failed", reason = t("ภาพเสียบางช่วง · บีบใหม่", "Faulty frames · made again"), outUri = ""))
            Library.enqueueUri(ctx, Uri.parse(it.uri), it.over)
        }
        Diag.count("recheck.redo", list.size); remake = remake - list.toSet(); Jobs.tick++
    }
}
