package com.goonightza.meconverter.engine

import android.content.Context
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.goonightza.meconverter.core.NativeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/** Fast mode: the phone's own HEVC encoder chip through Media3. Seconds to minutes, larger files than AV1. */
object Fast {
    suspend fun encode(ctx: Context, info: Info, p: Plan, out: File, onP: (Float) -> Unit) {
        try { once(ctx, info, p, out, onP, toneMap = false) }
        catch (e: ExportException) {
            // some phones cannot encode HDR: try again turned into normal (SDR) colours
            if (info.hdr == 0) throw e
            out.delete(); once(ctx, info, p, out, onP, toneMap = true)
        }
    }

    private suspend fun once(ctx: Context, info: Info, p: Plan, out: File, onP: (Float) -> Unit, toneMap: Boolean) = withContext(Dispatchers.Main) {
        NativeStep.run("encode_hw") {
            val fx = ArrayList<Effect>()
            fx.add(Presentation.createForWidthAndHeight(p.w, p.h, Presentation.LAYOUT_SCALE_TO_FIT))
            p.fps?.let { fx.add(FrameDropEffect.createDefaultFrameDropEffect(it)) }
            val em = EditedMediaItem.Builder(MediaItem.fromUri(info.uri)).setEffects(Effects(emptyList(), fx)).build()
            val enc = DefaultEncoderFactory.Builder(ctx.applicationContext)
                .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(p.hevcBps.toInt()).build())
                .setEnableFallback(true).build()
            val done = CompletableDeferred<Unit>()
            val tr = Transformer.Builder(ctx.applicationContext).setVideoMimeType(MimeTypes.VIDEO_H265).setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setEncoderFactory(enc).addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) { done.complete(Unit) }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) { done.completeExceptionally(exportException) }
                }).build()
            if (toneMap) tr.start(Composition.Builder(EditedMediaItemSequence(em)).setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build(), out.path)
            else tr.start(em, out.path)
            try {
                val ph = ProgressHolder()
                while (!done.isCompleted) { if (tr.getProgress(ph) == Transformer.PROGRESS_STATE_AVAILABLE) onP(ph.progress / 100f); delay(400) }
                done.await()
            } catch (e: CancellationException) { tr.cancel(); throw e }
        }
    }
}
