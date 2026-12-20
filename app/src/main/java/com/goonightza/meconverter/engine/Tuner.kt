package com.goonightza.meconverter.engine

import com.goonightza.meconverter.core.Diag
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.Locale

/**
 * Finds the largest CRF (smallest file) whose quality still meets the target, by really encoding short pieces of the
 * hardest scenes and scoring them with VMAF against the source. Starts from the predicted CRF, so after some history
 * it needs only one or two tries.
 */
object Tuner {
    class Result(val crf: Int, val vmaf: Double, val kbps: Double, val tries: Int)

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

    suspend fun run(src: String, info: Info, feat: Feat, plan: Plan, work: File, segments: Int, maxTries: Int, onTry: (Int, Int, Double?) -> Unit): Result? {
        if (!Ff.has("libvmaf") || !Ff.has("libsvtav1")) { Diag.count("tune.no_vmaf"); return null }
        val segLen = if (info.durMs < 8000) minOf(info.durMs - 200, 4000L).coerceAtLeast(500) else 2000L
        val starts = feat.hardMs.map { (it - segLen / 2).coerceIn(0, (info.durMs - segLen - 100).coerceAtLeast(0)) }
            .distinct().take(if (info.durMs < 8000) 1 else segments).ifEmpty { listOf(0L) }
        val chain = chain(plan, false)
        val tested = HashMap<Int, Pair<Double, Double>>()
        suspend fun probe(crf: Int): Pair<Double, Double>? {
            tested[crf]?.let { return it }
            var minV = 101.0; var kb = 0.0
            for ((i, st) in starts.withIndex()) {
                currentCoroutineContext().ensureActive()
                val enc = File(work, "t_${crf}_$i.mkv")
                try {
                    val e = Ff.run(listOf("-hide_banner", "-nostdin", "-y", "-ss", sec(st), "-t", sec(segLen), "-i", src, "-an", "-sn", "-dn",
                        "-vf", chain, "-c:v", "libsvtav1", "-preset", "10", "-crf", "$crf", "-svtav1-params", "tune=0", "-f", "matroska", enc.path), "test_svt")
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
        var c = plan.crf; var pass: Int? = null; var fail: Int? = null; var n = 0
        while (n < maxTries) {
            n++; onTry(n, c, null)
            val r = probe(c) ?: break
            onTry(n, c, r.first)
            // step size follows the distance from the target: far above it = big jump, close = small steps
            val gap = r.first - plan.target
            val step = (kotlin.math.abs(gap) * 2).toInt().coerceIn(2, 8)
            val next = if (gap >= 0) { pass = maxOf(pass ?: c, c); fail?.let { (c + it) / 2 } ?: (c + step) }
                       else { fail = minOf(fail ?: c, c); pass?.let { (c + it) / 2 } ?: (c - step - 1) }
            if (next !in 18..60 || next == c || tested.containsKey(next) || (pass != null && fail != null && fail!! - pass!! <= 1)) break
            c = next
        }
        Diag.count("tune.tries", n)
        val best = pass ?: tested.keys.minOrNull()?.let { if (tested[it]!!.first >= plan.target - 3) it else null } ?: return null
        val r = tested[best] ?: return null
        return Result(best, r.first, r.second, n)
    }
}
