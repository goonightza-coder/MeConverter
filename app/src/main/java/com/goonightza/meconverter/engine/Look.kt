package com.goonightza.meconverter.engine

import java.io.File

/**
 * One picture of a finished piece against its original (3.28: every piece, right after it is made, about a second on one
 * core while the chip makes the next). A piece is faulty only when its picture is nowhere near that moment in the
 * original: a low score alone never has a piece made again (3.26 and 3.27 did, for a film whose original reads oddly).
 */
object Look {
    /** ok, how alike (dB), and how alike the colours are where the light is right (99 = nothing to say). */
    class Seen(val ok: Boolean, val v: Double, val colour: Double = 99.0, val why: String = "",
        /** False: nothing speaks against it, but nothing could be compared either (3.29: its original is not removed). */
        val sure: Boolean = true)

    /**
     * 3.31: the moment of a piece (ms from its start) that is cheapest to look at: just after one of the original's
     * keyframes (its reader starts there) and close after one of the new piece's (one every [gopMs] from its start),
     * near the middle. A quarter of a second after the keyframe, so it is after it however the two clocks of an odd
     * original differ (167 ms on the OnePlus 10T), and so that reading from a second before comes over the keyframe: only
     * after one are the pictures of such an original right (3.32 looked 1.25 s after it: 4 of 5 good pieces were called
     * faulty). Null for short pieces (their start, a keyframe, is used) or without keyframe times.
     */
    fun pickRel(lenMs: Long, startUs: Long, keysUs: LongArray, gopMs: Long): Long? {
        val afterMs = testAfterMs
        if (lenMs < 20_000 || keysUs.isEmpty() || gopMs <= 0) return null
        val lo = lenMs / 4; val hi = lenMs * 3 / 4; val mid = lenMs / 2
        var at = java.util.Arrays.binarySearch(keysUs, startUs + lo * 1000).let { if (it < 0) -it - 1 else it }
        var best: Long? = null; var bestScore = Long.MAX_VALUE
        while (at < keysUs.size) { val r = (keysUs[at] - startUs) / 1000 + afterMs; at++
            if (r > hi) break; if (r < lo) continue
            // what the new piece decodes before it (ms), and a little for being far from the middle
            val score = (r + 50) % gopMs + kotlin.math.abs(r - mid) / 20
            if (score < bestScore) { bestScore = score; best = r } }
        return best
    }

    /** A film made in one piece is looked at this often (shorter in the emulator test). */
    @Volatile var everyMs = 120_000L
    /**
     * 3.34: the moments of a film in one piece that are looked at: one every two minutes and one just before its end. There
     * was a limit of sixty, so nothing after the second hour was seen, and the original could go all the same.
     */
    fun places(lenMs: Long, every: Long = everyMs): List<Long> { val top = (lenMs - 1_500).coerceAtLeast(0)
        val l = (0 until (lenMs / every)).map { (it * every + every / 2).coerceAtMost(top) }; val end = (lenMs - 3_000).coerceIn(0, top)
        return (if (l.isEmpty() || end - l.last() > every / 8) l + end else l).distinct() }
    /** The whole of such a film; the first faulty place ends it. [each] hears of every place. */
    suspend fun through(src: String, piece: File, p: Plan, startMs: Long, lenMs: Long, memo: Convert.ReadMemo? = null, shifty: Boolean = false, each: (Seen) -> Unit = {}): Seen {
        var v = 99.0; var sure = true; val l = places(lenMs); var n = 0
        for (rel in l) { Convert.restWhileVeryHot("look"); val x = at(src, piece, p, startMs, lenMs, rel, memo, shifty); n++; each(x); v = minOf(v, x.v); if (!x.sure) sure = false
            if (!x.ok) { com.goonightza.meconverter.core.Diag.note("look.whole", "faulty at ${rel / 1000} s of ${lenMs / 1000} s"); return Seen(false, v, x.colour, x.why, x.sure) } }
        com.goonightza.meconverter.core.Diag.note("look.whole", "$n places, the last at ${l.last() / 1000} s of ${lenMs / 1000} s" + if (sure) "" else " · not all could be compared")
        return Seen(true, v, sure = sure) }

    /** Emulator test only: how long after the keyframe (3.32 used 1250). */
    @Volatile var testAfterMs = 250L
    /** How far before a moment the original is read when a piece is about to be called faulty: over one keyframe at least. */
    private const val RUN_UP = 12_000L
    /**
     * [relMs]: which moment of the piece; the middle when not given. [shifty]: this original's own times are known to be
     * uneven, so a picture found up to half a second away is its own.
     */
    suspend fun at(src: String, piece: File, p: Plan, startMs: Long, lenMs: Long, relMs: Long? = null, memo: Convert.ReadMemo? = null, shifty: Boolean = false): Seen {
        val rel = relMs ?: if (lenMs >= 20_000) lenMs / 2 / 10_000 * 10_000 else 0L
        val all = Convert.matchAll(src, piece.path, startMs + rel, p.crop, rel, memo)
        if (all == null) {
            // 3.33: whose fault is it? A piece that decodes there is not faulty: the original could not be read (it was made again for that)
            val ok = Convert.frameCheck(piece, rel / 1000.0, 1.0, step = "look") == 0
            com.goonightza.meconverter.core.Diag.count(if (ok) "look.original_unreadable" else "look.piece_unreadable")
            return Seen(ok, 0.0, why = "cannot be read", sure = false) }
        val v = all[0]; val c = if (all[1] >= 24) minOf(all[2], all[3]) else 99.0
        if (v >= 18.0) return Seen(true, v, c)
        // not alike: looked for a little earlier and later
        val near = rel.coerceIn(0, (lenMs - 1_400).coerceAtLeast(0))
        var f = Align.look(src, piece.path, p.crop, near, srcMs = startMs + near)
        // 3.33: before a piece is called faulty its original is read once more from far enough back, without a jump near that
        // moment: the way a player gets there, and the one way that is right for every original
        if (f !is Align.At && f !== Align.Still && startMs + near > 0) { val g = Align.look(src, piece.path, p.crop, near, srcMs = startMs + near, runUp = minOf(RUN_UP, startMs + near)); com.goonightza.meconverter.core.Diag.count("look.sure_read")
            if (g != null) f = g }
        if (f is Align.At && kotlin.math.abs(f.ms) > (if (shifty) 500 else 70)) { com.goonightza.meconverter.core.Diag.count("look.out_of_step"); com.goonightza.meconverter.core.Diag.note("look.out_of_step", "${f.ms} ms"); return Seen(true, v, sure = false) }
        if (f is Align.At || f === Align.Still) { com.goonightza.meconverter.core.Diag.count("look.elsewhere"); return Seen(true, v) }
        if (f === Align.Nowhere) return Seen(false, v, why = Align.lastSay.get())
        // the piece is too short to look around in: its two seconds measured
        val sc = Quality.score(src, piece.path, p, lenMs, emptyList(), at = listOf(rel.coerceAtMost((lenMs - 2_200).coerceAtLeast(0)) to 2_000L.coerceAtMost(lenMs)), refOffMs = startMs)
        return Seen(sc == null || sc.min >= 30, v, why = "measured ${sc?.min?.toInt()}", sure = sc != null)
    }
}
