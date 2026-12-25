package com.goonightza.meconverter.core

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.goonightza.meconverter.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.CoroutineContext

/** App-wide scope for work that must outlive a screen. */
val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

fun CoroutineScope.launchSafe(tag: String, ctx: CoroutineContext = Dispatchers.IO, block: suspend CoroutineScope.() -> Unit) =
    launch(ctx) {
        try { block() } catch (e: CancellationException) { throw e } catch (t: Throwable) {
            Diag.count("err.$tag"); CrashLog.record(t, tag)
        }
    }

/** Every text in the app goes through t(th, en). */
fun t(th: String, en: String) = if (Prefs.lang == "en") en else th

lateinit var appCtx: Context

fun mb(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> String.format(Locale.US, "%.1f GB", bytes / 1e9)
    bytes >= 1_000_000L -> "${(bytes / 1e6).toInt()} MB"
    else -> "${(bytes / 1e3).toInt()} KB"
}

fun dur(ms: Long): String { val s = ms / 1000; return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) else String.format(Locale.US, "%d:%02d", s / 60, s % 60) }

object CrashLog {
    private lateinit var dir: File
    /** File paths can hold names: they never go into the report. */
    // 3.33: a name with spaces in it was cut at its first space and the rest of it stayed: everything up to the last video
    // ending on that line goes, or the rest of the line
    internal fun clean(s: String) = s.replace(Regex("'[^'\\n]*/[^'\\n]*'"), "'<file>'")
        .replace(Regex("(?:/storage|/sdcard|/mnt|/data/user|/data/data|/data/media|content://|file://)(?:[^\\n]*\\.(?:mp4|mov|mkv|webm|avi|3gp|m4v|mts|ts|flv|wmv|mpg|mpeg|mka|part|bin|txt)\\b|[^\\n]*)", RegexOption.IGNORE_CASE), "<file>")
    fun install(ctx: Context) {
        dir = File(ctx.filesDir, "crash").apply { mkdirs() }
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, e ->
            try { write(e, "uncaught:${th.name}") } catch (_: Throwable) {}
            prev?.uncaughtException(th, e)
        }
    }
    fun record(e: Throwable, tag: String) { try { write(e, tag) } catch (_: Throwable) {} }
    fun note(tag: String, text: String) { try { File(dir, "${System.currentTimeMillis()}.txt").writeText(clean("$tag · ${BuildConfig.VERSION_NAME}\n$text").take(12000)); trim() } catch (_: Throwable) {} }
    private fun write(e: Throwable, tag: String) {
        val sw = StringWriter(); e.printStackTrace(PrintWriter(sw))
        File(dir, "${System.currentTimeMillis()}.txt").writeText(clean("$tag · ${BuildConfig.VERSION_NAME}\n$sw").take(12000)); trim()
    }
    private fun trim() { dir.listFiles()?.sortedBy { it.name }?.dropLast(10)?.forEach { it.delete() } }
    fun recordNative(whenMs: Long, text: String) { try {
        File(dir, "$whenMs.txt").writeText("native crash · ${BuildConfig.VERSION_NAME}\n$text".take(12000)); trim() } catch (_: Throwable) {} }
    fun recent(): List<String> = dir.listFiles()?.sortedByDescending { it.name }?.take(10)?.map {
        val d = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date(it.name.removeSuffix(".txt").toLongOrNull() ?: 0))
        d + " " + it.readText().lines().take(14).joinToString("\n")
    } ?: emptyList()
}

/**
 * 3.33: something this phone could not do once (an encoder setting, a codec, two pieces at once ...) is left out, but not
 * for ever: one bad moment used to switch it off for good. It is tried again after 3 days, then 12, 27 and 48; when it
 * works it is back, when it fails again it waits longer.
 */
object Chance {
    private const val DAY = 86_400_000L
    /** Emulator test only: days added to the clock. */
    @Volatile var testDays = 0
    private fun now() = System.currentTimeMillis() + testDays * DAY
    fun ok(k: String): Boolean {
        if (Prefs.bool(k, true)) return true
        val at = Prefs.long("off_at_$k", 0L); if (at == 0L) { Prefs.putLong("off_at_$k", now()); return false }
        val n = Prefs.int("off_n_$k", 1).coerceIn(1, 4)
        return now() - at > 3L * n * n * DAY
    }
    fun off(k: String) { val again = !Prefs.bool(k, true) && !ok(k); set(k, false)
        if (!again) Prefs.putInt("off_n_$k", (Prefs.int("off_n_$k", 0) + 1).coerceAtMost(4)); Prefs.putLong("off_at_$k", now()); Diag.count("chance.off_$k") }
    /** It just worked: back for good if it had been left out. */
    fun worked(k: String) { if (Prefs.bool(k, true)) return; set(k, true); Diag.count("chance.back_$k") }
    private fun set(k: String, v: Boolean) { if (k == "opusOk") Prefs.set(k, v) else Prefs.putBool(k, v) }
}

