package com.goonightza.meconverter.engine

import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import java.util.Locale
import kotlin.math.pow

/**
 * What the app learns on this phone, without slowing anything down:
 *  - bits: after each file its quality (VMAF) is measured while the chip already works on the next one; the factor for
 *    that kind of video moves so the next file lands closer to the target (above it = fewer bits next time).
 *  - GPU noise filter: kept only while it does not make converting slower.
 *  - two pieces of a video at once: tried and kept only when it is really faster on this phone.
 */
object Learn {
    // ---- bits per kind of video and size class of the new picture (480p needs other bits than 1080p)
    fun cls(short: Int) = when { short <= 560 -> "480"; short <= 800 -> "720"; short <= 1200 -> "1080"; else -> "big" }
    // k3: learned with the 2.4 way of measuring (2.3's values were pushed up by a measuring mistake and are not used)
    /**
     * The factor learned for this kind and size. 3.33: one not learned yet starts from what this phone showed for others
     * instead of 1.0 (the OnePlus 10T needs 0.18 to 0.24 of the first guess: a fast-moving video of a kind it had not
     * learned got five times the bits it needed, or was skipped as "little to gain"): the same kind at another size first,
     * then other kinds at this size, a little on top. The first files of a kind are measured, which puts it right.
     */
    fun k(kind: String, short: Int): Double {
        val c = cls(short); if (known(kind, c)) return raw(kind, c)
        val order = listOf("480", "720", "1080", "big"); val at = order.indexOf(c)
        order.filter { known(kind, it) }.minByOrNull { kotlin.math.abs(order.indexOf(it) - at) }?.let { return (raw(kind, it) * 1.15).coerceIn(0.15, 1.0) }
        fun mean(l: List<Double>) = Math.exp(l.sumOf { kotlin.math.ln(it) } / l.size)
        val here = KINDS.filter { known(it, c) }.map { raw(it, c) }; if (here.isNotEmpty()) return (mean(here) * 1.25).coerceIn(0.15, 1.0)
        val any = KINDS.flatMap { kd -> order.filter { known(kd, it) }.map { raw(kd, it) } }; if (any.isNotEmpty()) return (mean(any) * 1.35).coerceIn(0.15, 1.0)
        return 1.0
    }
    /**
     * 3.34: a factor far above what everything around it needs (the same kind at other sizes, other kinds at this size;
     * compared by the bits a pixel gets, 2.5 times) is most likely an accident of its first files: 1.20 for talking films
     * at 480p on the OnePlus 10T beside 0.24 for ordinary ones, and those films came out too big. It is forgotten ONCE and
     * learned anew; learned as high again, it was right and stays.
     */
    fun doubtOdd() { val sizes = listOf("480", "720", "1080", "big"); fun need(kd: String, c: String) = raw(kd, c) * Planner.baseBpp(kd)
        repeat(4) {
            val odd = KINDS.flatMap { kd -> sizes.map { kd to it } }.filter { (kd, c) -> known(kd, c) && !Prefs.bool("kodd_${kd}_$c", false) }.mapNotNull { (kd, c) ->
                val near = KINDS.filter { it != kd && known(it, c) }.map { need(it, c) } + sizes.filter { it != c && known(kd, it) }.map { need(kd, it) }
                if (near.size < 2) null else Triple(kd, c, need(kd, c) / Math.exp(near.sumOf { kotlin.math.ln(it) } / near.size)) }.maxByOrNull { it.third } ?: return
            if (odd.third <= 2.5) return
            val key = "${odd.first}_${odd.second}"; val was = raw(odd.first, odd.second)
            Prefs.putBool("kodd_$key", true); Prefs.putInt("k3n_$key", 0); Prefs.putInt("kask_$key", 0)
            Diag.count("learn.doubted"); Diag.note("learn.doubted", String.format(Locale.US, "%s %.2f was %.1f times its neighbours: starts again from %.2f", key, was, odd.third, k(odd.first, if (odd.second == "big") 2160 else odd.second.toInt())))
        } }

