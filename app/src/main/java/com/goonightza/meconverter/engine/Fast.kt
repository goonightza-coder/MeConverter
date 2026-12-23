package com.goonightza.meconverter.engine

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import androidx.media3.common.ColorInfo
import androidx.media3.common.Effect
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.effect.Crop
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Codec
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultCodec
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.NativeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/** Thrown when the user pauses in the middle of a piece: the piece is made again from its start on resume. */
class PausedEx : Exception("paused")

/**
 * The phone's own encoder chip, through Media3. The picture goes decoder chip → GPU (drop frames, cut bars, resize,
 * noise filter, all in one pass) → encoder chip. The decoder and encoder are asked to run as fast as they can, not at
 * playback speed.
 */
object Fast {
    /** Finest quantiser the chip may use (own encoder settings). */
    const val QP_MIN = 18
    /** Coarsest quantiser for any frame / for keyframes (own encoder settings). */
    const val QP_MAX = 40
    const val QP_I_MAX = 34
    /** One way to encode: a codec, with or without the app's own encoder settings (B-frames, keyframe gap, frame rate). */
    data class Way(val mime: String, val tuned: Boolean) {
        fun enc() = "$mime|$tuned"
        companion object { fun dec(s: String) = s.split('|').let { Way(it[0], it.getOrNull(1) == "true") } }
    }

    /** Ways to try, best first. A file that one way cannot make is tried the next way instead of being skipped. */
    fun ways(codec: String): List<Way> {
        val l = ArrayList<Way>()
        val tunedOk = com.goonightza.meconverter.core.Prefs.bool("tunedOk", true)
        fun add(m: String, tuned: Boolean) { if (Caps.encoder(m) != null && l.none { it.mime == m && it.tuned == tuned }) l.add(Way(m, tuned)) }
        if (tunedOk) add(codec, true); add(codec, false)
        if (codec == MimeTypes.VIDEO_AV1) { if (tunedOk) add(MimeTypes.VIDEO_H265, true); add(MimeTypes.VIDEO_H265, false) }
        add(MimeTypes.VIDEO_H264, false)
        return l
    }

