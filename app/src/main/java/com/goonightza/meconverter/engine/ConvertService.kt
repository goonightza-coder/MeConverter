package com.goonightza.meconverter.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.goonightza.meconverter.R
import com.goonightza.meconverter.core.CrashLog
import android.net.Uri
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appCtx
import com.goonightza.meconverter.core.appScope
import com.goonightza.meconverter.core.mb
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/** One converter's current file (two can run at once when that is faster on this phone). */
class Slot {
    var name by mutableStateOf("")
    var stage by mutableStateOf<Stage?>(null)
    var pct by mutableFloatStateOf(0f)
    var detail by mutableStateOf("")
    var itemId by mutableLongStateOf(0L)
    /** For the speed shown while encoding: since when (0 = not yet), from how far, and how long the video is. */
    var t0 by mutableLongStateOf(0L); var p0 = 0f; var durMs = 0L
    /** Seconds of video per second, or null until it can be told (15 s). */
    fun speed(): Double? { val el = System.currentTimeMillis() - t0; return if (t0 == 0L || el < 15_000 || pct <= p0) null else (pct - p0) * durMs / el.toDouble() }
    fun clear() { name = ""; stage = null; pct = 0f; detail = ""; itemId = 0L; t0 = 0L; durMs = 0L }
}

/** What the queue is doing right now, for the screens (Compose state). */
object Jobs {
    /** The file being made is joining, checking or saving: background measuring of earlier files waits (3.20). */
    @Volatile var finishing = false
    /** The app is on screen (a slow stretch in the background is explained by it, 3.24). */
    @Volatile var visible = false
    var running by mutableStateOf(false)
    var paused by mutableStateOf(false)
    /** "" · "charge" (waiting for the charger) · "hot" (phone too warm) · "space" (storage almost full) · "battery" (low, not charging) */
    var waiting by mutableStateOf("")
    /** "Convert now": the user chose not to wait for the charger or a fuller battery (until the queue ends). */
    var override by mutableStateOf(false)
    val slots = listOf(Slot(), Slot())
    /** The file whose quality is being measured because the user asked (History), and how far. */
    var qaId by mutableLongStateOf(0L)
    var qaPct by mutableFloatStateOf(0f)
    // the first converter, for screens that show one file
    val name get() = slots[0].name.ifEmpty { slots[1].name }
    val stage get() = slots[0].stage ?: slots[1].stage
    val stagePct get() = if (slots[0].stage != null) slots[0].pct else slots[1].pct
    val detail get() = if (slots[0].stage != null) slots[0].detail else slots[1].detail
    var doneThisRun by mutableIntStateOf(0)
    var totalThisRun by mutableIntStateOf(0)
    var savedThisRun by mutableLongStateOf(0L)
    /** 3.33, for the notice in the morning: files that failed, and files whose original was kept although it was to go. */
    @Volatile var failedThisRun = 0; @Volatile var keptThisRun = 0
    /** 3.34: originals set to go for good that went to the trash instead (their new file could not be measured). */
    @Volatile var binnedThisRun = 0
    /** Bumped whenever a file finishes, so lists re-read the database. */
    var tick by mutableIntStateOf(0)
}

/**
 * Converts the queue in a foreground service (it keeps going with the screen off). No charger needed. One or two files
 * at a time (whichever this phone does faster), the next file's quick analysis prepared while the current one encodes,
 * and quality measured on the CPU next to the encoder chip. Rests when the phone is hot, the battery is low (setting)
 * or storage is short. Android 15 limits each kind of background work to 6 hours a day: this work is both "media
 * processing" and "local file processing", so before the first runs out it goes on as the second (3.33: a night of
 * converting stopped after 6 hours); after both it stops, and a tap goes on. Closed by the phone in between: [NewVideos]
 * starts it again within a quarter of an hour.
 */