/** Which native step (FFmpeg process, Media3 encoder) is running. Read after a crash so the report names it. */
object NativeStep {
    private var file: File? = null
    private val active = LinkedHashMap<String, Int>()
    var lastRun: String = ""; private set
    fun init(ctx: Context) {
        file = File(ctx.filesDir, "native_step")
        lastRun = try { file!!.takeIf { it.exists() }?.readText()?.trim() ?: "" } catch (_: Throwable) { "" }
        write()
    }
    suspend fun <T> run(name: String, f: suspend () -> T): T { enter(name); try { return f() } finally { exit(name) } }
    @Synchronized fun enter(name: String) { active[name] = (active[name] ?: 0) + 1; write() }
    @Synchronized fun exit(name: String) { val n = (active[name] ?: 1) - 1; if (n <= 0) active.remove(name) else active[name] = n; write() }
    private fun write() { try { file?.writeText(active.keys.joinToString(",")) } catch (_: Throwable) {} }
}

object Prefs {
    private lateinit var sp: SharedPreferences
    var lang by mutableStateOf("th"); private set
    /** Wait for the charger before converting (off by default: every file converts on battery too). */
    var chargingOnly by mutableStateOf(false); private set
    /** Rest when the battery drops below this (not charging): 20, 10 or 0 = never rest. */
    var batLow by mutableStateOf(20); private set
    /** folder = Movies/MeConverter · replace = next to the original · custom = chosen folder */
    var place by mutableStateOf("folder"); private set
    var tree by mutableStateOf(""); private set
    var treeName by mutableStateOf(""); private set
    /** Quality target (VMAF), any number from 85 to 97; 92 = balanced */
    var quality by mutableStateOf(92); private set
    /** Largest short side: 480, 720, 1080, 1440 or 4320 (= keep) */
    var maxShort by mutableStateOf(1080); private set
    /** HDR videos become normal (SDR) videos: smaller and play everywhere. Off = HDR kept. */
    var hdrSdr by mutableStateOf(false); private set
    /** Largest file for "convert and share" (bytes, 0 = no limit). */
    var shareMax by mutableStateOf(0L); private set
    /** Learned on this phone: false once an Opus track in MP4 could not be read back here (then AAC is used). */
    var opusOk by mutableStateOf(true); private set
    /** The queue is paused by the user (kept across app restarts). */
    var paused by mutableStateOf(false); private set
    /** Move the original to the trash once its new file has passed every check. Off by default. */
    var autoTrash by mutableStateOf(false); private set
    /** With autoTrash: the original is deleted for good (not trashed) and the new file takes its place and name. */
    var replaceOrig by mutableStateOf(false); private set
    /** Leave the sound out of every new file (picture only). Off by default. */
    var muteAll by mutableStateOf(false); private set
    /** 3.29: the user said yes to originals going although their new files have no sound (only with [muteAll]). */
    var muteGone by mutableStateOf(false); private set
    /** New videos are queued by themselves as soon as Android lists them (off by default). */
    var autoNew by mutableStateOf(false); private set
    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        lang = sp.getString("lang", if (Locale.getDefault().language == "th") "th" else "en")!!
        chargingOnly = sp.getBoolean("chargingOnly", false); batLow = sp.getInt("batLow", 20)
        place = sp.getString("place", "folder")!!; tree = sp.getString("tree", "")!!; treeName = sp.getString("treeName", "")!!
        quality = sp.getInt("quality", 92); maxShort = sp.getInt("maxShort", 1080); hdrSdr = sp.getBoolean("hdrSdr", false); shareMax = sp.getLong("shareMax", 0L)
        opusOk = sp.getBoolean("opusOk", true); paused = sp.getBoolean("paused", false); autoTrash = sp.getBoolean("autoTrash", false)
        muteAll = sp.getBoolean("muteAll", false); replaceOrig = sp.getBoolean("replaceOrig", false); muteGone = sp.getBoolean("muteGone", false); autoNew = sp.getBoolean("autoNew", false)
    }
    fun set(key: String, v: Any) {
        when (key) {
            "lang" -> lang = v as String; "chargingOnly" -> chargingOnly = v as Boolean; "batLow" -> batLow = v as Int
            "place" -> place = v as String; "tree" -> tree = v as String; "treeName" -> treeName = v as String
            "quality" -> quality = v as Int; "maxShort" -> maxShort = v as Int; "hdrSdr" -> hdrSdr = v as Boolean; "shareMax" -> shareMax = v as Long
            "opusOk" -> opusOk = v as Boolean; "paused" -> paused = v as Boolean; "autoTrash" -> autoTrash = v as Boolean
            "muteAll" -> muteAll = v as Boolean; "replaceOrig" -> replaceOrig = v as Boolean; "muteGone" -> muteGone = v as Boolean; "autoNew" -> autoNew = v as Boolean
        }
        sp.edit().apply { when (v) { is String -> putString(key, v); is Int -> putInt(key, v); is Boolean -> putBoolean(key, v); is Long -> putLong(key, v) } }.apply()
    }
    fun long(key: String, def: Long = 0L) = sp.getLong(key, def)
    fun putLong(key: String, v: Long) = sp.edit().putLong(key, v).apply()
    fun has(key: String) = sp.contains(key)
    fun bool(key: String, def: Boolean) = sp.getBoolean(key, def)
    fun putBool(key: String, v: Boolean) = sp.edit().putBoolean(key, v).apply()
    fun int(key: String, def: Int) = sp.getInt(key, def)
    fun string(key: String, def: String) = sp.getString(key, def) ?: def
    fun putString(key: String, v: String) = sp.edit().putString(key, v).apply()
    /** Written before this returns (what must survive the app ending the next moment). */
    @android.annotation.SuppressLint("ApplySharedPref") fun putNow(key: String, v: String) { sp.edit().putString(key, v).commit() }
    fun putInt(key: String, v: Int) = sp.edit().putInt(key, v).apply()
    var lastExit: Long
        get() = sp.getLong("lastExit", 0L)
        set(v) { sp.edit().putLong("lastExit", v).apply() }
}

