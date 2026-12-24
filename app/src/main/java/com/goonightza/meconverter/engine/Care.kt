package com.goonightza.meconverter.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appCtx
import com.goonightza.meconverter.core.t
import java.util.Locale

/** Converting would not make this file smaller (told after a few pieces, not at the end). */
class NoGain : Exception("no gain")
/** The original is gone (deleted, or its storage taken out) while it was being converted. */
class SourceGone : Exception("source gone")

/**
 * 3.25, the app's playbook: what it does by itself when something goes wrong. Convert follows it while converting; here is
 * what it needs to know: what the phone was doing when each piece was made, which conditions break pieces on this phone,
 * files that keep failing the same way, and its own changes that made things worse.
 *
 *  a faulty piece      → made again at once, one piece at a time until two in a row are right, standard settings last
 *  screen off / app    → the pieces being made at that moment are looked at
 *   switched
 *  the chip stands still → that piece again (twice), then the next way
 *  slow for long       → optional work rests; one at a time is tried and kept if faster
 *  no smaller          → stopped after a few pieces
 *  original moved/gone → followed to its new place, or stopped cleanly
 *  crash after crash   → the file is left alone after three without progress
 *  anything unknown    → once more in safe mode (one at a time, standard settings, every piece looked at)
 */
object Care {
    // ---- what the phone was doing
    private class At(val t: Long, val screen: Boolean, val front: Boolean)
    private val line = java.util.ArrayDeque<At>()
    @Volatile var screen = true; private set
    private var listening = false

