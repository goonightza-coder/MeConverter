package com.goonightza.meconverter.engine

import com.goonightza.meconverter.BuildConfig
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import java.util.Locale
import kotlin.math.pow

/**
 * What the app learns on this phone, without slowing anything down:
 *  - bits: after each file its quality (VMAF) is measured while the chip already works on the next one; the factor for
 *    that kind of video moves so the next file lands closer to the target (above it = fewer bits next time).
 *  - GPU noise filter: kept only while it does not make converting slower.
 *  - two files at once: tried after a few files and kept only when it is really faster on this phone.
 */
object Learn {
    // ---- bits per kind of video
    fun k(kind: String): Double = Prefs.long("k_$kind", 1000) / 1000.0

    /** vmaf measured for a file made with factor kUsed. Returns the new factor. */
    fun update(kind: String, kUsed: Double, vmaf: Double, target: Double): Double {
        // VMAF near the top changes ~4 points per doubling of bits, lower down ~5
        val gap = target + 0.5 - vmaf
        val ideal = kUsed * 2.0.pow(if (gap < 0) gap / 4 else gap / 5)
        val step = (ideal / kUsed).coerceIn(0.7, 1.4)
        val now = k(kind)
        val next = (now * 0.5 + kUsed * step * 0.5).coerceIn(0.3, 2.2)
        Prefs.putLong("k_$kind", (next * 1000).toLong())
        Diag.count("learn.updates"); Diag.note("learn.$kind", String.format(Locale.US, "vmaf %.1f with k %.2f -> k %.2f", vmaf, kUsed, next))
        return next
    }

    // ---- how far the encoder lands from the bits asked for (actual / asked), for size limits
    fun ovs(): Double = (Prefs.long("ovs", 1000) / 1000.0).coerceIn(0.7, 2.5)
    fun overshoot(ratio: Double) {
        if (ratio !in 0.4..4.0) return
        val n = Prefs.int("ovs_n", 0)
        Prefs.putLong("ovs", ((if (n == 0) ratio else ovs() * 0.6 + ratio * 0.4) * 1000).toLong()); Prefs.putInt("ovs_n", n + 1)
        Diag.note("encoder.overshoot", String.format(Locale.US, "%.2f (last %.2f)", ovs(), ratio))
    }

    // ---- GPU noise filter: speed with and without it (ms of work per million output pixels)
    fun denoiseOk() = Prefs.bool("dnOk", true)
    fun recordSpeed(denoise: Boolean, workMs: Long, outPx: Double) {
        if (outPx <= 0 || workMs <= 0) return
        val key = if (denoise) "spd_dn" else "spd_plain"
        val v = workMs / (outPx / 1e6); val n = Prefs.int("${key}_n", 0)
        val old = Prefs.long(key, 0) / 1000.0
        Prefs.putLong(key, ((if (n == 0) v else old * 0.7 + v * 0.3) * 1000).toLong()); Prefs.putInt("${key}_n", n + 1)
        val a = Prefs.long("spd_dn", 0); val b = Prefs.long("spd_plain", 0)
        if (Prefs.int("spd_dn_n", 0) >= 3 && Prefs.int("spd_plain_n", 0) >= 3 && b > 0 && a > b * 1.12) {
            Prefs.putBool("dnOk", false); Diag.count("denoise.turned_off_slower"); Diag.note("denoise", "off: ${a / 1000} vs ${b / 1000} ms/Mpx")
        }
    }

    // ---- one or two files at once
    /** Files measured before deciding (lower in the emulator test). */
    @Volatile var minFiles = 2
    @Volatile var testing = false

    private fun decided(): Int = if (Prefs.int("parVer", 0) == BuildConfig.VERSION_CODE) Prefs.int("par", 0) else 0

    /** How many files to convert at the same time now. */
    fun workers(left: Int): Int {
        if (left < 2 || Prefs.maxShort > 1080) return 1
        return when (decided()) {
            2 -> 2; 1 -> 1
            else -> if (Prefs.int("x1_n", 0) >= minFiles && Prefs.int("x2_n", 0) < minFiles * 2) { testing = true; 2 } else 1
        }
    }

    /** One file finished: pixels decoded per second of work. together = the other converter was busy too. */
    fun recordFile(pxPerS: Double, together: Boolean) {
        if (pxPerS <= 0 || decided() != 0) return
        val key = if (together) "x2" else "x1"
        val n = Prefs.int("${key}_n", 0); val old = Prefs.long(key, 0).toDouble()
        Prefs.putLong(key, (if (n == 0) pxPerS else old * 0.6 + pxPerS * 0.4).toLong()); Prefs.putInt("${key}_n", n + 1)
        if (Prefs.int("x1_n", 0) >= minFiles && Prefs.int("x2_n", 0) >= minFiles * 2) {
            val x1 = Prefs.long("x1", 0).toDouble(); val x2 = Prefs.long("x2", 0).toDouble()
            // two at once: each file goes slower, but together they must beat one at a time by 15%
            val par = if (2 * x2 > x1 * 1.15) 2 else 1
            Prefs.putInt("par", par); Prefs.putInt("parVer", BuildConfig.VERSION_CODE); testing = false
            Diag.note("parallel", String.format(Locale.US, "one %.1f Mpx/s · two %.1f Mpx/s together -> %d at once", x1 / 1e6, 2 * x2 / 1e6, par))
            Diag.count("parallel.decided_$par")
        }
    }
}
