package com.goonightza.meconverter.engine

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Item
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale

/**
 * 3.24: a finished file with a faulty piece gets that piece only (3.23 made the whole video again: 14 minutes for one
 * piece). The good stretches are copied out of the finished file, the faulty pieces are made again from the original,
 * everything is joined, checked, and only then takes the finished file's place. Any doubt = nothing is changed and the
 * caller makes the whole video again.
 */
object Repair {
    @Volatile private var checkAt: Long? = null

    /**
     * 3.26: a finished file whose pieces sit a little early or late is put in step: its pieces are copied to where they
     * belong (seconds, nothing is converted). [late]: places found out of step (ms → original's time minus the file's).
     */
    suspend fun retime(ctx: Context, item: Item, q: Db.Qa, st0: Quality.QaState, late: Map<Long, Long>, seen: Map<Long, Long>): Db.Qa? {
        // where the pieces really start in the file, whatever was meant
        // (made in one pass: its own keyframes, at most 40 stretches, so an original with several edits can be followed)
        val real = (if (st0.starts.size == 1) keys(File(q.out), item.durMs * 1000 / 40) else edges(File(q.out), st0.starts, 450_000)?.at) ?: run { Diag.note("retime", "piece edges not found"); return null }
        val st = Quality.QaState(st0.plan, real, st0.seen, st0.vm, st0.x)
        val p = st.plan ?: return null; val n = st.starts.size; val fps = Probe.read(ctx, Uri.fromFile(File(q.src))).fps
        fun of(ms: Long) = st.starts.indexOfLast { it / 1000 <= ms + 200 }.coerceAtLeast(0)
        suspend fun look(k: Int): Long? { val a = st.starts[k] / 1000; val e = (st.starts.getOrNull(k + 1)?.div(1000) ?: item.durMs)
            for (f in listOf(0.5, 0.25, 0.75)) { val at = a + ((e - a) * f).toLong(); if (at + 2000 > e) continue; Align.at(q.src, q.out, p.crop, at)?.let { return it.ms } }; return null }
        val by = HashMap<Int, Long>(); seen.forEach { (ms, o) -> by[of(ms)] = o }
        val rest = by.filterKeys { it > 0 }.values.toList()
        val shift: List<Long>
        if (n == 1) shift = listOf(0L)
        else if (st0.starts.size > 1 && rest.isNotEmpty() && rest.max() - rest.min() <= 34) {
            // all the same: the exact amount from the keyframe itself, when it can be read
            val k = n / 2; val about = rest.sorted()[rest.size / 2] * 1000
            val exact = Clock.keyAt(q.src, st.starts[k] + about, fps)?.let { it - st.starts[k] }?.takeIf { kotlin.math.abs(it - about) < 20_000 } ?: about
            shift = List(n) { if (it == 0) 0L else exact }
        } else { for (k in 1 until n) if (k !in by) look(k)?.let { by[k] = it }
            var last = 0L; shift = List(n) { k -> if (k == 0) 0L else { by[k]?.let { last = it * 1000 }; last } } }
        val first = by[0] ?: look(0) ?: 0L
        // the first piece early: all its frames but the very first come later. Late (hidden frames at the start were made
        // too): those are passed over in a few thousandths of a second
        val lead = if (kotlin.math.abs(first) >= 20) first * 1000 else 0L
        val put = st.starts.indices.map { if (it == 0) 0L else st.starts[it] + shift[it] }
        if (put.zipWithNext().any { (x, y) -> y <= x }) return null
        Diag.note("retime", "first part ${first} ms · others ${shift.drop(1).minOrNull()?.div(1000)} to ${shift.drop(1).maxOrNull()?.div(1000)} ms")
        checkAt = late.keys.lastOrNull { of(it) > 0 } ?: late.keys.first()
        val moved = checkAt!! + (if (of(checkAt!!) == 0) lead / 1000 else 0L) + (shift.getOrElse(of(checkAt!!)) { 0L } / 1000); checkAt = moved
        return run(ctx, item, q, st, emptySet(), place = put, late = lead)
    }

    /** Where each piece starts in the finished file: number of frames in it and the size of its first one. */
    private class Edges(val counts: List<Int>, val firstSize: List<Int>, val offsetUs: Long, val fps: Double, val at: List<Long>)