    fun listen(ctx: Context) {
        if (listening) return; listening = true
        screen = try { ctx.getSystemService(PowerManager::class.java)?.isInteractive != false } catch (_: Throwable) { true }
        try { ctx.registerReceiver(object : BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) { val on = i?.action == Intent.ACTION_SCREEN_ON; if (on != screen) { screen = on; moved() } } },
            IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) }) } catch (_: Throwable) {}
    }
    /** The screen went on or off, or the app was left or opened. */
    fun moved() = synchronized(line) { line.addLast(At(System.currentTimeMillis(), screen, Jobs.visible)); while (line.size > 400) line.removeFirst(); Unit }

    /** Did anything change while this piece was made (a second either way)? */
    fun changedIn(r: LongRange): Boolean = synchronized(line) { line.any { it.t in (r.first - 1000)..(r.last + 1000) } }
    /** "off" (screen off at some point), "back" (app not in front), "front". */
    fun bucket(r: LongRange): String = synchronized(line) {
        val inside = line.filter { it.t in r }; val start = line.lastOrNull { it.t < r.first }
        val l = inside + listOfNotNull(start); if (l.isEmpty()) return@synchronized now()
        if (l.any { !it.screen }) "off" else if (l.any { !it.front }) "back" else "front" }
    fun now() = if (!screen) "off" else if (!Jobs.visible) "back" else "front"
    fun heat() = try { appCtx.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0 } catch (_: Throwable) { 0 }

    // ---- which conditions break pieces here (pieces made two at a time; "1" = made one at a time because of it)
    private fun made(b: String) = Prefs.int("care_made_$b", 0)
    private fun bad(b: String) = Prefs.int("care_bad_$b", 0)
    fun count(b: String, one: Boolean, madeN: Int, badN: Int) { val k = if (one) b + "1" else b
        if (madeN != 0) Prefs.putInt("care_made_$k", made(k) + madeN); if (badN != 0) Prefs.putInt("care_bad_$k", bad(k) + badN) }

    /** Decided after each file: conditions (screen off, app in the background) in which pieces clearly break more often are
     *  worked through one piece at a time; taken back when that does not help. */
    fun decide() {
        for (b in listOf("off", "back")) {
            val other = listOf("front", if (b == "off") "back" else "off")
            val om = other.sumOf { made(it) }; val ob = other.sumOf { bad(it) }
            val rate = bad(b).toDouble() / made(b).coerceAtLeast(1); val base = ob.toDouble() / om.coerceAtLeast(1)
            if (!Prefs.bool("care_one_$b", false) && !Prefs.bool("care_one_${b}_no", false)) {
                if (made(b) >= 40 && bad(b) >= 4 && rate >= 0.04 && om >= 20 && rate >= base * 3) { Prefs.putBool("care_one_$b", true); Diag.count("care.one_$b") }
            } else if (Prefs.bool("care_one_$b", false) && made(b + "1") >= 40 && bad(b + "1").toDouble() / made(b + "1") > rate * 0.7) {
                Prefs.putBool("care_one_$b", false); Prefs.putBool("care_one_${b}_no", true); Diag.count("care.one_${b}_taken_back") }
        }
        Diag.note("care.when", listOf("front", "back", "off", "back1", "off1").filter { made(it) > 0 }.joinToString(" · ") { "$it ${bad(it)} of ${made(it)} broke" })
    }
    fun oneNow(): Boolean { val b = now(); return b != "front" && Prefs.bool("care_one_$b", false) }

    // ---- files that keep taking the app down
    private const val TRIES = 3
    private fun key(uri: String) = "care_run_${uri.hashCode()}"
    /** Before a file starts. False = it ended the app three times without getting any further: left alone. */
    fun start(uri: String, done: Int): Boolean {
        val f = Prefs.string(key(uri), "").split(':'); val n = f.getOrNull(0)?.toIntOrNull() ?: 0; val before = f.getOrNull(1)?.toIntOrNull() ?: -1
        val c = if (n > 0 && done <= before) n + 1 else 1
        if (c > TRIES) { Diag.count("care.gave_up"); return false }
        // 3.33: closed by the phone (no fault of the file) counts more kindly, but not without end: a file the phone closes the
        // app over seven times without a finished piece in between does not hold up the others for the whole night
        val k = Prefs.string("care_kill_${uri.hashCode()}", "").split(':'); if ((k.getOrNull(0)?.toIntOrNull() ?: 0) >= 7 && done <= (k.getOrNull(1)?.toIntOrNull() ?: -1)) {
            Prefs.putString("care_kill_${uri.hashCode()}", ""); Diag.count("care.gave_up_closed"); return false }
        Prefs.putInt("care_done", done)
        Prefs.putString(key(uri), "$c:$done"); Prefs.putString("care_active", uri.hashCode().toString()); return true
    }
    /** It ended in an ordinary way (made, failed with a reason, paused, stopped). */
    fun ended(uri: String) { Prefs.putString(key(uri), ""); Prefs.putString("care_kill_${uri.hashCode()}", ""); Prefs.putString("care_active", "") }
    fun clear(uri: String) = Prefs.putString(key(uri), "")
    /** At app start: the last run was ended by the user or an update, not by a fault. */
    fun notAFault() { val a = Prefs.string("care_active", ""); if (a.isNotEmpty()) {
        val k = Prefs.string("care_kill_$a", "").split(':'); val d = Prefs.int("care_done", 0); val same = (k.getOrNull(1)?.toIntOrNull() ?: -1) >= d
        Prefs.putString("care_kill_$a", "${(if (same) k.getOrNull(0)?.toIntOrNull() ?: 0 else 0) + 1}:$d"); Prefs.putString("care_run_$a", ""); Prefs.putString("care_active", "") } }

    // ---- the app's own changes to the chip's settings: watched, and taken back when pieces break more often afterwards
    fun changed(key: String, old: Int) { Prefs.putString("care_change", "$key:$old"); Prefs.putInt("care_change_made", 0); Prefs.putInt("care_change_bad", 0)
        Prefs.putInt("care_change_base", (1000.0 * Prefs.int("lanesBroken", 0) / Prefs.int("lanesPieces", 0).coerceAtLeast(1)).toInt()) }
    fun afterFile(n: Int, broken: Int): String? {
        val c = Prefs.string("care_change", ""); if (c.isEmpty()) return null
        val m = Prefs.int("care_change_made", 0) + n; val b = Prefs.int("care_change_bad", 0) + broken
        Prefs.putInt("care_change_made", m); Prefs.putInt("care_change_bad", b)
        val base = Prefs.int("care_change_base", 0) / 1000.0
        if (b >= 4 && b.toDouble() / m > maxOf(0.05, base * 2)) {
            Prefs.putInt(c.substringBefore(':'), c.substringAfter(':').toInt()); Prefs.putString("care_change", ""); Diag.count("care.change_taken_back"); Diag.note("care.change", "$c taken back: $b of $m pieces broke")
            return t("ถอยค่าชิปที่ปรับเองกลับ เพราะชิ้นเสียบ่อยขึ้น", "Took back its own chip setting: pieces broke more often") }
        if (m >= 200) Prefs.putString("care_change", "")
        return null
    }

    // ---- shown in Settings and the report
    fun did(what: String) = Diag.count("care.$what").also { Prefs.putInt("care_n_$what", Prefs.int("care_n_$what", 0) + 1) }
    private val names = listOf("redo" to ("ซ่อมชิ้นเสียระหว่างบีบ" to "faulty parts made again while converting"), "stuck" to ("ชิปค้างแล้วลองใหม่" to "chip stood still, tried again"),
        "no_gain" to ("หยุดเพราะไม่เล็กลง" to "stopped: no smaller"), "moved" to ("ตามต้นฉบับที่ถูกย้าย" to "followed a moved original"), "gone" to ("ต้นฉบับหายกลางทาง" to "original gone"),
        "doubt" to ("ผลตรวจไม่น่าเชื่อ จึงไม่บีบซ้ำ" to "check not trusted, nothing made again"), "time" to ("แก้เวลาภาพให้ตรง" to "timing put right"), "sound" to ("แก้เสียงให้ตรง" to "sound put right"), "whole" to ("ไฟล์ไม่ครบ บีบใหม่" to "incomplete, made again"),
        "colour" to ("สีเพี้ยน บีบใหม่" to "colours off, made again"), "slow_one" to ("ช้าจึงบีบทีละชิ้น" to "slow, one at a time"), "safe" to ("เข้าโหมดปลอดภัย" to "safe mode"))
    fun summary(): List<String> { val out = ArrayList<String>()
        names.filter { Prefs.int("care_n_${it.first}", 0) > 0 }.takeIf { it.isNotEmpty() }?.let { l -> out += t("จัดการเองแล้ว: ", "Handled by itself: ") + l.joinToString(" · ") { t(it.second.first, it.second.second) + " ${Prefs.int("care_n_${it.first}", 0)}" } }
        if (Prefs.bool("care_one_off", false)) out += t("บีบทีละชิ้นตอนปิดจอ เพราะเครื่องนี้ชิ้นเสียบ่อยตอนนั้น", "One part at a time while the screen is off: parts broke more often then")
        if (Prefs.bool("care_one_back", false)) out += t("บีบทีละชิ้นตอนแอปอยู่เบื้องหลัง เพราะเครื่องนี้ชิ้นเสียบ่อยตอนนั้น", "One part at a time in the background: parts broke more often then")
        return out }
    fun reset() { for (b in listOf("front", "back", "off", "back1", "off1")) { Prefs.putInt("care_made_$b", 0); Prefs.putInt("care_bad_$b", 0) }
        for (b in listOf("off", "back")) { Prefs.putBool("care_one_$b", false); Prefs.putBool("care_one_${b}_no", false) }; Prefs.putString("care_change", "") }
    fun where(b: String, heat: Int, two: Boolean) = String.format(Locale.US, "%s, heat %d, %s", when (b) { "off" -> "screen off"; "back" -> "app in the background"; else -> "app in front" }, heat, if (two) "2 at once" else "1 at a time")
}
