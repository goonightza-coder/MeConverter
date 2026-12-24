package com.goonightza.meconverter.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import com.goonightza.meconverter.core.appCtx
import java.io.File
import java.security.MessageDigest

/** What a video is: from Android's own media reader (no FFmpeg needed, fast). */
data class Info(
    val uri: Uri, val path: String, val name: String, val size: Long, val durMs: Long,
    val w: Int, val h: Int, val rot: Int, val fps: Float, val vMime: String, val vBitrate: Long,
    val aMime: String?, val aChannels: Int, val aBitrate: Long, val aTracks: Int,
    /** 0 = SDR, 6 = HDR10 (PQ), 7 = HLG */
    val hdr: Int, val mediaId: Long, val relPath: String, val dateTaken: Long,
    /** How wide a stored pixel is shown against its height (1 = square, as nearly always; 1.42 on a wide DVD film). */
    val par: Float = 1f,
) {
    // 3.33: pixels that are not square are shown stretched: the chip's picture already was, but the new file's size was planned from
    // the stored one, so such a film came out squeezed between black bars (the looks called it faulty and kept the original)
    private val sw get() = if (par > 1f) Math.round(w * par) else w
    private val sh get() = if (par < 1f) Math.round(h / par) else h
    /** Width and height as shown (pixel shape and rotation applied). */
    val dw get() = if (rot == 90 || rot == 270) sh else sw
    val dh get() = if (rot == 90 || rot == 270) sw else sh
    val short get() = minOf(dw, dh)
    /** Bits per pixel per frame of the video track. */
    val bpp: Double get() = if (w * h > 0 && fps > 0) vBitrate.toDouble() / (w.toDouble() * h * fps) else 0.0
    /** Same number scaled to what H.264 would need (newer codecs need fewer bits for the same picture). */
    val bppH264: Double get() = bpp / when {
        vMime.contains("av01") -> 0.5; vMime.contains("hevc") -> 0.65; vMime.contains("vp9") -> 0.6; else -> 1.0 }
    val codecName get() = when { vMime.contains("av01") -> "AV1"; vMime.contains("hevc") -> "HEVC"; vMime.contains("avc") -> "H.264"; vMime.contains("vp9") -> "VP9"; else -> vMime.substringAfter('/').uppercase() }
}

object Probe {
    private val fragCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    /**
     * A .mp4 in fragments (most downloads: short parts one after another, no index of the whole file at the start).
     * Android's readers have to walk such a file from the beginning to reach a point in it; FFmpeg does not.
     * Read from the top-level box headers only (a few bytes each).
     */
    /** Length from FFmpeg (ms), 0 if unknown. */
    suspend fun ffDurMs(path: String): Long {
        val r = Ff.run(listOf("-hide_banner", "-nostdin", "-i", path), "probe", keepLines = 40)
        val m = Regex("Duration: (\\d+):(\\d+):(\\d+)\\.(\\d+)").find(r.tail) ?: return 0
        val (h, mi, se, f) = m.destructured
        return ((h.toLong() * 3600 + mi.toLong() * 60 + se.toLong()) * 1000 + f.padEnd(3, '0').take(3).toLong())
    }

    fun fragmented(path: String): Boolean {
        if (path.isEmpty()) return false
        return fragCache.getOrPut(path) {
            try { java.io.RandomAccessFile(path, "r").use { f ->
                var pos = 0L; val len = f.length(); var n = 0; var res = false
                while (pos + 8 <= len && n++ < 64) {
                    f.seek(pos); var size = f.readInt().toLong() and 0xffffffffL
                    val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
                    if (type == "moof") { res = true; break }
                    if (size == 1L) size = f.readLong() else if (size == 0L) break
                    if (size < 8) break
                    pos += size
                }
                res } } catch (_: Throwable) { false }
        }
    }

