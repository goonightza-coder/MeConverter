package com.goonightza.meconverter.engine

import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.t
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Switches the user can turn off on the analysis screen (all on by default). */
data class Opts(val res: Boolean = true, val fps: Boolean = true, val stab: Boolean = true, val denoise: Boolean = true, val audio: Boolean = true, val crop: Boolean = true) {
    fun enc() = listOf(res, fps, stab, denoise, audio, crop).joinToString("") { if (it) "1" else "0" }
    companion object { fun dec(s: String) = if (s.length != 6) Opts() else Opts(s[0] == '1', s[1] == '1', s[2] == '1', s[3] == '1', s[4] == '1', s[5] == '1') }
}

data class Plan(
    val skip: String?, val engine: String, val w: Int, val h: Int, val fps: Float?, val crop: Crop?,
    val stab: Boolean, val denoise: Boolean, val grain: Int, val audio: String, val aKbps: Int,
    val preset: Int, val crf: Int, val target: Double, val hevcBps: Long, val estBytes: Long, val kind: String,
    val effShort: Int,
)

object Planner {
    private fun even(x: Double) = (x.roundToInt() / 2 * 2).coerceAtLeast(2)

    /** CRF that worked for the most similar videos converted on this phone (k nearest), or null with too little history. */
    fun predict(v: DoubleArray, target: Double): Int? {
        val all = Db.learned(); if (all.size < 3) return null
        val near = all.map { (f, crf) -> var d = 0.0; for (i in v.indices) { val x = v[i] - (f.getOrNull(i) ?: 0.0); d += x * x }; sqrt(d) to crf }.sortedBy { it.first }.take(5)
        var ws = 0.0; var s = 0.0; near.forEach { (d, c) -> val w = 1 / (d + 0.15); ws += w; s += w * c }
        // learned at the target of that time; a stricter target now = a lower CRF
        return ((s / ws) - (target - 93) * 1.2).roundToInt().coerceIn(18, 58)
    }