/** Numbers only. No video names, pictures or locations ever go into the report. */
object Diag {
    private lateinit var sp: SharedPreferences
    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("diag", Context.MODE_PRIVATE)
        // counters and timings start again with each new version (a report shows this version only); notes carry the
        // version they were written by, and the report shows those of this and the previous version
        if (sp.getInt("ver", 0) != BuildConfig.VERSION_CODE) {
            val e = sp.edit(); sp.all.keys.filter { it.startsWith("c.") || it.startsWith("t.") }.forEach { e.remove(it) }
            e.putInt("ver", BuildConfig.VERSION_CODE).apply()
        }
    }
    fun fresh(k: String): Boolean = ::sp.isInitialized && sp.getInt("nv.$k", 0) >= BuildConfig.VERSION_CODE - 1
    @Synchronized fun count(k: String, n: Int = 1) { if (::sp.isInitialized) sp.edit().putInt("c.$k", sp.getInt("c.$k", 0) + n).apply() }
    @Synchronized fun time(k: String, ms: Long) {
        if (::sp.isInitialized) sp.edit().putLong("t.$k.s", sp.getLong("t.$k.s", 0) + ms).putInt("t.$k.n", sp.getInt("t.$k.n", 0) + 1).apply()
    }
    fun get(k: String): Int = if (::sp.isInitialized) sp.getInt("c.$k", 0) else 0
    fun noteOf(k: String): String = if (::sp.isInitialized) sp.getString("n.$k", "") ?: "" else ""
    fun note(k: String, v: String) { if (::sp.isInitialized) sp.edit().putString("n.$k", v.take(1200)).putInt("nv.$k", BuildConfig.VERSION_CODE).apply() }

    fun readExitReasons(ctx: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        val am = ctx.getSystemService(ActivityManager::class.java)
        val last = Prefs.lastExit; var newest = last
        val list = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 5)
        list.filter { it.timestamp > last }.forEach { i ->
            val why = when (i.reason) {
                3 -> "low_memory"; 4 -> "crash"; 5 -> "crash_native"; 6 -> "anr"; 10 -> "user_requested"
                11 -> "user_stopped"; 1 -> "exit_self"; 2 -> "signaled"; 13 -> "other"; else -> "reason_${i.reason}"
            }
            val running = if (i.timestamp == list.maxOf { it.timestamp }) NativeStep.lastRun else ""
            note("exit_${i.timestamp}", "$why · ${i.pss / 1024} MB · ${i.description ?: ""}" + if (running.isNotEmpty()) " · running: $running" else "")
            if (i.reason == 5 && Build.VERSION.SDK_INT >= 31) try {
                i.traceInputStream?.use { ins -> CrashLog.recordNative(i.timestamp, (if (running.isNotEmpty()) "running: $running\n" else "") + tombstone(ins.readBytes())) } } catch (_: Throwable) {}
            // only a crash, a freeze or no memory counts against the file that was being made (Care.start)
            if (i.timestamp == list.maxOf { it.timestamp } && i.reason !in listOf(3, 4, 5, 6)) com.goonightza.meconverter.engine.Care.notAFault()
            count("exit.$why"); if (i.timestamp > newest) newest = i.timestamp
        }
        Prefs.lastExit = newest
    }
    private fun tombstone(b: ByteArray): String {
        val txt = String(b, Charsets.ISO_8859_1)
        if (txt.contains("*** *** ***") || txt.startsWith("pid:")) return txt.lines().filter { it.contains("signal") || it.contains("Abort message") || it.contains("#") }.take(40).joinToString("\n")
        val sig = Regex("SIG[A-Z]{2,6}").find(txt)?.value ?: "?"
        val frames = Regex("(?:([A-Za-z_][A-Za-z0-9_:<>~]{1,90})[^A-Za-z_/]{1,8})?(/[A-Za-z0-9_.@/+-]+\\.so)").findAll(txt)
            .map { m -> val fn = m.groupValues[1].takeIf { it.isNotEmpty() && !it.endsWith(".so") } ?: "?"; m.groupValues[2].substringAfterLast('/') + "  " + fn }
            .distinct().take(24).toList()
        return "signal $sig\n" + frames.mapIndexed { n, f -> "#%02d %s".format(n, f) }.joinToString("\n")
    }
    fun report(ctx: Context, extra: String): String {
        val sb = StringBuilder()
        val am = ctx.getSystemService(ActivityManager::class.java); val mi = ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
        val st = StatFs(Environment.getExternalStorageDirectory().path)
        sb.appendLine("MeConverter ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("${Build.MANUFACTURER} ${Build.MODEL} · ${if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE} · cores ${Runtime.getRuntime().availableProcessors()}")
        sb.appendLine("RAM free ${mi.availMem / 1048576} / ${mi.totalMem / 1048576} MB · storage free ${st.availableBytes / 1073741824} GB")
        sb.appendLine("originals can go while the screen is off: ${com.goonightza.meconverter.engine.Originals.report(ctx)}")
        sb.appendLine("app files ${dirMb(ctx.filesDir)} MB · cache ${dirMb(ctx.cacheDir)} MB")
        sb.appendLine("settings: lang=${Prefs.lang} quality=${Prefs.quality} maxShort=${Prefs.maxShort} hdrSdr=${Prefs.hdrSdr} shareMax=${Prefs.shareMax} chargingOnly=${Prefs.chargingOnly} batLow=${Prefs.batLow} place=${Prefs.place} opusOk=${Prefs.opusOk} paused=${Prefs.paused} autoTrash=${Prefs.autoTrash} replaceOrig=${Prefs.replaceOrig} muteGone=${Prefs.muteGone} muteAll=${Prefs.muteAll} autoNew=${Prefs.autoNew}")
        sb.appendLine(extra)
        sb.appendLine(); sb.appendLine("counters")
        sp.all.filterKeys { it.startsWith("c.") }.toSortedMap().forEach { (k, v) -> sb.appendLine("  ${k.drop(2)} $v") }
        sb.appendLine("timings (avg ms)")
        sp.all.filterKeys { it.startsWith("t.") && it.endsWith(".s") }.keys.sorted().forEach { k ->
            val n = sp.getInt(k.dropLast(2) + ".n", 1).coerceAtLeast(1); sb.appendLine("  ${k.drop(2).dropLast(2)} ${sp.getLong(k, 0) / n} (n=$n)")
        }
        sb.appendLine("notes")
        sp.all.filterKeys { it.startsWith("n.") && !it.startsWith("n.exit_") && fresh(it.drop(2)) }.toSortedMap().forEach { (k, v) -> sb.appendLine("  ${k.drop(2)}: $v") }
        sb.appendLine("exit reasons")
        sp.all.filterKeys { it.startsWith("n.exit_") && fresh(it.drop(2)) }.toSortedMap().entries.toList().takeLast(8).forEach { (k, v) ->
            sb.appendLine("  " + SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date(k.removePrefix("n.exit_").toLongOrNull() ?: 0)) + " $v")
        }
        // crash reports of this and the previous version only (older ones were fixed since)
        // versions compared part by part (as a number 3.8 looked newer than 3.23, so its crash stayed in every report)
        fun num(v: String) = v.trim().split('.').mapNotNull { it.toIntOrNull() }.let { if (it.size < 2) null else it[0] * 1000 + it[1] }
        val me = num(BuildConfig.VERSION_NAME) ?: 0
        val cr = CrashLog.recent().filter { c -> num(c.lines().firstOrNull()?.substringAfterLast("· ") ?: "")?.let { it >= me - 1 } ?: true }
        sb.appendLine("crash reports: ${cr.size}"); cr.forEach { sb.appendLine(it); sb.appendLine("--") }
        return sb.toString()
    }
    private fun dirMb(f: File) = f.walkTopDown().filter { it.isFile }.sumOf { it.length() } / 1048576
}

