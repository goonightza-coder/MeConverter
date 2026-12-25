package com.goonightza.meconverter.engine

import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.t
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 3.36: may the original go? The new file is measured at its beginning, middle and end, piece against piece, while it is
 * made (3.35 measured the finished film afterwards: 47 s a film on the OnePlus 10T, 13 runs of the measuring, because films
 * whose times are uneven are hard to read in the middle). A piece that reads low is made again with more bits and measured
 * again, which tells the two reasons apart: it gets better = it really was not clear enough (and now is); it reads the same
 * with clearly more bits = the bits are not the reason, most likely the measuring is, and the original goes to the trash
 * instead of for good. Everything that decides is here, so that it can be tested without converting.
 */
object Proof {
    /** Emulator test only: "none" = cannot be measured, "same" = low whatever is done, "low" = better but never enough, "mend" = low once. */
    @Volatile var test = ""
    fun heard(s: Quality.Score, again: Boolean, first: Boolean): Quality.Score = when (test) {
        "same" -> s.copy(min = 60.0); "low" -> s.copy(min = if (again) 70.0 else 60.0); "mend" -> if (again || !first) s else s.copy(min = 60.0); else -> s }

    /** ok = good enough now · small = hardly more bits came out, so nothing was learned · same = more bits, no better · better = better, not enough. */
    fun verdict(before: Double, after: Double, oldLen: Long, newLen: Long, limit: Double): String = when {
        after >= limit -> "ok"
        newLen < oldLen * 1.12 && test.isEmpty() -> "small"
        after - before < 1.5 -> "same"
        else -> "better" }

    /** Beginning, middle and end, of the pieces that can be measured. */
    fun pick(n: Int, can: (Int) -> Boolean): List<Int> { val l = (0 until n).filter(can); return if (l.isEmpty()) l else listOf(l.first(), l.minByOrNull { kotlin.math.abs(it - n / 2) }!!, l.last()).distinct() }
    /** One really was too low: two more between them, so that the film is not judged by the one put right. */
    fun more(n: Int, had: Set<Int>, can: (Int) -> Boolean): List<Int> { val l = (0 until n).filter { can(it) && it !in had }
        val a = l.minByOrNull { kotlin.math.abs(it - n / 4) } ?: return emptyList(); return listOfNotNull(a, l.filter { it != a }.minByOrNull { kotlin.math.abs(it - n * 3 / 4) }) }

    /** Two places in a piece; in a long one where it is cheap to jump to. */
    fun spots(lenMs: Long): List<Pair<Long, Long>> { if (lenMs <= 6_000) return listOf(0L to (lenMs - 100).coerceAtLeast(500))
        val last = lenMs - 2_200; return listOf(lenMs / 4, lenMs * 3 / 4).map { (if (lenMs >= 40_000) it / 10_000 * 10_000 else it - 1_000).coerceIn(0, last) }.distinct().map { it to 2_000L } }

    /**
     * The very first seconds of a film often read far lower than everything after them (82, 79 and 65 beside 97 on the OnePlus
     * 10T), and that alone made the whole film 30 % bigger. For the size and for the learning the places after them count; the
     * lowest value stays as it is, so the original stays safe. null = nothing to leave out.
     */
    fun withoutStart(s: Quality.Score): Quality.Score? { val rest = s.places.drop(1); if (rest.isEmpty() || s.places[0].first != 0L) return null
        val low = rest.minOf { it.second }; if (low - s.places[0].second < 8) return null
        val avg = rest.map { it.second }.average(); return s.copy(mean = avg, learn = minOf(avg, low + 6), low = low) }

    /** Several pieces as one. */
    fun sum(l: Collection<Quality.Score>): Quality.Score { val m = l.map { it.mean }.average(); val low = l.minOf { it.low }
        return Quality.Score(l.minOf { it.min }, m, minOf(m, low + 6), low, l.flatMap { it.places }) }

    /**
     * Is the first frame of FFmpeg's cut the keyframe Android read? "" = no. The two count its bytes differently on some
     * films, by one byte so far (six on the OnePlus 10T), and 3.35 still took three of them for other pictures: also when
     * the picture could not be read at all. Up to eight bytes are let pass (another picture of tens of thousands of bytes is hardly
     * ever that close): every piece's picture is looked at afterwards, so a wrong cut could not go unnoticed. The
     * report says how much of it was alike.
     */
    fun sameKey(a: ByteArray?, c: ByteArray?, sizeOff: Int): String {
        val near = sizeOff in -8..8
        if (a == null || c == null) return if (near) "could not be read, taken as the same" else ""
        if (a.size > 64 && a.contentEquals(c)) return "the same picture"
        val m = minOf(a.size, c.size); if (m < 1) return ""
        var x = 0; while (x < m && a[x] == c[x]) x++; var y = 0; while (y < m - x && a[a.size - 1 - y] == c[c.size - 1 - y]) y++
        val alike = (x + y) * 100L / m
        return if (near || (alike >= 90 && m >= 64)) "$alike % the same bytes, taken as the same" else "" }
}

/** 3.36: what happened to the queue and when, for the report and the queue screen (it could not be told why a queue stood still). */
object QueueLog {
    private fun time(at: Long) = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date(at))
    @Synchronized fun put(what: String, at: Long = System.currentTimeMillis()) { val l = Prefs.string("qlog", "").split("|").filter { it.isNotBlank() }
        // (the same thing again: only the first one is told)
        if (l.lastOrNull()?.substringAfter('~') == what) return
        Prefs.putString("qlog", (l + "$at~$what").takeLast(24).joinToString("|")) }
    fun last(): Pair<Long, String>? = Prefs.string("qlog", "").split("|").lastOrNull { '~' in it }?.let { (it.substringBefore('~').toLongOrNull() ?: 0L) to it.substringAfter('~') }
    fun report(): String = Prefs.string("qlog", "").split("|").filter { '~' in it }.joinToString(" · ") { "${time(it.substringBefore('~').toLongOrNull() ?: 0L)} ${it.substringAfter('~')}" }.ifEmpty { "nothing yet" }
    /** For the queue screen: why nothing is being made although files are waiting. "" = nothing to say. */
    fun say(): String { val (at, what) = last() ?: return ""; val h = SimpleDateFormat("HH:mm", Locale.US).format(Date(at))
        return when { what == "stopped by the user" -> t("คุณกดหยุดเมื่อ $h", "You stopped it at $h")
            what.startsWith("the app was closed") -> t("แอปถูกปิดเมื่อ $h", "The app was closed at $h")
            what.startsWith("Android's time") -> t("ครบเวลาทำงานเบื้องหลังของ Android เมื่อ $h", "Android's time for background work was used up at $h")
            else -> "" } }
}
