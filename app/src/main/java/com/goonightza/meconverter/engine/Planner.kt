package com.goonightza.meconverter.engine

import androidx.media3.common.MimeTypes
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.t
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Switches on the analysis screen (on by default, mute off). Position 3 (stabilise) is no longer used.
 * mute = picture only, the sound is left out.
 */
data class Opts(val res: Boolean = true, val fps: Boolean = true, val denoise: Boolean = true, val audio: Boolean = true, val crop: Boolean = true, val mute: Boolean = false,
    /** This file keeps its sound although Settings leaves it out of every file (3.24; the switch could not be turned off). */
    val keepSound: Boolean = false) {
    fun enc() = listOf(res, fps, true, denoise, audio, crop, mute, keepSound).joinToString("") { if (it) "1" else "0" }
    companion object { fun dec(s: String) = if (s.length < 6) Opts() else Opts(s[0] == '1', s[1] == '1', s[3] == '1', s[4] == '1', s[5] == '1', s.getOrNull(6) == '1', s.getOrNull(7) == '1') }
}

/**
 * Per-video wishes stored with the queue entry: switches, "share when done", a largest file size, and what happens when
 * done (dest, -1 = as in Settings).
 */
data class Over(val o: Opts = Opts(), val share: Boolean = false, val target: Long = 0, val dest: Int = -1, val q: Int = 0, val r: Int = 0) {
    fun enc() = "v2;${o.enc()};${if (share) 1 else 0};$target;$dest;$q;$r"
    /** Quality target (VMAF) for this file: chosen on the analysis screen (3.9), else Settings. */
    fun q(): Int = if (q in 85..99) q else Prefs.quality
    /** What happens when done for this file: settings unless chosen here; a replace for a picture-only file only when the user said yes to losing the sound. */
    fun dest(): Int = if (dest >= 0) dest else Dest.fromPrefs().let { if (o.mute && it >= Dest.REPLACE_TRASH && !(Prefs.muteAll && Prefs.muteGone)) Dest.MC else it }
    /** Largest resolution (short side) for this file: chosen on the analysis screen (3.10), else Settings. */
    fun r(): Int = if (r > 0) r else Prefs.maxShort
    companion object {
        fun dec(s: String): Over = if (!s.startsWith("v2;")) Over(Opts.dec(s)) else s.split(';').let { f ->
            Over(Opts.dec(f.getOrElse(1) { "" }), f.getOrNull(2) == "1", f.getOrNull(3)?.toLongOrNull() ?: 0, f.getOrNull(4)?.toIntOrNull() ?: -1, f.getOrNull(5)?.toIntOrNull() ?: 0, f.getOrNull(6)?.toIntOrNull() ?: 0) }
    }
}

/**
 * When a file is done (3.7): keep both (MeConverter folder / a chosen folder), or let the new file take the original's
 * place and name (original to the trash / deleted for good). Originals are touched only after every check and the
 * quality measurement.
 */
object Dest {
    const val MC = 0; const val FOLDER = 1; const val REPLACE_TRASH = 2; const val REPLACE_DELETE = 3
    fun fromPrefs(): Int = when {
        com.goonightza.meconverter.core.Prefs.autoTrash && com.goonightza.meconverter.core.Prefs.replaceOrig -> REPLACE_DELETE
        com.goonightza.meconverter.core.Prefs.autoTrash -> REPLACE_TRASH
        com.goonightza.meconverter.core.Prefs.place == "custom" && com.goonightza.meconverter.core.Prefs.tree.isNotEmpty() -> FOLDER
        else -> MC
    }
    /** Stores a choice as the setting. */
    fun setPrefs(d: Int) { val P = com.goonightza.meconverter.core.Prefs
        if (d < REPLACE_TRASH) P.set("muteGone", false)
        P.set("autoTrash", d >= REPLACE_TRASH); P.set("replaceOrig", d == REPLACE_DELETE)
        P.set("place", when (d) { FOLDER -> "custom"; REPLACE_TRASH, REPLACE_DELETE -> "replace"; else -> "folder" }) }
}

/**
 * How one video is made smaller.
 * codec: MIME type of the encoder chip · vBps: video bits per second · k: the learned factor used (fed back after the
 * quality is measured) · denoise: GPU noise filter strength (0 = off) · hdr: "" (not HDR), "keep", or made normal:
 * "sdr" (GPU tone-mapping), "sdr_mc" (decoder tone-mapping), "sdr_raw" (colours read as normal, last resort).
 */
data class Plan(
    val skip: String?, val codec: String, val w: Int, val h: Int, val fps: Float?, val crop: Crop?, val denoise: Float,
    val audio: String, val aKbps: Int, val vBps: Long, val k: Double, val kind: String, val effShort: Int, val estBytes: Long,
    val hdr: String, val target: Long,
)

