package com.goonightza.meconverter.engine

import android.net.Uri
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Db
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
    fun pending(): Boolean = !Prefs.bool("expGopDone", false) || !Prefs.bool("expBfDone", false) || !Prefs.bool("expPrioDone", false) || sizePending()

    /**
     * 3.21, the app's own size tests (for "the smallest file"): a setting is tried on a real part of a long video, made
     * twice at the same bits (as now, and changed), both measured. Score: quality gained + 4 VMAF per halving of size
     * (the encoder's own trade). Three parts from three different videos; kept when the mean is clearly better.
     * Each run is one part per test, only when the queue is empty and the phone is cool.
     */
    private val sizeTests = listOf("qpMin" to 4, "qpMax" to 2)
    private fun sizePending() = sizeTests.any { (k, _) -> !Prefs.bool("exp_${k}_done", false) }
    private const val SIZE_RUNS = 3
    fun sizeSummary(): List<String> = sizeTests.mapNotNull { (k, step) ->
        val n = Prefs.int("exp_${k}_n", 0); if (n == 0 && !Prefs.bool("exp_${k}_done", false)) return@mapNotNull null
        val name = if (k == "qpMin") com.goonightza.meconverter.core.t("พื้นคุณภาพของชิป +$step", "Chip quality floor +$step") else com.goonightza.meconverter.core.t("เพดานคุณภาพของชิป +$step", "Chip quality ceiling +$step")
        val mean = Prefs.long("exp_${k}_sum", 0) / 100.0 / n.coerceAtLeast(1)
        name + ": " + when { !Prefs.bool("exp_${k}_done", false) -> com.goonightza.meconverter.core.t("กำลังทดลอง $n/$SIZE_RUNS", "testing $n/$SIZE_RUNS")
            Prefs.int("${k}Add", 0) != 0 -> com.goonightza.meconverter.core.t("ใช้ต่อ (ดีขึ้น %.1f)".format(mean), "kept (better by %.1f)".format(mean))
            else -> com.goonightza.meconverter.core.t("ไม่ใช้ (ไม่ดีขึ้น)", "not kept (no better)") } }

    /** A measured piece of a long video, kept once for the test (a copy; the original is never touched). */
    fun offer(ref: File, p: Plan, kb: Int) {
        if (!pending() || p.fps != null && p.fps < 20f || p.crop != null || p.hdr != "") return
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
            // size tests: one part per test this time (a new part comes from the next long video)
            for ((k, step) in sizeTests) {
                if (Prefs.bool("exp_${k}_done", false)) continue
                if (Db.nextQueued() != null || warmNow()) break
                val a = make("${k}_a", Fast.gopS(), Fast.bFrames())
                if (k == "qpMin") Fast.qpMinTry = Fast.qpMinAdd() + step else Fast.qpMaxTry = Fast.qpMaxAdd() + step
                val b = try { make("${k}_b", Fast.gopS(), Fast.bFrames()) } finally { Fast.qpMinTry = null; Fast.qpMaxTry = null }
                val va = a.second; val vb = b.second
                if (va == null || vb == null || a.first <= 0 || b.first <= 0) continue
                val d = (vb - va) + 4 * kotlin.math.ln(a.first.toDouble() / b.first) / kotlin.math.ln(2.0)
                val n = Prefs.int("exp_${k}_n", 0) + 1; val sum = Prefs.long("exp_${k}_sum", 0) + (d * 100).toLong()
                Prefs.putInt("exp_${k}_n", n); Prefs.putLong("exp_${k}_sum", sum)
                Diag.note("exp.$k", String.format(Locale.US, "now %d KB VMAF %.1f · +%d: %d KB VMAF %.1f · score %+.2f (%d/%d)", a.first / 1000, va, step, b.first / 1000, vb, d, n, SIZE_RUNS))
                if (n >= SIZE_RUNS) { val mean = sum / 100.0 / n
                    // kept only when clearly better and the quality did not fall far (learning would have to buy it back)
                    if (mean > 0.3 && vb > va - 3) { Care.changed("${k}Add", Prefs.int("${k}Add", 0)); Prefs.putInt("${k}Add", (if (k == "qpMin") Fast.qpMinAdd() else Fast.qpMaxAdd()) + step); Diag.count("exp.${k}_kept") }
                    else Diag.count("exp.${k}_not_kept")
                    Prefs.putBool("exp_${k}_done", true) }
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Throwable) { CrashLog.record(e, "exp"); Diag.note("exp.failed", e.javaClass.simpleName)
            Prefs.putBool("expGopDone", true); Prefs.putBool("expBfDone", true); Prefs.putBool("expPrioDone", true)
            for ((k, _) in sizeTests) Prefs.putBool("exp_${k}_done", true) }
        end()
    }

    private fun end() { dir.deleteRecursively() }
    private fun warmNow() = try { (appCtx.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager).currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_LIGHT } catch (_: Throwable) { false }
}
