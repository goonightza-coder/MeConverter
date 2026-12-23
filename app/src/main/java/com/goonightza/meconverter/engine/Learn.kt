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
    // ---- bits per kind of video and size class of the new picture (480p needs other bits than 1080p)
    fun cls(short: Int) = when { short <= 560 -> "480"; short <= 800 -> "720"; short <= 1200 -> "1080"; else -> "big" }
    // k3: learned with the 2.4 way of measuring (2.3's values were pushed up by a measuring mistake and are not used)
    fun k(kind: String, short: Int): Double = Prefs.long("k3_${kind}_${cls(short)}", 1000) / 1000.0

    /** vmaf measured for a file made with factor kUsed (picture short side `short`). Returns the new factor. */
    fun update(kind: String, short: Int, kUsed: Double, vmaf: Double, target: Double): Double {
        val key = "${kind}_${cls(short)}"
        val n = Prefs.int("k3n_$key", 0)
        // VMAF near the top changes ~4 points per doubling of bits, lower down ~5
        val gap = target + 0.5 - vmaf
        val ideal = kUsed * 2.0.pow(if (gap < 0) gap / 4 else gap / 5)
        val now = k(kind, short)
        // 3.24: close enough is left alone once a kind is known (3.23: 0.6 short of the target raised the bits after every
        // file, and the average hardly moved)
        if (n >= 3 && vmaf - target in -1.2..2.0) {
            Prefs.putLong("k3v_$key", (vmaf * 10).toLong()); Prefs.putInt("k3n_$key", n + 1); Diag.count("learn.close_enough")
            Diag.note("learn.$key", String.format(Locale.US, "vmaf %.1f with k %.2f: close enough, k %.2f kept (n %d)", vmaf, kUsed, now, n + 1)); return now }
        // the first 3 files of a kind go straight to the new value, later ones move halfway (steadier). At most +20 % or
        // −25 % per file: one odd file can't make every later file much bigger
        // far above the target (2.7 on the OnePlus 10T: 98.9 for a target of 93): bits are wasted, so it comes down faster,
        // up to −40 % per file and three quarters of the way; going up stays careful
        val far = gap < -3
        val step = (ideal / kUsed).coerceIn(if (far) 0.6 else 0.75, 1.2)
        val wNew = if (n < 3) 1.0 else if (far) 0.75 else 0.5
        val next = (now * (1 - wNew) + kUsed * step * wNew).coerceIn(0.15, 2.5)
        Prefs.putLong("k3v_$key", (vmaf * 10).toLong())
        Prefs.putLong("k3_$key", (next * 1000).toLong()); Prefs.putInt("k3n_$key", n + 1)
        Diag.count("learn.updates"); Diag.note("learn.$key", String.format(Locale.US, "vmaf %.1f with k %.2f -> k %.2f (n %d)", vmaf, kUsed, next, n + 1))
        return next
    }
    /**
     * Skip measuring this file: only when originals are kept (deleting or replacing one needs its score), and the
     * learning for this kind is settled (3+ files, the last within 2.5 of the target). Then 1 file in 5 is still measured.
     */
    fun settled(kind: String, short: Int, q: Int = Prefs.quality): Boolean {
        val key = "${kind}_${cls(short)}"
        val n = Prefs.int("k3n_$key", 0); val last = Prefs.long("k3v_$key", 0) / 10.0
        // 3.2: settled after 3 files (was 5); long videos are still watched piece by piece inside the file
        return n >= 3 && kotlin.math.abs(last - q) <= 2.5
    }
    fun skipVmaf(kind: String, short: Int, dest: Int = Dest.fromPrefs(), q: Int = Prefs.quality): Boolean {
        if (dest >= Dest.REPLACE_TRASH) return false
        if (q != Prefs.quality || !settled(kind, short, q)) return false
        val key = "${kind}_${cls(short)}"
        val c = Prefs.int("vskip_$key", 0) + 1; Prefs.putInt("vskip_$key", c)
        return c % 5 != 0   // 1 file in 5 still measured
    }
    fun summary() = listOf("talk", "screen", "general", "action").joinToString(" ") { kd ->
        "$kd=" + listOf("480", "720", "1080", "big").joinToString("/") { c -> String.format(Locale.US, "%.2f", Prefs.long("k3_${kd}_$c", 1000) / 1000.0) } }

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

    // ---- two pieces of one long video at once (two encoder sessions)
    /** Pieces needed before trying (lower in the emulator test). */
    @Volatile var lanesMin = 5
    /** Emulator test only: force 1 or 2. */
    @Volatile var lanesOverride: Int? = null
    // measured once per phone (from 2.7), not again with every new version: the measuring itself costs time
    fun pieceLanes(): Int = lanesOverride ?: Prefs.int("lanes2", 0)
    /** r1, r2 = seconds of video per second of work, one piece at a time and two together. */
    fun decideLanes(r1: Double, r2: Double): Int {
        // any clear gain counts (2.6 on the OnePlus 10T: 12.7x vs 14.3x, 12.6% faster, was turned down by a 15% rule)
        val k = if (r2 > r1 * 1.05) 2 else 1
        Prefs.putInt("lanes2", k)
        Diag.note("lanes", String.format(Locale.US, "one piece %.1fx · two at once %.1fx -> %d at once", r1, r2, k)); Diag.count("lanes.decided_$k")
        return k
    }

    /** Three pieces at once: 0 = not tried yet, 2 = no faster (or refused), 3 = faster. */
    fun lanes3(): Int = if (lanesOverride == 3) 3 else Prefs.int("lanes3", 0)
    fun decideLanes3(r2: Double, r3: Double): Int {
        val k = if (r3 > r2 * 1.05) 3 else 2
        Prefs.putInt("lanes3", k)
        Diag.note("lanes3", String.format(Locale.US, "two at once %.1fx · three at once %.1fx -> %d at once", r2, r3, k)); Diag.count("lanes3.decided_$k")
        return k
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
