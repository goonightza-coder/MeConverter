package com.goonightza.meconverter.engine

import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.t

/**
 * 3.20: each optional check earns its place on this phone. After every file it is told how long it took and whether
 * it found anything. Ten files in a row with nothing found while it costs over 1 % of the file's time = switched off,
 * with the reason kept in plain words. It comes back on by itself when a problem of its kind shows up another way.
 * The checks that guard the originals (the whole-file quality before an original is touched) are not in here.
 */
object Checks {
    const val JOIN = "join"          // decoding the joined file at every join
    const val STRUCT = "struct"      // the pieces' structure (parameter sets between slices)
    private val all = listOf(JOIN, STRUCT)
    private const val QUIET_FILES = 10

    fun on(k: String) = !Prefs.bool("chk_${k}_off", false)

    /** After a file: [ms] the check took on it, [found] problems it found, [fileMs] the whole file's time. */
    fun record(k: String, ms: Long, found: Int, fileMs: Long) {
        if (!on(k)) return
        Prefs.putLong("chk_${k}_ms", Prefs.long("chk_${k}_ms", 0) + ms); Prefs.putInt("chk_${k}_runs", Prefs.int("chk_${k}_runs", 0) + 1)
        if (found > 0) { Prefs.putInt("chk_${k}_quiet", 0); Prefs.putInt("chk_${k}_finds", Prefs.int("chk_${k}_finds", 0) + found); return }
        val quiet = Prefs.int("chk_${k}_quiet", 0) + 1; Prefs.putInt("chk_${k}_quiet", quiet)
        if (quiet >= QUIET_FILES && fileMs > 0 && ms * 100 > fileMs) {
            Prefs.putBool("chk_${k}_off", true); Diag.count("ai.check_off_$k")
            val avg = Prefs.long("chk_${k}_ms", 0) / Prefs.int("chk_${k}_runs", 1).coerceAtLeast(1) / 1000
            Prefs.putString("chk_${k}_why", t("ปิดเอง: $quiet ไฟล์ติดไม่เคยเจอปัญหา · ประหยัดราว $avg วินาทีต่อไฟล์",
                "Switched off: nothing found in $quiet files in a row · saves about $avg s a file"))
        }
    }

    /** A problem of this kind found another way: the check comes back. */
    fun reopen(k: String, why: String) {
        Prefs.putInt("chk_${k}_quiet", 0)
        if (on(k)) return
        Prefs.putBool("chk_${k}_off", false); Diag.count("ai.check_on_$k")
        Prefs.putString("chk_${k}_why", t("เปิดกลับเอง: ", "Back on: ") + why)
    }

    private fun name(k: String) = when (k) {
        JOIN -> t("ตรวจรอยต่อหลังรวมไฟล์", "Join check after joining")
        else -> t("ตรวจโครงสร้างชิ้น", "Structure check of parts")
    }

    /** Everything the app decided on this phone, in plain words (Settings). */
    fun summary(): List<String> {
        val out = ArrayList<String>()
        for (k in all) {
            val why = Prefs.string("chk_${k}_why", "")
            val finds = Prefs.int("chk_${k}_finds", 0); val runs = Prefs.int("chk_${k}_runs", 0)
            out += name(k) + ": " + (if (on(k)) t("เปิด", "on") else t("ปิด", "off")) +
                (if (why.isNotEmpty()) " · $why" else if (runs > 0) t(" · ใช้ไป $runs ไฟล์ เจอปัญหา $finds ครั้ง", " · $runs files, $finds problems found") else "")
        }
        Prefs.int("sixFiles", 0).takeIf { it > 0 }?.let { out += t("เทียบไฟล์ใหม่กับต้นฉบับ 6 เรื่อง: ภาพ เวลา เสียง ความยาว สีและสัดส่วน การเปิดเล่น · ผ่านการตรวจ $it ไฟล์", "Each new file against its original: picture, timing, sound, length, colours and shape, playing · $it files checked") }
        Prefs.int("picFiles", 0).takeIf { it > 0 }?.let { out += t("ตรวจภาพและรอยต่อทุกชิ้นหลังบีบเสร็จ · $it ไฟล์ เจอชิ้นเสีย ${Prefs.int("picFinds", 0)} ซ่อมเฉพาะชิ้น ${Prefs.int("picFixed", 0)}", "Every part's picture and join checked after converting · $it files, ${Prefs.int("picFinds", 0)} faulty parts, ${Prefs.int("picFixed", 0)} repaired alone") }
        Scene.summary()?.let { out += t("แบ่ง bitrate ตามความยากของฉาก: เรียนรู้แล้ว $it", "Bits shared by how hard each scene is: learned $it") }
        if (!Prefs.bool("lanesOn", true)) out += t("บีบทีละชิ้น (บีบพร้อมกันแล้วเสียบ่อย)", "One part at a time (two at once broke too often)")
        else Prefs.int("lanesPieces", 0).takeIf { it > 0 }?.let { out += t("บีบ 2 ชิ้นพร้อมกัน · เสีย ${Prefs.int("lanesBroken", 0)} จาก $it ชิ้น", "Two parts at once · ${Prefs.int("lanesBroken", 0)} of $it broke") }
        out += Care.summary(); out += Experiment.sizeSummary()
        if (!Prefs.bool("tunedOk", true)) out += t("ใช้ค่ามาตรฐานของชิป (ค่าที่ปรับเองเคยมีปัญหา)", "Chip's standard settings (the tuned ones had trouble)")
        return out
    }

    /** Starts these decisions over (the quality learning is kept). */
    fun reset() {
        for (k in all) for (f in listOf("off")) Prefs.putBool("chk_${k}_$f", false)
        for (k in all) { Prefs.putInt("chk_${k}_quiet", 0); Prefs.putInt("chk_${k}_finds", 0); Prefs.putInt("chk_${k}_runs", 0); Prefs.putLong("chk_${k}_ms", 0); Prefs.putString("chk_${k}_why", "") }
        for (k in listOf("src", "mot")) { Prefs.putLong("sc_${k}_xx", 0); Prefs.putLong("sc_${k}_xy", 0); Prefs.putInt("sc_${k}_n", 0) }
        Prefs.putBool("lanesOn", true); Prefs.putInt("lanesPieces", 0); Prefs.putInt("lanesBroken", 0); Prefs.putInt("lanesFail", 0)
        Prefs.putBool("tunedOk", true); Care.reset()
        for (k in listOf("qpMin", "qpMax")) { Prefs.putBool("exp_${k}_done", false); Prefs.putInt("exp_${k}_n", 0); Prefs.putLong("exp_${k}_sum", 0); Prefs.putInt("${k}Add", 0) }
        Diag.count("ai.reset")
    }
}