    /**
     * One whole input (the video, or one piece of it cut at keyframes), picture only, to out. bps = bits per second.
     * Pieces are cut beforehand instead of clipped here: clipping between keyframes lost frames at the piece edges.
     */
    /** Softening before a reduction that is not a clean half (off only in the emulator test's comparison). */
    @Volatile var antiAlias = true
    /** Emulator test only: the next piece looks as if the chip had stopped. */
    @Volatile var testStill = false
    @Volatile var testDropMs = 0L
    /** Work folders of files whose pieces were resized with softening (shown in each file's speed note). */
    val aaDirs: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Encoder priority: 1 (as fast as possible) or 0 (realtime), whichever this phone's own test found faster. */
    fun prio(): Int = com.goonightza.meconverter.core.Prefs.int("encPrio", 1)
    /** Seconds between keyframes (10, or what this phone's own test chose; see Experiment). */
    fun gopS(): Float = com.goonightza.meconverter.core.Prefs.int("gopS", 10).toFloat()
    /** B-frames between reference frames (2, or what this phone's own test chose; see Experiment). */
    fun bFrames(): Int = com.goonightza.meconverter.core.Prefs.int("bFrames", 2)
    /** QP floor/ceiling offsets this phone's own size tests chose (3.21; see Experiment), or the ones being tried. */
    @Volatile var qpMinTry: Int? = null
    @Volatile var qpMaxTry: Int? = null
    fun qpMinAdd() = qpMinTry ?: com.goonightza.meconverter.core.Prefs.int("qpMinAdd", 0)
    fun qpMaxAdd() = qpMaxTry ?: com.goonightza.meconverter.core.Prefs.int("qpMaxAdd", 0)
    suspend fun piece(ctx: Context, input: android.net.Uri, info: Info, p: Plan, way: Way, bps: Long, out: File, gop: Float = gopS(), bf: Int = bFrames(), qpExtra: Int = 0, prio: Int = prio(), drop: Long = 0L, onP: (Float) -> Unit) = withContext(Dispatchers.Main) {
        NativeStep.run("encode_hw") {
            val fx = ArrayList<Effect>()
            // drop frames first: fewer frames for everything after it
            p.fps?.let { fx.add(FrameDropEffect.createDefaultFrameDropEffect(it)) }
            p.crop?.let { c -> val W = info.dw.toFloat(); val H = info.dh.toFloat()
                fx.add(Crop(c.x / W * 2 - 1, (c.x + c.w) / W * 2 - 1, 1 - (c.y + c.h) / H * 2, 1 - c.y / H * 2)) }
            // big reductions in halves first: one GPU step samples only 2×2 source pixels per new pixel, so going straight
            // from 4K to 480p skipped most pixels (jagged edges, shimmer; 2.0 measured VMAF 85 at 480p). Each half
            // step averages 2×2 pixels exactly, which is cheap on the GPU.
            var cw = p.crop?.w ?: info.dw; var ch = p.crop?.h ?: info.dh
            while (cw > p.w * 2 + 2 && ch > p.h * 2 + 2) {
                cw = cw / 2 / 2 * 2; ch = ch / 2 / 2 * 2
                fx.add(Presentation.createForWidthAndHeight(cw, ch, Presentation.LAYOUT_SCALE_TO_FIT))
            }
            // a reduction that is not a clean half: made by the softening resize itself (no extra pass at full size)
            val aa = antiAlias && p.hdr != "keep" && (AntiAlias.needed(cw, p.w) || AntiAlias.needed(ch, p.h))
            if (aa) { fx.add(AntiAlias(p.w, p.h)); out.parentFile?.path?.let { aaDirs.add(it) } }
            else fx.add(Presentation.createForWidthAndHeight(p.w, p.h, Presentation.LAYOUT_SCALE_TO_FIT))
            if (p.denoise > 0f && p.hdr == "") fx.add(Denoise(p.denoise))
            // Emulator test only: a chip that gives nothing for the first moments after a jump
            val mi = if (drop > 0) MediaItem.Builder().setUri(input).setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(drop).build()).build() else MediaItem.fromUri(input)
            val em = EditedMediaItem.Builder(mi).setRemoveAudio(true).setEffects(Effects(emptyList(), fx)).build()
            val enc = Enc(ctx, bps.toInt().coerceAtLeast(100_000), p.fps ?: info.fps, way.tuned, gop, bf, capQ = p.target == 0L, qpExtra = qpExtra, prio = prio)
            val dec = DefaultDecoderFactory.Builder(ctx.applicationContext).setShouldConfigureOperatingRate(true).setEnableDecoderFallback(true).build()
            val done = CompletableDeferred<Unit>()
            val tr = Transformer.Builder(ctx.applicationContext).setVideoMimeType(way.mime).setEncoderFactory(enc)
                .setAssetLoaderFactory(DefaultAssetLoaderFactory(ctx.applicationContext, dec, Clock.DEFAULT))
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) { done.complete(Unit) }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) { done.completeExceptionally(exportException) }
                }).build()
            val comp = Composition.Builder(EditedMediaItemSequence(em))
                .setHdrMode(when (p.hdr) { "sdr" -> Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL; "sdr_mc" -> Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
                    "sdr_raw" -> Composition.HDR_MODE_EXPERIMENTAL_FORCE_INTERPRET_HDR_AS_SDR; else -> Composition.HDR_MODE_KEEP_HDR }).build()
            out.delete()
            val t0 = System.currentTimeMillis()
            tr.start(comp, out.path)
            try {
                val ph = ProgressHolder(); var seen = -1; var seenLen = -1L; var still = 0
                while (!done.isCompleted) {
                    if (Jobs.paused) { tr.cancel(); out.delete(); throw PausedEx() }
                    if (tr.getProgress(ph) == Transformer.PROGRESS_STATE_AVAILABLE) onP(ph.progress / 100f)
                    // 3.25: no step forward for a minute of its own time (Media3 notices most such cases after 10 s): given up
                    // (a very long video in one piece can stay at the same percent for long: then the growing file counts)
                    val len = out.length()
                    if ((ph.progress != seen || len != seenLen) && !testStill) { seen = ph.progress; seenLen = len; still = 0 } else if (++still > (if (testStill) 6 else 240)) { testStill = false; Diag.count("chip.stood_still"); throw IllegalStateException("stood still at ${ph.progress} %") }
                    delay(250)
                }
                done.await()
                Diag.time("encode.piece", System.currentTimeMillis() - t0)
                Diag.note("encoder", "${enc.used} ${Caps.name(way.mime)}${if (enc.tunedUsed) " tuned" else ""}")
            } catch (e: CancellationException) { tr.cancel(); throw e }
            catch (e: IllegalStateException) { try { tr.cancel() } catch (_: Throwable) {}; throw e }
        }
    }

    /**
     * Encoder settings Media3 does not offer: B-frames (smaller files at the same quality on chips that support them),
     * a keyframe every 10 s, and the real output frame rate (after dropping frames) so the chip spreads the bits
     * right. Falls back to Media3's own settings if the chip does not accept these.
     */
    private class Enc(private val ctx: Context, private val bps: Int, private val fps: Float, private val tuned: Boolean, private val gop: Float, private val bf: Int, private val capQ: Boolean = true, private val qpExtra: Int = 0, private val prio: Int = 1) : Codec.EncoderFactory {
        private val def = DefaultEncoderFactory.Builder(ctx.applicationContext)
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bps).setiFrameIntervalSeconds(gop).build())
            .setEnableFallback(true).build()
        var used = ""; var tunedUsed = false
        override fun createForAudioEncoding(format: Format): Codec = def.createForAudioEncoding(format)
        override fun createForVideoEncoding(format: Format): Codec {
            // 3.12: the codec set-up is no longer repeated at every keyframe (3.7 added it as a guess; on the OnePlus 10T
            // FFmpeg then read "PPS changed between slices" in every piece). MP4 carries it once, in the file's header.
            if (tuned) try { return own(format, prepend = false) } catch (e: Throwable) {
                Diag.count("enc.tuned_refused"); CrashLog.note("encoder tuned refused", e.toString()) }
            val c = def.createForVideoEncoding(format); used = c.name; return c
        }
        override fun videoNeedsEncoding() = true
        override fun audioNeedsEncoding() = false

        private fun own(format: Format, prepend: Boolean = true): Codec {
            val mime = format.sampleMimeType ?: throw IllegalStateException("no type")
            if (ColorInfo.isTransferHdr(format.colorInfo)) throw IllegalStateException("hdr: Media3 settings")
            val e = Caps.encoder(mime) ?: throw IllegalStateException("no encoder")
            val vc = e.info.getCapabilitiesForType(mime).videoCapabilities
            if (!vc.isSizeSupported(format.width, format.height)) throw IllegalStateException("size ${format.width}x${format.height}")
            val f = format.buildUpon().setAverageBitrate(bps).setPeakBitrate(Format.NO_VALUE).setFrameRate(fps).build()
            val mf = MediaFormatUtil.createMediaFormatFromFormat(f)
            mf.setInteger(MediaFormat.KEY_BIT_RATE, bps)
            val ec = e.info.getCapabilitiesForType(mime).encoderCapabilities
            // a size limit (sharing): constant bitrate, which keeps to the bits asked; otherwise variable (better quality)
            if (!capQ && ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) mf.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            else if (ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) mf.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            mf.setInteger(MediaFormat.KEY_FRAME_RATE, fps.roundToInt().coerceAtLeast(1))
            mf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            mf.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, gop)
            // the codec set-up repeated at every keyframe: a player starting anywhere (or after a join) can always decode
            if (prepend) mf.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            mf.setInteger(MediaFormat.KEY_MAX_B_FRAMES, bf)
            // no finer than QP 18 (HEVC/H.264 scale): below that the chip spends bits on detail nobody sees on a phone,
            // mostly in easy, still scenes. Chips that do not take it ignore it.
            if (Build.VERSION.SDK_INT >= 31 && mime != androidx.media3.common.MimeTypes.VIDEO_AV1 && capQ) {
                mf.setInteger(MediaFormat.KEY_VIDEO_QP_MIN, QP_MIN + qpMinAdd())
                // ceilings too: a new encoder session starts coarse until its rate control settles (2.4 on the
                // OnePlus 10T: the first seconds scored 83.9, the rest 99+). Keyframes may be no coarser than 34.
                // few bits for the picture: a higher ceiling, or the chip cannot get down to the bits asked (2.9 on the
                // OnePlus 10T, 480p: asked 363 kbps, made 439). Quality is watched by the measuring instead.
                val bpp = bps.toDouble() / (format.width.toDouble() * format.height * fps.coerceAtLeast(1f))
                // hardware chips only: Android's software encoder (emulator test) made a size-limited file bigger with it
                val qMax = (if (e.info.isHardwareAccelerated) qpExtra + qpMaxAdd() else 0) + when { !e.info.isHardwareAccelerated || format.width <= 0 || format.height <= 0 -> QP_MAX; bpp < 0.035 -> QP_MAX + 4; bpp < 0.05 -> QP_MAX + 2; else -> QP_MAX }
                mf.setInteger(MediaFormat.KEY_VIDEO_QP_MAX, qMax.coerceAtMost(51)); mf.setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, (QP_I_MAX + (qMax - QP_MAX)).coerceAtMost(51))
            }
            // full speed, not playback speed (same values Media3 uses)
            mf.setInteger(MediaFormat.KEY_PRIORITY, prio)
            mf.setInteger(MediaFormat.KEY_OPERATING_RATE, if (Build.VERSION.SDK_INT in 31..34 && Build.SOC_MODEL in setOf("SM8550", "SM7450", "SM6450")) 1000 else Int.MAX_VALUE)
            val c = DefaultCodec(ctx.applicationContext, f, mf, e.info.name, false, null)
            used = e.info.name; tunedUsed = true
            return c
        }
    }
}
