package com.goonightza.meconverter.engine

import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln

/**
 * 3.23: how the bits of one long video are shared between its pieces. Each piece has a sign of how busy it is, known
 * before anything is encoded: the original's bytes in it ("src") or the motion the analysis saw ("mot"). A piece twice
 * as busy as the average gets 2^alpha times the bits. alpha starts at 0.5 (the square root used until 3.22) and is
 * learned from the pieces measured while converting: how many bits each one really needed for the target. The total
 * stays the same, so only the sharing changes.
 */
object Scene {
    /** Weight of the start value: a file whose pieces are all alike (constant bitrate) teaches almost nothing. */
    private const val PRIOR = 0.3
    private fun files(sig: String) = Prefs.int("sc_${sig}_n", 0)

    fun alpha(sig: String): Double {
        val xx = Prefs.long("sc_${sig}_xx", 0) / 1e6; val xy = Prefs.long("sc_${sig}_xy", 0) / 1e6
        return ((xy + 0.5 * PRIOR) / (xx + PRIOR)).coerceIn(0.2, 1.0)
    }

    /** x = ln(busy / average) per piece, len = its length. Returns the factor for each piece, averaging 1 over the video. */
    fun share(x: List<Double>, len: List<Double>, sig: String): List<Double> {
        val a = alpha(sig); val known = files(sig) > 0
        val f = x.map { exp(a * it).coerceIn(if (known) 0.7 else 0.8, if (known) 1.4 else 1.2) }
        val mean = f.indices.sumOf { f[it] * len[it] } / len.sum().coerceAtLeast(1e-9)
        return f.map { it / mean.coerceAtLeast(1e-9) }
    }

    /** After a file: x of each measured piece and ln(bits it needed for the target). Older files count less and less. */
    fun learn(sig: String, seen: List<Pair<Double, Double>>) {
        if (seen.size < 4) return
        val mx = seen.map { it.first }.average(); val my = seen.map { it.second }.average()
        val xx = seen.sumOf { (it.first - mx) * (it.first - mx) }; val xy = seen.sumOf { (it.first - mx) * (it.second - my) }
        val a0 = alpha(sig)
        Prefs.putLong("sc_${sig}_xx", (Prefs.long("sc_${sig}_xx", 0) * 0.7 + xx * 1e6).toLong())
        Prefs.putLong("sc_${sig}_xy", (Prefs.long("sc_${sig}_xy", 0) * 0.7 + xy * 1e6).toLong())
        Prefs.putInt("sc_${sig}_n", files(sig) + 1)
        Diag.count("scene.learned")
        Diag.note("scene.$sig", String.format(Locale.US, "%d parts · how different they are %.2f · share %.2f -> %.2f (file %d)", seen.size, xx, a0, alpha(sig), files(sig)))
    }

    /** ln(needed / used) for a piece that read [vmaf] when [target] was wanted. */
    fun needed(usedKb: Int, vmaf: Double, target: Double): Double {
        val gap = target + 0.5 - vmaf
        return ln(usedKb.coerceAtLeast(1).toDouble()) + ln(Math.pow(2.0, if (gap < 0) gap / 4 else gap / 5).coerceIn(0.5, 2.0))
    }

    /** What the rest of the video gets, from the pieces measured so far: nothing before three (3.22: one easy first piece
     *  set the whole file to x0.85), then the middle way (geometric mean) of the last four. */
    fun rest(ms: List<Double>): Double? = if (ms.size < 3) null else exp(ms.takeLast(4).map { ln(it.coerceIn(0.3, 1.3)) }.average())

    fun summary(): String? = listOf("src", "mot").filter { files(it) > 0 }.takeIf { it.isNotEmpty() }?.joinToString(" · ") { s -> String.format(Locale.US, "%.2f", alpha(s)) + " (${files(s)})" }
}
