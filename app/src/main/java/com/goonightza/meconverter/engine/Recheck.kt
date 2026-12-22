package com.goonightza.meconverter.engine

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.t
import java.io.File

/**
 * "Check converted files" (3.7): files made before the join check existed are decoded around every place a join could
 * be (each minute, and the middle for 40–90 s clips). Faulty ones can be made again from their originals.
 */
object Recheck {
    var running by mutableStateOf(false); private set
    var progress by mutableFloatStateOf(0f); private set
    var found by mutableStateOf<List<Item>?>(null); private set

    suspend fun scan(ctx: Context) {
        if (running) return
        running = true; progress = 0f; found = null
        try {
            val all = Db.history().filter { it.outUri.isNotEmpty() && it.durMs > 40_000 }
            val bad = ArrayList<Item>()
            all.forEachIndexed { k, it ->
                try {
                    val path = Probe.read(ctx, Uri.parse(it.outUri)).path
                    if (path.isNotEmpty() && File(path).canRead()) {
                        val d = it.durMs * 1000
                        // every minute covers the piece lengths of every version (1 and 2 minutes); 40–90 s clips: the middle
                        val b = if (it.durMs <= 90_000) listOf(0L, d / 2) else (0L until d step 60_000_000L).toList()
                        // every frame for green flashes (3.13: the joins and keyframes alone missed them), and the joins decoded
                        val fl = Convert.flashes(File(path), "recheck")
                        val dec = Convert.decodeCheck(File(path), b, it.durMs, after = 4.0, quiet = true)
                        if (dec.isNotEmpty() || !fl.isNullOrEmpty()) { bad.add(it)
                            Diag.note("recheck.found", (Diag.noteOf("recheck.found").split(" | ").filter { x -> x.isNotBlank() }.takeLast(3) +
                                "${it.name}: ${fl?.size ?: 0} flashes" + (fl?.take(6)?.joinToString(", ", " at ") { s -> "${(s / 60).toInt()}:${"%02d".format((s % 60).toInt())}" } ?: "") +
                                (if (dec.isNotEmpty()) " · ${dec.size} faulty joins" else "")).joinToString(" | ")) }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "recheck") }
                progress = (k + 1f) / all.size.coerceAtLeast(1)
            }
            Diag.count("recheck.files", all.size); if (bad.isNotEmpty()) Diag.count("recheck.bad", bad.size)
            found = bad
        } finally { running = false }
    }

    /** Faulty new files are deleted and their originals queued again (only where the original is still in place). */
    fun redo(ctx: Context): Int {
        val l = found ?: return 0
        var n = 0
        for (it in l) {
            if (it.origTrashed != 0) continue
            try { ctx.contentResolver.delete(Uri.parse(it.outUri), null, null) } catch (_: Throwable) {}
            Db.save(it.copy(status = "failed", reason = t("ภาพเสียบางช่วง · บีบใหม่", "Faulty frames · made again"), outUri = ""))
            Library.enqueueUri(ctx, Uri.parse(it.uri), it.over); n++
        }
        Diag.count("recheck.redo", n); found = null; Jobs.tick++
        return n
    }
}
