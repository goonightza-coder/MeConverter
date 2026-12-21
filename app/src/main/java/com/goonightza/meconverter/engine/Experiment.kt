package com.goonightza.meconverter.engine

import android.net.Uri
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appCtx
import java.io.File
import java.util.Locale

/**
 * One test per phone, run only when the queue is empty (it never delays a file): the same part of a real video made
 * twice at the same bits, keyframes every 10 s and every 20 s, and both measured (VMAF). Longer spacing is kept when
 * it gives clearly better quality for the same size; the learning then lowers the bits. 20 s at most, so scrubbing
 * through a video in the gallery stays quick.
 */
object Experiment {
    private val dir get() = File(appCtx.filesDir, "exp")
    fun pending(): Boolean = !Prefs.bool("expGopDone", false)

    /** A measured piece of a long video, kept once for the test (a copy; the original is never touched). */
    fun offer(ref: File, p: Plan, kb: Int) {
        if (!pending() || p.fps != null && p.fps < 20f) return
        try {
            val d = dir.apply { mkdirs() }; val f = File(d, "ref.mp4")
            if (f.exists()) return
            ref.copyTo(File(d, "ref.part"), true).renameTo(f)
            Prefs.putString("expPlan", Planner.enc(p)); Prefs.putInt("expKb", kb)
        } catch (e: Throwable) { CrashLog.record(e, "exp.offer") }
    }

    suspend fun runIfReady() {
        if (!pending()) return
        val ref = File(dir, "ref.mp4"); if (!ref.exists()) return
        val p = Planner.dec(Prefs.string("expPlan", "")) ?: run { finish(10, "no plan"); return }
        val kb = Prefs.int("expKb", 0).takeIf { it > 0 } ?: run { finish(10, "no bits"); return }
        try {
            val info = Probe.read(appCtx, Uri.fromFile(ref))
            val way = Fast.ways(p.codec).firstOrNull() ?: run { finish(10, "no encoder"); return }
            val res = listOf(10f, 20f).map { g ->
                Convert.gate(0)
                val out = File(dir, "g${g.toInt()}.mp4")
                Fast.piece(appCtx, Uri.fromFile(ref), info, p, way, kb * 1000L, out, gop = g) { }
                val v = Quality.score(ref.path, out.path, p, info.durMs, emptyList())?.mean
                Triple(g, out.length(), v).also { out.delete() }
            }
            val (a, b) = res
            val va = a.third; val vb = b.third
            val keep = if (va != null && vb != null && vb > va + 0.3 && b.second <= a.second * 1.03) 20 else 10
            finish(keep, String.format(Locale.US, "keyframes every 10 s: %d KB VMAF %.1f · every 20 s: %d KB VMAF %.1f -> %d s",
                a.second / 1000, va ?: -1.0, b.second / 1000, vb ?: -1.0, keep))
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Throwable) { CrashLog.record(e, "exp.gop"); finish(10, "failed: ${e.javaClass.simpleName}") }
    }

    private fun finish(gop: Int, why: String) {
        Prefs.putInt("gopS", gop); Prefs.putBool("expGopDone", true)
        Diag.note("exp.gop", why); Diag.count("exp.gop_$gop")
        dir.deleteRecursively()
    }
}
