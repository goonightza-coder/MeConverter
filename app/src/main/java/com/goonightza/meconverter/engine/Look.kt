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

    /** [relMs]: which moment of the piece; the middle when not given. */
    suspend fun at(src: String, piece: File, p: Plan, startMs: Long, lenMs: Long, relMs: Long? = null): Seen {
        val rel = relMs ?: if (lenMs >= 20_000) lenMs / 2 / 10_000 * 10_000 else 0L
        val all = Convert.matchAll(src, piece.path, startMs + rel, p.crop, rel) ?: return Seen(false, 0.0, why = "cannot be read")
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