    @Suppress("DEPRECATION")
    fun read(ctx: Context, uri: Uri): Info {
        var name = "video"; var size = 0L; var path = ""; var mediaId = -1L; var rel = ""; var taken = 0L
        try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    fun s(col: String) = c.getColumnIndex(col).takeIf { it >= 0 }?.let { c.getString(it) }
                    fun l(col: String) = c.getColumnIndex(col).takeIf { it >= 0 }?.let { c.getLong(it) }
                    name = s(MediaStore.MediaColumns.DISPLAY_NAME) ?: name; size = l(MediaStore.MediaColumns.SIZE) ?: 0
                    path = s(MediaStore.MediaColumns.DATA) ?: ""
                    rel = s(MediaStore.MediaColumns.RELATIVE_PATH) ?: ""; taken = l(MediaStore.MediaColumns.DATE_TAKEN) ?: 0
                    if (uri.authority == MediaStore.AUTHORITY) mediaId = l(MediaStore.MediaColumns._ID) ?: -1
                }
            }
        } catch (_: Throwable) {}
        if (uri.scheme == "file") { val f = File(uri.path!!); name = f.name; size = f.length(); path = f.path }
        // the media list can report 0 for a file that was just written: ask the file itself
        if (size <= 0) size = try { ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L } catch (_: Throwable) { 0L }
        val ex = MediaExtractor()
        var w = 0; var h = 0; var rot = 0; var fps = 0f; var vMime = ""; var vBr = 0L; var aMime: String? = null; var aCh = 0; var aBr = 0L; var aN = 0; var hdr = 0; var durUs = 0L; var par = 1f
        try {
            ex.setDataSource(ctx, uri, null)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i); val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (f.containsKey(MediaFormat.KEY_DURATION)) durUs = maxOf(durUs, f.getLong(MediaFormat.KEY_DURATION))
                if (mime.startsWith("video/") && vMime.isEmpty()) {
                    vMime = mime; w = f.getInteger(MediaFormat.KEY_WIDTH); h = f.getInteger(MediaFormat.KEY_HEIGHT)
                    // ("sar-width", "sar-height": the names have constants only from Android 11 on)
                    try { val a = if (f.containsKey("sar-width")) f.getInteger("sar-width") else 0; val b = if (f.containsKey("sar-height")) f.getInteger("sar-height") else 0
                        if (a > 0 && b > 0) (a.toFloat() / b).let { if (it in 0.3f..3.5f) par = it } } catch (_: Throwable) {}
                    if (f.containsKey(MediaFormat.KEY_ROTATION)) rot = f.getInteger(MediaFormat.KEY_ROTATION)
                    if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) fps = try { f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() } catch (_: Throwable) { f.getFloat(MediaFormat.KEY_FRAME_RATE) }
                    if (f.containsKey(MediaFormat.KEY_BIT_RATE)) vBr = f.getInteger(MediaFormat.KEY_BIT_RATE).toLong()
                    if (f.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) { val tr = f.getInteger(MediaFormat.KEY_COLOR_TRANSFER); if (tr == MediaFormat.COLOR_TRANSFER_ST2084 || tr == MediaFormat.COLOR_TRANSFER_HLG) hdr = tr }
                } else if (mime.startsWith("audio/")) {
                    aN++; if (aMime == null) { aMime = mime; if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) aCh = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (f.containsKey(MediaFormat.KEY_BIT_RATE)) aBr = f.getInteger(MediaFormat.KEY_BIT_RATE).toLong() }
                }
            }
        } finally { ex.release() }
        if (vMime.isEmpty()) throw IllegalStateException("no video track")
        val mr = MediaMetadataRetriever()
        try {
            mr.setDataSource(ctx, uri)
            val d = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            if (d != null && d > 0) durUs = d * 1000
            if (fps <= 0f) {
                val frames = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull() ?: 0
                if (frames > 0 && durUs > 0) fps = (frames * 1e6 / durUs).toFloat()
            }
            if (vBr <= 0) {
                val total = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0
                vBr = if (total > 0) (total - (if (aBr > 0) aBr else if (aMime != null) 128_000L else 0L)).coerceAtLeast(total / 2) else 0
            }
            if (rot == 0) rot = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Throwable) {} finally { try { mr.release() } catch (_: Throwable) {} }
        if (fps <= 0f || fps > 1000f) fps = 30f
        val durMs = durUs / 1000
        if (vBr <= 0 && durMs > 0 && size > 0) vBr = (size * 8 * 1000 / durMs) - (if (aMime != null) 128_000L else 0L)
        return Info(uri, path, name, size, durMs, w, h, rot, fps, vMime, vBr, aMime, aCh, aBr, aN, hdr, mediaId, rel, taken, par)
    }

    /** Fingerprint: size + SHA-1 of the first and last 64 KB. Same video under another name or folder = same fingerprint. */
    fun fingerprint(ctx: Context, uri: Uri, size: Long, durMs: Long): String {
        val md = MessageDigest.getInstance("SHA-1"); val buf = ByteArray(65536)
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).use { ins ->
                val ch = ins.channel; val n = ch.read(java.nio.ByteBuffer.wrap(buf)); if (n > 0) md.update(buf, 0, n)
                if (size > 2 * buf.size) { ch.position(size - buf.size); val m = ch.read(java.nio.ByteBuffer.wrap(buf)); if (m > 0) md.update(buf, 0, m) }
            }
        } ?: throw IllegalStateException("cannot open")
        val hex = md.digest().joinToString("") { "%02x".format(it) }.take(16)
        return "$size:$hex"
    }
    /** Length of a file in ms (0 if unknown), for speed numbers only. */
    fun durMsOf(path: String): Long { val mr = MediaMetadataRetriever(); return try { mr.setDataSource(path); mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0 } catch (_: Throwable) { 0 } finally { try { mr.release() } catch (_: Throwable) {} } }
    fun fingerprintFile(f: File, durMs: Long): String = fingerprint(appCtx, Uri.fromFile(f), f.length(), durMs)
}