object Planner {
    /** Fewer frames for calm videos (off in the emulator test's frame-count checks). */
    @Volatile var calmFps = true
    private fun even(x: Double) = (x.roundToInt() / 2 * 2).coerceAtLeast(2)

    /**
     * Bits per pixel per frame for HEVC at VMAF 93 on a 1080p picture, by kind of video. Smaller pictures need more
     * bits per pixel (less room to share detail between neighbours), bigger ones fewer. The learned factor (Learn.k)
     * moves this up or down from the quality measured on this phone's own encoder.
     */
    private fun baseBpp(kind: String) = when (kind) { "talk" -> 0.045; "screen" -> 0.04; "action" -> 0.075; else -> 0.06 }
    /** Bits for quality target q compared with 93 (3.23: every number from 85 to 97 can be chosen; it was three steps). */
    fun qf(q: Int): Double = if (q >= 93) 2.0.pow((q - 93) / 4.6) else 2.0.pow((q - 93) / 6.0)
    fun codecFactor(c: String) = when (c) { MimeTypes.VIDEO_AV1 -> 0.72; MimeTypes.VIDEO_H264 -> 1.55; else -> 1.0 }

    /**
     * early = only the file's own numbers are known (no frames looked at yet): skips only what is clearly not worth it.
     */
    fun make(info: Info, feat: Feat?, o: Opts = Opts(), target: Long = 0, codec: String = Caps.best(), early: Boolean = false, q: Int = Prefs.quality, maxShort: Int = Prefs.maxShort): Plan {
        val kind = feat?.kind ?: "general"
        val hdrIn = info.hdr != 0
        val sdr = hdrIn && (Prefs.hdrSdr || codec == MimeTypes.VIDEO_H264 || !com.goonightza.meconverter.core.Chance.ok("hdrEncOk"))
        // HDR → normal: GPU tone-mapping, else the decoder's own, else colours read as normal (what this phone can do is remembered)
        val hdr = if (!hdrIn) "" else if (!sdr) "keep" else if (com.goonightza.meconverter.core.Chance.ok("glToneOk")) "sdr" else if (com.goonightza.meconverter.core.Chance.ok("mcToneOk")) "sdr_mc" else "sdr_raw"
        val crop = if (o.crop) feat?.crop else null
        val bw = crop?.w ?: info.dw; val bh = crop?.h ?: info.dh; val short = minOf(bw, bh).coerceAtLeast(2)
        // resolution: never above the setting; lower when the picture holds less detail than its size
        var eff = short
        // 720p too (2.9): forwarded and enlarged clips hold far less than their size, and fewer pixels are also faster
        if (feat != null && short >= 700) { if (feat.detail < 0.18) eff = (short * 0.5).toInt() else if (feat.detail < 0.28) eff = (short * 0.7).toInt() }
        var tShort = if (o.res) minOf(short, maxShort, eff.coerceAtLeast(480)) else short
        // frame rate: 30 is enough unless the picture moves fast; slow-motion (100+ fps) is kept as filmed
        var outFps: Float? = if (o.fps && info.fps > 32f && info.fps < 100f && kind != "action") 30f else null
        // calm videos need fewer frames: a still screen recording half its rate (30 → 15), a calm talk 24 fps. Only when
        // motion was really measured at every sample (not guessed), and never for slow-motion
        if (calmFps && o.fps && feat != null && feat.samples.size >= 2 && info.fps < 100f) {
            val mx = feat.samples.maxOf { it.second }; val fr = outFps ?: info.fps
            if (kind == "screen" && mx < 1.5 && fr >= 24f) outFps = fr / 2
            else if (kind == "talk" && mx < 2.0 && fr in 28f..31f) outFps = 24f
        }
        val target0 = q.toDouble()
        val qf = qf(q)
        // sound
        val audio: String; val ak: Int
        if (info.aMime == null || o.mute || (Prefs.muteAll && !o.keepSound)) { audio = "none"; ak = 0 } else {
            val opus = com.goonightza.meconverter.core.Chance.ok("opusOk")
            // Opus: 32 kbps stereo sounds right on a phone (2.9; was 48)
            val base = if (info.aChannels >= 2) (if (target0 >= 95) 48 else if (target0 <= 90) 28 else 32) else (if (target0 >= 95) 32 else if (target0 <= 90) 20 else 24)
            val kb = if (opus) base else base * 3 / 2 + 16
            val aacIn = info.aMime.contains("mp4a")
            if (!o.audio || (aacIn && info.aBitrate in 1..(kb * 1150L))) { audio = "copy"; ak = (info.aBitrate / 1000).toInt().coerceAtLeast(kb) }
            else { audio = if (opus) "opus" else "aac"; ak = kb }
        }
        val noisy = feat != null && feat.noise >= 1.8
        val dn = if (o.denoise && noisy && hdr == "" && Learn.denoiseOk()) ((feat!!.noise - 1.5) / 6).coerceIn(0.15, 0.6).toFloat() else 0f
        val k = Learn.k(kind, tShort)
        fun bpsFor(s: Int, fr: Float): Long {
            val f = s.toDouble() / short
            val px = even(bw * f).toDouble() * even(bh * f)
            // small pictures need clearly more bits per pixel (2.0: 480p started too low, VMAF 85 on the OnePlus 10T)
            val resF = (2_073_600.0 / px).pow(0.35).coerceIn(0.55, 2.3)
            val noiseF = if (noisy && dn == 0f) 1.2 else if (noisy) 1.05 else 1.0
            return (px * fr * baseBpp(kind) * resF * qf * noiseF * k * codecFactor(codec)).toLong()
        }
        var vBps = bpsFor(tShort, outFps ?: info.fps)
        // never more than the source had (a smaller picture needs fewer bits still)
        vBps = vBps.coerceAtMost((info.vBitrate * 0.8).toLong().coerceAtLeast(150_000)).coerceAtLeast(120_000)
        var tooSmall = false
        if (target > 0 && info.durMs > 0) {
            // largest file: bits for the whole length, a little room for the container and the encoder's swings
            // the encoder's usual overshoot on this phone (learned) is taken off up front
            val tb = ((target * 8 * 0.92 * 1000 / info.durMs - ak * 1000L) / Learn.ovs()).toLong()
            if (tb < 100_000) tooSmall = true
            else if (tb < vBps) {
                vBps = tb
                // too few bits for this picture: smaller picture and 30 fps until each pixel gets enough
                if (o.fps && (outFps ?: info.fps) > 32f && info.fps < 100f) outFps = 30f
                val fr = outFps ?: info.fps
                while (tShort > 360 && vBps.toDouble() / (even(bw * tShort.toDouble() / short) * even(bh * tShort.toDouble() / short).toDouble() * fr) < 0.035 * codecFactor(codec))
                    tShort = (tShort * 0.85).toInt()
            }
        }
        val f = tShort.toDouble() / short
        val ow = even(bw * f); val oh = even(bh * f)
        val est = (vBps + ak * 1000L) * info.durMs / 8000
        val downscaled = f < 0.95 || crop != null || outFps != null
        val newCodec = info.vMime.contains("hevc") || info.vMime.contains("av01")
        val skip = when {
            info.durMs < 1500 -> t("สั้นเกินไป", "Too short")
            tooSmall -> t("ขนาดที่ตั้งไว้เล็กเกินไปสำหรับความยาวนี้", "The size limit is too small for this length")
            target > 0 && info.size <= target -> t("เล็กกว่าขนาดที่ตั้งไว้อยู่แล้ว", "Already under the size limit")
            target > 0 -> null
            info.vMime.contains("av01") && !downscaled -> t("เป็น AV1 อยู่แล้ว", "Already AV1")
            newCodec && !downscaled && info.bppH264 < 0.09 -> t("บีบมาแล้ว", "Already compressed")
            info.bppH264 < 0.035 && !downscaled -> t("ถูกบีบมาแล้ว (BPP %.3f)".format(info.bppH264), "Already compressed (BPP %.3f)".format(info.bppH264))
            est >= info.size * (if (early) 0.95 else 0.88) -> t("ประหยัดได้น้อย", "Little to gain")
            else -> null
        }
        return Plan(skip, codec, ow, oh, outFps, crop, dn, audio, ak, vBps, k, kind, eff, est, hdr, target)
    }

    /** Plan as text, so unfinished work resumes with exactly the same settings. */
    fun enc(p: Plan): String = listOf(p.codec, p.w, p.h, p.fps ?: "", p.crop?.let { "${it.x}:${it.y}:${it.w}:${it.h}" } ?: "", p.denoise,
        p.audio, p.aKbps, p.vBps, p.k, p.kind, p.effShort, p.estBytes, p.hdr, p.target).joinToString(";")
    fun dec(s: String): Plan? = try {
        val f = s.split(';'); if (f.size < 15) null else Plan(null, f[0], f[1].toInt(), f[2].toInt(), f[3].toFloatOrNull(),
            f[4].takeIf { it.isNotEmpty() }?.split(':')?.map { it.toInt() }?.let { Crop(it[0], it[1], it[2], it[3]) }, f[5].toFloat(),
            f[6], f[7].toInt(), f[8].toLong(), f[9].toDouble(), f[10], f[11].toInt(), f[12].toLong(), f[13], f[14].toLong())
    } catch (_: Throwable) { null }
}
