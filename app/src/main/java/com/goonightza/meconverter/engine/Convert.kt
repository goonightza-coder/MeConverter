package com.goonightza.meconverter.engine

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.media3.common.MimeTypes
import com.goonightza.meconverter.BuildConfig
import com.goonightza.meconverter.core.Chance
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.appCtx
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.Job
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/** Stage shown on screen while one video is converted. */
enum class Stage { ANALYZE, ENCODE, VERIFY, SAVE }

data class Outcome(val status: String, val reason: String = "", val outUri: String = "", val outSize: Long = 0, val outFp: String = "",
              val kbps: Int = 0, val vmaf: Double = 0.0, val codec: String = "", val w: Int = 0, val h: Int = 0,
              val srcW: Int = 0, val srcH: Int = 0, val srcCodec: String = "", val fp: String = "",
              /** for learning speed: output pixels made, source pixels read, GPU noise filter used */
              val outPx: Double = 0.0, val srcPx: Double = 0.0, val denoise: Boolean = false,
              /** the sound was left out on purpose: the original is kept (its sound exists nowhere else) */
              val muted: Boolean = false,
              /** failed in a way that may not be the file's fault: tried once more in safe mode (3.25) */
              val again: Boolean = false)

/**
 * One video, start to end: read it, look at it quickly, decide, encode the picture with the phone's chip (in pieces
 * for long videos, so a pause keeps what is done) while the CPU makes the sound, join, check that the new file plays
 * on this phone, then save it where the user chose. Its quality is measured afterwards (Quality) without waiting.
 */
object Convert {
    var onStage: (Stage, Float, String) -> Unit = { _, _, _ -> }
    /** Called before each step that takes time. Waits while paused; the service adds waits for space, battery and heat. */
    var gate: suspend (Long) -> Unit = { while (Jobs.paused) delay(500) }
    /** Videos longer than this are made in pieces of about pieceLenMs (changed by the emulator test only). */
    @Volatile var pieceMaxMs = 40_000L
    @Volatile var pieceLenMs = 60_000L
    /** Files being converted right now (two pieces at once only when one file runs). */
    val active = java.util.concurrent.atomic.AtomicInteger(0)
    /** Quick analysis done ahead, while the previous file was encoding (item id → result). */
    val ahead = ConcurrentHashMap<Long, Deferred<Feat?>>()
    /** The same, done when the library was scanned, for the biggest candidates (video id → result; size must still match). */
    val aheadByMedia = ConcurrentHashMap<Long, Pair<Long, Deferred<Feat?>>>()