    /** Emulator test only: short files are not measured. */
    @Volatile var testNoShort = false
    private val KINDS = listOf("talk", "screen", "general", "action")
    private fun raw(kind: String, c: String) = Prefs.long("k3_${kind}_$c", 1000) / 1000.0
    private fun known(kind: String, c: String) = Prefs.int("k3n_${kind}_$c", 0) > 0 && Prefs.has("k3_${kind}_$c")
    /** Is a short file of this kind to be measured (it has fewer than three pieces to learn from while converting)? The first
     *  three of a kind and size, then one in eight. */
    fun askShort(kind: String, short: Int): Boolean { if (testNoShort) return false; val key = "${kind}_${cls(short)}"; if (Prefs.int("k3n_$key", 0) < 3) return true
        val c = Prefs.int("kask_$key", 0) + 1; Prefs.putInt("kask_$key", c); return c % 8 == 0 }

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
        // (3.33: the first three may go up by half: they start from what other kinds needed)
        val step = (ideal / kUsed).coerceIn(if (far) 0.6 else 0.75, if (n < 3) 1.5 else 1.2)
        val wNew = if (n < 3) 1.0 else if (far) 0.75 else 0.5
        val next = (now * (1 - wNew) + kUsed * step * wNew).coerceIn(0.15, 2.5)
        Prefs.putLong("k3v_$key", (vmaf * 10).toLong())
        Prefs.putLong("k3_$key", (next * 1000).toLong()); Prefs.putInt("k3n_$key", n + 1)
        Diag.count("learn.updates"); Diag.note("learn.$key", String.format(Locale.US, "vmaf %.1f with k %.2f -> k %.2f (n %d)", vmaf, kUsed, next, n + 1))
        return next
    }
    /** What is used now; "~" = not learned yet, taken from its neighbours (3.35: a forgotten 1.20 still stood in the report). */
    fun summary() = listOf("talk", "screen", "general", "action").joinToString(" ") { kd ->
        "$kd=" + listOf("480", "720", "1080", "big").joinToString("/") { c -> (if (known(kd, c)) "" else "~") + String.format(Locale.US, "%.2f", k(kd, if (c == "big") 2160 else c.toInt())) } }

    // ---- how far the encoder lands from the bits asked for (actual / asked), for size limits
    fun ovs(): Double = (Prefs.long("ovs", 1000) / 1000.0).coerceIn(0.7, 2.5)
    fun overshoot(ratio: Double) {
        if (ratio !in 0.4..4.0) return
        val n = Prefs.int("ovs_n", 0)
        Prefs.putLong("ovs", ((if (n == 0) ratio else ovs() * 0.6 + ratio * 0.4) * 1000).toLong()); Prefs.putInt("ovs_n", n + 1)
        Diag.note("encoder.overshoot", String.format(Locale.US, "%.2f (last %.2f)", ovs(), ratio))
    }

    // ---- GPU noise filter: speed with and without it (ms of work per million output pixels)
    fun denoiseOk() = com.goonightza.meconverter.core.Chance.ok("dnOk")
    fun recordSpeed(denoise: Boolean, workMs: Long, outPx: Double) {
        if (outPx <= 0 || workMs <= 0) return
        val key = if (denoise) "spd_dn" else "spd_plain"
        val v = workMs / (outPx / 1e6); val n = Prefs.int("${key}_n", 0)
        val old = Prefs.long(key, 0) / 1000.0
        Prefs.putLong(key, ((if (n == 0) v else old * 0.7 + v * 0.3) * 1000).toLong()); Prefs.putInt("${key}_n", n + 1)
        val a = Prefs.long("spd_dn", 0); val b = Prefs.long("spd_plain", 0)
        if (Prefs.int("spd_dn_n", 0) >= 6 && Prefs.int("spd_plain_n", 0) >= 6 && b > 0 && a > b * 1.25) {
            com.goonightza.meconverter.core.Chance.off("dnOk"); Prefs.putInt("spd_dn_n", 0); Prefs.putLong("spd_dn", 0); Diag.count("denoise.turned_off_slower"); Diag.note("denoise", "off: ${a / 1000} vs ${b / 1000} ms/Mpx")
        } else if (Prefs.int("spd_dn_n", 0) >= 6) com.goonightza.meconverter.core.Chance.worked("dnOk")
    }

    // ---- two pieces of one long video at once (two encoder sessions)
    /** Pieces needed before trying (lower in the emulator test). */
    @Volatile var lanesMin = 5
    /** Emulator test only: force 1 or 2. */
    @Volatile var lanesOverride: Int? = null
    // measured once per phone (from 2.7), not again with every new version: the measuring itself costs time
    // (3.33: "no faster" is measured again after a month: it was decided by four pieces, once, for ever)
    fun pieceLanes(): Int = lanesOverride ?: Prefs.int("lanes2", 0).let { if (it == 1 && System.currentTimeMillis() - Prefs.long("lanes2_at", 0) > 30L * 86_400_000) 0 else it }
    /** r1, r2 = seconds of video per second of work, one piece at a time and two together. */
    fun decideLanes(r1: Double, r2: Double): Int {
        // any clear gain counts (2.6 on the OnePlus 10T: 12.7x vs 14.3x, 12.6% faster, was turned down by a 15% rule)
        val k = if (r2 > r1 * 1.05) 2 else 1
        Prefs.putInt("lanes2", k); Prefs.putLong("lanes2_at", System.currentTimeMillis())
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
}
