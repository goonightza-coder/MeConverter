package com.goonightza.meconverter.engine

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import androidx.media3.common.MimeTypes
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs

/**
 * What this phone's video chips can do, read once from Android's codec list: which encoders exist, which are real
 * hardware, and the biggest picture each takes. The app uses the best one the phone has: AV1 chip > HEVC chip > H.264 chip.
 */
object Caps {
    class Enc(val info: MediaCodecInfo, val mime: String, val hw: Boolean, val maxW: Int, val maxH: Int)

    val all: List<Enc> by lazy {
        val out = ArrayList<Enc>()
        try {
            for (ci in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
                if (!ci.isEncoder || ci.isAlias) continue
                for (t in ci.supportedTypes) {
                    if (!t.startsWith("video/")) continue
                    val vc = try { ci.getCapabilitiesForType(t).videoCapabilities } catch (_: Throwable) { null } ?: continue
                    out.add(Enc(ci, t, ci.isHardwareAccelerated && !ci.isSoftwareOnly, vc.supportedWidths.upper, vc.supportedHeights.upper))
                }
            }
        } catch (_: Throwable) {}
        out
    }

    /** The encoder to use for a type: hardware first, in the phone's own order. */
    fun encoder(mime: String): Enc? = all.filter { it.mime == mime }.let { l -> l.firstOrNull { it.hw } ?: l.firstOrNull() }
    fun hw(mime: String) = all.any { it.mime == mime && it.hw }

    /** AV1 needs Android 14 to be written into MP4 by the phone itself. */
    fun av1Usable() = Build.VERSION.SDK_INT >= 34 && hw(MimeTypes.VIDEO_AV1) && Prefs.bool("av1hw", true)

    /** The codec for new files on this phone. */
    fun best(): String = when {
        av1Usable() -> MimeTypes.VIDEO_AV1
        encoder(MimeTypes.VIDEO_H265) != null && Prefs.bool("hevcOk", true) -> MimeTypes.VIDEO_H265
        else -> MimeTypes.VIDEO_H264
    }

    fun name(mime: String) = when (mime) { MimeTypes.VIDEO_AV1 -> "AV1"; MimeTypes.VIDEO_H265 -> "HEVC"; MimeTypes.VIDEO_H264 -> "H.264"; else -> mime }

    /** One line for the diagnostics report (codec names only). */
    fun summary(): String = all.joinToString(" · ") { "${name(it.mime)} ${it.info.name}${if (it.hw) " hw" else ""} ${it.maxW}x${it.maxH}" }.ifEmpty { "none" }

    fun note() { Diag.note("caps", "best ${name(best())} · " + summary()) }
}
