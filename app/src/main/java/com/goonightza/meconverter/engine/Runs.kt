package com.goonightza.meconverter.engine

import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.t
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/** What the app decided for a file, in plain words (History's compare screen shows it). */
object Ai {
    fun of(id: Long) = Prefs.string("ai_$id", "")
    /** Adds a sentence after what is already there (after converting: measuring, repairs). */
    fun say(id: Long, text: String) { val had = of(id); if (text !in had) Prefs.putString("ai_$id", if (had.isEmpty()) text else "$had · $text") }
}

/**
 * 3.24: the app looks at what its own decisions led to. Every measured run of a video is remembered (by its content, the
 * last five): the bits asked, the size, the quality, and the score of each place. Made again, the video starts from the
 * smallest run that reached the target; more bits that brought (almost) no quality are taken back; places whose score does
 * not move with the bits (3.23 on the OnePlus 10T: 88.2 / 90.1 at 466, 534 and 571 MB alike) stop asking for more.
 */
object Runs {
    data class Run(val kbps: Int, val size: Long, val short: Int, val q: Int, val mean: Double, val low: Double, val spots: Map<Long, Double>) {
        fun enc() = listOf(kbps, size, short, q, f(mean), f(low), spots.entries.joinToString("/") { "${it.key}:${f(it.value)}" }).joinToString(";")
        private fun f(d: Double) = String.format(Locale.US, "%.2f", d)
        companion object { fun dec(s: String): Run? = try { val f = s.split(';')
            Run(f[0].toInt(), f[1].toLong(), f[2].toInt(), f[3].toInt(), f[4].toDouble(), f[5].toDouble(),
                f[6].split('/').filter { it.contains(':') }.associate { it.substringBefore(':').toLong() to it.substringAfter(':').toDouble() }) } catch (_: Throwable) { null } }
    }

    private const val KEEP = 5
    /** Bits have to differ this much for two runs to say anything about each other. */
    private const val APART = 1.08
    private fun key(fp: String) = "runs_" + fp.removePrefix("old:").hashCode().toUInt().toString(16)

    fun of(fp: String): List<Run> = if (fp.isEmpty()) emptyList() else Prefs.string(key(fp), "").split('|').mapNotNull { if (it.isEmpty()) null else Run.dec(it) }
    fun add(fp: String, r: Run) { if (fp.isEmpty() || r.kbps <= 0) return
        Prefs.putString(key(fp), (of(fp) + r).takeLast(KEEP).joinToString("|") { it.enc() }); Diag.count("runs.kept") }

    fun forget(fp: String) { if (fp.isNotEmpty()) Prefs.putString(key(fp), "") }

    /** Places (ms) that read the same with clearly more bits, and not because they are perfect already. */
    fun stuck(l: List<Run>, short: Int): Set<Long> {
        val rs = l.filter { it.short == short }; val out = HashSet<Long>()
        for (a in rs) for (b in rs) if (b.kbps >= a.kbps * APART) for ((at, va) in a.spots) { val vb = b.spots.entries.filter { abs(it.key - at) < 1500 }.minByOrNull { abs(it.key - at) }?.value ?: continue
            if (va < 97 && vb < 97 && abs(vb - va) < 0.5) out.add(at) }
        return out
    }

