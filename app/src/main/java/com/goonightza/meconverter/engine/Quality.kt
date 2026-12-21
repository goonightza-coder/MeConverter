package com.goonightza.meconverter.engine

import android.net.Uri
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appCtx
import java.io.File
import java.util.Locale

/**
 * Quality of a finished file (VMAF, 0–100), measured by the CPU while the encoder chip is busy with the next file, so
 * it adds no time. A few 2-second pieces are compared with the original, scaled the same way. The score is shown in
 * History and teaches Learn how many bits this kind of video needs on this phone.
 */
object Quality {
    /** Scores of the pieces compared for the last file (diagnostics). */
    @Volatile var lastSpots = ""
    private fun sec(ms: Long) = String.format(Locale.US, "%.3f", ms / 1000.0)

    /** Pieces to compare: the start, and points on the 10-second keyframe grid (cheap to jump to). */
    fun spots(durMs: Long): List<Pair<Long, Long>> {
        if (durMs <= 6000) return listOf(0L to (durMs - 100).coerceAtLeast(500))
        val len = 2000L; val last = durMs - len - 200
        val grid = listOf(0L, durMs / 2, durMs * 4 / 5).map { (it / 10_000 * 10_000).coerceIn(0, last) }.distinct()
        return grid.map { it to len }
    }

    /** VMAF of out against src for one finished file, or null when it cannot be measured. */
    suspend fun measure(src: String, out: String, p: Plan, durMs: Long): Double? {
        if (!Ff.available() || !Ff.has("libvmaf")) return null
        if (p.hdr != "") return null   // HDR source vs its new file: VMAF is made for normal (SDR) pictures
        val oi = try { Probe.read(appCtx, Uri.fromFile(File(out))) } catch (_: Throwable) { return null }
        val w = oi.dw; val h = oi.dh
        var worst = 101.0
        val each = ArrayList<String>()
        for ((st, len) in spots(durMs)) {
            fun chain(skipOut: Int, skipRef: Int): String {
                val ref = buildList {
                    p.crop?.let { add("crop=${it.w}:${it.h}:${it.x}:${it.y}") }
                    add("scale=$w:$h:flags=bicubic"); p.fps?.let { add("fps=" + String.format(Locale.US, "%.3f", it)) }
                    add("format=yuv420p"); if (skipRef > 0) add("trim=start_frame=$skipRef"); add("settb=1/1000,setpts=N")
                }.joinToString(",")
                val dis = (if (skipOut > 0) "trim=start_frame=$skipOut," else "") + "format=yuv420p,settb=1/1000,setpts=N"
                return "[0:v]$dis[d];[1:v]$ref[r];[d][r]libvmaf=n_subsample=2:n_threads=2"
            }
            suspend fun vm(c: String) = Ff.run(listOf("-hide_banner", "-nostdin", "-threads", "2", "-ss", sec(st), "-t", sec(len), "-i", out,
                "-ss", sec(st), "-t", sec(len), "-i", src, "-an", "-sn", "-dn", "-lavfi", c, "-f", "null", "-"), "vmaf").vmaf
            var v = vm(chain(0, 0)) ?: return null
            // frames out of step by one (container time rounding) look like bad quality: check both neighbours once
            if (v < Prefs.quality - 12) { val a = vm(chain(1, 0)) ?: 0.0; val b = vm(chain(0, 1)) ?: 0.0
                if (maxOf(a, b) > v) { Diag.count("vmaf.realigned"); v = maxOf(a, b) } }
            worst = minOf(worst, v); each.add("${st / 1000}s " + String.format(Locale.US, "%.1f", v))
        }
        lastSpots = each.joinToString(" · ")
        return if (worst > 100.5) null else worst
    }

    /** Measures every waiting file (called by the service next to the converters). Returns when none is left. */
    suspend fun drain(onDone: (Long) -> Unit) {
        while (true) {
            val q = Db.qaNext() ?: return
            Convert.gate(0)
            val item = Db.get(q.itemId)
            val p = Planner.dec(q.plan)
            var v: Double? = null
            if (item != null && p != null && File(q.src).canRead() && File(q.out).canRead()) {
                val t0 = System.currentTimeMillis()
                v = try { measure(q.src, q.out, p, item.durMs) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { null }
                Diag.time("vmaf.file", System.currentTimeMillis() - t0)
            }
            if (q.tmp) File(q.out).delete()
            Db.deleteQa(q.itemId)
            if (item != null) {
                val now = Db.get(item.id) ?: item
                Db.save(now.copy(vmaf = v ?: -2.0))
                if (v != null && p != null) Learn.update(p.kind, minOf(p.w, p.h), p.k, v, Prefs.quality.toDouble())
                Diag.count(if (v != null) "vmaf.measured" else "vmaf.not_measured")
                onDone(item.id)
            }
        }
    }
}