/** The run noted by 3.24 ("378 kbps … VMAF 91.9 / 84.7") belongs to the newest file whose lowest score is that one. */
internal fun seedRuns(): Boolean {
    val m = Regex("(\\d+) kbps .*?VMAF ([\\d.]+) / ([\\d.]+) \\(target (\\d+)\\)").findAll(Diag.noteOf("runs")).lastOrNull() ?: return false
    val low = m.groupValues[3].toDouble(); val i = Db.done().firstOrNull { it.fp.isNotEmpty() && kotlin.math.abs(it.vmaf - low) < 0.06 && it.outW > 0 } ?: return false
    if (com.goonightza.meconverter.engine.Runs.of(i.fp).isNotEmpty()) return false
    val spots = Regex("(\\d+)s(?: piece start)? ([\\d.]+)").findAll(Diag.noteOf("vmaf.files").substringBefore(" | ").substringAfter('(')).associate { it.groupValues[1].toLong() * 1000 to it.groupValues[2].toDouble() }
    com.goonightza.meconverter.engine.Runs.add(i.fp, com.goonightza.meconverter.engine.Runs.Run(m.groupValues[1].toInt(), i.outSize, minOf(i.outW, i.outH), m.groupValues[4].toInt(), m.groupValues[2].toDouble(), low, spots))
    Diag.count("runs.seeded"); return true
}

