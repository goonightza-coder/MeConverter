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
     * original differ (167 ms on the OnePlus 10T); 1.25 s after it when the original is read from a second before (3.32). Null for short pieces (their start is used) or without keyframe times.
     */
    fun pickRel(lenMs: Long, startUs: Long, keysUs: LongArray, gopMs: Long, afterMs: Long = 250): Long? {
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

    /** [relMs]: which moment of the piece; the middle when not given. */
    suspend fun at(src: String, piece: File, p: Plan, startMs: Long, lenMs: Long, relMs: Long? = null, memo: Convert.ReadMemo? = null): Seen {
        val rel = relMs ?: if (lenMs >= 20_000) lenMs / 2 / 10_000 * 10_000 else 0L
        val all = Convert.matchAll(src, piece.path, startMs + rel, p.crop, rel, memo) ?: return Seen(false, 0.0, why = "cannot be read")
        val v = all[0]; val c = if (all[1] >= 24) minOf(all[2], all[3]) else 99.0
        if (v >= 18.0) return Seen(true, v, c)
        // not alike: looked for a little earlier and later
        val near = rel.coerceIn(0, (lenMs - 1_400).coerceAtLeast(0))
        val f = Align.look(src, piece.path, p.crop, near, srcMs = startMs + near)
        if (f is Align.At || f === Align.Still) { com.goonightza.meconverter.core.Diag.count("look.elsewhere"); return Seen(true, v) }
        if (f === Align.Nowhere) return Seen(false, v, why = Align.lastSay.get())
        // the piece is too short to look around in: its two seconds measured
        val sc = Quality.score(src, piece.path, p, lenMs, emptyList(), at = listOf(rel.coerceAtMost((lenMs - 2_200).coerceAtLeast(0)) to 2_000L.coerceAtMost(lenMs)), refOffMs = startMs)
        return Seen(sc == null || sc.min >= 30, v, why = "measured ${sc?.min?.toInt()}", sure = sc != null)
    }
}