    fun make(info: Info, feat: Feat?, mode: String, o: Opts, has: Set<String>, av1: Boolean = av1Possible()): Plan {
        val engine = if (mode == "fast" || !av1) "hevc" else "av1"
        val kind = feat?.kind ?: "general"
        // resolution: never above the setting (1080 by default); lower if the picture holds less detail than its size
        val crop = if (o.crop && engine == "av1") feat?.crop else null
        val bw = crop?.w ?: info.dw; val bh = crop?.h ?: info.dh; val short = minOf(bw, bh)
        var eff = short
        if (feat != null && short > 720) { if (feat.detail < 0.18) eff = (short * 0.5).toInt() else if (feat.detail < 0.28) eff = (short * 0.7).toInt() }
        val tShort = if (o.res) minOf(short, Prefs.maxShort, eff.coerceAtLeast(480)) else short
        val f = tShort.toDouble() / short
        val ow = even(bw * f); val oh = even(bh * f)
        // frame rate: 30 is enough unless the picture moves fast; slow-motion (100+ fps) is kept as filmed
        val outFps: Float? = if (o.fps && info.fps > 32f && info.fps < 100f && kind != "action") 30f else null
        val fr = outFps ?: info.fps
        val stab = o.stab && engine == "av1" && feat?.shaky == true && "deshake" in has
        val grain = if (o.denoise && engine == "av1" && feat != null) when { feat.noise >= 6 -> 12; feat.noise >= 3.5 -> 8; else -> 0 } else 0
        val dn = o.denoise && engine == "av1" && grain == 0 && feat != null && feat.noise >= 2.2 && "atadenoise" in has
        val small = mode == "small"
        val audio: String; val ak: Int
        if (info.aMime == null) { audio = "none"; ak = 0 } else {
            val opus = Prefs.opusOk && engine == "av1"
            val base = if (info.aChannels >= 2) (if (small) 48 else 64) else (if (small) 24 else 32)
            val k = if (opus) base else base * 3 / 2 + 16
            val aacIn = info.aMime.contains("mp4a")
            if (!o.audio || (aacIn && info.aBitrate in 1..(k * 1150L))) { audio = "copy"; ak = (info.aBitrate / 1000).toInt().coerceAtLeast(k) }
            else { audio = if (opus) "opus" else "aac"; ak = k }
        }
        val target = Prefs.quality.toDouble()
        val qf = when { target >= 95 -> 1.35; target <= 90 -> 0.75; else -> 1.0 }
        val bppAv1 = when (kind) { "screen" -> 0.012; "talk" -> 0.02; "action" -> 0.045; else -> 0.03 } * (if (feat?.noisy == true && grain == 0) 1.2 else 1.0) * qf
        val px = ow.toDouble() * oh * fr
        val hevcBps = (px * when (kind) { "talk", "screen" -> 0.05; "action" -> 0.08; else -> 0.065 } * qf).toLong().coerceAtMost((info.vBitrate * 0.8).toLong().coerceAtLeast(400_000))
        val vBps = if (engine == "av1") (px * bppAv1).toLong().coerceAtMost((info.vBitrate * 0.9).toLong().coerceAtLeast(150_000)) else hevcBps
        val est = (vBps + ak * 1000L) * info.durMs / 8000
        val crf0 = feat?.let { predict(it.vector(info.bppH264, tShort), target) }
            ?: (when (kind) { "screen" -> 42; "talk" -> 38; "action" -> 34; else -> 36 } - (if (feat?.dark == true) 1 else 0) + (if (target <= 90) 3 else if (target >= 95) -3 else 0))
        val downscaled = f < 0.95 || crop != null || outFps != null
        val skip = when {
            info.durMs < 1500 -> t("สั้นเกินไป", "Too short")
            info.vMime.contains("av01") && !downscaled -> t("เป็น AV1 อยู่แล้ว", "Already AV1")
            engine == "hevc" && (info.vMime.contains("hevc") || info.vMime.contains("av01")) && !downscaled && info.bppH264 < 0.09 -> t("บีบมาแล้ว", "Already compressed")
            info.bppH264 < 0.035 && !downscaled -> t("ถูกบีบมาแล้ว (BPP %.3f)".format(info.bppH264), "Already compressed (BPP %.3f)".format(info.bppH264))
            est >= info.size * 0.88 -> t("ประหยัดได้น้อย", "Little to gain")
            else -> null
        }
        return Plan(skip, engine, ow, oh, outFps, crop, stab, dn, grain, audio, ak, if (small) 3 else 6, crf0, target, hevcBps, est, kind, eff)
    }

    fun av1Possible() = Ff.available() && Prefs.av1Ok

    /** Plan as text, so unfinished work resumes with exactly the same settings. */
    fun enc(p: Plan): String = listOf(p.engine, p.w, p.h, p.fps ?: "", p.crop?.let { "${it.x}:${it.y}:${it.w}:${it.h}" } ?: "", p.stab, p.denoise, p.grain,
        p.audio, p.aKbps, p.preset, p.crf, p.target, p.hevcBps, p.estBytes, p.kind, p.effShort).joinToString(";")
    fun dec(s: String): Plan? = try {
        val f = s.split(';'); if (f.size < 17) null else Plan(null, f[0], f[1].toInt(), f[2].toInt(), f[3].toFloatOrNull(),
            f[4].takeIf { it.isNotEmpty() }?.split(':')?.map { it.toInt() }?.let { Crop(it[0], it[1], it[2], it[3]) }, f[5].toBoolean(), f[6].toBoolean(), f[7].toInt(),
            f[8], f[9].toInt(), f[10].toInt(), f[11].toInt(), f[12].toDouble(), f[13].toLong(), f[14].toLong(), f[15], f[16].toInt())
    } catch (_: Throwable) { null }
}