internal fun undoChecks() {
    appCtx.getSystemService(android.app.job.JobScheduler::class.java)?.cancel(7302); appCtx.getSystemService(android.app.NotificationManager::class.java)?.cancel(5)
    Db.qaRows().forEach { q -> Db.deleteQa(q.itemId); if (q.tmp) java.io.File(q.out).delete() }; Db.unstickQa()
    // counted against this phone by checks that were wrong (3.26); half-made files of 3.26 were dropped by 3.27
    com.goonightza.meconverter.engine.Care.reset()
    for (i in Db.done()) if (Prefs.bool("uneven_${i.id}", false) || Prefs.bool("ask_${i.id}", false)) {
        Prefs.putString("vavg_${i.id}", ""); Prefs.putString("spots_${i.id}", ""); Prefs.putBool("unm_${i.id}", true); com.goonightza.meconverter.engine.Runs.forget(i.fp)
        Db.save(i.copy(vmaf = -2.0, reason = if (i.reason.startsWith("⚠")) "" else i.reason)); Diag.count("undo.scores") }
}

class App : Application() {
    companion object {
        /** 3.33: done with putting things in order after the start: the converter waits for it (it could begin a file while
         *  this was still clearing away work folders and putting "running" files back in the queue). */
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
    }
    override fun onCreate() {
        super.onCreate()
        appCtx = this
        CrashLog.install(this); NativeStep.init(this)
        Prefs.init(this); Diag.init(this)
        // 2.6 blamed its own encoder settings for a piece that was too long because of the original (frames an editing app
        // had cut off): that is undone once, so the phone uses the app's settings again
        if (!Prefs.bool("fix27", false)) { Prefs.putBool("tunedOk", true); Prefs.putBool("fix27", true) }
        // 3.0 raised 720p bits by 19 % because of one odd measured spot (by eye: hard to tell apart): back to 0.37 once
        // 3.23: the standard target is 92 (was 93); a target chosen by hand (90, 95) stays. No size limit when sharing any more
        if (!Prefs.bool("fix323", false)) { if (Prefs.quality == 93) Prefs.set("quality", 92); if (Prefs.shareMax != 0L) Prefs.set("shareMax", 0L); Prefs.putBool("fix323", true) }
        // 3.24: the bits 3.22–3.23 had added for 720p without better quality are taken back once, and the next 3 files measured
        if (!Prefs.bool("fix324", false)) { if (Prefs.long("k3_general_720", 1000) in 181..260) Prefs.putLong("k3_general_720", 180); Prefs.putInt("verifyLeft", 3); Prefs.putBool("fix324", true) }
        if (!Prefs.bool("fix321", false)) { Prefs.putInt("verifyLeft", 3); Prefs.putBool("fix321", true) }
        if (!Prefs.bool("fix316", false)) { if (Prefs.long("k3_general_720", 1000) in 231..299) Prefs.putLong("k3_general_720", 220); Prefs.putBool("fix316", true) }
        if (!Prefs.bool("fix312", false)) { Prefs.putInt("lanesFail", 0); Prefs.putBool("fix312", true) }
        if (!Prefs.bool("fix31", false)) { if (Prefs.long("k3_general_720", 1000) > 370) Prefs.putLong("k3_general_720", 370); Prefs.putBool("fix31", true) }
        com.goonightza.meconverter.engine.Care.listen(this)
        com.goonightza.meconverter.engine.NewVideos.schedule(this); com.goonightza.meconverter.engine.NewVideos.keepGoing(this)
        com.goonightza.meconverter.engine.Jobs.paused = Prefs.paused
        appScope.launchSafe("start") { try {
            // a new process means no converter is running: a file left "running" by a killed run waits in the queue again
            Diag.readExitReasons(this@App)
            if (Prefs.bool("queueActive", false) && !Prefs.paused && Db.queued().isNotEmpty()) {
                val at = try { if (Build.VERSION.SDK_INT >= 30) getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 1).firstOrNull()?.timestamp else null } catch (_: Throwable) { null }
                com.goonightza.meconverter.engine.QueueLog.put("the app was closed", at ?: System.currentTimeMillis()) }
            Db.requeueRunning()
            // 3.34: a pause with nothing left to pause (its last file was cancelled) kept new videos from being converted by themselves
            if (Prefs.paused && Db.queued().isEmpty()) { Prefs.set("paused", false); com.goonightza.meconverter.engine.Jobs.paused = false; Diag.count("queue.pause_over") }
            com.goonightza.meconverter.engine.Learn.doubtOdd()
            // 3.33: a new file that was being saved when the app ended, and is in no entry: taken out again (it is made anew)
            com.goonightza.meconverter.engine.Convert.dropHalfSaved(this@App)
            // temporary files from a run that was killed: hidden names in the cache, never the user's videos
            cacheDir.listFiles()?.filter { it.name.startsWith(".") || it.name.startsWith("work") }?.forEach { it.deleteRecursively() }
            // unfinished-work folders that no queued video needs any more
            com.goonightza.meconverter.engine.Work.cleanup(this@App)
            Db.unstickQa()
            // 3.25: the last measured run of 3.24, which it forgot to remember, is put into the memory once
            // 3.28: nothing is checked after converting any more. What earlier versions left waiting is dropped, and what they
            // said wrongly about films whose originals read oddly (scores of 11 to 40, warnings) is taken back once
            if (!Prefs.bool("fix328", false)) { Prefs.putBool("fix328", true); try { undoChecks() } catch (_: Throwable) {} }
            // 3.29: notes of the checks 3.28 took out would only confuse a report
            if (!Prefs.bool("fix329", false)) { Prefs.putBool("fix329", true); listOf("repair", "repair.after", "pic.found", "check.files", "align", "vmaf.files").forEach { Diag.note(it, "") } }
            if (!Prefs.bool("fix325", false)) { Prefs.putBool("fix325", true); try { seedRuns() } catch (_: Throwable) {} }
        } finally { ready.complete(Unit) } }
        Diag.count("app.start")
    }
}
