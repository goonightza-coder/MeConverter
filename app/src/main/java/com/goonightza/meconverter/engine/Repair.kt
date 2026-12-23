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
    /** Where each piece starts in the finished file: number of frames in it and the size of its first one. */
    private class Edges(val counts: List<Int>, val firstSize: List<Int>, val offsetUs: Long, val fps: Double)

    private fun video(ex: MediaExtractor): Int = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }

    private fun edges(f: File, starts: List<Long>): Edges? {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(f.path); ex.selectTrack(video(ex))
            val counts = ArrayList<Int>(); val sizes = ArrayList<Int>(); var off = -1L; var total = 0; var lastT = 0L
            while (ex.sampleTime >= 0) {
                val tm = ex.sampleTime; lastT = maxOf(lastT, tm)
                if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    if (off < 0) off = tm
                    // pieces were joined with their exact lengths, so each starts on a keyframe at its own time
                    if (counts.size < starts.size && kotlin.math.abs(tm - off - (starts[counts.size] - starts[0])) < 60_000) { counts.add(0); sizes.add(ex.sampleSize.toInt()) }
                }
                if (counts.isEmpty()) return null
                counts[counts.size - 1]++; total++
                if (!ex.advance()) break
            }
            if (counts.size != starts.size) { Diag.note("repair.edges", "${counts.size} of ${starts.size} pieces found in the file"); null }
            else Edges(counts, sizes, off, total * 1e6 / (lastT - off).coerceAtLeast(1))
        } catch (e: Throwable) { CrashLog.record(e, "repair.edges"); null } finally { ex.release() }
    }
    private fun first(f: File): Pair<Int, Int> { val ex = MediaExtractor(); return try { ex.setDataSource(f.path); ex.selectTrack(video(ex)); val s = ex.sampleSize.toInt(); var c = 0
        while (ex.sampleTime >= 0) { c++; if (!ex.advance()) break }; s to c } catch (_: Throwable) { -1 to 0 } finally { ex.release() } }

    /** Is this piece's picture its original's? One frame, a far one confirmed with VMAF. */
    suspend fun right(src: String, piece: File, p: Plan, startMs: Long, lenMs: Long): Boolean {
        val rel = if (lenMs >= 20_000) lenMs / 2 / 10_000 * 10_000 else 0L
        val v = Convert.matchAt(src, piece.path, startMs + rel, p.crop, rel) ?: return false
        if (v >= 18.0) return true
        val sc = Quality.score(src, piece.path, p, lenMs, emptyList(), at = listOf(rel.coerceAtMost((lenMs - 2_200).coerceAtLeast(0)) to 2_000L), refOffMs = startMs)
        return sc != null && sc.min >= 30
    }

    /**
     * Repairs q's file. [bad]: faulty pieces (may be empty with [forceTs]: only joined again, the safest way). Returns
     * the measuring entry of the new file, or null when nothing was changed.
     */
    suspend fun run(ctx: Context, item: Item, q: Db.Qa, st: Quality.QaState, bad: Set<Int>, forceTs: Boolean = false): Db.Qa? {
        val p = st.plan ?: return null; val n = st.starts.size
        fun no(why: String): Db.Qa? { Diag.count("repair.not_possible"); Diag.note("repair", why); return null }
        val way = st.x["w"]?.split(',')?.let { Fast.Way(it[0], it.getOrNull(1) == "true") } ?: return no("made by an earlier version")
        val counts = st.x["c"].orEmpty().split(',').mapNotNull { it.toIntOrNull() }
        if (st.x["nf"] == "1") return no("pieces with their own frame rate")
        if (n < 2 || counts.size != n) return no("not made in pieces")
        val old = File(q.out); val dir = File(ctx.cacheDir, "workfix${item.id}").apply { deleteRecursively(); mkdirs() }
        if (Convert.freeBytes(dir) < old.length() * 2 + 300_000_000L) { dir.deleteRecursively(); return no("not enough free space") }
        val t0 = System.currentTimeMillis()
        Convert.active.incrementAndGet()
        try {
            val info = Probe.read(ctx, Uri.parse(item.uri)); val durUs = info.durMs * 1000
            val e = edges(old, st.starts) ?: return no("piece edges not found in the file")
            fun len(k: Int) = (st.starts.getOrNull(k + 1) ?: durUs) - st.starts[k]
            val files = ArrayList<File>(); val bounds = ArrayList<Long>()
            fun slot() = File(dir, "piece_%03d.mp4".format(Locale.US, files.size))
            // the bits the pieces got on average
            val kbps = st.x["kb"]?.toIntOrNull() ?: (p.vBps / 1000).toInt()
            var k = 0
            while (k < n) {
                if (k in bad) {
                    val seg = Convert.cut(q.src, st.starts[k], counts[k], info.fps, File(dir, "src_%03d.mp4".format(Locale.US, k))) ?: return no("cut failed")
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
                    files.add(f); bounds.add(st.starts[k]); k++
                } else {
                    var z = k; while (z + 1 < n && z + 1 !in bad) z++
                    val frames = (k..z).sumOf { e.counts[it] }; val f = slot(); var ok = false
                    // the same keyframe whichever way the file's start is counted
                    for (at in listOf(st.starts[k], st.starts[k] + e.offsetUs).distinct()) {
                        f.delete(); Convert.cut(old.path, at, frames, e.fps.toFloat(), f) ?: continue
                        val (size, got) = first(f); if (size == e.firstSize[k] && got == frames) { ok = true; break } }
                    if (!ok) return no("part ${k + 1}–${z + 1} could not be copied exactly")
                    files.add(f); bounds.add(st.starts[k]); k = z + 1
                }
            }
            val oi = Probe.read(ctx, Uri.fromFile(old)); val out = File(dir, "out.mp4")
            if (!Convert.join(ctx, dir, files.size, bounds, if (oi.aMime != null) old else null, way, Uri.parse(item.uri), out, forceTs = forceTs || com.goonightza.meconverter.core.Prefs.bool("joinTs", false))) return no("join failed")
            files.forEach { it.delete() }
            // the new file is as complete as the old one, plays here, and its new pieces show the right picture in place
            val total = first(out).second; val want = e.counts.sum()
            if (kotlin.math.abs(total - want) > (if (p.fps == null) 0 else 2 * bad.size)) return no("$total frames instead of $want")
            if (Convert.verify(out, info, oi.aMime != null) != "ok") return no("the joined file failed the check")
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
            val nq = q.copy(out = path, plan = Quality.QaState(p, st.starts, if (bad.isEmpty()) st.seen else seen, st.vm,
                st.x - "b" + mapOf("f" to "${(st.x["f"]?.toIntOrNull() ?: 0) + 1}", "js" to (if (forceTs) emptySet() else joins).sorted().joinToString("."))).enc())
            Db.putQa(nq)
            val ms = System.currentTimeMillis() - t0
            Diag.count("repair.done"); Diag.time("repair", ms)
            Diag.note("repair", String.format(Locale.US, "%d of %d parts (%s) in %.1f s · %.1f -> %.1f MB", bad.size, n, bad.sorted().joinToString(",") { "${it + 1}" }, ms / 1000.0, now.outSize / 1e6, out.length() / 1e6))
            return nq
        } catch (x: CancellationException) { throw x }
        catch (x: Throwable) { CrashLog.record(x, "repair"); return no(x.javaClass.simpleName) }
        finally { Convert.active.decrementAndGet(); dir.deleteRecursively() }
    }
}