    /** Bits to start with for a video made before at this size, and why. null = no run to go by. */
    data class Advice(val kbps: Int, val why: String, val noGain: Boolean)
    /**
     * 3.31: runs measured at different places are compared where all of them were measured. On the OnePlus 10T the film's
     * 3.28 run had two hard places late in it that 3.30 did not measure: 91.9 against 94.1 looked like too few bits (0.1
     * under the line), although at the same three places it read 93.1, on target. The film came out 6 % bigger.
     */
    fun fair(rs: List<Run>): List<Run> {
        if (rs.size < 2) return rs
        val shared = rs.first().spots.keys.filter { k -> rs.all { r -> r.spots.keys.any { abs(it - k) < 1500 } } }
        if (shared.size < 2) return rs
        return rs.map { r -> r.copy(mean = shared.map { k -> r.spots.entries.minByOrNull { abs(it.key - k) }!!.value }.average()) }
    }
    fun advice(l: List<Run>, short: Int, q: Int): Advice? {
        val rs = fair(l.filter { it.short == short && it.mean > 30 }); if (rs.isEmpty()) return null
        rs.filter { it.mean >= q - 1.0 }.minByOrNull { it.kbps }?.let { b ->
            // clearly above the target: a little less is tried, never a leap
            val f = if (b.mean > q + 2.0) 2.0.pow(-(b.mean - (q + 0.5)) / 4).coerceAtLeast(0.8) else 1.0
            return Advice((b.kbps * f).toInt(), if (f < 1) t("รอบก่อนคุณภาพเกินเป้า จึงลด bitrate ลง", "The last run was above the target, so fewer bits")
                else t("ใช้ค่าของรอบที่เล็กสุดซึ่งคุณภาพถึงเป้า", "Starts from the smallest run that reached the target"), false) }
        val hi = rs.maxByOrNull { it.kbps }!!; val lo = rs.minByOrNull { it.kbps }!!
        if (hi.kbps >= lo.kbps * APART) {
            // a doubling of the bits is worth 4–5 points; under a quarter of that = the bits were wasted
            val expected = 4.5 * ln(hi.kbps.toDouble() / lo.kbps) / ln(2.0)
            if (hi.mean - lo.mean < expected * 0.25) { val s = rs.filter { it.mean >= hi.mean - 0.7 }.minByOrNull { it.kbps } ?: lo
                return Advice(s.kbps, t("ไม่เพิ่ม bitrate เพราะรอบก่อนเพิ่มแล้วคุณภาพแทบไม่ขึ้น", "No more bits: last time they brought almost no quality"), true) }
        }
        return Advice((hi.kbps * 2.0.pow((q - 0.5 - hi.mean) / 5).coerceIn(1.0, 1.2)).toInt(), t("รอบก่อนคุณภาพยังไม่ถึงเป้า จึงเพิ่ม bitrate", "The last run was below the target, so more bits"), false)
    }

    /**
     * Average quality of a file from every place measured: the places looked at afterwards (stuck ones left out, as long as
     * others remain) and the pieces measured while converting (three places each). What learning goes by.
     */
    fun average(spots: Map<Long, Double>, pieces: List<Double>, stuck: Set<Long>): Double {
        val open = spots.filterKeys { k -> stuck.none { abs(it - k) < 1500 } }.ifEmpty { spots }
        val w = open.size + pieces.size * 3; if (w == 0) return 0.0
        return (open.values.sum() + pieces.sum() * 3) / w
    }
}

/** Pieces worth a look before joining, from what is known anyway (3.24). */
object Odd {
    /**
     * Pieces whose size is out of line with the bits asked for: made/asked far from the file's own middle value (3.23 on
     * the OnePlus 10T: 1.25 everywhere, the broken piece 1.71).
     */
    fun sizes(askedMade: Map<Int, Pair<Int, Int>>): Set<Int> {
        val r = askedMade.filter { it.value.first > 0 }.mapValues { it.value.second.toDouble() / it.value.first }
        if (r.size < 5) return emptySet()
        val mid = r.values.sorted()[r.size / 2]
        return r.filter { it.value > mid * 1.22 || it.value < mid * 0.6 }.keys
    }
    /** Pieces made at the same time as a faulty one (two encoder sessions share one chip). */
    fun together(bad: Set<Int>, spans: Map<Int, LongRange>): Set<Int> = bad.flatMap { b -> val s = spans[b] ?: return@flatMap emptyList()
        spans.filter { (k, o) -> k != b && o.first < s.last && s.first < o.last }.keys }.toSet()
}