    private fun video(ex: MediaExtractor): Int = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }

    private fun edges(f: File, starts: List<Long>, tol: Long = 60_000): Edges? {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(f.path); ex.selectTrack(video(ex))
            val counts = ArrayList<Int>(); val sizes = ArrayList<Int>(); val at = ArrayList<Long>(); var off = -1L; var total = 0; var lastT = 0L
            while (ex.sampleTime >= 0) {
                val tm = ex.sampleTime; lastT = maxOf(lastT, tm)
                if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    if (off < 0) off = tm
                    // pieces were joined with their exact lengths, so each starts on a keyframe at its own time
                    if (counts.size < starts.size && kotlin.math.abs(tm - off - (starts[counts.size] - starts[0])) < tol) { counts.add(0); at.add(tm - off); sizes.add(ex.sampleSize.toInt()) }
                }
                if (counts.isEmpty()) return null
                counts[counts.size - 1]++; total++
                if (!ex.advance()) break
            }
            if (counts.size != starts.size) { Diag.note("repair.edges", "${counts.size} of ${starts.size} pieces found in the file"); null }
            else Edges(counts, sizes, off, total * 1e6 / (lastT - off).coerceAtLeast(1), at)
        } catch (e: Throwable) { CrashLog.record(e, "repair.edges"); null } finally { ex.release() }
    }
    private fun keys(f: File, apart: Long): List<Long>? { val ex = MediaExtractor()
        return try { ex.setDataSource(f.path); ex.selectTrack(video(ex)); val l = ArrayList<Long>(); var o = -1L
            while (ex.sampleTime >= 0) { if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) { val t = ex.sampleTime; if (o < 0) o = t; if (l.isEmpty() || t - o - l.last() >= apart) l.add(t - o) }; if (!ex.advance()) break }
            l.ifEmpty { null } } catch (_: Throwable) { null } finally { ex.release() } }
    private fun first(f: File): Pair<Int, Int> { val ex = MediaExtractor(); return try { ex.setDataSource(f.path); ex.selectTrack(video(ex)); val s = ex.sampleSize.toInt(); var c = 0
        while (ex.sampleTime >= 0) { c++; if (!ex.advance()) break }; s to c } catch (_: Throwable) { -1 to 0 } finally { ex.release() } }

    /** Is this piece's picture its original's? One frame, a far one confirmed with VMAF. */
    suspend fun right(src: String, piece: File, p: Plan, startMs: Long, lenMs: Long): Boolean = rightAt(src, piece, p, startMs, lenMs).first
    /** With what the picture read (dB). 3.27: not alike at the same moment = looked for a little earlier and later; faulty only when it is nowhere. */
    suspend fun rightAt(src: String, piece: File, p: Plan, startMs: Long, lenMs: Long): Pair<Boolean, Double> {
        val rel = if (lenMs >= 20_000) lenMs / 2 / 10_000 * 10_000 else 0L
        val v = Convert.matchAt(src, piece.path, startMs + rel, p.crop, rel) ?: return false to 0.0
        if (v >= 18.0) return true to v
        val near = rel.coerceIn(0, (lenMs - 1_400).coerceAtLeast(0)); val f = Align.look(src, piece.path, p.crop, near, srcMs = startMs + near)
        if (f is Align.At || f === Align.Still) { Diag.count("look.elsewhere"); return true to v }
        if (f === Align.Nowhere) return false to v
        val sc = Quality.score(src, piece.path, p, lenMs, emptyList(), at = listOf(rel.coerceAtMost((lenMs - 2_200).coerceAtLeast(0)) to 2_000L), refOffMs = startMs)
        return (sc != null && sc.min >= 30) to v
    }

    /**
     * Repairs q's file. [bad]: faulty pieces (may be empty with [forceTs]: only joined again, the safest way). Returns
     * the measuring entry of the new file, or null when nothing was changed.
     */
    suspend fun run(ctx: Context, item: Item, q: Db.Qa, st: Quality.QaState, bad: Set<Int>, forceTs: Boolean = false,
                    /** 3.26: where each piece belongs, when that is not where it is (µs), and how much later all but the very first frame come. */
                    place: List<Long>? = null, late: Long = 0, sound: Boolean = false): Db.Qa? {
        val p = st.plan ?: return null; val n = st.starts.size
        fun no(why: String): Db.Qa? { Diag.count("repair.not_possible"); Diag.note("repair", why); return null }
        val way = st.x["w"]?.split(',')?.let { Fast.Way(it[0], it.getOrNull(1) == "true") } ?: return no("made by an earlier version")
        val counts = st.x["c"].orEmpty().split(',').mapNotNull { it.toIntOrNull() }
        if (bad.isNotEmpty() && st.x["nf"] == "1") return no("pieces with their own frame rate")
        if (bad.isNotEmpty() && (n < 2 || counts.size != n)) return no("not made in pieces")
        val old = File(q.out); val dir = File(ctx.cacheDir, "workfix${item.id}").apply { deleteRecursively(); mkdirs() }
        if (Convert.freeBytes(dir) < old.length() * 2 + 300_000_000L) { dir.deleteRecursively(); return no("not enough free space") }
        val t0 = System.currentTimeMillis()
        Convert.active.incrementAndGet()
        try {
            val info = Probe.read(ctx, Uri.parse(item.uri)); val durUs = info.durMs * 1000
            val e = edges(old, st.starts) ?: return no("piece edges not found in the file")
            val put = place ?: st.starts
            fun len(k: Int) = (st.starts.getOrNull(k + 1) ?: durUs) - st.starts[k]
            val files = ArrayList<File>(); val bounds = ArrayList<Long>()
            fun slot() = File(dir, "piece_%03d.mp4".format(Locale.US, files.size))
            // the bits the pieces got on average
            val kbps = st.x["kb"]?.toIntOrNull() ?: (p.vBps / 1000).toInt()
            var k = 0
            while (k < n) {
                if (k in bad) {
                    val seg = Convert.cut(q.src, st.starts[k] - (if (k > 0) st.x["sh"]?.toLongOrNull() ?: 0L else 0L), counts[k], info.fps, File(dir, "src_%03d.mp4".format(Locale.US, k))) ?: return no("cut failed")
                    val f = slot(); var ok = false
                    for (attempt in 1..2) {
                        val part = File(dir, "new.part.mp4")
                        while (true) { while (Jobs.paused) delay(500)
                            try { Fast.piece(ctx, Uri.fromFile(seg), info, p, way, kbps * 1000L, part) { }; break } catch (_: PausedEx) { part.delete() } }
                        if (Convert.lengthOk(Convert.videoUs(part), len(k), p.fps ?: info.fps, k == n - 1) && right(q.src, part, p, st.starts[k] / 1000, len(k) / 1000)) { part.renameTo(f); ok = true; break }
                        Diag.count("repair.piece_again"); part.delete()
                    }
                    seg.delete()
                    if (!ok) return no("part ${k + 1} came out wrong twice")
                    files.add(f); bounds.add(put[k]); k++
                } else {
                    val tried = ArrayList<String>(); var z = k; while (z + 1 < n && z + 1 !in bad && put[z + 1] - put[z] == st.starts[z + 1] - st.starts[z]) z++
                    val frames = (k..z).sumOf { e.counts[it] }; val f = slot(); var ok = false
                    // the same keyframe whichever way the file's start is counted
                    val one = (1e6 / e.fps.coerceAtLeast(1.0)).toLong()
                    for (at in listOf(st.starts[k], st.starts[k] + e.offsetUs, st.starts[k] + one, st.starts[k] + 2 * one, st.starts[k] - one).distinct().filter { it >= 0 }) {
                        f.delete(); Convert.cut(old.path, at, frames, e.fps.toFloat(), f) ?: continue
                        val (size, got) = first(f); if (size == e.firstSize[k] && got == frames) { ok = true; break }; tried.add("${at / 1000} ms: $size bytes $got frames") }
                    if (!ok) return no("part ${k + 1}–${z + 1} could not be copied exactly (wanted ${e.firstSize[k]} bytes, $frames frames; got $tried)")
                    files.add(f); bounds.add(put[k]); k = z + 1
                }
            }
            val oi = Probe.read(ctx, Uri.fromFile(old)); val out = File(dir, "out.mp4")
            val lead = if (0 in bad) st.x["ld"]?.toLongOrNull() ?: 0L else late
            val snd = if (sound) Convert.audio(q.src, p, dir, info.aChannels, info.durMs) ?: return no("the sound could not be made") else if (oi.aMime != null) old else null
            if (!Convert.join(ctx, dir, files.size, bounds, snd, way, Uri.parse(item.uri), out, forceTs = forceTs || com.goonightza.meconverter.core.Prefs.bool("joinTs", false), lead = lead)) return no("join failed")
            files.forEach { it.delete() }
            // the new file is as complete as the old one, plays here, and its new pieces show the right picture in place
            val total = first(out).second; val want = e.counts.sum()
            if (kotlin.math.abs(total - want) > (if (p.fps == null) 0 else 2 * bad.size)) return no("$total frames instead of $want")
            if (Convert.verify(out, info, oi.aMime != null) != "ok") return no("the joined file failed the check")
            if (place != null) { val x = checkAt ?: 0L; val al = Align.at(q.src, out.path, p.crop, x)
                if (al == null || kotlin.math.abs(al.ms) >= 25) return no("still ${al?.ms} ms off at ${x / 1000} s") }
            for (b in bad) { val rel = if (len(b) >= 20_000_000) len(b) / 1000 / 2 / 10_000 * 10_000 else 0L; val at = st.starts[b] / 1000 + rel
                val v = Convert.matchAt(q.src, out.path, at, p.crop)
                if (v == null || (v < 18.0 && (Quality.score(q.src, out.path, p, info.durMs, emptyList(), at = listOf(at to 2_000L))?.min ?: 0.0) < 30)) return no("part ${b + 1} is not in its place") }
            // ---- swap: the new file is saved and read back before the old one goes
            val now = Db.get(item.id) ?: return no("entry gone"); if (now.outUri.isEmpty()) return no("file gone")
            val oldUri = Uri.parse(now.outUri); val media = oldUri.authority == MediaStore.AUTHORITY
            val at = try { Probe.read(ctx, oldUri) } catch (_: Throwable) { return no("file gone") }
            val newUri = if (media) Convert.insert(ctx, out, info, at.name, at.relPath.ifEmpty { "Movies/MeConverter/" }) else Convert.save(ctx, out, info, Dest.FOLDER)
            val saved = try { Probe.read(ctx, newUri) } catch (_: Throwable) { null }
            fun drop(u: Uri) = try { if (u.authority == MediaStore.AUTHORITY) ctx.contentResolver.delete(u, null, null) > 0 else DocumentsContract.deleteDocument(ctx.contentResolver, u) } catch (x: Throwable) { CrashLog.record(x, "repair.drop"); false }
            if (saved == null || saved.size != out.length()) { drop(newUri); return no("could not be saved") }
            // the old file goes and the new one takes its name first: the place the checks read from is the final one (3.24 kept
            // the name from before, found no file there, and skipped the last look)
            if (drop(oldUri) && media) try { ctx.contentResolver.update(newUri, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, at.name) }, null, null) } catch (_: Throwable) {}
            Db.save(now.copy(outUri = newUri.toString(), outSize = out.length(), outFp = Probe.fingerprintFile(out, info.durMs), crf = (out.length() * 8 / info.durMs.coerceAtLeast(1)).toInt()))
            val path = if (q.tmp) q.out.also { out.copyTo(File(it), true) } else try { Probe.read(ctx, newUri).path } catch (_: Throwable) { saved.path }
            val seen = st.seen - bad; val joins = st.joins() - bad - bad.map { it + 1 }.toSet()
            val nq = q.copy(out = path, plan = Quality.QaState(p, put, if (bad.isEmpty() && place == null) st.seen else if (place != null) emptySet() else seen, if (place != null) "" else st.vm,
                st.x - "b" + (if (place != null) mapOf("sh" to "${(st.x["sh"]?.toLongOrNull() ?: 0L) + (put.getOrNull(n / 2) ?: 0L) - (st.starts.getOrNull(n / 2) ?: 0L)}", "t" to "${(st.x["t"]?.toIntOrNull() ?: 0) + 1}") else if (sound) emptyMap() else mapOf("f" to "${(st.x["f"]?.toIntOrNull() ?: 0) + 1}")) + mapOf( "js" to (if (forceTs) emptySet() else joins).sorted().joinToString("."))).enc())
            Db.putQa(nq)
            val ms = System.currentTimeMillis() - t0
            Diag.count(if (place != null) "retime.done" else if (sound) "repair.sound" else "repair.done"); Diag.time("repair", ms)
            Diag.note("repair", String.format(Locale.US, "%d of %d parts (%s) in %.1f s · %.1f -> %.1f MB", bad.size, n, bad.sorted().joinToString(",") { "${it + 1}" }, ms / 1000.0, now.outSize / 1e6, out.length() / 1e6))
            return nq
        } catch (x: CancellationException) { throw x }
        catch (x: Throwable) { CrashLog.record(x, "repair"); return no(x.javaClass.simpleName) }
        finally { Convert.active.decrementAndGet(); dir.deleteRecursively() }
    }
}