class ConvertService : Service() {
    private var job: Job? = null
    /** The loop has looked for the last time and is putting things away: a start that comes now needs a loop of its own. */
    private var ending = false
    private val turn = Any()
    /** The last command Android handed over: the service ends only when no newer one is on its way. */
    @Volatile private var lastStart = 0
    /**
     * 3.36: the number of the command is noted in the same breath as its loop is begun. Noted before, a queue ending in just
     * those milliseconds ended the service with it, and the new start was gone; and what it took off the screen is put back.
     */
    private fun ensureLoop(startId: Int) = synchronized(turn) { lastStart = startId; val fresh = job?.isActive != true || ending
        if (fresh) { try { startFg(noteText, -1) } catch (e: Throwable) { CrashLog.record(e, "fgs.start") }; ending = false; job = appScope.launch { loop() } } }
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForeground first, always: returning before it crashes the app (MeBrown 1.46–1.47 lesson)
        try { startFg(t("เตรียมบีบวิดีโอ…", "Getting ready…"), -1) } catch (e: Throwable) { CrashLog.record(e, "fgs.start"); Diag.count("fgs.start_fail"); stopSelf(); return START_NOT_STICKY }
        Convert.gate = { need -> gate(need) }; Convert.otherFits = { it, free -> otherFits(it, free) }
        when (intent?.action) {
            // pause: the piece being encoded stops (it is made again on resume); finished pieces stay; FFmpeg is frozen
            "pause" -> { setPaused(true); Ff.freeze(); try { wake?.release() } catch (_: Throwable) {}; Diag.count("queue.pause")
                QueueLog.put("paused by the user"); ensureLoop(startId)
                notifyText(pausedText(), -1, paused = true); return START_NOT_STICKY }
            // stop: the queue and every finished piece stay; the piece in progress is redone next time
            "stop" -> { synchronized(turn) { lastStart = startId }; QueueLog.put("stopped by the user"); Prefs.putBool("queueActive", false); NewVideos.keepGoing(this); setPaused(false); Ff.thaw(); job?.cancel(); job = null; Db.requeueRunning(); Diag.count("queue.stop"); stopNow(); return START_NOT_STICKY }
            "now" -> { Jobs.override = true; Diag.count("queue.convert_now") }
            else -> { if (Jobs.paused) { Diag.count("queue.resume"); QueueLog.put("resumed") }; setPaused(false); Ff.thaw(); holdWake() }
        }
        ensureLoop(startId)
        return START_NOT_STICKY
    }

    private fun setPaused(p: Boolean) { Jobs.slots.forEach { it.t0 = 0L }; Jobs.paused = p; Prefs.set("paused", p) }
    private fun pausedText() = t("พักไว้", "Paused") + (if (Jobs.name.isNotEmpty()) " · ${Jobs.name} ${(Jobs.stagePct * 100).toInt()}%" else "")
    // 3.33: taken again as the work goes on (it was taken once, for 6 hours: after that the phone fell asleep in the middle)
    @Volatile private var wakeAt = 0L
    private fun holdWake() {
        val now = System.currentTimeMillis(); if (wake?.isHeld == true && now - wakeAt < 10 * 60_000) return
        val w = wake ?: (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "meconverter:convert").apply { setReferenceCounted(false) }.also { wake = it }
        wakeAt = now; w.acquire(2 * 3600_000L)
    }
    private fun letSleep() { try { if (wake?.isHeld == true) wake?.release() } catch (_: Throwable) {}; wakeAt = 0L }

    // ---- Android 15's daily limit
    private val used = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    @Volatile private var fgType = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    @Volatile private var fgAt = 0L
    private fun other(t: Int) = if (t == ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    /** Called all the time while work goes on. With the app on the screen Android starts its count anew, and so does this. */
    @Synchronized private fun fgsTick() {
        if (Build.VERSION.SDK_INT < 35) return
        val now = System.currentTimeMillis(); if (Jobs.visible || fgAt == 0L) { used.clear(); fgAt = now; return }
        if (now - fgAt < fgsMost) return
        used[fgType] = fgsMost; fgAt = now
        val o = other(fgType); if (used.containsKey(o)) return   // both used up: Android says when (onTimeout)
        fgType = o; try { startFg(noteText, -1); Diag.count("fgs.other_kind") } catch (e: Throwable) { CrashLog.record(e, "fgs.switch"); Diag.count("fgs.switch_fail") }
    }

    /** Another waiting file that fits in the room that is left (each file steps back once only). */
    private val stepped = java.util.Collections.synchronizedSet(HashSet<Long>())
    private fun otherFits(it: Item, free: Long): Boolean {
        if (it.id in stepped) return false
        val ok = Db.queued().any { o -> o.status == "queued" && o.id != it.id && o.id !in stepped && (o.size - o.estSave).coerceAtLeast(o.size / 10) * 3 + 200_000_000L < free }
        if (ok) stepped.add(it.id); return ok }

    private fun batteryPct(): Int = try { (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } catch (_: Throwable) { 100 }
    private var lowBattery = false

    /** Waits while paused, while free space is short, for the charger (setting), while the battery is low and while the phone is hot. */
    private suspend fun gate(need: Long) {
        var counted = ""; val since = System.currentTimeMillis(); var frozen = false; var asleep = 0
        try { while (true) {
            fgsTick()
            // 3.34: paused, and then the last waiting file was cancelled: there is nothing to be paused for. The service stayed
            // behind with its notice for hours, using up Android's daily time for background work
            if (Jobs.paused && asleep++ % 6 == 0 && Db.queued().isEmpty()) { setPaused(false); Ff.thaw(); Jobs.waiting = ""; Diag.count("queue.pause_over"); return }
            if (Jobs.paused) { Jobs.waiting = ""; lastMove = System.currentTimeMillis(); delay(500); continue }
            val low = Prefs.batLow
            val why = when {
                need > 0 && Convert.freeBytes(Work.base(this)) < need -> "space"
                Prefs.chargingOnly && !Jobs.override && !charging() -> "charge"
                low > 0 && !Jobs.override && !charging() && batteryPct().let { b -> if (lowBattery) b < low + 5 else b < low } -> { lowBattery = true; "battery" }
                thermal() >= PowerManager.THERMAL_STATUS_SEVERE -> "hot"
                else -> { lowBattery = false; "" }
            }
            if (why.isEmpty()) { Jobs.waiting = ""; if (counted.isNotEmpty() && counted != "hot") QueueLog.put("went on, battery ${batteryPct()} %"); holdWake(); return }
            Jobs.waiting = why; lastMove = System.currentTimeMillis()
            // 3.33: very hot: the sound and the checks on the processor stand still too, not only the chip
            if (why == "hot" && !frozen) { frozen = true; Ff.freeze() } else if (why != "hot" && frozen) { frozen = false; Ff.thaw() }
            // waiting for room, the charger or the battery can take hours: the phone may sleep meanwhile
            if (why != "hot" && System.currentTimeMillis() - since > 10 * 60_000) letSleep()
            if (counted != why) { Diag.count("queue.wait_$why"); counted = why; if (why != "hot") QueueLog.put("waits: $why, battery ${batteryPct()} %")
                notifyText(when (why) { "space" -> t("พื้นที่ใกล้เต็ม · พักรอ (ลบไฟล์เพื่อทำต่อ)", "Storage almost full · waiting (free some space)")
                    "charge" -> t("รอเสียบชาร์จ", "Waiting for the charger")
                    "battery" -> t("แบตต่ำ · พักรอ", "Battery low · waiting"); else -> t("เครื่องร้อน · พักรอ", "Phone is hot · resting") }, -1) }
            delay(if (why == "space") 15_000 else 3_000)
        } } finally { if (frozen && !Jobs.paused) Ff.thaw() }
    }

    private fun charging() = (getSystemService(BATTERY_SERVICE) as BatteryManager).isCharging
    private fun thermal(): Int = Convert.heatNow()

    /** When the file being made last got a step further (or had a reason to wait). */
    @Volatile private var lastMove = 0L

    /** One file on one converter. */
    private suspend fun one(slot: Int, item: Item) {
        // (3.35: cancelled between being taken from the queue and now)
        if (item.id in gone || Db.get(item.id) == null) { Diag.count("queue.was_cancelled"); return }
        val sl = Jobs.slots[slot]
        // only what is shown for this very file is taken away (3.35: a file on its way out cleared the next one's)
        fun away() { if (sl.itemId == item.id) sl.clear() }
        sl.name = item.name; sl.stage = Stage.ANALYZE; sl.pct = Db.job(item.id)?.pct ?: 0f; sl.detail = ""; sl.itemId = item.id; sl.t0 = 0L; sl.durMs = item.durMs; Jobs.tick++
        val t0 = System.currentTimeMillis(); lastMove = t0; var seenS: Stage? = null; var seenP = -1f
        Jobs.finishing = false
        fun entry(o: Outcome): Item { val now = Db.get(item.id) ?: item
            // sound left out by the "all files" setting: noted on the file, so its original is kept
            val ov = if (o.muted) Over.dec(now.over).let { it.copy(o = it.o.copy(mute = true)) }.enc() else now.over
            return now.copy(over = ov, status = o.status, reason = o.reason, fp = o.fp.ifEmpty { item.fp }, outUri = o.outUri, outSize = o.outSize, outFp = o.outFp, crf = o.kbps, vmaf = o.vmaf,
                outCodec = o.codec, outW = o.w, outH = o.h, mode = "fast", ts = System.currentTimeMillis(),
                srcW = if (o.srcW > 0) o.srcW else item.srcW, srcH = if (o.srcH > 0) o.srcH else item.srcH, srcCodec = o.srcCodec.ifEmpty { item.srcCodec }) }
        var saved: Item? = null
        val o = try { Convert.run(this, item, commit = { o -> val e = entry(o)
                // 3.35: a finished file is always known, also when its entry was taken away meanwhile (then its original stays)
                if (Db.get(item.id) == null) { Db.put(e); Diag.count("done.entry_again") } else { Db.save(e); Originals.mark(e) }
                saved = Db.get(item.id) ?: e }) { s, p, d ->
                if (s != seenS || p != seenP) { seenS = s; seenP = p; lastMove = System.currentTimeMillis() }
                sl.stage = s; sl.pct = p; if (d.isNotEmpty()) sl.detail = d
                if (s == Stage.ENCODE && sl.t0 == 0L && !Jobs.paused) { sl.p0 = p; sl.t0 = System.currentTimeMillis() }; notifyStage(item.name, s, p) } }
            // (3.33: anything else that went wrong ends this file only, not the whole night's queue)
            catch (e: CancellationException) { away(); Jobs.tick++; Jobs.finishing = false; throw e }
            catch (e: Throwable) { CrashLog.record(e, "one"); Diag.count("queue.file_threw"); Outcome("failed", t("เกิดข้อผิดพลาด: ", "Error: ") + e.javaClass.simpleName) }
            finally { Jobs.finishing = false }
        // too big for the room that is left while another one fits: that one first
        if (o.status == "defer") { val low = Db.queued().minOfOrNull { it.prio } ?: 0L; Db.save((Db.get(item.id) ?: item).copy(status = "queued", prio = low - 1)); Jobs.tick++; away(); return }
        // (3.34: without the time it was paused or waited for room or the charger: the app's estimates went by that too)
        val wall = (System.currentTimeMillis() - t0 - Convert.heldMs()).coerceAtLeast(1)
        val done = saved ?: entry(o).also { Db.save(it) }
        if (o.status == "done") {
            Jobs.savedThisRun += item.size - o.outSize
            Library.learnSpeed(wall, item.durMs)
            Learn.recordSpeed(o.denoise, wall, o.outPx)
            if (Over.dec(done.over).dest() >= Dest.REPLACE_TRASH && Originals.why(done).isNotEmpty()) Jobs.keptThisRun++
        } else if (o.status == "failed") Jobs.failedThisRun++
        Diag.count("queue.${o.status}")
        // original to the trash only after every check passed, the new file was saved and read back, and every piece of it was seen to be right
        try { Originals.trySilent(this) } catch (e: Throwable) { CrashLog.record(e, "originals") }
        if (o.status == "done" && Over.dec(item.over).share) notifyShare(done)
        stepped.clear()
        Jobs.doneThisRun++; Jobs.tick++
        away()
    }

    /** The next waiting file's quick analysis, done now on the CPU while the encoder chip is busy. */
    private fun prepareNext() {
        // 3.32: not while the phone is hot (it is done at the start of the next file instead, a few seconds)
        if (thermal() >= PowerManager.THERMAL_STATUS_MODERATE) { Diag.count("ahead.skipped_hot"); return }
        val nx = Db.nextQueued() ?: return
        if (Convert.ahead.containsKey(nx.id) || Db.job(nx.id) != null) return
        Convert.ahead[nx.id] = appScope.async(Dispatchers.Default) {
            try { val i = Probe.read(this@ConvertService, Uri.parse(nx.uri))
                if (Planner.make(i, null, early = true).skip != null) null else Analyze.quick(this@ConvertService, i) }
            catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
        }
    }

    /** 3.35: one loop at a time, also across two lives of the service: started again while the last one was still putting things
     *  away, both worked at once, one cleared what the other showed, and a file cancelled then went on without its entry. */
    private suspend fun loop() { val me = kotlinx.coroutines.currentCoroutineContext()[Job]; oneLoop.withLock { work(me) } }
    private suspend fun work(me: Job?) {
        // 3.33: the app's own tidying up after its start comes first (it could put a file just begun back in the queue)
        kotlinx.coroutines.withTimeoutOrNull(60_000) { com.goonightza.meconverter.core.App.ready.await() }
        // 3.32: measuring a file's quality (History) stops when converting starts: both on the CPU made the phone hot
        if (Jobs.qaId != 0L) { Quality.stopMeasuring(); Diag.count("measure.stopped_by_queue") }
        Jobs.running = true; Jobs.doneThisRun = 0; Jobs.savedThisRun = 0; Jobs.failedThisRun = 0; Jobs.keptThisRun = 0; Jobs.binnedThisRun = 0; Jobs.totalThisRun = Db.queued().size; stepped.clear()
        // still true after the app was killed mid-run (phone maker's battery saver): the app then carries on by itself, when
        // opened or a little later (keepGoing)
        Prefs.putBool("queueActive", true); NewVideos.keepGoing(this); if (Jobs.totalThisRun > 0) QueueLog.put("started, ${Jobs.totalThisRun} waiting")
        if (!Jobs.paused) holdWake()
        Db.requeueRunning()
        Caps.note()
        var now: Job? = null; var nowId = 0L; var worked = 0L
        try {
            // one file at a time (3.5, the user's choice): a long video then always gets two pieces at once, which is
            // what makes it fast (3.4 on the OnePlus 10T: 8.8x next to another file, 12–15x alone)
            while (true) {
                if (now?.isActive == true) {
                    // (3.33: the file being made does its own waiting before every piece. This loop asked too, twice a second, and
                    // wiped out what it was waiting for: the screen hardly ever said that the storage was full)
                    fgsTick(); if (Jobs.paused) lastMove = System.currentTimeMillis()
                    // 3.33: a file that has not moved for half an hour, with nothing to wait for, is left and the next one starts
                    if (!Jobs.paused && Jobs.waiting.isEmpty() && System.currentTimeMillis() - lastMove > stuckMost) {
                        Diag.count("queue.stuck"); Diag.note("queue.stuck", "${Jobs.stage} ${(Jobs.stagePct * 100).toInt()}% ${Diag.noteOf("speed.files").take(80)}"); now?.cancel()
                        val gone = kotlinx.coroutines.withTimeoutOrNull(30_000) { now?.join(); true } == true; if (!gone) Diag.count("queue.stuck_hard")
                        Db.get(nowId)?.takeIf { it.status != "done" }?.let { Work.drop(this, it.id); Db.save(it.copy(status = "failed", reason = t("ไฟล์นี้ค้างนานเกินไป จึงข้ามไว้ · ต้นฉบับยังอยู่", "This file stood still for too long and was left · the original is untouched"), ts = System.currentTimeMillis())); Jobs.failedThisRun++ }
                        files.remove(nowId); now = null; Jobs.slots.forEach { it.clear() }; Jobs.finishing = false; Jobs.tick++; continue }
                    delay(400); continue }
                gate(0)
                // (a start that comes just now either still finds this loop looking, or gets a loop of its own)
                val next = Db.nextQueued() ?: synchronized(turn) { Db.nextQueued().also { if (it == null) ending = true } } ?: break   // 3.28: the last file is made = everything is done, nothing comes after it
                // a warm phone cools down between files, so the chip runs at full speed again. 3.33: for a seventh of the time worked
                // since the last rest, a minute at most (it was up to a minute after every file, however short: many short clips
                // spent most of the night waiting)
                val rest = (worked / 7).coerceAtMost(60_000L)
                if (rest >= 4_000 && thermal() >= PowerManager.THERMAL_STATUS_LIGHT && !Jobs.override) {
                    Diag.count("cool.wait"); worked = 0; val r0 = System.currentTimeMillis(); Jobs.waiting = "cool"
                    while (System.currentTimeMillis() - r0 < rest && thermal() >= PowerManager.THERMAL_STATUS_LIGHT && !Jobs.paused && !Jobs.override) delay(1_000)
                    Jobs.waiting = "" ; continue }
                val item = Db.claimNext() ?: continue; nowId = item.id; if (next.id != item.id) Diag.count("queue.order_changed")
                // stopped and started again at once: the earlier work on this file ends first (both would write into one folder)
                files[item.id]?.let { old -> kotlinx.coroutines.withTimeoutOrNull(30_000) { old.join() } }
                val t0 = System.currentTimeMillis(); lastMove = t0
                now = appScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { try { one(0, item) } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "one"); Db.requeueRunning() } finally { kotlinx.coroutines.currentCoroutineContext()[Job]?.let { files.remove(item.id, it) }; worked += System.currentTimeMillis() - t0 } }.also { files[item.id] = it; it.start() }
                prepareNext()
            }
            Prefs.putBool("queueActive", false); NewVideos.keepGoing(this); if (Jobs.totalThisRun > 0) QueueLog.put("all done, ${Jobs.doneThisRun} made")
            if (Jobs.doneThisRun > 0) notifyDone() else notifyTrashWaiting()
        } catch (e: CancellationException) { now?.cancel(); Db.requeueRunning(); throw e }
        catch (e: Throwable) { CrashLog.record(e, "queue"); now?.cancel(); Db.requeueRunning() }
        finally {
            synchronized(turn) { if (job === me) ending = true }
            // 3.35: the file being made ends before anything else begins
            now?.let { n -> kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { kotlinx.coroutines.withTimeoutOrNull(30_000) { n.join() } } }
            Jobs.running = false; Jobs.slots.forEach { it.clear() }; Jobs.waiting = ""; Jobs.override = false; Jobs.tick++
            Convert.ahead.values.forEach { it.cancel() }; Convert.ahead.clear()
            letSleep()
            // the loop ends only when nothing is left (or on stop): a paused queue keeps waiting inside gate()
            synchronized(turn) { if (job === me) stopNow() }
        }
    }

    private fun stopNow() { Jobs.running = false; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(lastStart) }

    /** Android 15+: the daily limit for this kind of work was reached. Stop cleanly; the queue and finished pieces stay. */
    override fun onTimeout(startId: Int, fgsType: Int) { Diag.count("fgs.timeout"); QueueLog.put("Android's time for background work used up"); if (used.containsKey(other(fgsType))) Prefs.putLong("fgsOutAt", System.currentTimeMillis()); Ff.thaw(); job?.cancel(); Db.requeueRunning(); stopNow(); stopSelf()
        notifyGoOn(this, t("ครบเวลาทำงานเบื้องหลังที่ Android ให้ต่อวัน", "Android's daily time for background work is used up")) }

    override fun onDestroy() { Ff.thaw(); job?.cancel(); super.onDestroy() }

    // ---- notification
    private val nm get() = getSystemService(NotificationManager::class.java)
    private fun act(label: String, action: String) = Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_notif), label,
        PendingIntent.getForegroundService(this, action.hashCode(), Intent(this, ConvertService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
    private fun builder(paused: Boolean = Jobs.paused): Notification.Builder {
        nm.createNotificationChannel(NotificationChannel("convert", t("การบีบวิดีโอ", "Video conversion"), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).putExtra("go", "queue"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, "convert").setSmallIcon(R.drawable.ic_notif).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(if (paused) act(t("ทำต่อ", "Resume"), "resume") else act(t("พัก", "Pause"), "pause")).addAction(act(t("หยุด", "Stop"), "stop"))
    }
    @Volatile private var noteText = "MeConverter"
    private fun startFg(text: String, pct: Int) { noteText = text
        val n = builder().setContentTitle("MeConverter").setContentText(text).apply { if (pct >= 0) setProgress(100, pct, false) }.build()
        try { startForeground(1, n, fgType) } catch (e: Throwable) {
            // this kind's time for today is used up: the other one
            if (Build.VERSION.SDK_INT < 35) throw e; startForeground(1, n, other(fgType)); fgType = other(fgType); fgAt = System.currentTimeMillis(); Diag.count("fgs.other_kind_at_start") }
    }
    private var lastNote = 0L
    private fun notifyText(text: String, pct: Int, paused: Boolean = Jobs.paused) { noteText = text
        val n = builder(paused).setContentTitle("MeConverter").setContentText(text).apply { if (pct >= 0) setProgress(100, pct, false) }.build()
        nm.notify(1, n)
    }
    private fun notifyStage(name: String, s: Stage, p: Float) {
        if (Jobs.paused) return
        val now = System.currentTimeMillis(); if (now - lastNote < 1500) return; lastNote = now; fgsTick(); holdWake()
        val st = when (s) { Stage.ANALYZE -> t("วิเคราะห์", "Analysing"); Stage.ENCODE -> t("กำลังบีบ", "Converting")
            Stage.VERIFY -> t("ตรวจไฟล์", "Checking"); Stage.SAVE -> t("บันทึก", "Saving") }
        notifyText("${Jobs.doneThisRun + 1}/${Jobs.totalThisRun.coerceAtLeast(Jobs.doneThisRun + 1)} · $st ${(p * 100).toInt()}% · $name", (p * 100).toInt())
    }
    private fun notifyTrashWaiting() = notifyTrashWaiting(this)
    /** "Convert and share": done → one tap opens Android's share sheet with the new file. */
    private fun notifyShare(it: Item) {
        val send = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, Uri.parse(it.outUri)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val chooser = Intent.createChooser(send, t("ส่งวิดีโอที่บีบแล้ว", "Share the smaller video"))
        val note = Notification.Builder(this, "convert").setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(t("บีบเสร็จ พร้อมส่งต่อ", "Ready to share")).setContentText("${it.name} · ${mb(it.size)} → ${mb(it.outSize)}").setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, 4 + (it.id % 1000).toInt(), chooser, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
        nm.notify(4, note); Diag.count("share.ready")
    }
    private fun notifyDone() {
        notifyTrashWaiting()
        stopForeground(STOP_FOREGROUND_REMOVE)
        val n = Notification.Builder(this, "convert").setSmallIcon(R.drawable.ic_notif).setContentTitle(t("บีบเสร็จแล้ว", "All done"))
            .setContentText(listOfNotNull(t("${Jobs.doneThisRun} ไฟล์ · เล็กลง ", "${Jobs.doneThisRun} files · smaller by ") + mb(Jobs.savedThisRun),
                if (Jobs.keptThisRun > 0) t("เก็บต้นฉบับไว้ ${Jobs.keptThisRun} ไฟล์ (ตรวจไม่ครบ)", "${Jobs.keptThisRun} originals kept (not fully checked)") else null,
                if (Jobs.binnedThisRun > 0) t("ต้นฉบับ ${Jobs.binnedThisRun} ไฟล์ไปถังขยะแทนการลบถาวร (วัดความชัดไม่ได้)", "${Jobs.binnedThisRun} originals in the trash instead of deleted (quality not measured)") else null,
                if (Jobs.failedThisRun > 0) t("ไม่สำเร็จ ${Jobs.failedThisRun}", "${Jobs.failedThisRun} failed") else null).joinToString(" · ")).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
        nm.notify(2, n)
    }

    companion object {
        /** Emulator test only: shorter limits (a kind of background work, a file that stands still). Android gives 6 hours a kind;
         *  changed over well before that. */
        @Volatile var fgsMost = 5 * 3600_000L + 30 * 60_000L
        @Volatile var stuckMost = 30 * 60_000L
        /** Nothing can go on by itself: one tap does. */
        fun notifyGoOn(ctx: Context, why: String) { try {
            val nm = ctx.getSystemService(NotificationManager::class.java); nm.createNotificationChannel(NotificationChannel("convert", t("การบีบวิดีโอ", "Video conversion"), NotificationManager.IMPORTANCE_LOW))
            nm.notify(6, Notification.Builder(ctx, "convert").setSmallIcon(R.drawable.ic_notif).setContentTitle(t("คิวหยุดอยู่ · แตะเพื่อทำต่อ", "The queue stopped · tap to go on")).setContentText(why).setAutoCancel(true).setOnlyAlertOnce(true)
                .setContentIntent(PendingIntent.getActivity(ctx, 6, Intent(ctx, MainActivity::class.java).putExtra("go", "queue"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()) } catch (_: Throwable) {} }
        /**
         * Android lets an app move other apps' videos to the trash only while it is on screen. Originals still waiting get
         * one tap-to-finish notification; opening the app does it (no dialog when "Media management" is allowed).
         */
        fun notifyTrashWaiting(ctx: Context) {
            val n = Db.trashPending().size + Db.replacePending().size; if (n == 0) return
            val note = Notification.Builder(ctx, "convert").setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(if (Db.replacePending().isNotEmpty()) t("ต้นฉบับ $n ไฟล์รอแทนที่ด้วยไฟล์ใหม่", "$n originals waiting to be replaced")
                    else t("ต้นฉบับ $n ไฟล์รอย้ายไปถังขยะ", "$n originals waiting for the trash"))
                .setContentText(t("แตะเพื่อเปิดแอปแล้วย้ายให้เสร็จ", "Tap to open the app and finish")).setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(ctx, 3, Intent(ctx, MainActivity::class.java).putExtra("go", "history"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
            ctx.getSystemService(NotificationManager::class.java).notify(3, note); Diag.count("trash.waiting_note")
        }
        /** Files being converted now (item id → its work), whichever life of the service began them. */
        private val files = java.util.concurrent.ConcurrentHashMap<Long, Job>()
        /** Entries the user cancelled: not begun any more. */
        private val gone: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        private val oneLoop = kotlinx.coroutines.sync.Mutex()
        /**
         * One file cancelled, waiting or being made: its work ENDS first, then its entry and its folder go; the original is not
         * touched and the next file starts. 3.35: the one way to do it. There were two, chosen by what the screen showed, and one of
         * them took the entry and the folder away without stopping anything (OnePlus 10T: the film was made to its
         * end, unknown to the app). Finished in the very last moment = it stays as done.
         */
        suspend fun cancelNow(ctx: Context, id: Long) {
            gone.add(id); Convert.ahead.remove(id)?.cancel()
            for (go in 0..2) { val w = files[id] ?: break; w.cancel(); kotlinx.coroutines.withTimeoutOrNull(30_000) { w.join() }; if (w.isCompleted) files.remove(id, w) }
            if (Db.get(id)?.status == "done") gone.remove(id) else { Db.delete(id); Work.drop(ctx, id) }
            Diag.count("queue.cancel_file"); Jobs.tick++
        }
        fun cancelFile(ctx: Context, itemId: Long) { appScope.launch { try { cancelNow(ctx, itemId) } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "queue.cancel") } } }
        fun start(ctx: Context = appCtx, action: String? = null) {
            val i = Intent(ctx, ConvertService::class.java).apply { this.action = action }
            ctx.startForegroundService(i)
        }
    }
}
