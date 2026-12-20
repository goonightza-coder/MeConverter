package com.goonightza.meconverter.engine

import com.goonightza.meconverter.core.Diag
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.Locale

/**
 * Finds the largest CRF (smallest file) whose quality still meets the target, by really encoding short pieces and
 * scoring them with VMAF against the source. First for the whole video on its hardest scenes, then (for long videos)
 * again for each part, so calm parts are squeezed harder than busy ones.
 */
object Tuner {
    class Result(val crf: Int, val vmaf: Double, val kbps: Double, val tries: Int)

    /**
     * Extra SVT-AV1 settings for the current video. Becomes "asm=c" after SVT-AV1 crashes: on the emulator its fast ARM
     * code crashes on 720×1280 10-bit (tested: SVT-AV1 2.3 and 3.1 alike); the plain C code works, more slowly.
     */
    @Volatile var svtExtra = ""
    fun svt(base: String) = if (svtExtra.isEmpty()) base else "$base:$svtExtra"
    fun crashed(r: Ff.Res) = !r.ok && (r.code == 139 || r.code == 134 || r.code == 135)

    /** Waits while the queue is paused (and for space/battery/heat when the service sets it). Called between tests. */
    var gate: suspend () -> Unit = { Convert.gate(0) }

    // VMAF pairs frames by timestamp. The test piece (Matroska, millisecond times) and the source round differently,
    // which shifted the pairing by a frame (scores stuck near 70). Both sides are renumbered 0, 1, 2… on one time base.
    /** Picture steps shared by the test encodes and their reference: cut bars, resize, frame rate, 10-bit. */
    fun chain(p: Plan, final: Boolean): String = buildList {
        p.crop?.let { add("crop=${it.w}:${it.h}:${it.x}:${it.y}") }
        if (final && p.stab) add("deshake")
        if (final && p.denoise) add("atadenoise")
        add("scale=${p.w}:${p.h}:flags=lanczos")
        p.fps?.let { add("fps=${fmt(it)}") }
        add("format=yuv420p10le")
    }.joinToString(",")

    fun fmt(f: Float) = String.format(Locale.US, "%.3f", f).trimEnd('0').trimEnd('.')
    private fun sec(ms: Long) = String.format(Locale.US, "%.3f", ms / 1000.0)

    /** Whole video: test pieces at the hardest scenes the analyser found. */
    suspend fun run(src: String, info: Info, feat: Feat, plan: Plan, work: File, segments: Int, maxTries: Int, onTry: (Int, Int, Double?) -> Unit): Result? {
        val segLen = if (info.durMs < 8000) minOf(info.durMs - 200, 4000L).coerceAtLeast(500) else 2000L
        val starts = feat.hardMs.map { (it - segLen / 2).coerceIn(0, (info.durMs - segLen - 100).coerceAtLeast(0)) }
            .distinct().take(if (info.durMs < 8000) 1 else segments).ifEmpty { listOf(0L) }
        return search(src, plan, starts, segLen, plan.crf, 18, 60, work, maxTries, onTry)
    }

    /**
     * One part of a long video (fromMs–toMs): starts just above the whole-video CRF and never goes below it, never more
     * than 8 above. Tested on the hardest scene inside the part (if the analyser saw one) and its middle.
     */
    suspend fun part(src: String, plan: Plan, feat: Feat?, base: Int, fromMs: Long, toMs: Long, work: File, maxTries: Int, onTry: (Int, Int, Double?) -> Unit): Result? {
        val segLen = 2000L
        if (toMs - fromMs < segLen * 2) return null
        val inside = feat?.hardMs?.filter { it in (fromMs + segLen)..(toMs - segLen) }?.take(1).orEmpty()
        val starts = (inside + listOf((fromMs + toMs) / 2)).map { (it - segLen / 2).coerceIn(fromMs, toMs - segLen) }.distinct()
        return search(src, plan, starts, segLen, base + 3, base, base + 8, work, maxTries, onTry, strict = true)
    }

    private suspend fun search(src: String, plan: Plan, starts: List<Long>, segLen: Long, start: Int, lo: Int, hi: Int, work: File, maxTries: Int, onTry: (Int, Int, Double?) -> Unit, strict: Boolean = false): Result? {
        if (!Ff.has("libvmaf") || !Ff.has("libsvtav1")) { Diag.count("tune.no_vmaf"); return null }
        val chain = chain(plan, false)
        val tested = HashMap<Int, Pair<Double, Double>>()
        suspend fun probe(crf: Int): Pair<Double, Double>? {
            tested[crf]?.let { return it }
            var minV = 101.0; var kb = 0.0
            for ((i, st) in starts.withIndex()) {
                gate(); currentCoroutineContext().ensureActive()
                val enc = File(work, "t_${crf}_$i.mkv")
                try {
                    fun args() = listOf("-hide_banner", "-nostdin", "-y", "-ss", sec(st), "-t", sec(segLen), "-i", src, "-an", "-sn", "-dn",
                        "-vf", chain, "-c:v", "libsvtav1", "-preset", "10", "-crf", "$crf", "-svtav1-params", svt("tune=0"), "-f", "matroska", enc.path)
                    var e = Ff.run(args(), "test_svt")
                    if (crashed(e) && svtExtra.isEmpty()) { svtExtra = "asm=c"; Diag.count("svt.crash_to_c"); e = Ff.run(args(), "test_svt") }
                    if (!e.ok || !enc.exists()) return null
                    kb += enc.length() * 8.0 / segLen
                    val v = Ff.run(listOf("-hide_banner", "-nostdin", "-i", enc.path, "-ss", sec(st), "-t", sec(segLen), "-i", src, "-an",
                        "-lavfi", "[0:v]settb=1/1000,setpts=N[d];[1:v]$chain,settb=1/1000,setpts=N[r];[d][r]libvmaf=n_subsample=2:n_threads=4", "-f", "null", "-"), "vmaf")
                    val score = v.vmaf ?: return null
                    minV = minOf(minV, score)
                } finally { enc.delete() }
            }
            val r = minV to kb / starts.size; tested[crf] = r; return r
        }
        var c = start.coerceIn(lo, hi); var pass: Int? = null; var fail: Int? = null; var n = 0
        while (n < maxTries) {
            n++; onTry(n, c, null)
            val r = probe(c) ?: break
            onTry(n, c, r.first)
            // step size follows the distance from the target: far above it = big jump, close = small steps
            val gap = r.first - plan.target
            val step = (kotlin.math.abs(gap) * 2).toInt().coerceIn(2, 8)
            val next = if (gap >= 0) { pass = maxOf(pass ?: c, c); fail?.let { (c + it) / 2 } ?: (c + step) }
                       else { fail = minOf(fail ?: c, c); pass?.let { (c + it) / 2 } ?: (c - step - 1) }
            if (next !in lo..hi || next == c || tested.containsKey(next) || (pass != null && fail != null && fail!! - pass!! <= 1)) break
            c = next
        }
        Diag.count("tune.tries", n)
        // a part only moves above the whole-video CRF when a test really passed
        val best = pass ?: if (strict) return null else tested.keys.minOrNull()?.let { if (tested[it]!!.first >= plan.target - 3) it else null } ?: return null
        val r = tested[best] ?: return null
        return Result(best, r.first, r.second, n)
    }
}
