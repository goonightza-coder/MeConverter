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
    fun pending(): Boolean = !Prefs.bool("expGopDone", false) || !Prefs.bool("expBfDone", false) || !Prefs.bool("expPrioDone", false)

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
        val p = Planner.dec(Prefs.string("expPlan", "")) ?: run { end(); return }
        val kb = Prefs.int("expKb", 0).takeIf { it > 0 } ?: run { end(); return }
        try {
            val info = Probe.read(appCtx, Uri.fromFile(ref))
            val way = Fast.ways(p.codec).firstOrNull { it.tuned } ?: run { end(); return }
            /** The same part at the same bits with one setting changed: size and VMAF. */
            suspend fun make(name: String, gop: Float, bf: Int): Pair<Long, Double?> {
                Convert.gate(0)
                val out = File(dir, "$name.mp4")
                Fast.piece(appCtx, Uri.fromFile(ref), info, p, way, kb * 1000L, out, gop = gop, bf = bf) { }
                val v = Quality.score(ref.path, out.path, p, info.durMs, emptyList())?.mean
                return (out.length() to v).also { out.delete() }
            }
            // a change is kept only when it gives clearly better quality for (about) the same size
            fun better(a: Pair<Long, Double?>, b: Pair<Long, Double?>) = a.second != null && b.second != null && b.second!! > a.second!! + 0.3 && b.first <= a.first * 1.03
            if (!Prefs.bool("expGopDone", false)) {
                val a = make("g10", 10f, Fast.bFrames()); val b = make("g20", 20f, Fast.bFrames())
                val keep = if (better(a, b)) 20 else 10
                Prefs.putInt("gopS", keep); Prefs.putBool("expGopDone", true); Diag.count("exp.gop_$keep")
                Diag.note("exp.gop", String.format(Locale.US, "keyframes every 10 s: %d KB VMAF %.1f · every 20 s: %d KB VMAF %.1f -> %d s", a.first / 1000, a.second ?: -1.0, b.first / 1000, b.second ?: -1.0, keep))
            }
            if (!Prefs.bool("expBfDone", false)) {
                val g = Fast.gopS()
                val a = make("b2", g, 2); val r0 = Diag.get("enc.tuned_refused"); val b = make("b3", g, 3)
                // a chip that refuses the setting (falls back to Media3's) or ignores it (the same file twice): nothing to keep
                val keep = if (better(a, b) && b.first != a.first && Diag.get("enc.tuned_refused") == r0) 3 else 2
                Prefs.putInt("bFrames", keep); Prefs.putBool("expBfDone", true); Diag.count("exp.bframes_$keep")
                Diag.note("exp.bframes", String.format(Locale.US, "2 B-frames: %d KB VMAF %.1f · 3 B-frames: %d KB VMAF %.1f -> %d", a.first / 1000, a.second ?: -1.0, b.first / 1000, b.second ?: -1.0, keep))
            }
            if (!Prefs.bool("expPrioDone", false)) {
                // realtime (0) or "as fast as possible" (1): only the time differs; made in turns, A B A B, against warm-up
                suspend fun timed(pr: Int): Long { Convert.gate(0); val out = File(dir, "p$pr.mp4"); val t0 = System.currentTimeMillis()
                    Fast.piece(appCtx, Uri.fromFile(ref), info, p, way, kb * 1000L, out, prio = pr) { }; return (System.currentTimeMillis() - t0).also { out.delete() } }
                timed(1)   // warm-up, not counted
                val r1 = timed(1); val r0 = timed(0); val r1b = timed(1); val r0b = timed(0)
                val one = (r1 + r1b) / 2.0; val zero = (r0 + r0b) / 2.0
                val keep = if (zero < one * 0.95) 0 else 1
                Prefs.putInt("encPrio", keep); Prefs.putBool("expPrioDone", true); Diag.count("exp.prio_$keep")
                Diag.note("exp.prio", String.format(Locale.US, "as fast as possible %.1f s · realtime %.1f s -> %s", one / 1000, zero / 1000, if (keep == 0) "realtime" else "as fast as possible"))
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Throwable) { CrashLog.record(e, "exp"); Diag.note("exp.failed", e.javaClass.simpleName)
            Prefs.putBool("expGopDone", true); Prefs.putBool("expBfDone", true); Prefs.putBool("expPrioDone", true) }
        end()
    }

    private fun end() { dir.deleteRecursively() }
}