    private fun sizeOf(ctx: Context, u: Uri): Long = try { ctx.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize } ?: 0L } catch (_: Throwable) { 0L }
    fun freeBytes(dir: File) = testFree ?: try { StatFs(dir.path).availableBytes } catch (_: Throwable) { Long.MAX_VALUE }
    private fun pieceName(i: Int) = "piece_%03d.mp4".format(Locale.US, i)

    /** Whether another waiting file would fit in the room that is left (the queue's answer): then a file too big for it waits. */
    @Volatile var otherFits: (Item, Long) -> Boolean = { _, _ -> false }

    /**
     * [commit] writes a finished file down the moment it is saved. 3.33: it was written after this returned, so a stop in the
     * last moment threw the result away: the new file stayed in the gallery, unknown to the app, and was made once more.
     */
    suspend fun run(ctx: Context, it: Item, commit: (Outcome) -> Unit = {}, stage: (Stage, Float, String) -> Unit = { s, p, d -> onStage(s, p, d) }): Outcome = withContext(Dispatchers.IO) {
        val tmp = File(ctx.cacheDir, "work${it.id}").apply { deleteRecursively(); mkdirs() }
        val fp = it.fp.ifEmpty { try { Probe.fingerprint(ctx, Uri.parse(it.uri), it.size.takeIf { s -> s > 0 } ?: sizeOf(ctx, Uri.parse(it.uri)), it.durMs) } catch (_: Throwable) { "" } }
        // 3.25: a file that ended the app three times without getting further is left alone (the queue goes on)
        if (!Care.start(it.uri, Db.job(it.id)?.done?.size ?: 0)) { Work.drop(ctx, it.id); tmp.deleteRecursively(); Care.ended(it.uri)
            return@withContext Outcome("failed", t("ไฟล์นี้ทำให้แอปหยุดซ้ำ 3 ครั้ง จึงข้ามไว้ · ต้นฉบับยังอยู่ กดลองใหม่ได้", "This file stopped the app 3 times, so it is left alone · the original is untouched, it can be tried again"), fp = fp) }
        active.incrementAndGet()
        pausedMs = 0L; hotMs = 0L; otherMs = 0L; peak = heatNow(); val mine = currentCoroutineContext()[kotlinx.coroutines.Job]; val watch = launch { watchHeld(it.id) { mine?.cancel(CancellationException("its entry is gone")) } }
        try {
            suspend fun go(safe: Boolean): Outcome { tmp.deleteRecursively(); tmp.mkdirs(); return body(ctx, it.copy(fp = fp), tmp, stage, safe).copy(fp = fp) }
            var o = try { go(false) } catch (e: CancellationException) { throw e } catch (e: NoGain) { throw e } catch (e: SourceGone) { throw e }
                // anything the playbook does not know: once more in safe mode, from the start
                catch (e: Throwable) { currentCoroutineContext().ensureActive(); CrashLog.record(e, "convert"); Diag.count("convert.unknown"); null }
            if (o?.status == "done") { commit(o); savedDown(); Work.drop(ctx, it.id); return@withContext o }
            currentCoroutineContext().ensureActive()
            if (o == null || o.again) { Care.did("safe"); Work.drop(ctx, it.id); delay(1500); o = go(true); if (o.status == "done") { commit(o); savedDown(); Work.drop(ctx, it.id); return@withContext o } }
            // stopped while it was ending (a piece's error can arrive with the stop): the finished pieces stay for next time
            currentCoroutineContext().ensureActive()
            Work.drop(ctx, it.id); o
        }
        catch (e: CancellationException) { throw e }   // paused, stopped or killed: finished pieces stay for next time
        catch (e: NoGain) { currentCoroutineContext().ensureActive(); Care.did("no_gain"); Work.drop(ctx, it.id); Outcome("skipped", t("ไฟล์ใหม่จะไม่เล็กลง หยุดให้ตั้งแต่ต้น · เก็บไฟล์เดิมไว้", "The new file would not be smaller: stopped early, original kept"), fp = fp) }
        catch (e: SourceGone) { currentCoroutineContext().ensureActive(); Care.did("gone"); Work.drop(ctx, it.id); Outcome("failed", t("ต้นฉบับถูกย้ายหรือลบระหว่างบีบ", "The original was moved or deleted meanwhile"), fp = fp) }
        catch (e: Throwable) { currentCoroutineContext().ensureActive(); CrashLog.record(e, "convert"); Diag.count("convert.fail"); Work.drop(ctx, it.id)
            Outcome("failed", t("เกิดข้อผิดพลาด: ", "Error: ") + (e.message ?: e.javaClass.simpleName).take(80), fp = fp) }
        finally { watch.cancel(); Care.ended(it.uri); active.decrementAndGet(); tmp.deleteRecursively(); ahead.remove(it.id)
            if (it.id != 0L && Db.get(it.id) == null) Work.drop(ctx, it.id) }
    }

    // ---- 3.34: how long the file being made stood still, and why: it was all counted as converting (a film paused for a while
    // looked slow, and the estimates followed), and the report never said how hot the phone became in between
    @Volatile private var pausedMs = 0L; @Volatile private var hotMs = 0L; @Volatile private var otherMs = 0L; @Volatile private var peak = 0
    /** Paused by the user, or waiting for room, the charger or the battery. Rests for the heat are part of the work. */
    fun heldMs() = pausedMs + otherMs
    /** 3.35: and whether its entry is still there: a file whose entry is gone (cancelled) ends within two seconds, whatever else happens. */
    private suspend fun watchHeld(id: Long, end: () -> Unit) { var last = System.currentTimeMillis(); var n = 0
        while (true) { delay(500); if (id != 0L && ++n % 4 == 0 && Db.get(id) == null) { Diag.count("queue.entry_gone"); end(); return }
            val now = System.currentTimeMillis(); val d = now - last; last = now
            when { Jobs.paused -> pausedMs += d; Jobs.waiting == "hot" -> hotMs += d; Jobs.waiting.isNotEmpty() -> otherMs += d }
            peak = maxOf(peak, heatNow()) } }

    // ---- the new file being saved: noted before its first byte, forgotten once it is written down (3.33)
    private const val SAVING = "saving"
    private fun saving(id: Long, uri: Uri) = Prefs.putNow(SAVING, "$id|$uri")
    private fun savedDown() = Prefs.putNow(SAVING, "")
    private fun remove(ctx: Context, u: Uri) = try { if (u.authority == MediaStore.AUTHORITY) ctx.contentResolver.delete(u, null, null) > 0 else DocumentsContract.deleteDocument(ctx.contentResolver, u) } catch (_: Throwable) { false }
    /** At app start: a new file saved just before the app ended, that no entry knows, is taken away again. */
    fun dropHalfSaved(ctx: Context) {
        val s = Prefs.string(SAVING, ""); if (s.isEmpty()) return
        val id = s.substringBefore('|').toLongOrNull() ?: 0L; val uri = s.substringAfter('|')
        if (uri.isNotEmpty() && uri !in Db.outputUris() && Db.get(id)?.status != "done") { if (remove(ctx, Uri.parse(uri))) Diag.count("save.half_removed") }
        savedDown()
    }

    /**
     * How far the new file is from the original at one moment: one frame of each, made small, compared (PSNR), one
     * thread. Null when it could not be read. Its parts: all, light, and the two colour channels.
     */
    suspend fun matchAll(src: String, out: String, atMs: Long, crop: Crop?, outAtMs: Long = atMs, memo: ReadMemo? = null): DoubleArray? {
        val ru = if (atMs >= 1100 && memo?.first() == true) 1000L else 0L
        val v = matchOnce(src, out, atMs, crop, outAtMs, ru) ?: return null
        // 3.27: some originals hold their pictures back for a few frames after a jump: read again from a second before
        // (3.32: or the other way round, when that is what this file needed so far)
        if (v[0] >= 20 || atMs < 1100) { if (v[0] >= 20) memo?.worked(ru > 0); return v }
        val other = if (ru > 0) 0L else 1000L
        val w = matchOnce(src, out, atMs, crop, outAtMs, other); Diag.count("look.read_again")
        if (w != null && w[0] >= 20) memo?.worked(other > 0)
        return w?.takeIf { it[0] > v[0] } ?: v
    }
    private suspend fun matchOnce(src: String, out: String, atMs: Long, crop: Crop?, outAtMs: Long, runUp: Long): DoubleArray? {
        val ss = String.format(Locale.US, "%.3f", (atMs - runUp + Clock.held(atMs - runUp, atMs)) / 1000.0 + 0.05); val from = if (runUp > 0) "trim=start=${runUp / 1000.0}," else ""; val so = String.format(Locale.US, "%.3f", outAtMs / 1000.0 + 0.05)
        val c = crop?.let { "crop=${it.w}:${it.h}:${it.x}:${it.y}," } ?: ""
        val r = Ff.run(listOf("-hide_banner", "-nostdin", "-nostats", "-v", "info", "-threads", "1", "-ss", so, "-i", out, "-threads", "1", "-ss", ss, "-i", src,
            "-filter_threads", "1", "-an", "-sn", "-dn", "-lavfi", "[0:v]trim=end_frame=1,setpts=PTS-STARTPTS,scale=160:90,format=yuv420p[a];[1:v]${from}trim=end_frame=1,setpts=PTS-STARTPTS,${c}scale=160:90,format=yuv420p[b];[a][b]psnr",
            "-f", "null", "-"), "match", keepLines = 20)
        val line = r.tail.lines().lastOrNull { it.contains("PSNR y:") } ?: return null
        fun part(k: String) = Regex("$k:(inf|[0-9.]+)").find(line)?.groupValues?.get(1)?.let { if (it == "inf") 99.0 else it.toDoubleOrNull() }
        val all = part("average") ?: return null; val y = part("y") ?: all
        if (testColour > 0) { testColour--; return doubleArrayOf(all, y, 12.0, 12.0) }
        return doubleArrayOf(all, y, part("u") ?: 99.0, part("v") ?: 99.0)
    }
    /** Emulator test only: the phone's heat level as if Android said so (2 hot, 3 very hot). */
    @Volatile var testHeat: Int? = null
    /** Emulator test only: copying into the chosen folder stops after it began, once. */
    @Volatile var testSaveFail = false
    /** Android's heat level (0 normal, 1 warm, 2 hot, 3 very hot …), for the converter, the queue and the screens. */
    // 3.33: the battery's own warmth counts too (Android's level goes by the chip; converting for hours on the charger warms
    // the battery most): from 43 °C one piece at a time, from 46 °C a rest until it is under 44 °C
    fun heatNow(): Int { testHeat?.let { return it }
        val s = try { (appCtx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).currentThermalStatus } catch (_: Throwable) { 0 }
        val b = testBattery ?: batteryTenths(); if (b >= 460) { if (!battRest) Diag.count("battery.too_warm"); battRest = true } else if (b < 440) battRest = false
        return maxOf(s, if (battRest) 3 else if (b >= 430) 2 else 0) }
    @Volatile private var battRest = false; @Volatile private var battAt = 0L; @Volatile private var batt = 0
    /** Emulator test only: the battery's temperature (tenths of a degree). */
    @Volatile var testBattery: Int? = null
    /** The battery's temperature in tenths of a degree (read every 5 seconds at most). */
    fun batteryTenths(): Int { val now = System.currentTimeMillis(); if (now - battAt < 5_000) return batt; battAt = now
        batt = try { appCtx.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0 } catch (_: Throwable) { 0 }
        return batt }
    private fun hot() = heatNow() >= android.os.PowerManager.THERMAL_STATUS_MODERATE
    /** Very hot: the queue rests; so does everything done beside the chip (3.32). */
    fun resting() = heatNow() >= android.os.PowerManager.THERMAL_STATUS_SEVERE
    /** 3.32: waits while the phone is very hot (at most 10 minutes, then goes on). */
    internal suspend fun restWhileVeryHot(what: String) { var w = 0; while (resting() && w < 200) { if (w == 0) Diag.count("$what.rested"); delay(3000); w++ } }

    /**
     * 3.32: which way of reading the original gives its right picture at a moment: from that moment, or from a second
     * before (an original that holds its pictures back after a jump, like the OnePlus 10T's second film, needs that:
     * 3.31 read 117 times for 61 looks). Learned on the file's first looks and used first from then on; the other way is
     * still tried when the first gives nothing alike.
     */
    class ReadMemo(hint: Boolean) {
        private val runUp = java.util.concurrent.atomic.AtomicInteger(if (hint) 1 else 0); private val plain = java.util.concurrent.atomic.AtomicInteger(0)
        fun first(): Boolean = runUp.get() > plain.get()
        fun worked(withRunUp: Boolean) { (if (withRunUp) runUp else plain).incrementAndGet() }
    }

    /** The original's bytes in each piece (from the same pass): how busy each part is, when the analysis had no samples. */
    @Volatile private var lastBytes: List<Long> = emptyList()
    /** Size of the keyframe each piece starts on, as Android reads the original (same pass). */
    @Volatile private var lastKeySize: List<Int> = emptyList()
    /** When each of its frames is shown (µs, file order, same pass): the pieces are checked against them (3.26). */
    @Volatile private var lastTimes = LongArray(0)
    /** Where the original's keyframes are (µs, same pass): pieces are looked at there (3.31). */
    @Volatile private var lastKeys = LongArray(0)

    /**
     * 3.16: does FFmpeg's cut land on the same keyframe Android's reading put each piece on? A file trimmed by a gallery
     * or editor app without making it again keeps a hidden start (an edit list): Android and FFmpeg then count time
     * differently, every cut lands seconds away, and the picture no longer matches the sound (OnePlus 10T: a 2-hour file
     * read VMAF 0 in places). A one-frame cut at three places, its first frame's size compared (no decoding).
     */
    private suspend fun seekMatches(src: String, b: List<Long>, fps: Float, dir: File): Boolean {
        val keys = lastKeySize; nearCut = false; if (keys.size != b.size) return true
        for (k in listOf(1, b.size / 2, b.size - 1).distinct().filter { it in 1 until b.size }) {
            val seg = File(dir, "seek_%03d.mp4".format(Locale.US, k)); seg.delete()
            try {
                // 3.35: a cut that could not be written says nothing about the picture: tried again
                dir.mkdirs()
                val f = cut(src, b[k], 1, fps, seg) ?: run { Diag.count("pieces.seek_again"); delay(500); dir.mkdirs(); cut(src, b[k], 1, fps, seg) }
                    ?: run { Diag.note("pieces.seek", "piece ${k + 1}: could not be cut | ${Diag.noteOf("pieces.seek")}".take(500)); return false }
                val ex = MediaExtractor()
                val size = try { ex.setDataSource(f.path); ex.selectTrack(0); ex.sampleSize.toInt() } finally { ex.release() }
                if (size != keys[k] + testKeyOff) {
                    // 3.34: a size that differs says nothing yet: the two readers can count a byte of padding or the notes before a
                    // picture differently (OnePlus 10T: 26369 and 26368 bytes, and three films were made in one piece for that: slower,
                    // no rests, from the start again when stopped). The picture's own bytes decide
                    val off = size - keys[k] - testKeyOff; val how = Proof.sameKey(frameBytes(src, b[k])?.let { heart(it) }, frameBytes(f.path, -1L)?.let { heart(it) }, off); val same = how.isNotEmpty(); Diag.count(if (same) "pieces.seek_same" else "pieces.seek_other")
                    if (same && !how.startsWith("the same")) nearCut = true
                    Diag.note("pieces.seek", (listOf("${sizeSay(src)}piece ${k + 1} at ${b[k] / 1000} ms: FFmpeg's frame $size bytes, Android's ${keys[k]} bytes: ${how.ifEmpty { "another picture" }}") + Diag.noteOf("pieces.seek").split(" | ").filter { it.isNotBlank() }).take(5).joinToString(" | "))
                    if (!same) return false }
            } finally { seg.delete() }
        }
        return true
    }
    private fun sizeSay(src: String) = try { "${File(src).length() / 1_000_000} MB, " } catch (_: Throwable) { "" }
    /** Emulator test only: Android's sizes are said to be this much bigger. */
    @Volatile var testKeyOff = 0
    /** The film being made is cut where the two readers did not agree to the byte: should its looks say faulty, it is made in one piece next time. */
    @Volatile private var nearCut = false
    /** The original's frame at [us] (Android's reading), or a file's first one (-1). */
    private fun frameBytes(f: String, us: Long): ByteArray? { val ex = MediaExtractor()
        return try { ex.setDataSource(f); ex.selectTrack((0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true })
            if (us >= 0) { ex.seekTo(us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); var g = 0; while (ex.sampleTime in 0 until us && g++ < 3000) if (!ex.advance()) break; if (ex.sampleTime != us) return null }
            val n = ex.sampleSize.toInt(); if (n <= 0) return null; val bb = java.nio.ByteBuffer.allocate(n + 64); val got = ex.readSampleData(bb, 0); if (got <= 0) null else bb.array().copyOf(got)
        } catch (_: Throwable) { null } finally { ex.release() } }
    /** The biggest part of a frame between its start codes, without padding at its end: the picture itself. */
    internal fun heart(d: ByteArray): ByteArray { var best = 0 to d.size; var from = -1; var most = -1; var i = 0
        fun part(a: Int, z: Int) { var e = z; while (e > a && d[e - 1].toInt() == 0) e--; if (e - a > most) { most = e - a; best = a to e } }
        while (i + 2 < d.size) { if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) { if (from >= 0) part(from, i); from = i + 3; i += 3 } else i++ }
        if (from >= 0) part(from, d.size) else part(0, d.size)
        return d.copyOfRange(best.first, best.second) }

    /** The original had frames past its end (trimmed by an app): the whole new file is measured, never skipped (3.18). */
    @Volatile private var lastOdd = false
    internal fun pieces(ctx: Context, info: Info, alive: () -> Unit = {}): Pair<List<Long>, List<Int>> {
        lastBytes = emptyList(); lastOdd = false; lastTimes = LongArray(0); lastKeys = LongArray(0)
        if (info.durMs <= pieceMaxMs) return listOf(0L) to emptyList()
        // videos of 12 minutes and more: pieces of 2 minutes (each piece costs about half a second to start the chip;
        // shorter videos keep 1-minute pieces so they still have enough pieces for 2 or 3 at once)
        // 40–90 s: two halves, so even these are made two pieces at once (3.5)
        val plen = if (pieceLenMs != 60_000L) pieceLenMs else if (info.durMs >= 720_000L) 120_000L else if (info.durMs <= 90_000L) info.durMs / 2 + 1_000 else pieceLenMs
        val n = kotlin.math.ceil(info.durMs.toDouble() / plen).toInt(); val d = info.durMs * 1000
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, info.uri, null)
            val vt = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ex.selectTrack(vt)
            // one pass from the start, no jumping: a file in fragments (downloaded .mp4) cannot be jumped into quickly
            // (3.2 on the OnePlus 10T: a 2-hour download took minutes). Each piece starts at the first keyframe at or after
            // its share of the length; frames per piece are counted on the way, in file order.
            // Only frames inside the length the original plays are counted: a file cut short by a gallery or editor app
            // (without making it again) can keep the cut-off frames (OnePlus 10T, 2.5/2.6: 108 s extra at the end).
            val b = arrayListOf(0L); val counts = arrayListOf(0); var syncN = 0; var beyond = 0; var maxT = 0L
            val bytes = arrayListOf(0L); val keySize = arrayListOf(-1); var tm = LongArray(((info.durMs / 1000.0 * info.fps).toInt() + 1000).coerceIn(1000, 4_000_000)); var tn = 0
            var ks = LongArray(256); var kn = 0
            var seenN = 0
            while (ex.sampleTime >= 0) {
                if (++seenN % 2000 == 0) alive()   // (3.35: cancelled while a long film is read through: at once, not at its end)
                val st = ex.sampleTime
                val sync = ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                if (st >= d) { beyond++; maxT = maxOf(maxT, st) }
                else {
                    if (sync) { syncN++; if (kn == ks.size) ks = ks.copyOf(kn * 2); ks[kn++] = st
                        if (b.size < n && st >= d * b.size / n - 1000 && st > b.last() + 2_000_000 && st < d - 2_000_000) { b.add(st); counts.add(0); bytes.add(0L); keySize.add(ex.sampleSize.toInt()) } }
                    if (tn == tm.size) tm = tm.copyOf(tn * 2); tm[tn++] = st
                    counts[counts.size - 1]++; bytes[bytes.size - 1] += ex.sampleSize.coerceAtLeast(0)
                }
                if (!ex.advance()) break
            }
            if (b.size == 1) return listOf(0L) to emptyList()
            lastOdd = beyond > 0
            if (beyond > 0) { Diag.count("source.beyond_end"); Diag.note("source.beyond_end", "$beyond frames up to ${maxT / 1000} ms past the end (${d / 1000} ms) left out") }
            Diag.note("source.keyframes", "$syncN keyframes in ${d / 1_000_000} s (every ~${String.format(Locale.US, "%.1f", d / 1e6 / syncN.coerceAtLeast(1))} s)")
            lastBytes = bytes.toList(); lastKeySize = keySize.toList(); lastTimes = tm.copyOf(tn); lastKeys = ks.copyOf(kn)
            return b.toList() to counts.toList()
        } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "pieces"); return listOf(0L) to emptyList() } finally { ex.release() }
    }

    private fun sec(us: Long) = String.format(Locale.US, "%.6f", us / 1e6)

    /** What this phone tells about a slow stretch. */
    private fun slowWhy(ctx: Context): String = when {
        hot() -> t("เครื่องร้อน", "phone hot")
        try { (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isPowerSaveMode } catch (_: Throwable) { false } -> t("โหมดประหยัดแบต", "battery saver on")
        freeBytes(Work.base(ctx)) < 3_000_000_000L -> t("พื้นที่ใกล้เต็ม", "storage almost full")
        !Jobs.visible -> t("แอปอยู่เบื้องหลัง", "app in the background")
        else -> t("ไม่ทราบสาเหตุ อาจใช้เครื่องทำอย่างอื่นอยู่", "cause unknown, the phone may have been busy") }

    /** Emulator test only: what goes wrong with a piece, once: "stuck" (the chip gives nothing), "bad" (looks wrong when looked at). */
    val testFault = ConcurrentHashMap<Int, String>()
    /** Emulator test only: these pieces are always out of time, however often they are made. */
    @Volatile var testLate: Set<Int>? = null
    /** Emulator test only: the speed a piece is said to have had (how many before it, made alone). */
    @Volatile var testRate: ((Int, Boolean) -> Double)? = null
    /** Emulator test only: the finished file gets its pieces after the first this much late (µs), its sound this much late (ms); its colours, length or shape read wrong once. */
    @Volatile var testShiftUs = 0L
    @Volatile var testSoundMs = 0
    @Volatile var testColour = 0
    @Volatile var testVerify = ""
    /** Emulator test only: every look says faulty. */
    @Volatile var testLookWrong = false
    /** … joined by the raw times alone, as 3.25 did. */
    @Volatile var testNoProve = false
    /** Emulator test only: an unknown error once; the new file is said to be no smaller; free space as told. */
    @Volatile var testCrash = false
    @Volatile var testNoGain = false
    @Volatile var testFree: Long? = null
    /** How long a hot phone (not very hot) makes one piece at a time (shorter in the emulator test). */
    @Volatile var testHotMs = 300_000L
    /** Emulator test only: this piece is taken for faulty once when it is looked at before joining. */
    @Volatile var testOddPiece: Int? = null
    /** Emulator test only: the encoded piece looks wrong once (the encoder is blamed). */
    @Volatile var testBadPiece: Int? = null
    /** Emulator test only: a fault is said to be found after joining, once (one-piece files: made again with standard settings). */
    @Volatile var testBadJoin = false
    /** Emulator test only: a short clip is said to have come out this far below its target, once. */
    @Volatile var testShortLow = 0.0
    /** Emulator test only: the measuring before an original goes for good: "none" = it cannot be made, "low" = it reads low. */
    var testProof: String get() = Proof.test; set(v) { Proof.test = v }
    /** Emulator test only: another limit for the looks and measurings beside converting (the emulator is many times slower). */
    @Volatile var testExtraMs: Long? = null
    /** Emulator test only: the piece and its part of the original look too long once (the original is blamed). */
    @Volatile var testLongSource: Int? = null

    /** Length of a file's picture track (µs), 0 if unknown. */
    internal fun videoUs(f: File): Long = try { val ex = MediaExtractor(); try { ex.setDataSource(f.path)
        (0 until ex.trackCount).map { ex.getTrackFormat(it) }.firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ?.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }?.getLong(MediaFormat.KEY_DURATION) ?: 0L } finally { ex.release() } } catch (_: Throwable) { 0L }

    /** A piece as long as its part of the original (the last may end a little early: the original's length counts its sound too). */
    internal fun lengthOk(got: Long, wantUs: Long, fps: Float, last: Boolean): Boolean {
        val tol = maxOf((3_000_000 / fps.coerceAtLeast(1f)).toLong(), 250_000L) + wantUs / 200
        return got > 0 && got - wantUs <= tol && wantUs - got <= tol + (if (last) 1_500_000 else 0)
    }

    /**
     * Frames of the original shown between two times, in file order (for a part cut again by time). A time limit on the
     * copy took 2 frames too many in the emulator test (frames are stored out of order), so the frames are counted.
     */
    private fun framesIn(src: String, fromUs: Long, toUs: Long): Int {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(src)
            val vt = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ex.selectTrack(vt); ex.seekTo(fromUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            var c = 0
            while (ex.sampleTime >= 0) { val st = ex.sampleTime
                if (st >= fromUs - 1000 && st < toUs - 1000) c++ else if (st > toUs + 2_000_000) break
                if (!ex.advance()) break }
            c.coerceAtLeast(1)
        } catch (_: Throwable) { 1 } finally { ex.release() }
    }

    /** Cuts piece i out of the original without decoding (it starts on a keyframe): exactly its own frames. */
    internal suspend fun cut(src: String, startUs: Long, frames: Int, fps: Float, seg: File): File? {
        if (seg.exists()) return seg
        val part = File(seg.parentFile, seg.name + ".${System.nanoTime()}.part")
        // a quarter frame past the keyframe: the seek lands on it even if time stamps round a little differently
        val at = startUs + (250_000 / fps.coerceAtLeast(1f)).toLong()
        val r = Ff.run(listOf("-hide_banner", "-nostdin", "-y", "-ss", sec(at), "-i", src, "-map", "0:v:0", "-c", "copy", "-an", "-sn", "-dn",
            "-frames:v", "$frames",
            "-avoid_negative_ts", "make_zero", "-f", "mp4", part.path), "cut")
        if (!r.ok || part.length() < 100 || !part.renameTo(seg)) { part.delete(); Diag.count("cut.fail"); return null }
        return seg
    }

    /**
     * Screen recordings: pieces where the screen stands still get fewer frames (10 or 5 a second). Read from the sizes of
     * the stored frames alone (no decoding): a frame that repeats the one before is stored in a few hundred bytes.
     * null = the piece keeps the plan's frame rate.
     */
    /** Emulator test only: a pause after each finished piece, so a kill lands in the middle of the file. */
    @Volatile var testPieceDelayMs = 0L
    /** Emulator test only: these pieces are treated as a still screen (10 fps). */
    @Volatile var testStaticPieces: Set<Int>? = null
    internal fun staticFps(src: String, b: List<Long>, durUs: Long, baseFps: Float): List<Float?> {
        val none = List<Float?>(b.size) { null }
        if (src.isEmpty() || baseFps < 20f) return none
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(src)
            val vt = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ex.selectTrack(vt)
            val keySizes = ArrayList<Long>(); val tiny = IntArray(b.size); val all = IntArray(b.size)
            val rows = ArrayList<Triple<Int, Long, Boolean>>()
            while (ex.sampleTime >= 0) {
                val st = ex.sampleTime; if (st >= durUs) { if (!ex.advance()) break; continue }
                val k = b.indexOfLast { it <= st + 1000 }.coerceAtLeast(0)
                val sync = ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                val sz = ex.sampleSize
                if (sync) keySizes.add(sz) else rows.add(Triple(k, sz, sync))
                if (!ex.advance()) break
            }
            val keyMed = keySizes.sorted().getOrNull(keySizes.size / 2) ?: return none
            val small = maxOf(800L, keyMed / 100)
            rows.forEach { (k, sz, _) -> all[k]++; if (sz < small) tiny[k]++ }
            val out = (b.indices).map { k -> val share = if (all[k] > 0) tiny[k].toDouble() / all[k] else 0.0
                // (3.33: only when it stands still all along; a tenth of its frames moving at 5 a second stuttered)
                when { all[k] < 20 -> null; share >= 0.985 -> 10f; else -> null } }
            Diag.note("static.pieces", out.joinToString(",") { it?.toInt()?.toString() ?: "-" })
            out
        } catch (_: Throwable) { none } finally { ex.release() }
    }

    /** Bits for each piece (kbps): calm parts get less, busy parts more, the same total as one bitrate for the whole video. */
    private fun pieceKbps(p: Plan, feat: Feat?, b: List<Long>, durMs: Long): Pair<List<Int>, Pair<String, List<Double>>?> {
        val n = b.size
        val lens = (0 until n).map { ((b.getOrNull(it + 1) ?: (durMs * 1000)) - b[it]).toDouble().coerceAtLeast(1.0) }
        val sig: String; val x: List<Double>
        if (n > 1 && lastBytes.size == n && (feat == null || feat.samples.size < n / 2)) {
            // the original's own bytes in each piece (3.13: the analysis timed out on a 2-hour file; 3.23: also when it
            // looked at fewer places than half the pieces, the bytes say more)
            val rate = (0 until n).map { lastBytes[it] / lens[it] }; val avg = rate.average().coerceAtLeast(1e-9)
            sig = "src"; x = rate.map { kotlin.math.ln((it / avg).coerceIn(0.1, 10.0)) }
            Diag.count("kbps.by_source_bytes")
        } else if (n > 1 && feat != null && feat.samples.size >= 2) {
            val avg = feat.samples.map { it.second }.average()
            sig = "mot"; x = (0 until n).map { i ->
                val a = b[i] / 1000; val e = (b.getOrNull(i + 1) ?: (durMs * 1000)) / 1000
                val inside = feat.samples.filter { it.first in a until e }.map { it.second }
                val m = if (inside.isNotEmpty()) inside.average() else feat.samples.minByOrNull { kotlin.math.abs(it.first - (a + e) / 2) }!!.second
                kotlin.math.ln((m + 1) / (avg + 1)) }
        } else return List(n) { (p.vBps / 1000).toInt() } to null
        return Scene.share(x, lens, sig).map { (p.vBps * it / 1000).toInt() } to (sig to x)
    }

    private suspend fun body(ctx: Context, item: Item, tmp: File, onStage: (Stage, Float, String) -> Unit, safe: Boolean = false): Outcome {
        if (testCrash && !safe) { testCrash = false; throw IllegalStateException("unknown trouble (test)") }
        val uri = Uri.parse(item.uri)
        onStage(Stage.ANALYZE, 0f, "")
        val info0 = try { Probe.read(ctx, uri) } catch (e: Throwable) { return Outcome("failed", t("เปิดไฟล์นี้ไม่ได้", "Can't open this file")) }
        // a .mp4 in fragments can lack the length where Android looks for it (it reads 0 or the first part only);
        // FFmpeg reads it from the file's index of parts
        val info = if (Probe.fragmented(info0.path) && info0.durMs < 3_000) Probe.ffDurMs(info0.path).takeIf { it > info0.durMs }
            ?.let { Diag.count("probe.fragment_length"); info0.copy(durMs = it) } ?: info0 else info0
        if (Db.isOutput(item.fp)) return Outcome("skipped", t("เป็นไฟล์ที่แอปบีบแล้ว", "Already made by this app"))
        Db.doneFor(item.fp)?.let { d -> if (d.id != item.id && d.status == "done") return Outcome("skipped", t("เคยบีบแล้ว", "Converted before")) }
        gate(0)
        val over = Over.dec(item.over); val over0 = over
        val target = if (over.target > 0) over.target else if (over.share) Prefs.shareMax else 0L
        var job = Db.job(item.id)?.takeIf { j -> j.mode == "v2" && j.fp == item.fp && File(j.dir).isDirectory && Planner.dec(j.plan.substringBefore('|')) != null }
        if (job == null) Work.drop(ctx, item.id)
        if (safe) Diag.count("convert.safe_mode")
        if (job == null) Checks.fileStarts()
        var feat: Feat? = null; var waitAnalyze = 0L; var waitAudio = 0L; var encMs = 0L
        val oneOnly = java.util.concurrent.atomic.AtomicBoolean(false)
        val rates = java.util.concurrent.ConcurrentLinkedQueue<Double>(); var lanesUsed = false; var lanesK = 1
        // phone warmth at the start and end (Android's levels: 0 none, 1 light, 2 moderate, 3 severe…)
        val heat0 = heatNow(); val hot00 = hotMs; val held00 = heldMs(); val paused00 = pausedMs
        // per piece: kbps asked, kbps made, ceiling steps added
        val pstat = java.util.concurrent.ConcurrentHashMap<Int, Triple<Int, Int, Int>>()
        // bits actually used / bits planned (the first piece's quality can change the rest of a long video)
        var kRatio = 1.0; var shortScore: Quality.Score? = null; var proof: Quality.Score? = null
        // 3.36: pieces measured for the original's sake: ran, the lowest value of each, and those whose measuring says nothing
        var pvRan = false; val pvLow = HashMap<Int, Double>(); val pvUnsure = HashSet<Int>()
        // 3.19: what the app decided by itself for this file, in plain words (shown in History)
        val ai: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
        if (safe) ai.add(t("มีปัญหาที่ไม่รู้จัก · บีบแบบปลอดภัยให้ใหม่", "Unknown trouble · made again in safe mode"))
        // 3.20: what each optional check cost on this file and what it found (Checks decides whether it stays on)
        var joinMs = -1L; var joinFound = 0
        val structMs = java.util.concurrent.atomic.AtomicLong(0); val structRuns = java.util.concurrent.atomic.AtomicInteger(0); var structFound = 0
        // every piece read clean and joined as it is: the joined file need not be read again (29 s for 2 h in 3.14)
        var allSeen = false; var whyKept = "pics"; var colourOff = false; var soundOff = false; var extraSay = ""; var measuredEnd: Map<Int, Pair<Double, Double>> = emptyMap(); var piecesClean = false; var late = 0L; var lead2 = 0L
        // how busy each piece is ("src"/"mot" to its values; Scene), and the pieces already compared with the original in full
        var busy: Pair<String, List<Double>>? = null
        val seenOk: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        // 3.24: pieces measured in full (average, lowest); when each piece was made; slow pieces and why; a video made before
        val measured = ConcurrentHashMap<Int, Pair<Double, Double>>(); val spans = ConcurrentHashMap<Int, LongRange>()
        val slow = ConcurrentHashMap<Int, String>(); val slowNow = java.util.concurrent.atomic.AtomicBoolean(false); var repeatRun = false
        var plan: Plan; var way: Fast.Way
        if (job != null) {
            plan = Planner.dec(job.plan.substringBefore('|'))!!; way = Fast.Way.dec(job.plan.substringAfter('|')); Diag.count("resume.job")
            onStage(Stage.ENCODE, job.pct, t("ทำต่อจาก ${(job.pct * 100).toInt()}%", "Resuming from ${(job.pct * 100).toInt()}%"))
        } else {
            Learn.doubtOdd()
            // the file's own numbers first: clearly not worth it = skipped without opening a single frame
            val early = Planner.make(info, null, over.o, target, early = true, q = over.q(), maxShort = over.r())
            if (early.skip != null) { Diag.count("skip.early"); return Outcome("skipped", early.skip) }
            val ta = System.currentTimeMillis()
            feat = (ahead.remove(item.id) ?: aheadByMedia.remove(item.mediaId)?.takeIf { it.first == info.size }?.second)?.let { d -> try { d.await().also { if (it != null) Diag.count("analyze.ahead_used") } } catch (e: CancellationException) { throw e } catch (_: Throwable) { null } }
                ?: try { Analyze.quick(ctx, info) { p -> onStage(Stage.ANALYZE, p, "") } } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "analyze"); null }
            waitAnalyze = System.currentTimeMillis() - ta
            plan = Planner.make(info, feat, over.o, target, q = over.q(), maxShort = over.r())
            if (plan.skip != null) return Outcome("skipped", plan.skip)
            // 3.33: black bars are cut only after every keyframe was looked at (subtitles in them, scenes that fill the picture)
            plan.crop?.let { c -> onStage(Stage.ANALYZE, 0.95f, t("ตรวจขอบดำทั้งเรื่อง", "Checking the black bars")); val sure = Analyze.sureCrop(info, c)
                if (sure != c) { feat = feat?.copy(crop = sure); plan = Planner.make(info, feat, over.o, target, q = over.q(), maxShort = over.r()); if (plan.skip != null) return Outcome("skipped", plan.skip) } }
            // 3.24: made before at this size: starts from what its own earlier runs showed
            if (target == 0L) Runs.advice(Runs.of(item.fp), minOf(plan.w, plan.h), over.q())?.let { ad ->
                val v = (ad.kbps * 1000L).coerceAtLeast(120_000); val f = v.toDouble() / plan.vBps.coerceAtLeast(1)
                plan = plan.copy(vBps = v, k = plan.k * f, estBytes = (plan.estBytes + (v - plan.vBps) * info.durMs / 8000).coerceAtLeast(1)); repeatRun = true
                ai.add(ad.why); Diag.count(if (ad.noGain) "runs.no_gain" else "runs.advice"); Diag.note("runs.advice", "${ad.kbps} kbps (x%.2f of the plan)".format(Locale.US, f)) }
            way = Fast.ways(plan.codec).let { l -> if (safe) l.firstOrNull { !it.tuned } ?: l.firstOrNull() else l.firstOrNull() } ?: return Outcome("failed", t("เครื่องนี้ไม่มีชิปบีบวิดีโอ", "No video encoder on this phone"))
        }
        // room for the pieces and the new file; the service waits here for space, then the check is repeated
        // (3.32: an original the app cannot read where it lies is copied first: its size counts too)
        val need = plan.estBytes * 3 + 200_000_000L + (if (info.path.isEmpty() || !File(info.path).canRead()) info.size else 0L)
        if (job == null) { val free = freeBytes(Work.base(ctx)); if (free < need && otherFits(item, free)) { Diag.count("space.smaller_first"); return Outcome("defer") } }
        gate(need)
        if (freeBytes(Work.base(ctx)) < need) return Outcome("failed", t("ที่ว่างในเครื่องไม่พอ", "Not enough free space"))
        val dir = job?.let { File(it.dir) } ?: Work.dirFor(ctx, item)
        var src = info.path.takeIf { it.isNotEmpty() && File(it).canRead() } ?: ""
        val srcReadable = src.isNotEmpty()
        val cc = currentCoroutineContext(); val alive = { cc.ensureActive() }
        val (b0, c0) = job?.let { jb -> jb.bounds to jb.vmafs.map { it.toInt() } } ?: pieces(ctx, info, alive)
        // 3.32: resumed after the app was closed: the original's keyframes and frame times are read again (one pass over its
        // index), so the pieces still to make get the frame-time check and the light looks too (they had neither)
        val reread = job != null && b0.size > 1 && (try { pieces(ctx, info, alive).first.size > 1 } catch (e: CancellationException) { throw e } catch (_: Throwable) { false }).also { if (it) Diag.count("resume.keys_read") }
        if (src.isEmpty() && (plan.audio != "none" || b0.size > 1)) {
            // a file the app cannot read by path (shared from another app): copied once for the sound and the pieces
            val f = File(dir, "src.bin")
            if (!f.exists()) { val p = File(dir, "src.part"); ctx.contentResolver.openInputStream(uri)?.use { i -> p.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }; p.renameTo(f) }
            src = f.path
        }
        // 3.16: cuts that would not land where Android's reading says (a trimmed original), or a file whose last result
        // did not match its original: made in one pass, no pieces
        val asked1 = job == null && b0.size > 1 && (Prefs.bool("onePass_" + item.uri.hashCode(), false).also { if (it) Diag.count("pieces.one_pass_asked") } ||
            (src.isNotEmpty() && !seekMatches(src, b0, info.fps, dir).also { if (!it) Diag.count("pieces.seek_mismatch") }))
        // 3.27: is this an original whose times Android and FFmpeg read differently? Only a hint: 3.26 moved the pieces by that
        // number alone, on a film whose readers hold back 5 frames after every jump, and took its own good pieces for faulty.
        // The pieces are cut by Android's times as ever; where they belong is proven by their pictures before joining (prove)
        val own = if (job == null && src.isNotEmpty()) try { Clock.line(src, if (asked1) listOf(0L) else b0, info.fps) } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "clock"); null } else null
        val onePass = asked1 || own?.whole == true
        val srcBytes = if ((job == null || reread) && !onePass) lastBytes else emptyList()
        val uneven = if (job == null) (own != null).also { Prefs.putBool("uneven_${item.id}", it) } else Prefs.bool("uneven_${item.id}", false)
        val b = if (onePass) listOf(0L) else b0; val counts = if (onePass) emptyList() else c0
        val cutOut = if (src.isEmpty()) 0L else Clock.shown(src).let { (k, us) -> if (k > 1 && us < info.durMs * 1000 - 200_000) us else 0L }
        val frameTimes = if (job == null || reread) lastTimes else LongArray(0)
        // 3.31: a look reads the original from its keyframe before that moment, so it is made right after one (OnePlus 10T,
        // 3.30: 1.76 s a look, the original's keyframe lay just after the moment, so 5 s of it were decoded each time)
        val keyTimes = if (job == null || reread) lastKeys else LongArray(0); val readMemo = ReadMemo(uneven); val gopMs = (Fast.gopS() * 1000).toLong()
        if (Clock.testHoldMs > 0) Clock.testKeys = keyTimes
        val firstOf = IntArray(counts.size + 1).also { a -> counts.forEachIndexed { i, c -> a[i + 1] = a[i] + c } }
        if (job == null && lastOdd) { Diag.count("vmaf.forced_odd_source") }
        if (onePass) ai.add(if (Prefs.bool("onePass_" + item.uri.hashCode(), false)) t("บีบใหม่แบบรอบเดียวให้ภาพตรงต้นฉบับ", "Made again in one pass to match the original")
            else t("ต้นฉบับเคยถูกตัดต่อ · บีบรอบเดียวให้ภาพตรง", "Original was trimmed by an app · made in one pass to keep it in step"))
        val baseFps = plan.fps ?: info.fps
        val pf: List<Float?> = testStaticPieces?.let { t -> b.indices.map { if (it in t) 10f else null } } ?: if (Planner.calmFps && plan.kind == "screen" && over.o.fps && plan.hdr == "") staticFps(src, b, info.durMs * 1000, baseFps).map { f -> f?.takeIf { it < baseFps } } else List(b.size) { null }
        if (pf.any { it != null }) Diag.count("static.pieces")
        if (job == null) {
            // fewer frames, fewer bits (the same bits per frame)
            val (kbs, bz) = pieceKbps(plan, feat, b, info.durMs); busy = bz
            val kb = kbs.mapIndexed { i, k -> pf[i]?.let { (k * it / baseFps).toInt().coerceAtLeast(60) } ?: k }
            job = Job(item.id, dir.path, Planner.enc(plan) + "|" + way.enc(), (plan.vBps / 1000).toInt(), 0.0, b, kb, counts.map { it.toDouble() }, emptySet(), 0f,
                System.currentTimeMillis(), "v2", 0, item.fp)
            Db.saveJob(job)
        }
        val t0 = System.currentTimeMillis()
        val n = b.size; val durUs = info.durMs * 1000
        fun len(i: Int) = (b.getOrNull(i + 1) ?: durUs) - b[i]
        fun lookRel(i: Int): Long? = Look.pickRel(len(i) / 1000, b[i], keyTimes, gopMs)?.also { Diag.count("look.at_key") }
        var out = File(tmp, "out.mp4")
        val r: Boolean = coroutineScope {
            // the sound is made by the CPU at the same time as the picture by the encoder chip
            val aud = async(Dispatchers.IO) { restWhileVeryHot("audio"); audio(src, plan, dir, info.aChannels, info.durMs) }
            var j = job!!
            // pieces finished in an earlier run (only these count as "resumed")
            val doneBefore = j.done
            fun pct(i: Int, frac: Float) = ((j.done.sumOf { len(it) } + len(i) * frac) / durUs.toDouble()).toFloat().coerceIn(0f, 1f)
            val list = Fast.ways(plan.codec).let { l -> if (way in l) l else listOf(way) + l }
            var wi = list.indexOf(way); var failedFrom: Fast.Way? = null
            // the next piece is cut (file copy, CPU) while the chip encodes the current one
            val cuts = ConcurrentHashMap<Int, Deferred<File?>>()
            val timeCut: MutableSet<Int> = ConcurrentHashMap.newKeySet()
            // 3.34: one piece is made again to see whether that helps; the same again = it is how this file is, and no other is made
            // again for it (two were, every time, for one frame); helped = the others that were off are made again too
            val lateOne = java.util.concurrent.atomic.AtomicInteger(-1); val lateGood = java.util.concurrent.atomic.AtomicBoolean(false); val lateStop = java.util.concurrent.atomic.AtomicBoolean(false); val lateWait: MutableSet<Int> = ConcurrentHashMap.newKeySet()
            val lateTried: MutableSet<Int> = ConcurrentHashMap.newKeySet(); val timed = java.util.concurrent.atomic.AtomicInteger(0)   // (0.4 s a piece on the phone: the first two speak for the file)
            /** The plan for piece i (its own frame rate when the screen stands still in it). */
            fun pp(i: Int): Plan = pf.getOrNull(i)?.let { plan.copy(fps = it) } ?: plan
            // ---- quality kept near the target all through a long video: every third piece is measured (CPU) while the chip
            // makes the next ones, and the pieces not started yet get the bits for the target. Never waited for.
            val kb0 = j.crfs.toList()
            val started: MutableSet<Int> = ConcurrentHashMap.newKeySet()
            val usedKb = ConcurrentHashMap<Int, Int>()
            val inMult = java.util.concurrent.atomic.AtomicReference<Double?>(null)
            // 3.23: what each measured piece asked for; the rest changes only from three of them on (Scene.rest)
            val asks: MutableList<Double> = java.util.Collections.synchronizedList(ArrayList())
            val needs = ConcurrentHashMap<Int, Double>()
            // the chip stopping above the bits asked while quality is far above the target (3.4 on the OnePlus 10T: asked
            // 388 kbps, made 503, VMAF 97–99): its coarseness ceiling goes up 2 steps for the pieces still to come, and back
            // down as soon as a measured piece comes close to the target. Long videos only (they are measured as they go).
            val qpBoost = java.util.concurrent.atomic.AtomicInteger(0)
            var inFileJob: kotlinx.coroutines.Job? = null
            // ---- every piece checked as soon as it is made (CPU, while the chip makes the next): its first 1.5 s decoded
            // in full and its keyframes, for decoder faults and green frames. A piece measured at VMAF under 30 counts too.
            val pieceChecks = ConcurrentHashMap<Int, Deferred<Int>>()
            val suspect: MutableSet<Int> = ConcurrentHashMap.newKeySet()
            val checkSlots = kotlinx.coroutines.sync.Semaphore(2)
            // 3.14: the piece's structure is read instead of decoding every frame (28.6 s a piece and a hot phone in 3.13):
            // parameter sets between slices are what FFmpeg-based players show as green; they are taken out after the join
            val pieceNal = ConcurrentHashMap<Int, Nal.Rep>()
            fun checkPiece(i: Int, fin: File) { pieceChecks[i] = async(Dispatchers.IO) { checkSlots.withPermit {
                try { if (!Checks.on(Checks.STRUCT)) return@withPermit 0
                    val t0 = System.currentTimeMillis(); Nal.scan(fin)?.let { pieceNal[i] = it }
                    val ms = System.currentTimeMillis() - t0; Diag.time("nal.piece", ms); structMs.addAndGet(ms); structRuns.incrementAndGet(); 0 }
                catch (e: CancellationException) { throw e } catch (_: Throwable) { 0 } } } }
            var systematic = false
            var remade = 0; val remadeAt: java.util.SortedSet<Int> = java.util.Collections.synchronizedSortedSet(java.util.TreeSet()); var hotNoted = false
            // ---- 3.25, the playbook (Care) at work. Pieces made under suspicion are looked at as soon as they are done (one
            // frame, one core, beside the chip); a faulty one is made again at once, one piece at a time until two in a row
            // are right. No suspicion = nothing is looked at.
            val lock = kotlinx.coroutines.sync.Mutex()
            val live = ConcurrentHashMap<Int, Float>()
            val canLook = src.isNotEmpty() && plan.hdr == ""
            val careful = java.util.concurrent.atomic.AtomicBoolean(safe); val good = java.util.concurrent.atomic.AtomicInteger(0)
            val redo = java.util.concurrent.ConcurrentLinkedQueue<Int>(); val redone = ConcurrentHashMap<Int, Int>()
            val extraMs = java.util.concurrent.atomic.AtomicLong(0); val extraMost = testExtraMs ?: (15_000L + info.durMs / 60); val sizeMs = java.util.concurrent.atomic.AtomicLong(0); val lookMost = 60_000L + info.durMs / 40   // (3.30: about 4 minutes for a 2-hour film, at most; 1.7 s a look needs under 2)
            val looked: MutableSet<Int> = ConcurrentHashMap.newKeySet(); val lookJobs = java.util.concurrent.ConcurrentLinkedQueue<kotlinx.coroutines.Job>()
            val badSpans = ConcurrentHashMap<Int, LongRange>(); val state = ConcurrentHashMap<Int, String>(); val stateTwo = ConcurrentHashMap<Int, Boolean>()
            val badLog: MutableList<String> = java.util.Collections.synchronizedList(ArrayList()); val failed = ConcurrentHashMap<Int, Int>()
            lateinit var lookAt: (Int, String) -> Unit
            // 3.27: the check itself can be wrong (3.26 called 11 of 16 good pieces faulty and made them again: hot and slow).
            // The same piece made again and reading the same = it is the check: nothing more is made again or looked at for
            // this file, two at once again. Broken pieces read differently every time. The picture check after converting stays.
            val lookV = ConcurrentHashMap<Int, Double>(); val looksDone = java.util.concurrent.atomic.AtomicInteger(0); val looksBad = java.util.concurrent.atomic.AtomicInteger(0); val lookMs = java.util.concurrent.atomic.AtomicLong(0); val doubt = java.util.concurrent.atomic.AtomicBoolean(false)
            val lookFlagged: MutableSet<Int> = ConcurrentHashMap.newKeySet(); val lookCounted = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, Boolean>>(); val lookSlot = kotlinx.coroutines.sync.Semaphore(1)
            val toneN = java.util.concurrent.atomic.AtomicInteger(0); val toneBad = java.util.concurrent.atomic.AtomicInteger(0)
            fun distrust(why: String) { if (!doubt.compareAndSet(false, true)) return
                if (nearCut) Prefs.putBool("onePass_" + item.uri.hashCode(), true)
                Diag.count("look.distrusted"); Diag.note("look.distrusted", "$why · ${looksBad.get()} of ${looksDone.get()} looks said faulty"); Care.did("doubt")
                redo.clear(); suspect.removeAll(lookFlagged); badSpans.keys.removeAll(lookFlagged); if (!safe) careful.set(false)
                // what was counted against the phone is taken back
                // (3.31: exactly what was counted, as it was counted: worked out again it could differ, and a wrong check stayed
                // counted against the phone, which can make it work one piece at a time for nothing)
                while (true) { val (b1, one) = lookCounted.poll() ?: break; Care.count(b1, one, 0, -1) }
                badLog.clear(); ai.add(t("ผลตรวจระหว่างบีบไม่น่าเชื่อ จึงหยุดบีบซ้ำ และเก็บต้นฉบับไว้ให้", "The checks while converting could not be trusted, so nothing more was made again, and the original is kept")) }
            fun faulty(i: Int, how: String) {
                if (!suspect.add(i)) return
                spans[i]?.let { badSpans[i] = it }; careful.set(true); good.set(0)
                val b0 = state[i] ?: "front"; badLog.add("part ${i + 1} ($how): " + Care.where(b0, Care.heat(), stateTwo[i] == true))
                val byLook = i in lookFlagged
                if (stateTwo[i] == true) { Care.count(b0, false, 0, 1); if (byLook) lookCounted.add(b0 to false) } else if (Care.oneNow()) { Care.count(b0, true, 0, 1); if (byLook) lookCounted.add(b0 to true) }
                val c = (redone[i] ?: 0) + 1; redone[i] = c; if (c <= 2 && !doubt.get()) redo.add(i)
                // made at the same moment: the trouble may have hit those too
                Odd.together(setOf(i), spans + badSpans).filter { it in j.done }.forEach { lookAt(it, "together") }
            }
            /** One piece looked at: one picture; a long film in one piece: a picture every two minutes, to its end (3.34: everywhere, also after a remake). */
            suspend fun see(i: Int, each: (Look.Seen) -> Unit = {}): Look.Seen { val l = len(i) / 1000; val f = File(dir, pieceName(i))
                return if (n > 1 || l < Look.everyMs * 2) Look.at(src, f, pp(i), b[i] / 1000, l, lookRel(i), readMemo, uneven).also(each) else Look.through(src, f, pp(i), b[i] / 1000, l, readMemo, uneven, each) }
            // 3.28: every piece, one at a time, one picture. 3.29: all of them, always (on the OnePlus 10T a look took 1.7 s, not
            // 0.9, and 22 of 61 pieces were left out, so the original could not go); measuring for the size gets what is left
            // of two minutes for a film of two hours. Only looks many times slower than that are given up
            lookAt = { i, why -> if (canLook && !doubt.get() && i !in suspect && (why != "each" || lookMs.get() < lookMost) && looked.add(i)) { Diag.count("look.$why")
                lookJobs.add(launch(Dispatchers.IO) { lookSlot.withPermit {
                    restWhileVeryHot("look")
                    val t0 = System.currentTimeMillis()
                    var v = 99.0; var sure = true
                    val fine = if (testFault.remove(i, "bad")) { v = 5.0; false } else try { run {
                        val x = see(i) { y -> if (y.colour < 99) { toneN.incrementAndGet(); if (y.colour < 20) toneBad.incrementAndGet() } }; v = x.v; if (!x.sure) sure = false
                        if (!x.ok) Diag.note("look.why", "part ${i + 1}: ${"%.1f".format(Locale.US, x.v)} dB, ${x.why} | ${Diag.noteOf("look.why")}".take(400))
                        x.ok && !testLookWrong } } catch (e: CancellationException) { throw e } catch (_: Throwable) { sure = false; true }
                    (System.currentTimeMillis() - t0).let { Diag.time("look.piece", it); extraMs.addAndGet(it); lookMs.addAndGet(it) }
                    val seen = looksDone.incrementAndGet(); val before = lookV.put(i, v)
                    if (!fine) { Diag.count("look.faulty"); val bad = looksBad.incrementAndGet()
                        if (doubt.get()) return@withPermit
                        if (why == "again" && before != null && kotlin.math.abs(before - v) < 1.5) { distrust("part ${i + 1} made again reads the same (${String.format(Locale.US, "%.1f", v)} dB)"); return@withPermit }
                        if (seen >= 5 && bad * 2 > seen) { distrust("most looks say faulty"); return@withPermit }
                        lookFlagged.add(i); faulty(i, why) }
                    else { if (sure) seenOk.add(i) else Diag.count("look.unsure"); if ((why == "again" || why == "careful") && good.incrementAndGet() >= 2 && !safe) careful.set(false) } } }) } }
            /** A piece is done and counted: does anything speak for a look at it? Is it worth going on at all? */
            fun afterDone(i: Int) {
                val sp = spans[i] ?: return; state[i] = Care.bucket(sp); stateTwo[i] = live.keys.any { it != i } || spans.any { (k, o) -> k != i && o.first < sp.last && sp.first < o.last }
                if (stateTwo[i] == true) Care.count(state[i]!!, false, 1, 0) else if (Care.oneNow()) Care.count(state[i]!!, true, 1, 0)
                val why = when { (redone[i] ?: 0) > 0 -> "again"; careful.get() -> "careful"; Care.changedIn(sp) -> "moved"
                    i in Odd.sizes(pstat.mapValues { it.value.first to it.value.second }) -> "size"; i in Odd.together(badSpans.keys.toSet(), spans + badSpans) -> "together"; else -> "each" }.takeIf { !doubt.get() }
                if (canLook) { if (why != null) lookAt(i, why) } else if (careful.get() && !safe && good.incrementAndGet() >= 2) careful.set(false)
                // no smaller than the original's own pieces after eight of them: the rest will not be either
                if (target == 0L && (testNoGain || j.done.size >= maxOf(8, n / 10))) {
                    val made = j.done.sumOf { File(dir, pieceName(it)).length() }; val orig = if (srcBytes.size == n) j.done.sumOf { srcBytes[it] } else (info.size.toDouble() * j.done.sumOf { len(it) } / durUs).toLong()
                    if (testNoGain || made > orig * 0.97) { testNoGain = false; Diag.note("care.no_gain", "${made / 1000} KB made from ${orig / 1000} KB after ${j.done.size} parts"); throw NoGain() } }
            }
            /** A faulty piece is taken out, to be made again right away. */
            val housed = java.util.concurrent.atomic.AtomicInteger(0)
            suspend fun takeOut(i: Int) { lock.withLock { j = j.copy(done = j.done - i); Db.saveJob(j) }
                File(dir, pieceName(i)).delete(); suspect.remove(i); seenOk.remove(i); measured.remove(i); pieceChecks.remove(i); looked.remove(i); pstat.remove(i); spans.remove(i)
                remade++; remadeAt.add(i); Care.did("redo"); Diag.count("piece.redo_now"); if (doubt.get()) Diag.count("piece.redo_after_doubt") }
            /** 3.35: the work folder is gone (deleted from outside): made again, and what was in it counts as not made. It was taken for a
             *  fault of the chip: the whole film was made anew, slowly, one part at a time. */
            suspend fun house() { if (dir.isDirectory) return
                lock.withLock { if (dir.isDirectory) return@withLock; dir.mkdirs(); Diag.count("work.folder_again"); housed.incrementAndGet()
                    val lost = j.done; j = j.copy(done = emptySet()); Db.saveJob(j)
                    lost.forEach { k -> suspect.remove(k); seenOk.remove(k); measured.remove(k); pieceChecks.remove(k); looked.remove(k); pstat.remove(k); spans.remove(k) }
                    cuts.keys.toList().forEach { k -> cuts.remove(k)?.cancel() } } }
            /** The original where it was, or followed to where it was moved to. */
            fun sourceThere(): Boolean {
                if (src.isEmpty() || File(src).canRead()) return true
                if (!srcReadable) return false
                val p = try { Probe.read(ctx, uri) } catch (_: Throwable) { return false }
                if (p.path.isEmpty() || p.size != info.size || !File(p.path).canRead()) return false
                src = p.path; Care.did("moved"); return true
            }
            /** A piece failed: made again the same way (the chip can stand still for a moment) before anything bigger is done. */
            suspend fun again(i: Int, e: Throwable): Boolean {
                if (e is NoGain) throw e
                if (!sourceThere()) throw SourceGone()
                if (!dir.isDirectory && housed.get() < 5) { house(); delay(300); return true }
                val c = (failed[i] ?: 0) + 1; failed[i] = c
                if (c > (if (j.done.isEmpty()) 1 else 2)) return false
                CrashLog.record(e, "encode.again"); Care.did("stuck"); if (n > 1) { careful.set(true); good.set(0) }
                // (deleted before it is forgotten: the other lane could take the old one just before it went)
                val old = cuts[i]; old?.cancel(); listOf("seg_%03d.mp4", "seg_%03d_t.mp4").forEach { File(dir, it.format(Locale.US, i)).delete() }; if (old != null) cuts.remove(i, old)
                delay(1500L * c); return true
            }
            val inFileOn = n >= 4 && plan.target == 0L && plan.hdr == "" && srcReadable
            // ---- 3.36: what decides about the original is measured piece against piece (Proof): 2 = its beginning, middle and end
            // (the original is to go for good), 1 = only what read low anyway (it goes to the trash), 0 = the original stays
            val proofMode = if (item.mediaId <= 0 || !canLook || !srcReadable || n < 2) 0 else when (over.dest()) { Dest.REPLACE_DELETE -> 2; Dest.REPLACE_TRASH -> 1; else -> 0 }
            fun canRate(i: Int) = i in 0 until n && pf.getOrNull(i) == null && len(i) >= 1_500_000
            val proofSet = if (proofMode == 2) Proof.pick(n) { canRate(it) }.toSet() else emptySet()
            val scores = ConcurrentHashMap<Int, Pair<Long, Quality.Score>>(); val firsts = ConcurrentHashMap<Int, Quality.Score>()
            var cutAgain: suspend (Int) -> File? = { null }
            fun stamp(i: Int) = File(dir, pieceName(i)).let { it.length() * 31 + it.lastModified() }
            fun scoreNow(i: Int) = scores[i]?.takeIf { it.first == stamp(i) }?.second
            /** One piece measured against its own part of the original (cut again when it is not there any more). */
            suspend fun rate(i: Int, at: List<Pair<Long, Long>>): Quality.Score? { if (testProof == "none") return null
                val ref = File(dir, "ref_%03d.mp4".format(Locale.US, i)); val piece = File(dir, pieceName(i))
                if (!ref.exists()) { val c = try { cutAgain(i) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null } ?: return null; if (!c.renameTo(ref)) return null }
                val rep = Nal.scan(piece); val clean = if (rep != null && rep.strippable) File(dir, "m_" + piece.name).takeIf { Nal.strip(piece, it, "ps_strip_piece") } else null
                return try { Quality.score(ref.path, (clean ?: piece).path, pp(i), len(i) / 1000, emptyList(), at = at, q = over0.q(), quick = true) } finally { clean?.delete() } }
            // a first piece that read low: whether that is the film or only its beginning is worth knowing even while the phone is warm
            val firstLow = java.util.concurrent.atomic.AtomicBoolean(false)
            fun measure(i: Int, ref: File, piece: File) {
                inFileJob = launch(Dispatchers.Default) {
                    val tm = System.currentTimeMillis(); val at0 = stamp(i)
                    try {
                        val rep = Nal.scan(piece)
                        val clean = if (rep != null && rep.strippable) File(piece.parentFile, "m_" + piece.name).takeIf { Nal.strip(piece, it, "ps_strip_piece") } else null
                        val sc0 = try { Quality.score(ref.path, (clean ?: piece).path, pp(i), len(i) / 1000, emptyList()) } finally { clean?.delete() }
                        // nothing like its original: a broken piece (made again before the join), not a reason to change the bits
                        val sc = if (sc0 != null && sc0.low < 30) {
                            Quality.score(ref.path, piece.path, pp(i), len(i) / 1000, emptyList()).also { s2 -> Diag.count(if (s2 != null && s2.low >= 30) "infile.remeasured_ok" else "infile.remeasured_low") } ?: sc0
                        } else sc0
                        // 3.28: a low score alone is not a broken piece: only when its picture is not in the original there
                        val lowAt = if (sc != null && sc.low < 30) sc.places.minByOrNull { it.second }?.first else null
                        val gone = lowAt != null && Align.look(ref.path, piece.path, pp(i).crop, lowAt.coerceIn(0, (len(i) / 1000 - 1_400).coerceAtLeast(0))) === Align.Nowhere
                        if (lowAt != null && !gone) { Diag.count("infile.low_but_alike") }
                        else if (sc != null && sc.low < 30) { faulty(i, "measured"); Diag.count("infile.broken")
                            Diag.note("infile", (Diag.noteOf("infile").split(" | ").filter { it.startsWith("part") }.takeLast(4) +
                                String.format(Locale.US, "part %d: VMAF %.1f (lowest %.1f) -> broken, made again", i + 1, sc.learn, sc.low)).joinToString(" | "))
                        } else if (sc != null) {
                            scores[i] = at0 to sc; firsts[i] = sc
                            // 3.36: the first seconds of the film alone do not decide about all of it
                            val all = sc; val sc = if (i == 0) Proof.withoutStart(all)?.also { Diag.count("infile.start_low"); Diag.note("infile.start", String.format(Locale.US, "first seconds %.1f, after them %.1f", all.min, it.low)) } ?: all else all
                            // 3.17: halfway between the piece's average and its weakest spot, at most ±15 % a step: the same 2-hour
                            // file came out 610.6 MB in one run and 702.5 MB in another (OnePlus 10T, 3.14/3.16), one weak spot
                            // pushing the rest up 30 % at a time. A weakest spot more than 5 below the target still decides
                            // alone, up to +30 % (2.9: an easy piece read 99.4, the rest got half the bits, a hard part fell to 74.7)
                            // 3.21: the piece's average decides (one weak spot no longer pushes the rest up; the same 2 h file
                            // came out 575.7 to 638.8 MB by which spots happened to be measured)
                            val protect = sc.low < over0.q() - 5
                            val v = if (protect) sc.low else sc.learn
                            val gap = over0.q() + 0.5 - v
                            val f = if (kotlin.math.abs(gap) <= 1.5) 1.0 else Math.pow(2.0, if (gap < 0) gap / 4 else gap / 5).coerceIn(0.85, if (protect) 1.3 else 1.15)
                            val mine = ((usedKb[i] ?: kb0[i]).toDouble() / kb0[i].coerceAtLeast(1) * f).coerceIn(0.3, 1.3)
                            seenOk.add(i); measured[i] = sc.mean to all.low; needs[i] = Scene.needed(usedKb[i] ?: kb0[i], sc.learn, over0.q().toDouble()); asks.add(mine)
                            // far below the target with fewer than three measured: only upwards, so a bad start is not left alone
                            // (3.36: from the second one on. One first piece pushed whole films up by 30 %; it only sees to it that a second is measured)
                            val farOff = sc.learn < over0.q() - 6; firstLow.set(farOff && asks.size < 2)
                            val m = Scene.rest(asks.toList()) ?: if (farOff && asks.size >= 2) maxOf(mine, 1.0) else null
                            Diag.count("infile.measured")
                            Diag.note("infile", (Diag.noteOf("infile").split(" | ").filter { it.startsWith("part") }.takeLast(4) +
                                String.format(Locale.US, "part %d: VMAF %.1f (lowest %.1f) asks x%.2f -> %s", i + 1, sc.learn, sc.low, mine, if (m == null) "rest unchanged (${asks.size} of 3)" else "rest x%.2f".format(Locale.US, m))).joinToString(" | "))
                            // a video made before already starts from what it needs: no more than a little on top
                            if (m != null) inMult.set(if (repeatRun) m.coerceAtMost(1.05) else m)
                            val gotKbps = piece.length() * 8.0 / len(i).coerceAtLeast(1) * 1000
                            val askKbps = (usedKb[i] ?: kb0[i]).toDouble()
                            val over = gotKbps > askKbps * 1.15
                            val b0 = qpBoost.get()
                            val b1 = when { Prefs.bool("qpBoostOff", false) -> 0; sc.low >= over0.q() + 4 && over -> (b0 + 2).coerceAtMost(6); sc.low < over0.q() + 1 -> (b0 - 2).coerceAtLeast(0); else -> b0 }
                            if (b1 != b0) { qpBoost.set(b1); Diag.count("qp.boost_$b1") }
                        }
                    } catch (e: CancellationException) { throw e } catch (_: Throwable) {} finally { if (i !in proofSet) ref.delete(); (System.currentTimeMillis() - tm).let { extraMs.addAndGet(it); sizeMs.addAndGet(it) } }
                }
            }
            fun applyInFile() { val m = inMult.getAndSet(null) ?: return
                j = j.copy(crfs = j.crfs.mapIndexed { idx, c -> if (idx in j.done || idx in started) c else (kb0[idx] * m).toInt().coerceAtLeast(60) }); Db.saveJob(j); Diag.count("infile.adjusted") }
            /** After a piece is made: its cut part is deleted, except one kept to measure against (every third piece). */
            fun afterPiece(i: Int, fin: File) {
                cuts.remove(i); checkPiece(i, fin)
                val segs = listOf(File(dir, "seg_%03d.mp4".format(Locale.US, i)), File(dir, "seg_%03d_t.mp4".format(Locale.US, i)))
                val ref = File(dir, "ref_%03d.mp4".format(Locale.US, i))
                // three early ones set the size (3.29: no later ones, the time goes to a look at every piece); a third of the time at most
                if (inFileOn && i % 3 == 0 && i < n - 1 && asks.size < 3 && sizeMs.get() < extraMost / 2 && pf.getOrNull(i) == null && inFileJob?.isActive != true && (firstLow.get() || !hot().also { if (it) Diag.count("infile.skipped_hot") }) && !slowNow.get().also { if (it) Diag.count("infile.skipped_slow") })
                    segs.firstOrNull { it.exists() }?.let { if (it.renameTo(ref)) { measure(i, ref, fin) } }
                // 3.36: its part of the original stays for the measuring that decides about the original; beside the chip when the
                // phone is not busy with anything else, or else once the pieces are made
                else if (i in proofSet) segs.firstOrNull { it.exists() }?.let { if (it.renameTo(ref) && inFileJob?.isActive != true && !hot() && !slowNow.get()) inFileJob = launch(Dispatchers.Default) {
                    val at0 = stamp(i); val tp = System.currentTimeMillis()
                    try { rate(i, Proof.spots(len(i) / 1000))?.let { s -> scores[i] = at0 to s; firsts[i] = s; Diag.count("proof.beside") } } catch (e: CancellationException) { throw e } catch (_: Throwable) {}
                    Diag.time("proof.beside", System.currentTimeMillis() - tp) } }
                segs.forEach { it.delete() }
            }
            // speed of each piece (seconds of video per second): fastest vs slowest shows a phone that got hot
            fun cutAsync(i: Int): Deferred<File?> = cuts.computeIfAbsent(i) { async(Dispatchers.IO) {
                if (i in timeCut) cut(src, b[i], framesIn(src, b[i], b[i] + len(i)), info.fps, File(dir, "seg_%03d_t.mp4".format(Locale.US, i)))
                else cut(src, b[i], counts[i], info.fps, File(dir, "seg_%03d.mp4".format(Locale.US, i))) } }
            // the next piece is cut (file copy, CPU) while the chip encodes this one
            /** 3.29: the piece's part of the original, there for sure (cut again when the file went away in between). */
            suspend fun cutFile(i: Int): File? { repeat(3) { val d = cutAsync(i); val f = d.await() ?: return null; if (f.exists()) return f; cuts.remove(i, d); Diag.count("cut.gone_again") }; return null }
            cutAgain = { i -> cutFile(i)?.also { cuts.remove(i) } }
            fun prefetch(i: Int) { if (n > 1) (0 until n).firstOrNull { it > i && it !in j.done && !cuts.containsKey(it) }?.let { cutAsync(it) } }
            /**
             * One piece, its length checked as soon as it is made. Too long or short because its part of the original already
             * was (frames cut off by an editing app): that part is cut again by time and the piece made again, same settings.
             * Wrong although its part was right: the encoder is to blame (the caller moves on to the next way).
             */
            suspend fun encodeChecked(i: Int, part: File, kb: Int, onF: (Float) -> Unit) {
                while (true) {
                    if (housed.get() < 5) house()
                    val viaCut = n > 1 || i in timeCut
                    val input = if (!viaCut) uri else Uri.fromFile(cutFile(i) ?: throw IllegalStateException("cut failed"))
                    prefetch(i)
                    val tp = System.currentTimeMillis()
                    if (testFault.remove(i, "stuck")) throw IllegalStateException("stood still (test)")
                    usedKb[i] = (kb * Planner.codecFactor(plan.codec) / Planner.codecFactor(way.mime)).toInt()
                    val qpUsed = qpBoost.get()
                    Fast.piece(ctx, input, info, pp(i), way, kb * 1000L, part, qpExtra = qpUsed, drop = if (i > 0) Fast.testDropMs else 0L, onP = onF)
                    val tn = System.currentTimeMillis(); val rate = len(i) / 1000.0 / (tn - tp).coerceAtLeast(1); spans[i] = tp..tn
                    // 3.24: a piece made at less than half the file's usual speed: why, as far as the phone tells, and the
                    // optional measuring rests until it is over
                    val mid = rates.toList().sorted().let { if (it.size < 4) 0.0 else it[it.size / 2] }
                    val isSlow = mid > 0 && rate < mid * 0.5; slowNow.set(isSlow); if (isSlow) slow[i] = slowWhy(ctx)
                    rates.add(testRate?.invoke(rates.size, oneOnly.get()) ?: rate)
                    if (!part.exists() || part.length() < 200) throw IllegalStateException("piece not written")
                    // (an original with parts left out by an editor: as long as what it shows)
                    val want = if (n == 1 && cutOut > 0) cutOut else len(i); val last = i == n - 1
                    var got = videoUs(part); var inUs = if (viaCut) videoUs(File(input.path!!)) else -1L
                    if (testBadPiece == i) { testBadPiece = null; got = want + 10_000_000 }
                    if (testLongSource == i) { testLongSource = null; got = want + 10_000_000; inUs = got }
                    val ofps = minOf(info.fps, pp(i).fps ?: info.fps)
                    if (lengthOk(got, want, ofps, last)) {
                        // 3.26: every frame in its time, against the original's own frame times (nothing is decoded). Made again
                        // once; the same again is how this chip or file is (noted), three pieces like that and it is left alone
                        if (n > 1 && i !in timeCut && pp(i).fps == null && firstOf.lastOrNull() == frameTimes.size && frameTimes.isNotEmpty() && !lateStop.get() && lateTried.size < 3 && (i == lateOne.get() || timed.getAndIncrement() < 2 || i in lateTried || testFault[i] == "time")) {
                            val tq = System.currentTimeMillis()
                            val late = if (testFault.remove(i, "time") || testLate?.contains(i) == true) "test" else Clock.fault(part, frameTimes.copyOfRange(firstOf[i], firstOf[i + 1]), info.fps)
                            Diag.time("time.piece", System.currentTimeMillis() - tq)
                            if (late != null) { Diag.count("time.piece_off"); Diag.note("time.piece", "part ${i + 1}: $late")
                                if (lateOne.compareAndSet(-1, i) || (lateGood.get() && i != lateOne.get() && lateTried.add(i))) { Care.did("time"); part.delete(); continue }
                                if (i == lateOne.get()) { lateStop.set(true); lateWait.clear(); Diag.count("time.same_again") } else lateWait.add(i) }
                            else if (i == lateOne.get()) lateGood.set(true)
                        }
                        pstat[i] = Triple(usedKb[i] ?: kb, (part.length() * 8.0 / want.coerceAtLeast(1) * 1000).toInt(), qpUsed)
                        return }
                    val inputWrong = inUs < 0 || !lengthOk(inUs, want, info.fps, last)
                    Diag.count("piece.length_bad")
                    Diag.note("piece.length", "part ${i + 1}: ${got / 1000} ms, expected ${want / 1000} ms, its part of the original ${if (inUs < 0) "?" else "${inUs / 1000} ms"}" +
                        (if (i in timeCut) " (cut by time)" else "") + " · ${Caps.name(way.mime)}${if (way.tuned) " own settings" else " Media3 settings"}")
                    part.delete()
                    if (inputWrong && i !in timeCut && src.isNotEmpty()) {
                        timeCut.add(i); cuts.remove(i)?.cancel(); File(dir, "seg_%03d.mp4".format(Locale.US, i)).delete()
                        Diag.count("piece.cut_by_time"); continue
                    }
                    throw IllegalStateException("piece ${i + 1} length ${got / 1000} ms, expected ${want / 1000} ms")
                }
            }
            suspend fun encodeAll(): Boolean {
                var i = 0
                while (i < n) {
                    redo.poll()?.let { takeOut(it); i = minOf(i, it) }
                    val fin = File(dir, pieceName(i))
                    if (i in j.done && fin.exists()) { if (i in doneBefore) Diag.count("resume.piece_skipped"); i++; continue }
                    applyInFile(); started.add(i)
                    val kb = (j.crfs.getOrElse(i) { j.crf0 } * Planner.codecFactor(way.mime) / Planner.codecFactor(plan.codec)).toInt()
                    gate((plan.estBytes * len(i) / durUs.coerceAtLeast(1)).coerceAtLeast(5_000_000) * 2 + 100_000_000)
                    val part = File(dir, "piece_%03d.part.mp4".format(Locale.US, i))
                    val label = (if (n > 1) t("ช่วง ${i + 1}/$n · ", "Part ${i + 1}/$n · ") else "") + Caps.name(way.mime) + " · $kb kbps"
                    onStage(Stage.ENCODE, pct(i, 0f), label)
                    try {
                        encodeChecked(i, part, kb) { f -> onStage(Stage.ENCODE, pct(i, f), label) }
                        if (!part.renameTo(fin)) throw IllegalStateException("piece not written")
                        afterPiece(i, fin)
                        failedFrom?.let { ff ->
                            // remember what this phone cannot do, so the next file does not lose time on it
                            if (ff.tuned && !way.tuned && ff.mime == way.mime) { Chance.off("tunedOk"); Diag.count("learn.tuned_off") }
                            if (ff.mime == MimeTypes.VIDEO_AV1 && way.mime != MimeTypes.VIDEO_AV1) { Chance.off("av1hw"); Diag.count("learn.av1_off") }
                            failedFrom = null }
                        lock.withLock { j = j.copy(done = j.done + i, pct = pct(i, 1f), ts = System.currentTimeMillis()); Db.saveJob(j) }; afterDone(i); i++
                        if (testPieceDelayMs > 0) delay(testPieceDelayMs)
                    } catch (e: PausedEx) { part.delete(); Diag.count("pause.piece_redo"); gate(0) }
                    catch (e: CancellationException) { part.delete(); throw e }
                    catch (e: Throwable) {
                        part.delete(); if (again(i, e)) continue
                        CrashLog.record(e, "encode"); Diag.count("encode.fail")
                        // HDR: keep → GPU tone-mapping → decoder tone-mapping → read as normal, before trying another codec
                        val nextHdr = mapOf("keep" to "sdr", "sdr" to "sdr_mc", "sdr_mc" to "sdr_raw")[plan.hdr]
                        if (nextHdr != null) {
                            Chance.off(when (plan.hdr) { "keep" -> "hdrEncOk"; "sdr" -> "glToneOk"; else -> "mcToneOk" })
                            Diag.count("hdr.${plan.hdr}_failed"); plan = plan.copy(hdr = nextHdr)
                        } else {
                            wi++
                            if (wi >= list.size) return false
                            failedFrom = way; way = list[wi]; Diag.count("encode.next_way")
                        }
                        // pieces made another way cannot be joined with new ones: start the picture again
                        j.done.forEach { File(dir, pieceName(it)).delete() }
                        j = j.copy(plan = Planner.enc(plan) + "|" + way.enc(), done = emptySet(), pct = 0f); Db.saveJob(j); i = 0
                    }
                }
                return true
            }
            val te = System.currentTimeMillis()
            // ---- two pieces at once on two encoder sessions (long videos), when this phone does that faster
            fun pctAll() = ((j.done.sumOf { len(it) } + live.entries.sumOf { (len(it.key) * it.value).toLong() }) / durUs.toDouble()).toFloat().coerceIn(0f, 1f)
            suspend fun one(i: Int) {
                while (true) {
                    val fin = File(dir, pieceName(i)); if (i in j.done && fin.exists()) return
                    // 3.32: the queue's checks before every piece here too (very hot, storage, battery): two at once only checked them
                    // when the file started (3.30 on the OnePlus 10T reached "very hot" in the middle of a film and went on)
                    gate((plan.estBytes * len(i) / durUs.coerceAtLeast(1)).coerceAtLeast(5_000_000) * 2 + 100_000_000)
                    lock.withLock { applyInFile(); started.add(i) }
                    val kb = (j.crfs.getOrElse(i) { j.crf0 } * Planner.codecFactor(way.mime) / Planner.codecFactor(plan.codec)).toInt()
                    val part = File(dir, "piece_%03d.part.mp4".format(Locale.US, i))
                    val label = t("ช่วง ${i + 1}/$n · 2 ช่วงพร้อมกัน · ", "Part ${i + 1}/$n · 2 at once · ") + Caps.name(way.mime) + " · $kb kbps"
                    try {
                        encodeChecked(i, part, kb) { f -> live[i] = f; onStage(Stage.ENCODE, pctAll(), label) }
                        if (!part.renameTo(fin)) throw IllegalStateException("piece not written")
                        afterPiece(i, fin)
                        lock.withLock { j = j.copy(done = j.done + i, ts = System.currentTimeMillis()); j = j.copy(pct = pctAll()); Db.saveJob(j) }
                        live.remove(i); afterDone(i)
                        if (testPieceDelayMs > 0) delay(testPieceDelayMs)
                        return
                    } catch (e: PausedEx) { part.delete(); live.remove(i); Diag.count("pause.piece_redo"); gate(0) }
                    catch (e: CancellationException) { part.delete(); live.remove(i); throw e }
                    catch (e: Throwable) { part.delete(); live.remove(i); if (!again(i, e)) throw e }
                }
            }
            // a long slow stretch (three pieces in a row under half the usual speed, phone not hot; usual = the
            // faster quarter): pieces are made one at a time to see; kept that way for this file when that is faster than two together were (3.25)
            val trial = java.util.concurrent.atomic.AtomicBoolean(false); val keepOne = java.util.concurrent.atomic.AtomicBoolean(false); var trialDone = false; var dual = 0.0; val single = ArrayList<Double>()
            fun slowTrial() {
                val all = rates.toList()
                if (trial.get()) { if (all.isNotEmpty()) single.add(all.last())
                    if (single.size >= 3) { val one = single.drop(1).average(); if (one > dual * 1.05) { keepOne.set(true); Care.did("slow_one"); ai.add(t("ช่วงนี้บีบทีละชิ้นเร็วกว่า จึงเปลี่ยนให้", "One part at a time was faster here, so it changed")) }
                        Diag.note("care.slow", String.format(Locale.US, "two together %.1fx · one %.1fx", dual, one)); trial.set(false); trialDone = true; oneOnly.set(keepOne.get()) } }
                else if (!trialDone && all.size >= 6 && !careful.get() && !hot()) { val mid = all.sorted()[all.size * 3 / 4]; val last = all.takeLast(3)
                    if (last.all { it < mid * 0.5 }) { dual = last.average() * 2; single.clear(); trial.set(true); oneOnly.set(true); Diag.count("care.slow_trial"); Diag.note("care.slow", "trying one at a time from part ${all.size + 1} of $n") } }
            }
            val hotAt = java.util.concurrent.atomic.AtomicLong(0)
            fun hotWait(): Boolean { val h = heatNow(); val now = System.currentTimeMillis()
                if (h < android.os.PowerManager.THERMAL_STATUS_MODERATE) { hotAt.set(0); return false }
                if (h >= android.os.PowerManager.THERMAL_STATUS_SEVERE) { hotAt.set(now); return true }
                hotAt.compareAndSet(0, now); return now - hotAt.get() < testHotMs }
            suspend fun lanes(list: List<Int>, k: Int) = coroutineScope {
                val q = ArrayDeque(list)
                // 3.21: a hot phone (thermal MODERATE or more) makes one part at a time until it cools, instead of stopping.
                // 3.25: also after a faulty piece, in conditions that break pieces on this phone, and where one is faster
                repeat(k) { w -> launch { while (true) {
                    if (w > 0) { var c = 0; while (true) {
                        // 3.33: for the first 5 minutes of a hot stretch (3.32 stayed at one for as long as it was hot, and a film
                        // took 12 % longer); after a very hot moment, which always means a rest, the 5 minutes start over
                        val h = hotWait()
                        if (!h && !careful.get() && !Care.oneNow() && !trial.get() && !keepOne.get()) break
                        if (h && c == 0) { Diag.count("lanes.paused_hot"); if (!hotNoted) { hotNoted = true; ai.add(t("เครื่องร้อน · บีบทีละชิ้นชั่วคราว", "Phone hot · one part at a time for a while")) } }
                        delay(2500); c++; if (synchronized(q) { q.isEmpty() }) break }
                        if (hot() && synchronized(q) { q.isNotEmpty() }) Diag.count("lanes.two_while_hot") }
                    else { slowTrial(); redo.poll()?.let { r -> takeOut(r); one(r) } }
                    val i = synchronized(q) { q.removeFirstOrNull() } ?: break; one(i) } } }
            }
            val pending = (0 until n).filter { !(it in j.done && File(dir, pieceName(it)).exists()) }
            if (n >= 2 && pending.size >= 2 && active.get() <= 1 && plan.hdr != "keep" && Chance.ok("lanesTry") && !safe &&
                (Learn.lanesOverride != null || Chance.ok("lanesOn"))) {
                try {
                    var k = Learn.pieceLanes()
                    var rest = pending
                    if (k == 0 && pending.size >= Learn.lanesMin) {
                        // measured once on this phone: 2 pieces one at a time, then 2 together
                        val a2 = rest.take(2); val t1 = System.currentTimeMillis(); lanes(a2, 1); val w1 = System.currentTimeMillis() - t1
                        val b2 = rest.drop(2).take(2); val t2 = System.currentTimeMillis(); lanes(b2, 2); val w2 = System.currentTimeMillis() - t2
                        k = Learn.decideLanes(a2.sumOf { len(it) } / 1000.0 / w1.coerceAtLeast(1), b2.sumOf { len(it) } / 1000.0 / w2.coerceAtLeast(1))
                        rest = rest.drop(4)
                    }
                    // three at once: tried once on this phone (2 pieces two at a time, then 3 together), kept only if faster
                    if (k == 2) { val k3 = Learn.lanes3()
                        if (k3 == 3) k = 3
                        else if (k3 == 0 && rest.size >= 6 && Learn.lanesOverride == null) {
                            val a2 = rest.take(2); val t1 = System.currentTimeMillis(); lanes(a2, 2); val w1 = System.currentTimeMillis() - t1
                            val c3 = rest.drop(2).take(3); val t2 = System.currentTimeMillis()
                            val ok3 = try { lanes(c3, 3); true } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "lanes3"); false }
                            val w2 = System.currentTimeMillis() - t2
                            k = if (ok3) Learn.decideLanes3(a2.sumOf { len(it) } / 1000.0 / w1.coerceAtLeast(1), c3.sumOf { len(it) } / 1000.0 / w2.coerceAtLeast(1)) else Learn.decideLanes3(1.0, 0.0)
                            rest = rest.filter { !(it in j.done && File(dir, pieceName(it)).exists()) }
                        } }
                    if (k >= 2 && rest.isNotEmpty()) { Diag.count("lanes.used_$k"); lanesUsed = true; lanesK = k; lanes(rest, k) }
                } catch (e: CancellationException) { throw e } catch (e: NoGain) { throw e } catch (e: SourceGone) { throw e }
                catch (e: Throwable) { CrashLog.record(e, "lanes"); Diag.count("lanes.fail"); lanesUsed = false
                    val lf = Prefs.int("lanesFail", 0) + 1; Prefs.putInt("lanesFail", if (lf >= 3) 0 else lf); if (lf >= 3) Chance.off("lanesTry") }   // the one-at-a-time pass below finishes (and handles failures)
            }
            val okAll = encodeAll()
            // never waited for: if the first piece is still being measured, that is simply dropped (3.36: unless the original's fate needs it)
            if (okAll && proofMode == 2 && inFileJob?.isActive == true) withTimeoutOrNull(30_000) { inFileJob?.join() }
            inFileJob?.cancel(); val keepRefs = proofSet.map { "ref_%03d.mp4".format(Locale.US, it) }.toSet(); dir.listFiles()?.filter { it.name.startsWith("ref_") && it.name !in keepRefs }?.forEach { it.delete() }
            if (!okAll) { aud.cancel(); return@coroutineScope false }
            if (lateGood.get()) lateWait.filter { it < n && it !in lateTried }.let { if (it.isNotEmpty()) { Diag.count("time.others_again", it.size); suspect.addAll(it) } }
            // faulty pieces made again (twice at most), then the whole picture with Media3's own settings, then given up
            // (each part of this work in a function of its own: all in one was too big for Android)
            suspend fun repair(): Boolean {
            run { var fixes = 0; var viaMedia3 = false
                while (true) {
                    // looks still under way may find more, and those look at their neighbours
                    while (true) { (lookJobs.poll() ?: break).join() }
                    redo.clear()
                    val res = pieceChecks.entries.associate { (k, d) -> k to d.await() }
                    var green = res.filter { it.value > 0 }.keys
                    // flashes in most pieces on the first pass: the detector misreads this video, not broken pieces
                    if (fixes == 0 && !viaMedia3 && green.size > maxOf(3, n / 3)) { Diag.count("piece.flash_systematic")
                        Diag.note("piece.flash_systematic", "${green.size} of ${res.size} parts · $lastFault"); green = emptySet(); pieceChecks.clear() }
                    var errs = res.filter { it.value < 0 }.keys
                    // the same decoder message in most pieces: the check's, not broken pieces (the join check still decides)
                    if (systematic || errs.size > maxOf(3, n / 3)) { if (!systematic && errs.isNotEmpty()) { Diag.count("piece.check_systematic")
                        Diag.note("piece.systematic", "${errs.size} of ${res.size} parts · $lastFault") }; systematic = true; errs = emptySet() }
                    // pieces not looked at yet: made before the app was closed, made again just now, of an odd size
                    if (canLook) {
                        val badNow = suspect + green + errs
                        val odd = Odd.sizes(pstat.mapValues { it.value.first to it.value.second }) + listOfNotNull(testOddPiece)
                        val first = odd + Odd.together(badNow, spans) + remadeAt.toList()
                        for (k in (if (doubt.get()) emptySet<Int>() else first + (0 until n).filter { it !in seenOk }).filter { it !in badNow && (it !in looked || it == testOddPiece) && it < n }.distinct().sortedBy { it !in first }) {
                            if (k !in first && lookMs.get() >= lookMost) { Diag.count("look.left_out"); continue }
                            if (!looked.add(k) && k != testOddPiece) continue; Diag.count("look.before_join"); restWhileVeryHot("look"); val tl = System.currentTimeMillis(); var sure = true
                            val fine = if (testOddPiece == k) { testOddPiece = null; false } else
                                try { see(k).let { x -> sure = x.sure; x.ok } } catch (e: CancellationException) { throw e } catch (_: Throwable) { sure = false; true }
                            (System.currentTimeMillis() - tl).let { extraMs.addAndGet(it); lookMs.addAndGet(it) }
                            if (fine) { if (sure) seenOk.add(k) } else { Diag.count("odd.faulty"); faulty(k, "size") }
                        }
                    }
                    val psLow = suspect.filter { (pieceNal[it]?.midAu ?: 0) > 0 }.toSet()
                    if (psLow.isNotEmpty()) { Diag.count("infile.low_ps", psLow.size); suspect.removeAll(psLow) }
                    while (true) { (lookJobs.poll() ?: break).join() }
                    redo.clear()
                    val bp = (suspect + green + errs).filter { it < n }.toSortedSet()
                    if (bp.isEmpty()) { if (viaMedia3) { Chance.off("tunedOk"); Diag.count("learn.tuned_off_green") }; break }
                    Diag.count("piece.bad", bp.size); remade += bp.size; remadeAt.addAll(bp)
                    Diag.note("piece.bad", "parts ${bp.joinToString(",") { "${it + 1}" }} · ${if (way.tuned) "own" else "Media3"} settings · try ${fixes + 1} · ${badLog.joinToString(", ")} ${bp.mapNotNull { k -> lookV[k]?.let { "%.1f dB".format(Locale.US, it) } }.joinToString(" ")} $lastFault | ${Diag.noteOf("piece.bad")}".take(600))
                    suspect.clear(); bp.forEach { pieceChecks.remove(it); seenOk.remove(it); measured.remove(it); looked.remove(it); pstat.remove(it); spans.remove(it) }
                    if (fixes >= 2) {
                        if (!way.tuned) { Diag.count("check.failed"); aud.cancel(); return false }
                        Diag.count("piece.redo_media3"); viaMedia3 = true; fixes = 0
                        ai.add(t("ชิปทำภาพเสียซ้ำ · บีบใหม่ด้วยค่ามาตรฐาน", "The chip kept making faulty parts · made again with standard settings"))
                        way = way.copy(tuned = false); pieceChecks.clear(); seenOk.clear(); measured.clear(); looked.clear(); pstat.clear(); spans.clear()
                        j.done.forEach { File(dir, pieceName(it)).delete() }
                        j = j.copy(plan = Planner.enc(plan) + "|" + way.enc(), done = emptySet(), pct = 0f); Db.saveJob(j)
                    } else { bp.forEach { File(dir, pieceName(it)).delete() }; j = j.copy(done = j.done - bp); Db.saveJob(j) }
                    fixes++
                    if (!encodeAll()) { aud.cancel(); return false }
                }
            }
                return true
            }
            if (!repair()) return@coroutineScope false
            // (3.29: pictures that cannot be compared, HDR or no path to the original, are not "seen": such an original is kept)
            fun settle() { val unseen = (0 until n).count { it !in seenOk }; allSeen = canLook && !doubt.get() && unseen == 0
                whyKept = when { allSeen -> ""; plan.hdr != "" -> "hdr"; !canLook -> "path"; doubt.get() -> "doubt"; else -> "pics" }
                Diag.note("look.seen", "${n - unseen} of $n parts seen right" + if (whyKept.isEmpty()) "" else " · $whyKept") }
            settle()
            /**
             * 3.33: the whole picture made again after the pieces had been looked at (a fault at a join, a size limit, a short
             * clip that came out too low). What was made again is looked at again, all of it: until 3.32 the looks at the
             * pieces thrown away counted for the new ones, and the original could go. False = it cannot be made right.
             */
            suspend fun wholeAgain(): Boolean {
                scores.clear(); firsts.clear(); pvRan = false; proof = null
                seenOk.clear(); measured.clear(); looked.clear(); suspect.clear(); lookFlagged.clear(); redo.clear(); redone.clear(); pieceChecks.clear(); pieceNal.clear(); pstat.clear(); spans.clear(); badSpans.clear()
                j.done.forEach { File(dir, pieceName(it)).delete() }; j = j.copy(plan = Planner.enc(plan) + "|" + way.enc(), done = emptySet(), pct = 0f); Db.saveJob(j)
                for (go in 0..1) {
                    if (!encodeAll()) return false
                    while (true) { (lookJobs.poll() ?: break).join() }
                    if (canLook && !doubt.get()) for (k in 0 until n) if (k !in seenOk && k !in suspect) { restWhileVeryHot("look")
                        val x = try { see(k) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
                        if (x != null && !x.ok) suspect.add(k) else if (x != null && x.sure) seenOk.add(k) }
                    if (doubt.get() || suspect.isEmpty()) break
                    Diag.count("again.faulty", suspect.size); if (go == 1) return false
                    val bp = suspect.toSet(); suspect.clear(); redo.clear(); bp.forEach { k -> File(dir, pieceName(k)).delete(); looked.remove(k); seenOk.remove(k) }; j = j.copy(done = j.done - bp); Db.saveJob(j)
                }
                settle(); piecesClean = n > 1 && (0 until n).all { pieceNal[it]?.clean == true }; Diag.count("again.seen"); return true
            }
            if (toneN.get() >= minOf(3, n) && toneBad.get() * 10 >= toneN.get() * 6) { colourOff = true; Diag.count("colour.off"); Diag.note("colour", "${toneBad.get()} of ${toneN.get()} pictures"); Care.did("colour"); aud.cancel(); return@coroutineScope false }
            extraSay = String.format(Locale.US, "pictures %.0f s, sizes %.0f s", lookMs.get() / 1000.0, sizeMs.get() / 1000.0); measuredEnd = measured.toMap()
            piecesClean = n > 1 && (0 until n).all { pieceNal[it]?.clean == true }
            structFound = pieceNal.values.count { !it.clean }
            if (remade > 0 && !doubt.get()) ai.add(t("ซ่อมชิ้นเสีย $remade ชิ้น", "Repaired $remade faulty parts") + " (" + t("นาทีที่ ", "minute ") +
                remadeAt.take(4).joinToString(", ") { "${b[it] / 60_000_000}" } + ")")
            busy?.let { (sig, x) -> if (needs.isNotEmpty()) Scene.learn(sig, needs.entries.mapNotNull { (k, v) -> x.getOrNull(k)?.let { it to v } }) }
            // two at once on this phone: broken parts counted; far more than one in twenty = one at a time from now on
            if (badLog.isNotEmpty()) Diag.note("care.broken", badLog.joinToString(" · "))
            Care.decide(); Care.afterFile(n, remade)?.let { ai.add(it) }
            // (3.33: three failures ever, months apart, meant one at a time for ever: a file that went well clears them)
            if (lanesUsed) { Prefs.putInt("lanesFail", 0); Chance.worked("lanesTry"); if (remade == 0) Chance.worked("lanesOn")
                val lp = Prefs.int("lanesPieces", 0) + n; val lb = Prefs.int("lanesBroken", 0) + remade
                Prefs.putInt("lanesPieces", lp); Prefs.putInt("lanesBroken", lb)
                if (lp >= 140 && lb * 20 > lp && Prefs.bool("lanesOn", true)) { Chance.off("lanesOn"); Prefs.putInt("lanesPieces", 0); Prefs.putInt("lanesBroken", 0); Diag.count("lanes.off_broken")
                    ai.add(t("ต่อไปบีบทีละชิ้น เพราะบีบพร้อมกันแล้วเสียบ่อย", "From now on one part at a time: two at once broke too often")) } }
            kRatio = (0 until n).sumOf { len(it).toDouble() * j.crfs.getOrElse(it) { j.crf0 } } / (0 until n).sumOf { len(it).toDouble() * kb0.getOrElse(it) { j.crf0 } }.coerceAtLeast(1.0)
            encMs = System.currentTimeMillis() - te
            // ---- 3.36: may the original go? Before the pieces are joined, so that one that is not clear enough can still be made again
            /**
             * One piece that read low, made again with more bits (twice at most), looked at again and measured at the same
             * places. No better for it: the old, smaller one stays.
             */
            suspend fun mend(i: Int, sc0: Quality.Score, lim: Double): Pair<String, Quality.Score> {
                val fin = File(dir, pieceName(i)); val back = File(dir, "old_%03d.mp4".format(Locale.US, i)); val part = File(dir, "piece_%03d.part.mp4".format(Locale.US, i))
                val r = Planner.codecFactor(way.mime) / Planner.codecFactor(plan.codec); val l = len(i) / 1000
                val at = if (l <= 6_000) Proof.spots(l) else sc0.places.map { it.first to 2_000L }.ifEmpty { Proof.spots(l) }
                // (no more than the original has there)
                val most = (if (srcBytes.size == n) srcBytes[i] * 8_000.0 / len(i).coerceAtLeast(1) else info.vBitrate / 1000.0) * 0.9
                var cur = sc0
                for (go in 0..1) {
                    val none = if (go == 0) "small" else "better"
                    val got = fin.length() * 8_000.0 / len(i).coerceAtLeast(1); val was = j.crfs.getOrElse(i) { j.crf0 }
                    val ask = maxOf(was * 1.5, got / r * 1.35).coerceAtMost(maxOf(most, 60.0)).toInt()
                    if (ask * r < got * 1.15 && testProof.isEmpty()) return none to cur
                    val oldLen = fin.length(); back.delete(); if (!fin.renameTo(back)) return none to cur
                    lock.withLock { j = j.copy(done = j.done - i, crfs = j.crfs.mapIndexed { k, c -> if (k == i) ask else c }); Db.saveJob(j) }
                    suspend fun undo() { part.delete(); fin.delete(); back.renameTo(fin); lock.withLock { j = j.copy(done = j.done + i, crfs = j.crfs.mapIndexed { k, c -> if (k == i) was else c }); Db.saveJob(j) } }
                    val label = t("ช่วงที่ ${i + 1} ไม่ชัดพอ · บีบใหม่ให้ชัดขึ้น", "Part ${i + 1} was not clear enough · made again")
                    var made = false; var stops = 0
                    while (true) try {
                        gate((plan.estBytes * len(i) / durUs.coerceAtLeast(1)).coerceAtLeast(5_000_000) * 2 + 100_000_000)
                        qpBoost.set(0); encodeChecked(i, part, (ask * r).toInt()) { f -> onStage(Stage.VERIFY, 0.1f + 0.2f * f, label) }
                        made = part.renameTo(fin); break
                    } catch (e: PausedEx) { part.delete(); Diag.count("pause.piece_redo"); if (stops++ > 20) break; gate(0) }
                    catch (e: CancellationException) { part.delete(); throw e } catch (e: Throwable) { CrashLog.record(e, "mend"); break }
                    listOf("seg_%03d.mp4", "seg_%03d_t.mp4").forEach { File(dir, it.format(Locale.US, i)).delete() }; cuts.remove(i)
                    if (!made) { undo(); return none to cur }
                    pieceNal.remove(i); checkPiece(i, fin); pieceChecks[i]?.await()
                    val x = try { see(i) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
                    if (x == null || !x.ok || !x.sure) { Diag.count("mend.not_seen"); undo(); return none to cur }
                    lock.withLock { j = j.copy(done = j.done + i); Db.saveJob(j) }
                    val s2 = (rate(i, at) ?: rate(i, at))?.let { Proof.heard(it, true, true) }
                    if (s2 == null) { undo(); return (if (go == 0) "none" else "better") to cur }
                    val v = Proof.verdict(cur.min, s2.min, oldLen, fin.length(), lim)
                    Diag.note("mend", (listOf(String.format(Locale.US, "part %d: %.1f -> %.1f with %.0f -> %.0f kbps: %s", i + 1, cur.min, s2.min, got, fin.length() * 8_000.0 / len(i).coerceAtLeast(1), v)) + Diag.noteOf("mend").split(" | ").filter { it.isNotBlank() }).take(6).joinToString(" | "))
                    if (v == "same" || v == "small") { undo(); return (if (go == 0) v else "better") to cur }
                    back.delete(); val gain = s2.min - cur.min; cur = s2
                    if (v == "ok") return "ok" to cur
                    if (lim - cur.min > gain * 1.5) return "better" to cur
                }
                return "better" to cur
            }
            suspend fun prove() {
                val lim = over0.q() - 8.0; val t0 = System.currentTimeMillis(); val most = 60_000L + info.durMs / 40
                inFileJob?.let { withTimeoutOrNull(30_000) { it.join() }; it.cancel() }
                val low0 = scores.keys.filter { k -> k < n && canRate(k) && (scoreNow(k)?.min ?: 99.0) < lim }
                val todo = ArrayDeque((proofSet + low0).distinct().sorted()); if (todo.isEmpty()) return
                val firstOne = todo.first(); val good = LinkedHashMap<Int, Quality.Score>(); var low = false; var mends = 0; var wider = false
                onStage(Stage.VERIFY, 0.1f, t("วัดความชัดก่อนแทนที่ต้นฉบับ", "Measuring before the original goes"))
                while (todo.isNotEmpty()) {
                    val i = todo.removeFirst(); if (i in good || i in pvUnsure) continue
                    if (System.currentTimeMillis() - t0 > most) { Diag.count("proof.out_of_time"); pvUnsure.add(i); break }
                    restWhileVeryHot("proof")
                    val s0 = scoreNow(i) ?: (rate(i, Proof.spots(len(i) / 1000)) ?: rate(i, Proof.spots(len(i) / 1000)))?.also { s -> scores[i] = stamp(i) to s; firsts[i] = s }
                    if (s0 == null) { pvUnsure.add(i); continue }
                    val s = Proof.heard(s0, false, i == firstOne)
                    if (s.min >= lim) { good[i] = s; continue }
                    // the same moment by its picture and yet nothing alike: the measuring is wrong here, more bits would not tell
                    if (s0.places.any { p -> p.second < 50 && s0.offs[p.first] == 0L }) { Diag.count("proof.odd"); pvUnsure.add(i); firsts.remove(i); continue }
                    if (target > 0L || mends >= 3) { good[i] = s; low = true; break }
                    mends++; val (v, s2) = mend(i, s, lim); Diag.count("mend.$v")
                    when (v) {
                        "ok" -> { good[i] = s2; ai.add(t("นาทีที่ ${b[i] / 60_000_000} ไม่ชัดพอ · บีบช่วงนั้นใหม่ให้ชัดขึ้นแล้ว", "Minute ${b[i] / 60_000_000} was not clear enough · that part was made again, clearer"))
                            // it really was too low: the film is not judged by the piece that was put right, two more are measured
                            if (proofMode == 2 && !wider) { wider = true; todo.addAll(Proof.more(n, good.keys + pvUnsure + todo) { canRate(it) }) } }
                        "same", "none" -> { pvUnsure.add(i); firsts.remove(i) }
                        else -> { good[i] = s2; low = true }
                    }
                    if (low) break
                }
                pvRan = true; pvLow.clear(); good.forEach { (k, v) -> pvLow[k] = v.min }
                val state = when { low -> "low"; pvUnsure.isNotEmpty() || good.isEmpty() -> "none"; else -> "ok" }
                if (proofMode == 2) { Diag.count("proof.$state"); if (state == "ok") proof = Proof.sum(good.values)
                    if (state == "none") ai.add(t("วัดความชัดบางช่วงแล้วเชื่อไม่ได้ · ต้นฉบับไปถังขยะแทนการลบถาวร", "The measuring could not be trusted in places · the original goes to the trash instead of being deleted")) }
                Diag.time("proof", System.currentTimeMillis() - t0)
                Diag.note("proof", (listOf("$state: " + (good.entries.map { (k, v) -> "part ${k + 1} ${"%.0f".format(Locale.US, v.min)}" } + pvUnsure.map { "part ${it + 1} ?" }).joinToString(", ") + " of $n · ${(System.currentTimeMillis() - t0) / 1000} s") + Diag.noteOf("proof").split(" | ").filter { it.isNotBlank() }).take(8).joinToString(" | "))
                piecesClean = n > 1 && (0 until n).all { pieceNal[it]?.clean == true }
                // a film made while the phone was warm had nothing measured to learn from: these do (as they were before anything was made again)
                if (target == 0L && measured.size < 3 && plan.denoise == 0f && !uneven && pf.all { it == null }) firsts.filter { it.value.offs.isEmpty() }.takeIf { it.size >= 2 }?.let { m ->
                    shortScore = Proof.sum(m.map { (k, v) -> if (k == 0) Proof.withoutStart(v) ?: v else v }) }
            }
            if (proofMode > 0 && allSeen) try { prove() } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "proof"); pvRan = true; pvUnsure.add(-1); proof = null
                // (whatever was being made again is there again before the pieces are joined)
                for (k in 0 until n) { val o = File(dir, "old_%03d.mp4".format(Locale.US, k)); if (o.exists() && !File(dir, pieceName(k)).exists()) o.renameTo(File(dir, pieceName(k))) } }
            val tw = System.currentTimeMillis()
            // the sound could not be read because the original was moved: read from its new place
            // (3.35: gone with its folder: made again)
            val a = aud.await()?.let { if (it.exists()) it else { dir.mkdirs(); audio(src, plan, dir, info.aChannels, info.durMs) } } ?: if (plan.audio != "none" && src.isNotEmpty() && !File(src).canRead()) { if (!sourceThere()) throw SourceGone(); audio(src, plan, dir, info.aChannels, info.durMs) } else null
            waitAudio = System.currentTimeMillis() - tw; Diag.time("audio.wait", waitAudio)
            if (plan.audio != "none" && a == null) Diag.count("audio.missing")
            onStage(Stage.VERIFY, 0f, t("รวมไฟล์", "Joining"))
            // 3.27: such an original: where do the pieces belong? Three of them (and the first) are found in the original by
            // their pictures; they are moved only by what all of them show
            suspend fun belongings() {
            if (srcReadable && plan.hdr == "" && uneven && n > 1 && !testNoProve) try {
                suspend fun belongs(k: Int): Long? { val l = len(k) / 1000
                    for (f in listOf(0.5, 0.3, 0.75)) { val rel = (l * f).toLong(); if (rel + 1400 > l) continue
                        (Align.look(src, File(dir, pieceName(k)).path, plan.crop, rel, srcMs = b[k] / 1000 + rel) as? Align.At)?.let { return it.ms } }; return null }
                val t0 = System.currentTimeMillis()
                val rest = listOf(n / 4, n / 2, n * 3 / 4).map { it.coerceIn(1, n - 1) }.distinct().mapNotNull { belongs(it) }; val first = belongs(0)
                Diag.time("prove", System.currentTimeMillis() - t0); Diag.note("prove", "first part ${first ?: "?"} ms, others $rest ms")
                if (rest.isNotEmpty() && rest.max() - rest.min() <= 34 && kotlin.math.abs(rest.sorted()[rest.size / 2]) >= 20) late = rest.sorted()[rest.size / 2] * 1000
                if (first != null && kotlin.math.abs(first) >= 20) lead2 = first * 1000
                if (late != 0L || lead2 != 0L) { Diag.count("prove.moved"); ai.add(t("เวลาในต้นฉบับไม่ตรง · จัดภาพให้ตรงแล้ว", "The original's times were uneven · put in step")) }
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "prove") }
            }
            belongings()
            val place = if (late == 0L) b else b.mapIndexed { i, v -> if (i == 0) 0L else v + late }
            if (!join(ctx, dir, n, place, a, way, uri, out, lead = lead2)) return@coroutineScope false
            // 3.26: an original with edits of its own, or a file made in one pass: is it in step? (two short looks) Joined
            // again where it belongs if not; whatever is still off is found and put right after converting
            if (srcReadable && plan.hdr == "" && n == 1 && (uneven || onePass || Clock.edits(src) > 1)) try {
                val ms = info.durMs; val l = listOf(ms / 4, ms * 3 / 4).mapNotNull { Align.at(src, out.path, plan.crop, it)?.ms }
                if (l.isNotEmpty() && l.all { kotlin.math.abs(it) >= 20 } && l.max() - l.min() <= 20) { val more = l.average().toLong() * 1000
                    Diag.count("clock.rejoined"); Diag.note("clock.rejoin", "${more / 1000} ms"); Care.did("time")
                    lead2 = more
                    if (!join(ctx, dir, n, place, a, way, uri, out, lead = lead2)) return@coroutineScope false }
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "clock.rejoin") }
            // learned: how far this encoder lands from the bits asked for
            val asked = (0 until n).sumOf { j.crfs.getOrElse(it) { j.crf0 }.toLong() * len(it) / 8000 }
            val got = (0 until n).sumOf { File(dir, pieceName(it)).length() }
            if (asked > 0) Learn.overshoot(got.toDouble() / asked)
            // size limit: if the encoder still overshot, the picture is made once more with fewer bits (at most twice)
            var tries = 0; var prev = Long.MAX_VALUE
            while (target > 0 && out.length() > target * 1.03 && tries < 3) {
                tries++; Diag.count("target.redo")
                val ab = a?.length() ?: 0L
                val f = ((target * 0.95 - ab - 20_000) / (out.length() - ab).coerceAtLeast(1).toDouble()).coerceIn(0.2, 0.97)
                // fewer bits did not make it smaller (the encoder's floor): a smaller picture instead
                if (out.length() > prev * 0.9) { plan = plan.copy(w = (plan.w * 3 / 4) / 2 * 2, h = (plan.h * 3 / 4) / 2 * 2); Diag.count("target.smaller_picture") }
                prev = out.length()
                j = j.copy(crfs = j.crfs.map { (it * f).toInt().coerceAtLeast(60) })
                onStage(Stage.ENCODE, 0f, t("ปรับให้ไม่เกินขนาดที่ตั้งไว้", "Fitting the size limit"))
                if (!wholeAgain()) return@coroutineScope false
                if (!join(ctx, dir, n, place, a, way, uri, out, lead = lead2)) return@coroutineScope false
            }
            // ---- the new file decoded for real around every join and a few keyframes (3.6 on the OnePlus 10T: green
            // flashes now and then in another player). A fault: joined again the safer way; still faulty: made again
            // with Media3's own encoder settings; still faulty: not saved (the original is untouched)
            Jobs.finishing = true
            // 3.28: three joins are decoded here and that is all (11–64 s a file for all of them, and never one found faulty on the
            // OnePlus 10T). All of them for a file whose pieces could not be looked at (HDR, or no path to its original)
            // 3.34: a long film in one piece too, at five places (it was not decoded at all)
            val spotsAt = if (n > 1) b else if (info.durMs >= Look.everyMs * 2) listOf(0L) + listOf(0.0, 0.25, 0.5, 0.75, 0.98).map { (info.durMs * it * 1000).toLong() } else b
            if (n == 1 && spotsAt.size > 1) Diag.count("check.whole_film")
            var bad = if (canLook) (if (n == 1) (if (spotsAt.size > 1) decodeCheck(out, spotsAt, info.durMs) else emptyList()) else decodeCheck(out, listOf(place[0], place[1], place[n / 2], place[n - 1]).distinct(), info.durMs)) else if (Checks.on(Checks.JOIN)) { onStage(Stage.VERIFY, 0f, t("ตรวจภาพทุกรอยต่อ", "Checking every join"))
                val tj = System.currentTimeMillis(); decodeCheck(out, b, info.durMs).also { joinMs = System.currentTimeMillis() - tj; joinFound = it.size } }
                else { Diag.count("check.join_skipped"); emptyList() }
            if (testBadJoin) { testBadJoin = false; bad = listOf(1.0) }
            if (bad.isNotEmpty()) { Checks.reopen(Checks.JOIN, t("เจอภาพเสียที่รอยต่อ", "a fault at a join")); Checks.reopen(Checks.STRUCT, t("เจอภาพเสียที่รอยต่อ", "a fault at a join")) }
            if (bad.isNotEmpty() && n > 1 && !Prefs.bool("joinTs", false)) {
                Diag.count("check.rejoin_ts")
                if (!join(ctx, dir, n, place, a, way, uri, out, forceTs = true, lead = lead2)) return@coroutineScope false
                bad = decodeCheck(out, b, info.durMs)
                if (bad.isEmpty()) { Prefs.putBool("joinTs", true); Diag.count("learn.join_ts") }
            }
            if (bad.isNotEmpty() && way.tuned) {
                Diag.count("check.redo_media3")
                way = way.copy(tuned = false)
                onStage(Stage.ENCODE, 0f, t("บีบใหม่ด้วยค่ามาตรฐาน", "Making it again with standard settings"))
                if (!wholeAgain()) return@coroutineScope false
                if (!join(ctx, dir, n, place, a, way, uri, out, forceTs = Prefs.bool("joinTs", false), lead = lead2)) return@coroutineScope false
                bad = decodeCheck(out, spotsAt, info.durMs)
                if (bad.isEmpty()) { Chance.off("tunedOk"); Diag.count("learn.tuned_off_decode") }
            }
            if (bad.isNotEmpty()) { Diag.count("check.failed"); return@coroutineScope false }
            // 3.33: a short file has fewer than three pieces to learn from, so its kind was never learned and never put right
            // (since 3.28). Three places of the first files of a kind and size are measured here (a few seconds), then one file in
            // eight; one that came out far below its target is made once more with what it needs, the original waits for that
            suspend fun lookAtShort(): Boolean {
            if (target == 0L && plan.hdr == "" && plan.denoise == 0f && srcReadable && !uneven && !onePass && measured.size < 3 && pf.all { it == null } && !pvRan && shortScore == null && !hot() && Learn.askShort(plan.kind, minOf(plan.w, plan.h))) try {
                val d = info.durMs; val at = if (d < 8_000) listOf(0L to (d - 200).coerceIn(500, 4_000)) else (0 until 3).map { k -> (d * (2 * k + 1) / 6 - 1_000).coerceIn(0, d - 2_300) to 2_000L }
                var go = 0
                while (true) {
                    onStage(Stage.VERIFY, 0.3f, t("วัดความชัดเพื่อเรียนรู้", "Measuring to learn")); val tm = System.currentTimeMillis()
                    var sc = Quality.score(src, out.path, plan, d, emptyList(), at = at, q = over0.q()) ?: break
                    Diag.time("short.measure", System.currentTimeMillis() - tm); Diag.count("short.measured")
                    // the same moment and yet nothing alike: the measuring is wrong here, not the file
                    if (sc.places.any { it.second < 50 && sc.offs[it.first] == 0L }) { Diag.count("short.odd"); break }
                    if (testShortLow > 0) { val v = over0.q() - testShortLow; testShortLow = 0.0; sc = Quality.Score(v, v, v, v, sc.places) }
                    shortScore = sc; val miss = over0.q() - sc.learn
                    Diag.note("short", String.format(Locale.US, "%s %dp k %.2f: %.1f (lowest %.1f), target %d%s", plan.kind, minOf(plan.w, plan.h), plan.k, sc.mean, sc.min, over0.q(), if (go > 0) ", made again" else ""))
                    val most = (info.vBitrate * 0.85 / 1000).toInt().coerceAtLeast(60); val f = Math.pow(2.0, miss / 5).coerceIn(1.2, 2.2)
                    if (go == 0 && miss > 5 && j.crfs.any { it < most * 0.95 }) { go++; shortScore = null; Diag.count("short.made_again"); ai.add(t("ชัดน้อยกว่าที่ตั้งไว้มาก · บีบใหม่ให้ชัดขึ้น", "Well below the quality asked · made again with more bits"))
                        j = j.copy(crfs = j.crfs.map { (it * f).toInt().coerceAtMost(most) }); onStage(Stage.ENCODE, 0f, t("บีบใหม่ให้ชัดขึ้น", "Making it again, clearer"))
                        if (!wholeAgain() || !join(ctx, dir, n, place, a, way, uri, out, lead = lead2)) return false
                        continue }
                    break
                }
                kRatio = (0 until n).sumOf { len(it).toDouble() * j.crfs.getOrElse(it) { j.crf0 } } / (0 until n).sumOf { len(it).toDouble() * kb0.getOrElse(it) { j.crf0 } }.coerceAtLeast(1.0)
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "short") }
                return true
            }
            if (!lookAtShort()) return@coroutineScope false
            // 3.28: the sound against the original's before saving (three places, a second or two); wrong: made once more
            if (a != null && srcReadable && info.aMime != null) try { val ts = System.currentTimeMillis()
                fun off(l: Sound.Look?) = l != null && l.wrong * 2 > l.places
                val l1 = Sound.check(src, out.path, info.durMs); l1?.let { Diag.note("sound", it.text) }
                if (off(l1)) { Diag.count("sound.off"); File(dir, "audio.mka").delete(); val a2 = audio(src, plan, dir, info.aChannels, info.durMs)
                    if (a2 == null || !join(ctx, dir, n, place, a2, way, uri, out, lead = lead2)) return@coroutineScope false
                    val l2 = Sound.check(src, out.path, info.durMs); l2?.let { Diag.note("sound", "${l1?.text} -> ${it.text}") }
                    if (off(l2)) { soundOff = true; Diag.count("sound.still_off") } else { Diag.count("sound.fixed"); Care.did("sound"); ai.add(t("แก้เสียงให้ตรงต้นฉบับ", "Sound put right")) } }
                Diag.time("sound.file", System.currentTimeMillis() - ts)
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "sound.check") }
            // 3.34: the original is set to go for good: the new file is measured first at its beginning, middle and end. Until 3.33 only
            // the first quarter of an hour of a film was measured, and a film in one piece, most short ones and anything made while the
            // phone was hot not at all; the original went all the same. Not measured = the trash, not for good
            // 3.36: only for what is not made of pieces (or was made again as a whole just now); a minute at most
            suspend fun proveWhole() {
            if (!pvRan && over.dest() == Dest.REPLACE_DELETE && item.mediaId > 0 && allSeen && !soundOff && plan.hdr == "" && srcReadable) try {
                restWhileVeryHot("proof"); onStage(Stage.VERIFY, 0.4f, t("วัดความชัดก่อนลบต้นฉบับ", "Measuring before the original goes")); val tp = System.currentTimeMillis()
                val d = if (cutOut > 0) cutOut / 1000 else info.durMs
                val want = if (d < 8_000) listOf(0L to (d - 200).coerceIn(500, 4_000)) else (if (measured.size >= 3 || d < 1_200_000) listOf(1 / 6.0, 0.5, 5 / 6.0) else listOf(0.03, 0.25, 0.5, 0.75, 0.97)).mapNotNull { x ->
                    val at = (d * x).toLong(); val i = (0 until n).last { k -> b[k] / 1000 <= at }
                    // (a piece made with fewer frames, a still screen, cannot be measured: the nearest one that was not)
                    if (pf.getOrNull(i) == null) at - 1_000 else (0 until n).filter { k -> pf.getOrNull(k) == null }.minByOrNull { k -> kotlin.math.abs(k - i) }?.let { k -> (b[k] + len(k) / 2) / 1000 - 1_000 } }.map { x -> x.coerceIn(0, d - 2_300) to 2_000L }.distinct()
                var sc: Quality.Score? = null
                if (want.isNotEmpty() && testProof != "none") withTimeoutOrNull(60_000) { for (go in 0..1) { sc = Quality.score(src, out.path, plan, d, emptyList(), at = want, q = over0.q(), quick = true); if (sc != null) break } }
                // the same moment and yet nothing alike: the measuring is wrong here, not the file: as good as not measured
                sc?.let { s -> if (s.places.any { p -> p.second < 50 && s.offs[p.first] == 0L }) { Diag.count("proof.odd"); sc = null } }
                val first = sc; sc = sc?.let { Proof.heard(it, false, true) }; val lim = over0.q() - 8.0
                // a short one that reads low: made again with more bits, like a piece of a long one
                val s1 = sc
                if (s1 != null && s1.min < lim && n == 1 && !onePass && target == 0L && info.durMs < 240_000 && cutOut <= 0) {
                    val old = File(tmp, "old_out.mp4"); val r = Planner.codecFactor(way.mime) / Planner.codecFactor(plan.codec); val oldLen = File(dir, pieceName(0)).length(); val got = oldLen * 8_000.0 / durUs.coerceAtLeast(1)
                    val was = j.crfs.getOrElse(0) { j.crf0 }; val ask = maxOf(was * 1.5, got / r * 1.35).coerceAtMost(maxOf(info.vBitrate * 0.9 / 1000, 60.0)).toInt(); var v = "small"
                    if ((ask * r >= got * 1.15 || testProof.isNotEmpty()) && out.renameTo(old)) {
                        onStage(Stage.ENCODE, 0f, t("ไม่ชัดพอ · บีบใหม่ให้ชัดขึ้น", "Not clear enough · made again")); j = j.copy(crfs = listOf(ask))
                        val made = wholeAgain() && join(ctx, dir, n, place, a, way, uri, out, lead = lead2) && allSeen
                        val s2 = if (made) withTimeoutOrNull(60_000) { Quality.score(src, out.path, plan, d, emptyList(), at = want, q = over0.q(), quick = true) }?.let { Proof.heard(it, true, true) } else null
                        v = if (!made) "small" else if (s2 == null) "none" else Proof.verdict(s1.min, s2.min, oldLen, File(dir, pieceName(0)).length(), lim)
                        Diag.note("mend", (listOf(String.format(Locale.US, "short file: %.1f -> %.1f: %s", s1.min, s2?.min ?: -1.0, v)) + Diag.noteOf("mend").split(" | ").filter { it.isNotBlank() }).take(6).joinToString(" | "))
                        if (v == "ok" || v == "better") { sc = s2; old.delete() } else { out.delete(); old.renameTo(out); allSeen = true; whyKept = ""; if (v != "small") sc = null } }
                    Diag.count("mend.$v") }
                if (sc == null) { pvRan = true; pvUnsure.add(0) }
                proof = sc; Diag.time("proof", System.currentTimeMillis() - tp)
                Diag.count(if (sc == null) "proof.none" else if (sc!!.min < over0.q() - 8) "proof.low" else "proof.ok")
                Diag.note("proof", (listOf(sc?.let { s -> s.places.joinToString(" ") { p -> String.format(Locale.US, "%ds %.0f", p.first / 1000, p.second) } } ?: "not measured") + Diag.noteOf("proof").split(" | ").filter { it.isNotBlank() }).take(4).joinToString(" | "))
                if (sc == null) ai.add(t("วัดความชัดไม่ได้ · ต้นฉบับไปถังขยะแทนการลบถาวร", "Quality could not be measured · the original goes to the trash instead of being deleted"))
                // a film that had no measured pieces is learned from here (only when nothing had to be put in step first)
                else if (target == 0L && measured.size < 3 && shortScore == null && plan.denoise == 0f && pf.all { it == null } && first != null && first.offs.isEmpty()) shortScore = first
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "proof") }
            }
            proveWhole()
            true
        }
        if (!r && colourOff) return Outcome("failed", t("สีของไฟล์ใหม่ไม่ตรงต้นฉบับ · เก็บต้นฉบับไว้", "The new file's colours were off · original kept"), again = !safe)
        if (!r) return Outcome("failed", t("ชิปเครื่องบีบไฟล์นี้ไม่ได้", "The phone's encoder could not make this file"), again = !safe)
        if (piecesClean) Diag.count("nal.pieces_clean") else if (Checks.on(Checks.STRUCT)) cleanPs(out, onStage) else Diag.count("nal.skipped_off")
        onStage(Stage.VERIFY, 0.5f, "")
        val wantAudio = plan.audio != "none"
        // where its last picture has to be: the original's last frame, in the file's own time
        // (an original with edits of its own leaves frames out: Android's last frame says nothing then)
        val lastUs = if (frameTimes.isEmpty() || onePass || Clock.edits(src) > 1) -1L else frameTimes.max()
        val bySix = Complete.fault(out, lastUs, plan.fps ?: info.fps, plan.w.toDouble() / plan.h.coerceAtLeast(1))
        if (bySix != null) { Diag.count("verify.${bySix.substringBefore(' ')}"); Diag.note("verify", bySix); if (!safe) Care.did("whole")
            return Outcome("failed", t("ไฟล์ใหม่ไม่ครบเหมือนต้นฉบับ · เก็บต้นฉบับไว้", "The new file was not complete like its original · original kept"), again = !safe) }
        when (verify(out, info, wantAudio)) {
            "ok" -> {}
            "no_audio" -> { val had = hasSound(out); if (had && plan.audio == "opus") Chance.off("opusOk"); Diag.count(if (had) "verify.no_opus" else "verify.sound_missing")
                // the phone cannot read Opus in MP4: the source sound goes back in as AAC, picture untouched
                val fixed = File(tmp, "fix.mp4")
                val rr = Ff.run(listOf("-hide_banner", "-nostdin", "-y", "-i", out.path, "-i", src, "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy",
                    "-af", "aresample=async=1:first_pts=0", "-c:a", "aac", "-b:a", "${plan.aKbps * 3 / 2 + 16}k", "-map_metadata", "0", "-movflags", "+faststart", fixed.path), "remux_aac")
                if (!rr.ok || verify(fixed, info, true) != "ok") return Outcome("failed", t("ตรวจเสียงไม่ผ่าน", "Sound check failed"))
                // (3.33: this sound is compared with the original's too; it was taken on trust)
                if (srcReadable) try { Sound.check(src, fixed.path, info.durMs)?.let { l -> soundOff = l.wrong * 2 > l.places; Diag.note("sound", "made again as AAC: ${l.text}") } } catch (e: CancellationException) { throw e } catch (_: Throwable) { soundOff = true }
                out = fixed }
            else -> return Outcome("failed", t("ตรวจไฟล์ใหม่ไม่ผ่าน", "New file failed the check"), again = !safe)
        }
        if (out.length() >= info.size * 0.95) return Outcome("skipped", t("ไฟล์ใหม่ไม่เล็กลง เก็บไฟล์เดิมไว้", "New file isn't smaller; original kept"))
        onStage(Stage.SAVE, 0f, "")
        // 3.33: more than one sound track, or subtitles, are not carried over: such an original is never removed by the app
        val more = extraTracks(ctx, uri, plan.audio == "none")
        val outFp = Probe.fingerprintFile(out, info.durMs)
        val dest = save(ctx, out, info, over.dest(), item.id)
        // read the saved copy back: only a file that really landed counts as done (and may replace its original)
        val saved = try { Probe.read(ctx, dest) } catch (_: Throwable) { null }
        val savedFp = if (outFp.isEmpty()) "" else try { Probe.fingerprint(ctx, dest, out.length(), info.durMs) } catch (_: Throwable) { "" }
        if (saved == null || saved.size != out.length()) { Diag.note("save.readback", "${saved?.size} vs ${out.length()}"); remove(ctx, dest); savedDown(); return Outcome("failed", t("บันทึกไฟล์ใหม่ไม่สำเร็จ", "Saving the new file failed")) }
        val kbAsked = (plan.vBps * kRatio / 1000).toInt()
        // 3.28: made = done. Nothing is left to check, measure or repair afterwards
        // (3.36: a piece made again counts as it is now; one whose measuring says nothing does not count, its original goes to the trash at most)
        val lows = HashMap<Int, Double>(); if (pvRan || measuredEnd.size >= 3) measuredEnd.forEach { (k, v) -> lows[k] = v.second }
        if (pvRan) { pvUnsure.forEach { lows.remove(it) }; lows.putAll(pvLow) }
        val vm = listOfNotNull(lows.values.minOrNull() ?: if (pvRan || proof != null) null else shortScore?.min, proof?.min).minOrNull() ?: -2.0
        Prefs.putBool("proof_${item.id}", proof != null)
        if (target == 0L && plan.hdr == "") Quality.learn(item, item.fp, plan.copy(k = plan.k * kRatio), kbAsked, out.length(), b, measuredEnd)
        val sq = shortScore
        if (measuredEnd.size < 3 && sq != null) Quality.learnShort(item, item.fp, plan.copy(k = plan.k * kRatio), kbAsked, out.length(), sq)
        else if (measuredEnd.size < 3) { Prefs.putString("vavg_${item.id}", proof?.let { String.format(Locale.US, "%.1f", it.mean) } ?: ""); Prefs.putString("spots_${item.id}", "") }
        Prefs.putBool("unm_${item.id}", false)
        Prefs.putString("made_${item.id}", if (plan.crop != null || plan.fps != null) (plan.crop?.let { "${it.w}:${it.h}:${it.x}:${it.y}" } ?: ":::") + ":" + (plan.fps ?: "") else "")
        // every piece was seen to be right: only then may the app remove the original by itself (when that is asked for)
        // (the start and end of the saved copy read back differently: the original stays)
        val copyOff = savedFp != outFp; if (copyOff) Diag.count("save.copy_differs")
        Prefs.putString("why_${item.id}", if (soundOff) "sound" else if (copyOff) "doubt" else if (allSeen && more) "tracks" else whyKept)
        Prefs.putBool("warn_${item.id}", !allSeen || soundOff || more || copyOff); if (more) Diag.count("done.more_tracks")
        // what this phone could not do once and just did is back
        if (way.tuned) Chance.worked("tunedOk"); if (way.mime == MimeTypes.VIDEO_AV1) Chance.worked("av1hw"); if (plan.audio == "opus" && out.name == "out.mp4") Chance.worked("opusOk")
        when (plan.hdr) { "keep" -> Chance.worked("hdrEncOk"); "sdr" -> Chance.worked("glToneOk"); "sdr_mc" -> Chance.worked("mcToneOk") }
        Diag.count(if (allSeen) "done.all_seen" else "done.not_all_seen")
        val frames = info.durMs / 1000.0 * (plan.fps ?: info.fps)
        val held = heldMs() - held00; val wall = (System.currentTimeMillis() - t0 - held).coerceAtLeast(1); encMs = (encMs - held).coerceAtLeast(0)
        Diag.count("convert.ok.${Caps.name(way.mime)}"); Diag.time("convert.file", wall)
        if (joinMs >= 0) Checks.record(Checks.JOIN, joinMs, joinFound, wall)
        if (structRuns.get() > 0) Checks.record(Checks.STRUCT, structMs.get() / 2, structFound, wall)
        // real speed on this phone, last 5 files (numbers only)
        val line = String.format(Locale.US, "%dp→%dp %.0fs video in %.1fs = %.1fx (encode %.1fs, waited sound %.1fs, analysis %.1fs, %d part%s) · %.1f→%.1f MB, %d kbps (asked %d)",
            info.short, minOf(plan.w, plan.h), info.durMs / 1000.0, wall / 1000.0, info.durMs / wall.coerceAtLeast(1).toDouble(), encMs / 1000.0, waitAudio / 1000.0,
            waitAnalyze / 1000.0, n, if (n > 1) "s" else "", info.size / 1e6, out.length() / 1e6, (out.length() * 8 / info.durMs.coerceAtLeast(1)).toInt(), (plan.vBps * kRatio / 1000 + plan.aKbps).toInt())
        val ps = pstat.toSortedMap()
        if (ps.isNotEmpty()) Diag.note("pieces.last", ps.entries.joinToString(" · ") { (k, v) -> "${k + 1}: ${v.first}→${v.second}" + (if (v.third > 0) " q+${v.third}" else "") })
        // does a higher ceiling bring this chip closer to the bits asked? judged over 6+ pieces each way, then kept
        if (ps.values.any { it.third > 0 } && !Prefs.bool("qpBoostOff", false) && !Prefs.bool("qpBoostOk", false)) {
            fun add(key: String, l: List<Triple<Int, Int, Int>>) { if (l.isEmpty()) return
                Prefs.putLong("${key}_s", Prefs.long("${key}_s", 0) + (l.sumOf { it.second.toDouble() / it.first.coerceAtLeast(1) } * 1000).toLong()); Prefs.putInt("${key}_n", Prefs.int("${key}_n", 0) + l.size) }
            add("qpbA", ps.values.filter { it.third > 0 }); add("qpb0", ps.values.filter { it.third == 0 })
            val nA = Prefs.int("qpbA_n", 0); val n0 = Prefs.int("qpb0_n", 0)
            if (nA >= 6 && n0 >= 6) {
                val a = Prefs.long("qpbA_s", 0) / 1000.0 / nA; val z = Prefs.long("qpb0_s", 0) / 1000.0 / n0
                val works = a <= 1.10 || a < z * 0.92
                Prefs.putBool(if (works) "qpBoostOk" else "qpBoostOff", true); Diag.count(if (works) "qp.boost_kept" else "qp.boost_off")
                Diag.note("qp.boost_check", String.format(Locale.US, "made/asked with a higher ceiling %.2f · without %.2f -> %s", a, z, if (works) "kept" else "off (this chip has its own floor)"))
            }
        }
        val rl = rates.toList()
        val line2 = line + String.format(Locale.US, " · source %s %.0f fps %d kbps%s%s · %s%s%s",
            info.codecName, info.fps, (info.vBitrate / 1000).toInt(), if (info.hdr != 0) " HDR" else "", if (Probe.fragmented(info.path)) " in fragments" else "",
            if (lanesUsed) "$lanesK at once" else "1 at a time", if (Fast.aaDirs.remove(dir.path)) " · softened resize" else "",
            if (rl.size > 1) String.format(Locale.US, " · pieces %.1fx–%.1fx", rl.min(), rl.max()) else "") + " · heat $heat0→${heatNow()}, highest ${maxOf(peak, heat0)}" +
            (if (hotMs - hot00 >= 1000) ", rested ${(hotMs - hot00) / 1000} s for it" else "") + (if (pausedMs - paused00 >= 1000) " · paused ${(pausedMs - paused00) / 1000} s (not counted)" else "") +
            (if (held - (pausedMs - paused00) >= 1000) " · waited ${(held - (pausedMs - paused00)) / 1000} s (not counted)" else "")
        Diag.note("speed.files", (listOf(line2) + Diag.noteOf("speed.files").split(" | ").filter { it.isNotBlank() }).take(3).joinToString(" | "))
        val muted = info.aMime != null && plan.audio == "none"
        if (slow.isNotEmpty()) { val why = slow.values.groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
            ai.add(t("ช้ากว่าปกติ ${slow.size} ช่วง ($why)", "${slow.size} slow stretches ($why)")); Diag.count("slow.pieces", slow.size)
            Diag.note("slow.pieces", slow.toSortedMap().entries.joinToString(" · ") { "${it.key + 1}: ${it.value}" }) }
        Diag.note("extras", (listOf(String.format(Locale.US, "%s of %.0f s converting (%d parts)", extraSay, wall / 1000.0, n)) + Diag.noteOf("extras").split(" | ").filter { it.isNotBlank() }).take(3).joinToString(" | "))
        Prefs.putInt("seenFiles", Prefs.int("seenFiles", 0) + 1)
        Prefs.putString("ai_${item.id}", ai.joinToString(" · "))
        return Outcome("done", when { soundOff -> t("⚠ เสียงไม่ตรงต้นฉบับ · เก็บต้นฉบับไว้", "⚠ Sound off its original · original kept"); muted -> t("ตัดเสียงออก", "Sound removed"); target > 0 && out.length() > target -> t("ใหญ่กว่าขนาดที่ตั้งไว้เล็กน้อย", "Slightly over the size limit"); else -> "" },
            dest.toString(), out.length(), outFp, (out.length() * 8 / info.durMs.coerceAtLeast(1)).toInt(), vm, Caps.name(way.mime),
            saved.dw, saved.dh, info.dw, info.dh, info.codecName, outPx = plan.w.toDouble() * plan.h * frames, srcPx = info.w.toDouble() * info.h * info.fps * info.durMs / 1000.0,
            denoise = plan.denoise > 0f, muted = muted)
    }

    private fun tracks(ctx: Context, u: Uri): List<String> { val ex = MediaExtractor()
        return try { ex.setDataSource(ctx, u, null); (0 until ex.trackCount).mapNotNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME) } } catch (_: Throwable) { emptyList() } finally { ex.release() } }
    private fun hasSound(f: File) = tracks(appCtx, Uri.fromFile(f)).any { it.startsWith("audio/") }
    /** Does the original hold sound tracks beside the first, or subtitles? (What the new file leaves out without being asked.) */
    internal fun extraTracks(ctx: Context, u: Uri, noSound: Boolean): Boolean { val l = tracks(ctx, u)
        return (!noSound && l.count { it.startsWith("audio/") } > 1) || l.any { it.startsWith("text/") || it.contains("subrip") || it.contains("ttml") || it.contains("cea-") || it.contains("vobsub") || it.contains("pgs") } }

    /** The sound, once, by FFmpeg on the CPU: Opus (or AAC), or the original sound when it is already small. */
    internal suspend fun audio(src: String, p: Plan, dir: File, chans: Int = 2, durMs: Long = 0): File? {
        if (p.audio == "none" || src.isEmpty()) return null
        val f = File(dir, "audio.mka"); if (f.exists()) return f
        val part = File(dir, "audio.part")
        // two channels carrying the same sound (most phone clips of people talking): one channel at half the bits; a
        // calm talk is coded as speech. Checked on 30 s of the sound while the picture is being made (adds no time)
        val mono = p.audio == "opus" && chans >= 2 && nearMono(src, durMs)
        val speech = p.audio == "opus" && p.kind == "talk"
        if (mono) Diag.count("audio.mono"); if (speech) Diag.count("audio.speech")
        for (how in listOf(p.audio, "aac", "copy").distinct()) {
            // 3.26: a sound that starts later than the picture, or has gaps, keeps its time (silence goes in)
            val a = listOf("-hide_banner", "-nostdin", "-y", "-i", src, "-vn", "-sn", "-dn", "-map", "0:a:0") +
                (if (how == "copy") emptyList() else listOf("-af", "aresample=async=1:first_pts=0" + (if (testSoundMs > 0) ",adelay=$testSoundMs:all=1" else ""))) +
                (when (how) { "opus" -> listOf("-c:a", "libopus", "-b:a", "${if (mono) (p.aKbps / 2).coerceAtLeast(16) else p.aKbps}k", "-vbr", "on", "-compression_level", "6") +
                        (if (mono) listOf("-ac", "1") else emptyList()) + (if (speech) listOf("-application", "voip") else emptyList())
                    "aac" -> listOf("-c:a", "aac", "-b:a", "${if (p.audio == "aac") p.aKbps else p.aKbps * 3 / 2 + 16}k"); else -> listOf("-c:a", "copy") }) +
                listOf("-f", "matroska", part.path)
            val t0 = System.currentTimeMillis()
            testSoundMs = 0
            if (Ff.run(a, "audio_$how").ok && part.length() > 0 && part.renameTo(f)) {
                Diag.note("audio.speed", String.format(Locale.US, "%s %.0fx real time", how, (Probe.durMsOf(src) / (System.currentTimeMillis() - t0).coerceAtLeast(1).toDouble())))
                return f }
            part.delete(); Diag.count("audio.fail_$how")
        }
        return null
    }

    /** True when the two channels are (nearly) the same: the difference is 25 dB below the sum. */
    private suspend fun nearMono(src: String, durMs: Long): Boolean {
        val st = ((durMs - 30_000) / 2).coerceAtLeast(0) / 1000.0
        val r = Ff.run(listOf("-hide_banner", "-nostdin", "-ss", String.format(Locale.US, "%.1f", st), "-t", "30", "-i", src, "-vn", "-sn", "-dn", "-map", "0:a:0",
            "-af", "pan=stereo|c0=0.5*c0+0.5*c1|c1=0.5*c0-0.5*c1,astats=measure_overall=none:measure_perchannel=RMS_level", "-f", "null", "-"), "audio_mono", keepLines = 120)
        if (!r.ok) return false
        val lv = r.tail.lines().mapNotNull { l -> if (!l.contains("RMS level dB")) null else l.substringAfter(':').trim().let { v -> if (v.contains("inf")) -200.0 else v.toDoubleOrNull() } }
        if (lv.size < 2) return false
        val (mid, side) = lv[0] to lv[1]
        Diag.note("audio.channels", String.format(Locale.US, "sum %.1f dB · difference %.1f dB", mid, side))
        return mid > -60 && side - mid < -25
    }

    /** Codec set-up data of a piece (its parameter sets). Pieces with the same data can simply be put one after another. */
    private fun csd(f: File): String = try {
        val ex = MediaExtractor(); try { ex.setDataSource(f.path)
            val fm = (0 until ex.trackCount).map { ex.getTrackFormat(it) }.first { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            listOf("csd-0", "csd-1", "csd-2").joinToString("|") { k -> fm.getByteBuffer(k)?.let { bb -> val c = bb.duplicate(); val a = ByteArray(c.remaining()); c.get(a); a.joinToString("") { "%02x".format(it) } } ?: "" }
        } finally { ex.release() }
    } catch (_: Throwable) { "?" }

    /** "2023-12-01T10:10:10.000000Z" and "+13.7563+100.5018/" from the original, the only details kept. */
    private fun meta(ctx: Context, uri: Uri): Pair<String?, String?> {
        val mr = MediaMetadataRetriever()
        return try {
            mr.setDataSource(ctx, uri)
            val d = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)?.let { s ->
                try { val inF = SimpleDateFormat("yyyyMMdd'T'HHmmss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                    val dt = inF.parse(s) ?: return@let null
                    if (dt.time < 631152000000L) null else SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'000Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(dt)
                } catch (_: Throwable) { null } }
            d to mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION)?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) { null to null } finally { try { mr.release() } catch (_: Throwable) {} }
    }

    /**
     * Pieces in order + sound → one MP4, without re-encoding. Only the date and place of the original are kept (no other
     * tracks or tags). If the encoder wrote different set-up data into the pieces, they go through MPEG-TS so each piece
     * keeps its own (else the later pieces would decode wrongly).
     */
    internal suspend fun join(ctx: Context, dir: File, n: Int, bounds: List<Long>, audio: File?, way: Fast.Way, uri: Uri, out: File, forceTs: Boolean = Prefs.bool("joinTs", false), lead: Long = 0): Boolean {
        val ps = (0 until n).map { File(dir, pieceName(it)) }
        // forceTs: each piece carries its own codec set-up (MPEG-TS, in-band), the safest way to join
        val same = n == 1 || (!forceTs && ps.map { csd(it) }.distinct().size == 1)
        var tag: String? = if (way.mime == MimeTypes.VIDEO_H265) "hvc1" else null
        var files = ps
        if (!same && way.mime != MimeTypes.VIDEO_AV1) {
            Diag.count("join.via_ts")
            val bsf = if (way.mime == MimeTypes.VIDEO_H265) "hevc_mp4toannexb" else "h264_mp4toannexb"
            files = ps.mapIndexed { i, p -> File(dir, "piece_%03d.ts".format(Locale.US, i)).also { ts ->
                if (!Ff.run(listOf("-hide_banner", "-nostdin", "-y", "-i", p.path, "-map", "0:v:0", "-c", "copy", "-bsf:v", bsf, "-muxdelay", "0", "-muxpreload", "0", "-f", "mpegts", ts.path), "to_ts").ok) return false } }
            if (way.mime == MimeTypes.VIDEO_H265) tag = "hev1"
        }
        // each piece's exact length from the original's keyframe times: the encoder's files may leave the last frame's
        // length out, which would shift every later piece by a frame
        val shift = testShiftUs; testShiftUs = 0L
        val list = File(dir, "list.txt"); list.writeText(files.mapIndexed { i, f -> "file '" + f.name + "'" +
            (bounds.getOrNull(i + 1)?.let { e -> "\nduration " + String.format(Locale.US, "%.6f", (e - bounds[i] - (if (i == 0) lead - shift else 0L)) / 1e6) } ?: "") }.joinToString("\n") + "\n")
        val (date, loc) = meta(ctx, uri)
        val a = ArrayList<String>()
        a += listOf("-hide_banner", "-nostdin", "-y", "-f", "concat", "-safe", "0", "-i", list.path)
        if (audio != null) a += listOf("-i", audio.path)
        a += listOf("-map", "0:v:0"); if (audio != null) a += listOf("-map", "1:a:0")
        a += listOf("-c", "copy", "-map_metadata", "-1", "-map_chapters", "-1")
        // the original's first picture comes a little after its start: the first frame here is shown from the start and all
        // others keep their time (3.26; the whole first part came early)
        // the other way round (frames hidden in the original were made too): the first moments are passed over at once
        if (lead < 0) { val l = String.format(Locale.US, "%.6f", -lead / 1e6); fun g(x: String) = "if(lte($x,STARTPTS),$x,if(lt($x-STARTPTS,$l/TB),STARTPTS+($x-STARTPTS)*0.05,$x-$l*0.95/TB))"
            a += listOf("-bsf:v", "setts=pts='${g("PTS")}':dts='${g("DTS")}'") }
        if (lead > 0) { val l = String.format(Locale.US, "%.6f", lead / 1e6); a += listOf("-bsf:v", "setts=pts='if(gt(N,0),PTS+$l/TB,PTS)':dts='if(gt(N,0),DTS+$l/TB,DTS)'") }
        date?.let { a += listOf("-metadata", "creation_time=$it") }
        loc?.let { a += listOf("-metadata", "location=$it") }
        a += listOf("-metadata", "comment=MeConverter ${BuildConfig.VERSION_NAME}")
        tag?.let { a += listOf("-tag:v", it) }
        a += listOf("-movflags", "+faststart", out.path)
        out.delete()
        if (!Ff.run(a, "join").ok || !out.exists()) { Diag.count("join.fail"); return false }
        return true
    }

    /**
     * Decodes the new file at every join, from the join's own keyframe for [after] seconds (3.11: no run-up from the
     * keyframe before, which cost ~10 s a place on a 10-second keyframe spacing), four places at a time; a decoder
     * fault or a green frame counts. Returns the times (s) of faulty places.
     */
    suspend fun decodeCheck(out: File, bounds: List<Long>, durMs: Long, after: Double = 1.5, quiet: Boolean = false): List<Double> = coroutineScope {
        val t0 = System.currentTimeMillis()
        val starts = if (bounds.size > 1) bounds.drop(1).map { it / 1e6 + 0.05 } else listOf(0.0, durMs / 2000.0)
        val wins = starts.filter { it + 0.5 < durMs / 1000.0 }.map { it to after }
        val bad = java.util.Collections.synchronizedList(ArrayList<Double>())
        for (chunk in wins.chunked(4)) chunk.map { (st, len) -> async(Dispatchers.IO) { if (frameCheck(out, st, len) != 0) bad.add(st) } }.awaitAll()
        if (!quiet) Diag.time("check.decode", System.currentTimeMillis() - t0)
        if (bad.isNotEmpty() && !quiet) { Diag.count("check.bad_file")
            Diag.note("check.decode", "${bad.size} of ${wins.size} places faulty, at " + bad.sorted().take(8).joinToString(", ") { String.format(Locale.US, "%.0fs", it) } + " · $lastFault") }
        bad.toList()
    }

    /**
     * Green flashes (3.13): every frame decoded small (no deblocking, it only needs the colours) and its colour averages
     * compared with the frames just before and a little after. A frame far below both in U and V (towards green) is a
     * flash; a cut to a green scene stays low afterwards and is not. A frame with both near zero is always one.
     * Returns the flash times (s), or null when the file could not be read.
     */
    suspend fun flashes(f: File, step: String = "flash", ss: Double? = null, len: Double? = null): List<Double>? {
        val dir = File(appCtx.cacheDir, "flash").apply { mkdirs() }
        val tag = "${System.nanoTime()}"; val uf = File(dir, "$tag.u"); val vf = File(dir, "$tag.v")
        try {
            val a = arrayListOf("-hide_banner", "-nostdin", "-nostats", "-v", "error", "-skip_loop_filter", "all", "-flags2", "+fast")
            if (ss != null) a += listOf("-ss", String.format(Locale.US, "%.3f", ss))
            if (len != null) a += listOf("-t", String.format(Locale.US, "%.3f", len))
            a += listOf("-i", f.path, "-map", "0:v:0", "-vf", "scale=64:36,format=yuv420p,signalstats," +
                "metadata=print:key=lavfi.signalstats.UAVG:file=${uf.path},metadata=print:key=lavfi.signalstats.VAVG:file=${vf.path}", "-f", "null", "-")
            val r = Ff.run(a, step, keepLines = 10)
            if (!r.ok) return null
            fun read(x: File): List<Pair<Double, Double>> { val out = ArrayList<Pair<Double, Double>>(); var t = 0.0
                x.forEachLine { l -> if (l.startsWith("frame:")) t = l.substringAfter("pts_time:").trim().toDoubleOrNull() ?: t
                    else if (l.contains("AVG=")) l.substringAfter('=').toDoubleOrNull()?.let { out.add(t to it) } }
                return out }
            val u = read(uf); val v = read(vf); val n = minOf(u.size, v.size)
            fun med(l: List<Double>) = l.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
            val hits = ArrayList<Double>()
            for (k in 0 until n) {
                val uk = u[k].second; val vk = v[k].second
                if (uk < 64 && vk < 64) { hits.add(u[k].first); continue }
                if (k < 8 || k + 12 >= n) continue
                val ub = med((k - 8 until k).map { u[it].second }); val ua = med((k + 4..k + 12).map { u[it].second })
                val vb = med((k - 8 until k).map { v[it].second }); val va = med((k + 4..k + 12).map { v[it].second })
                if (ub - uk > 18 && ua - uk > 18 && vb - vk > 18 && va - vk > 18) hits.add(u[k].first)
            }
            if (hits.isNotEmpty()) lastFault = "${hits.size} flashes, at " + hits.take(5).joinToString(", ") { String.format(Locale.US, "%.1fs", it + (ss ?: 0.0)) }
            return hits.map { it + (ss ?: 0.0) }
        } finally { uf.delete(); vf.delete() }
    }

    /**
     * 3.14: parameter sets between the slices of a picture (green in FFmpeg-based players) taken out of the new file when
     * they are copies of the header's (no picture changes). Different ones cannot be taken out: noted, and the next
     * files use Media3's own encoder settings to see whether those avoid them.
     */
    private suspend fun cleanPs(out: File, onStage: (Stage, Float, String) -> Unit) {
        val t0 = System.currentTimeMillis()
        val rep = Nal.scan(out) ?: return
        Diag.time("nal.file", System.currentTimeMillis() - t0)
        if (!rep.hevc || rep.clean) { if (rep.hevc) Diag.count("nal.clean"); return }
        Diag.count("nal.mid_found"); Diag.note("nal", rep.text())
        if (rep.strippable) {
            onStage(Stage.VERIFY, 0.2f, t("แก้ไฟล์ให้เล่นได้ทุกแอป", "Making it play in every app"))
            val tmp = File(out.parentFile, "ps_" + out.name)
            val t1 = System.currentTimeMillis()
            if (Nal.strip(out, tmp)) { out.delete(); tmp.renameTo(out); Diag.count("nal.stripped"); Diag.time("nal.strip", System.currentTimeMillis() - t1) }
        } else { Diag.count("nal.mid_diff"); if (Chance.ok("tunedOk")) { Chance.off("tunedOk"); Diag.count("learn.tuned_off_ps") } }
    }

    @Volatile private var lastFault = ""
    /** A frame whose colour channels are both near zero: what a hardware encoder's broken output looks like (bright green). */
    private const val GREEN = "scale=64:36,format=yuv420p,signalstats,metadata=select:key=lavfi.signalstats.UAVG:value=64:function=less," +
        "metadata=select:key=lavfi.signalstats.VAVG:value=64:function=less,metadata=print:key=lavfi.signalstats.YAVG"
    /**
     * Decodes part of a file (or its keyframes only) and returns -1 for a decoder fault, else the number of green frames
     * (3.11 on the OnePlus 10T: a 2-minute part of a long video read VMAF 0 against its original; it decoded without an error).
     */
    suspend fun frameCheck(f: File, ss: Double? = null, len: Double? = null, keyOnly: Boolean = false, step: String = "check"): Int {
        val a = arrayListOf("-hide_banner", "-nostdin", "-nostats", "-v", "level+info")
        if (keyOnly) a += listOf("-skip_frame", "nokey")
        if (ss != null) a += listOf("-ss", String.format(Locale.US, "%.3f", ss))
        // read only this much (3.12: as an output limit it never came, since the green filter passes no normal frame,
        // and a 2-minute piece was decoded whole: 69 s a check on the OnePlus 10T)
        if (len != null) a += listOf("-t", String.format(Locale.US, "%.3f", len))
        a += listOf("-i", f.path)
        a += listOf("-map", "0:v:0", "-vf", GREEN, "-f", "null", "-")
        val r = Ff.run(a, step, keepLines = 40)
        val lines = r.tail.lines()
        val err = if (keyOnly) null else lines.firstOrNull { it.contains("[error]") || it.contains("[fatal]") }
        if ((!r.ok && !keyOnly) || err != null) { lastFault = (err ?: "exit ${r.code}").substringAfter("] ").take(120); return -1 }
        return lines.count { it.contains("] frame:") || it.contains("[info] frame:") }.also { if (it > 0) lastFault = "$it green frames" }
    }

    /** The new file must open, be as long as the original, keep its sound, and be decodable by this phone. */
    /** 3.26: is all of it there, to the end, in its shape? null = yes. */
    private object Complete {
        fun fault(f: File, lastUs: Long, fps: Float, shape: Double): String? {
            testVerify.takeIf { it.isNotEmpty() }?.let { testVerify = ""; return "$it (test)" }
            val i = try { Probe.read(appCtx, Uri.fromFile(f)) } catch (_: Throwable) { return "unreadable" }
            val sh = i.dw.toDouble() / i.dh.coerceAtLeast(1)
            if (shape > 0 && i.dh > 0 && kotlin.math.abs(sh / shape - 1) > 0.05) return String.format(Locale.US, "shape %.3f instead of %.3f", sh, shape)
            if (lastUs > 0) { val got = lastFrame(f); val one = (1_000_000 / fps.coerceAtLeast(1f)).toLong()
                if (got >= 0 && got < lastUs - 500_000 - one) return "length: last picture at ${got / 1000} ms instead of ${lastUs / 1000} ms" }
            return null
        }
        private fun lastFrame(f: File): Long { val ex = MediaExtractor()
            return try { ex.setDataSource(f.path); ex.selectTrack((0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true })
                ex.seekTo(Long.MAX_VALUE / 2, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); var m = -1L; while (ex.sampleTime >= 0) { m = maxOf(m, ex.sampleTime); if (!ex.advance()) break }; m
            } catch (_: Throwable) { -1L } finally { ex.release() } }
    }
    fun verify(f: File, src: Info, wantAudio: Boolean): String {
        if (!f.exists() || f.length() < 1000) return "bad"
        val ex = MediaExtractor(); var v: MediaFormat? = null; var a: MediaFormat? = null; var dur = 0L
        try {
            ex.setDataSource(f.path)
            for (i in 0 until ex.trackCount) { val fm = ex.getTrackFormat(i); val m = fm.getString(MediaFormat.KEY_MIME) ?: continue
                if (fm.containsKey(MediaFormat.KEY_DURATION)) dur = maxOf(dur, fm.getLong(MediaFormat.KEY_DURATION) / 1000)
                if (m.startsWith("video/") && v == null) v = fm else if (m.startsWith("audio/") && a == null) a = fm }
        } catch (_: Throwable) { return "bad" } finally { ex.release() }
        val vf = v ?: return "bad"
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        if (list.findDecoderForFormat(MediaFormat.createVideoFormat(vf.getString(MediaFormat.KEY_MIME)!!, vf.getInteger(MediaFormat.KEY_WIDTH), vf.getInteger(MediaFormat.KEY_HEIGHT))) == null) return "bad"
        if (src.aMime != null && wantAudio) {
            val af = a ?: return "no_audio"
            val probe = MediaFormat.createAudioFormat(af.getString(MediaFormat.KEY_MIME)!!, af.getInteger(MediaFormat.KEY_SAMPLE_RATE), af.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            if (list.findDecoderForFormat(probe) == null) return "no_audio"
        }
        if (src.durMs > 0 && kotlin.math.abs(dur - src.durMs) > 1500L + src.durMs * 3 / 1000) {
            Diag.note("verify.dur", "$dur vs ${src.durMs} · picture ${videoUs(f) / 1000} ms · sound ${a?.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }?.getLong(MediaFormat.KEY_DURATION)?.div(1000) ?: 0} ms"); return "bad" }
        val mr = MediaMetadataRetriever()
        try { mr.setDataSource(f.path); mr.getFrameAtTime(dur * 500, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.recycle() ?: return "bad" }
        catch (_: Throwable) { return "bad" } finally { try { mr.release() } catch (_: Throwable) {} }
        return "ok"
    }

    /** Puts the new file where the user chose. Returns its content address. */
    internal fun save(ctx: Context, f: File, info: Info, dest: Int = Dest.fromPrefs(), id: Long = 0L): Uri {
        val base = info.name.substringBeforeLast('.').removeSuffix("_mc")
        val name = "${base}_mc.mp4"
        val cr = ctx.contentResolver
        // "replace the original": the new file goes next to it (it takes the original's name once the original is deleted)
        val replace = dest >= Dest.REPLACE_TRASH && info.mediaId > 0 && info.relPath.isNotEmpty()
        if (dest == Dest.FOLDER && Prefs.tree.isNotEmpty()) { var doc: Uri? = null
            try {
                val tree = Uri.parse(Prefs.tree)
                val dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                doc = DocumentsContract.createDocument(cr, dir, "video/mp4", name) ?: throw IllegalStateException("createDocument")
                saving(id, doc)
                copyInto(cr, doc, f)
                if (testSaveFail) { testSaveFail = false; throw IllegalStateException("copy stopped (test)") }
                return doc
            } catch (e: Throwable) { CrashLog.record(e, "save.custom"); Diag.count("save.custom.fail")
                // 3.32: the half-copied file is not left in the user's folder (the new file goes to Movies/MeConverter instead)
                doc?.let { d -> try { if (DocumentsContract.deleteDocument(cr, d)) Diag.count("save.custom.half_removed") } catch (_: Throwable) {} } } }
        val mine = Environment.DIRECTORY_MOVIES + "/MeConverter/"
        val rel = if (replace) info.relPath else mine
        return try { insert(ctx, f, info, name, rel, id) } catch (e: Throwable) {
            // Android lets apps add videos only under DCIM, Movies and Pictures: anything else goes to Movies/MeConverter
            if (rel == mine) throw e; Diag.count("save.replace_fallback"); insert(ctx, f, info, name, mine, id) }
    }

    /** 3.33: written down to the storage before this returns: the original can go seconds later, and a phone that switched off
     *  just then would have had neither. */
    private fun copyInto(cr: android.content.ContentResolver, u: Uri, f: File) { cr.openFileDescriptor(u, "w")?.use { p -> java.io.FileOutputStream(p.fileDescriptor).use { o -> f.inputStream().use { it.copyTo(o, 1 shl 20) }; o.flush()
        try { p.fileDescriptor.sync() } catch (_: Throwable) { Diag.count("save.no_sync") } } } ?: throw IllegalStateException("open") }

    internal fun insert(ctx: Context, f: File, info: Info, name: String, rel: String, id: Long = 0L): Uri {
        val cr = ctx.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, rel); put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (info.dateTaken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, info.dateTaken)
        }
        val col = if (Build.VERSION.SDK_INT >= 29) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val u = cr.insert(col, cv) ?: throw IllegalStateException("insert")
        saving(id, u)
        try {
            copyInto(cr, u, f)
            cr.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) { try { cr.delete(u, null, null) } catch (_: Throwable) {}; throw e }
        return u
    }
}
