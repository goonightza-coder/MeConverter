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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    /** Quality measuring in progress (files left). */
    var measuring by mutableIntStateOf(0)
    /** The file being measured (0 = none), how far, and what it waits for: "" · "cool" (warm phone) · "busy" (a file being finished). */
    var qaId by mutableLongStateOf(0L)
    var qaPct by mutableFloatStateOf(0f)
    var qaWait by mutableStateOf("")
    /** Pieces whose picture is checked, "38/70" ("" while the quality is measured). */
    var qaPart by mutableStateOf("")
    /** Every file is made; only quality measuring is left. */
    var onlyMeasuring by mutableStateOf(false)
    // the first converter, for screens that show one file
    val name get() = slots[0].name.ifEmpty { slots[1].name }
    val stage get() = slots[0].stage ?: slots[1].stage
    val stagePct get() = if (slots[0].stage != null) slots[0].pct else slots[1].pct
    val detail get() = if (slots[0].stage != null) slots[0].detail else slots[1].detail
    var doneThisRun by mutableIntStateOf(0)
    var totalThisRun by mutableIntStateOf(0)
    var savedThisRun by mutableLongStateOf(0L)
    /** Bumped whenever a file finishes, so lists re-read the database. */
    var tick by mutableIntStateOf(0)
}

/**
 * Converts the queue in a foreground service (it keeps going with the screen off). No charger needed. One or two files
 * at a time (whichever this phone does faster), the next file's quick analysis prepared while the current one encodes,
 * and quality measured on the CPU next to the encoder chip. Rests when the phone is hot, the battery is low (setting)
 * or storage is short. Android 15 limits this kind of work to about 6 hours a day: then it stops and continues the
 * next time it is started.
 */
class ConvertService : Service() {
    private var job: Job? = null
    /** Files being converted now (item id → its work), so one of them can be cancelled alone. */
    private val files = java.util.concurrent.ConcurrentHashMap<Long, Job>()
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForeground first, always: returning before it crashes the app (MeBrown 1.46–1.47 lesson)
        try { startFg(t("เตรียมบีบวิดีโอ…", "Getting ready…"), -1) } catch (e: Throwable) { CrashLog.record(e, "fgs.start"); Diag.count("fgs.start_fail"); stopSelf(); return START_NOT_STICKY }
        Convert.gate = { need -> gate(need) }
        when (intent?.action) {
            // pause: the piece being encoded stops (it is made again on resume); finished pieces stay; FFmpeg is frozen
            "pause" -> { setPaused(true); Ff.freeze(); try { wake?.release() } catch (_: Throwable) {}; Diag.count("queue.pause")
                if (job?.isActive != true) job = appScope.launch { loop() }
                notifyText(pausedText(), -1, paused = true); return START_NOT_STICKY }
            // stop: the queue and every finished piece stay; the piece in progress is redone next time
            "stop" -> { Prefs.putBool("queueActive", false); setPaused(false); Ff.thaw(); job?.cancel(); job = null; Db.requeueRunning(); Diag.count("queue.stop"); stopNow(); return START_NOT_STICKY }
            "now" -> { Jobs.override = true; Diag.count("queue.convert_now") }
            // one file cancelled: its work and its queue entry go, the original is not touched, the next file starts
            "cancel" -> { val id = intent.getLongExtra("id", -1L); val w = files[id]
                if (w != null) { w.cancel(); appScope.launch { w.join(); Work.drop(this@ConvertService, id); Db.delete(id); Convert.ahead.remove(id)?.cancel(); Diag.count("queue.cancel_file"); Jobs.tick++ } }
                return START_NOT_STICKY }
            else -> { if (Jobs.paused) Diag.count("queue.resume"); setPaused(false); Ff.thaw(); holdWake() }
        }
        if (job?.isActive != true) job = appScope.launch { loop() }
        return START_NOT_STICKY
    }

    private fun setPaused(p: Boolean) { Jobs.slots.forEach { it.t0 = 0L }; Jobs.paused = p; Prefs.set("paused", p) }
    private fun pausedText() = t("พักไว้", "Paused") + (if (Jobs.name.isNotEmpty()) " · ${Jobs.name} ${(Jobs.stagePct * 100).toInt()}%" else "")
    private fun holdWake() {
        if (wake?.isHeld == true) return
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "meconverter:convert").apply { acquire(6 * 3600_000L) }
    }
    private fun batteryPct(): Int = try { (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } catch (_: Throwable) { 100 }
    private var lowBattery = false

    /** Waits while paused, while free space is short, for the charger (setting), while the battery is low and while the phone is hot. */
    private suspend fun gate(need: Long) {
        var counted = ""
        while (true) {
            if (Jobs.paused) { Jobs.waiting = ""; delay(500); continue }
            val low = Prefs.batLow
            val why = when {
                need > 0 && Convert.freeBytes(Work.base(this)) < need -> "space"
                Prefs.chargingOnly && !Jobs.override && !charging() -> "charge"
                low > 0 && !Jobs.override && !charging() && batteryPct().let { b -> if (lowBattery) b < low + 5 else b < low } -> { lowBattery = true; "battery" }
                thermal() >= PowerManager.THERMAL_STATUS_SEVERE -> "hot"
                else -> { lowBattery = false; "" }
            }
            if (why.isEmpty()) { Jobs.waiting = ""; return }
            Jobs.waiting = why
            if (counted != why) { Diag.count("queue.wait_$why"); counted = why
                notifyText(when (why) { "space" -> t("พื้นที่ใกล้เต็ม · พักรอ (ลบไฟล์เพื่อทำต่อ)", "Storage almost full · waiting (free some space)")
                    "charge" -> t("รอเสียบชาร์จ", "Waiting for the charger")
                    "battery" -> t("แบตต่ำ · พักรอ", "Battery low · waiting"); else -> t("เครื่องร้อน · พักรอ", "Phone is hot · resting") }, -1) }
            delay(if (why == "space") 15_000 else 3_000)
        }
    }

    private fun charging() = (getSystemService(BATTERY_SERVICE) as BatteryManager).isCharging
    private fun thermal(): Int = try { (getSystemService(POWER_SERVICE) as PowerManager).currentThermalStatus } catch (_: Throwable) { 0 }

    /** One file on one converter. */
    private suspend fun one(slot: Int, item: Item, together: () -> Boolean) {
        val sl = Jobs.slots[slot]
        sl.name = item.name; sl.stage = Stage.ANALYZE; sl.pct = Db.job(item.id)?.pct ?: 0f; sl.detail = ""; sl.itemId = item.id; sl.t0 = 0L; sl.durMs = item.durMs; Jobs.tick++
        val t0 = System.currentTimeMillis(); var tog = together()
        Jobs.finishing = false
        val o = try { Convert.run(this, item) { s, p, d -> sl.stage = s; sl.pct = p; if (d.isNotEmpty()) sl.detail = d
                if (s == Stage.ENCODE && sl.t0 == 0L && !Jobs.paused) { sl.p0 = p; sl.t0 = System.currentTimeMillis() }; tog = tog && together(); notifyStage(item.name, s, p) } }
            catch (e: CancellationException) { sl.clear(); Jobs.tick++; Jobs.finishing = false; throw e }
            finally { Jobs.finishing = false }
        val wall = System.currentTimeMillis() - t0
        val now = Db.get(item.id) ?: item
        // sound left out by the "all files" setting: noted on the file, so its original is kept
        val ov = if (o.muted) Over.dec(now.over).let { it.copy(o = it.o.copy(mute = true)) }.enc() else now.over
        val saved = now.copy(over = ov, status = o.status, reason = o.reason, fp = o.fp.ifEmpty { item.fp }, outUri = o.outUri, outSize = o.outSize, outFp = o.outFp, crf = o.kbps, vmaf = o.vmaf,
            outCodec = o.codec, outW = o.w, outH = o.h, mode = "fast", ts = System.currentTimeMillis(),
            srcW = if (o.srcW > 0) o.srcW else item.srcW, srcH = if (o.srcH > 0) o.srcH else item.srcH, srcCodec = o.srcCodec.ifEmpty { item.srcCodec })
        Db.save(saved)
        if (o.status == "done") {
            Jobs.savedThisRun += item.size - o.outSize
            Library.learnSpeed(wall, item.durMs)
            Learn.recordSpeed(o.denoise, wall, o.outPx)
            Learn.recordFile(o.srcPx / (wall / 1000.0).coerceAtLeast(0.05), tog)
        }
        Diag.count("queue.${o.status}")
        // original to the trash only after every check passed, the new file was saved and read back, and its quality measured
        Originals.mark(saved); Originals.trySilent(this)
        if (o.status == "done" && Over.dec(item.over).share) notifyShare(saved)
        Jobs.doneThisRun++; Jobs.tick++
        sl.clear()
    }

    /** The next waiting file's quick analysis, done now on the CPU while the encoder chip is busy. */
    private fun prepareNext() {
        val nx = Db.nextQueued() ?: return
        if (Convert.ahead.containsKey(nx.id) || Db.job(nx.id) != null) return
        Convert.ahead[nx.id] = appScope.async(Dispatchers.Default) {
            try { val i = Probe.read(this@ConvertService, Uri.parse(nx.uri))
                if (Planner.make(i, null, early = true).skip != null) null else Analyze.quick(this@ConvertService, i) }
            catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
        }
    }

    private suspend fun loop() {
        Jobs.running = true; Jobs.doneThisRun = 0; Jobs.savedThisRun = 0; Jobs.totalThisRun = Db.queued().size
        // still true after the app was killed mid-run (phone maker's battery saver): the app then carries on by itself when opened
        Prefs.putBool("queueActive", true)
        if (!Jobs.paused) holdWake()
        Db.requeueRunning()
        Caps.note()
        try {
            coroutineScope {
                // quality of finished files, next to the converters (CPU, low thread count)
                var qa: kotlinx.coroutines.Job? = null
                // next to the converters: quality only. Pictures (every piece): when nothing is left to convert (3.23)
                fun startQa(pictures: Boolean = false) { if (qa?.isActive != true && (pictures || !Quality.warmNow()) && (if (pictures) Db.qaCount() > 0 else Db.qaVmafLeft())) qa = launch(Dispatchers.IO) { Jobs.measuring = Db.qaCount()
                    Quality.drain(pictures = pictures) { id -> Jobs.measuring = Db.qaCount(); Db.get(id)?.let { Originals.mark(it) }; Originals.trySilent(this@ConvertService); Jobs.tick++ }
                    Jobs.measuring = 0 } }
                val busy = arrayOfNulls<kotlinx.coroutines.Job>(2)
                while (true) {
                    startQa()
                    gate(0)
                    val left = Db.queued().count { it.status == "queued" }
                    // one file at a time (3.5, the user's choice): a long video then always gets two pieces at once, which is
                    // what makes it fast (3.4 on the OnePlus 10T: 8.8x next to another file, 12–15x alone)
                    val want = 1
                    for (s in 0 until want) {
                        if (busy[s]?.isActive == true) continue
                        if (s == 1 && busy[0]?.isActive != true) continue
                        // a warm phone gets up to a minute to cool down between files: the chip then runs at full speed again
                        // instead of slowing for the whole next file (only when something is waiting)
                        if (thermal() >= PowerManager.THERMAL_STATUS_LIGHT && Db.nextQueued() != null && !Jobs.override) {
                            Diag.count("cool.wait"); var c = 0; Jobs.waiting = "cool"
                            while (c < 24 && thermal() >= PowerManager.THERMAL_STATUS_LIGHT && !Jobs.paused && !Jobs.override) { delay(2_500); c++ }
                            Jobs.waiting = "" }
                        val item = Db.claimNext() ?: break
                        busy[s] = launch { try { one(s, item) { busy.count { it?.isActive == true } == 2 } } finally { files.remove(item.id) } }.also { files[item.id] = it }
                        prepareNext()
                    }
                    if (busy.none { it?.isActive == true } && Db.nextQueued() == null) {
                        // last files' quality; a file queued meanwhile starts at once (3.10: it waited for the measuring,
                        // then the loop ended and the file sat in the queue)
                        // 3.22: said plainly instead of leaving the last file's text up while it waits for a cool phone
                        suspend fun waitQa() { if (qa?.isActive != true) return
                            Jobs.onlyMeasuring = true; var said = ""
                            while (qa?.isActive == true && Db.nextQueued() == null) {
                                val s = if (Jobs.waiting.isNotEmpty() || Jobs.paused) "" else measuringText()
                                if (s.isEmpty()) said = "" else if (s != said) { said = s; notifyText(s, if (Jobs.qaWait.isEmpty()) (Jobs.qaPct * 100).toInt() else -1) }
                                delay(400) }
                            Jobs.onlyMeasuring = false }
                        waitQa()   // the measuring that ran next to the last file
                        if (Db.nextQueued() == null) { startQa(pictures = true); waitQa() }
                        if (Db.nextQueued() != null) { Diag.count("queue.joined_late"); continue }
                        // the phone's one-time keyframe test, only now that nothing waits (never delays a file)
                        try { Experiment.runIfReady() } catch (e: CancellationException) { throw e } catch (e: Throwable) { CrashLog.record(e, "exp") }
                        if (Db.nextQueued() != null) { Diag.count("queue.joined_late"); continue }
                        break
                    }
                    delay(400)
                }
            }
            Prefs.putBool("queueActive", false)
            notifyDone()
        } catch (e: CancellationException) { Db.requeueRunning(); throw e }
        catch (e: Throwable) { CrashLog.record(e, "queue"); Db.requeueRunning() }
        finally {
            Jobs.running = false; Jobs.slots.forEach { it.clear() }; Jobs.waiting = ""; Jobs.override = false; Jobs.measuring = 0; Jobs.onlyMeasuring = false; Jobs.tick++
            MeasureJob.ensure(this)   // stopped with measuring left: Android takes it up later
            Convert.ahead.values.forEach { it.cancel() }; Convert.ahead.clear()
            try { wake?.release() } catch (_: Throwable) {}
            // the loop ends only when nothing is left (or on stop): a paused queue keeps waiting inside gate()
            stopNow()
        }
    }

    private fun stopNow() { Jobs.running = false; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }

    /** Android 15+: the daily limit for this kind of work was reached. Stop cleanly; the queue and finished pieces stay. */
    override fun onTimeout(startId: Int, fgsType: Int) { Diag.count("fgs.timeout"); Ff.thaw(); job?.cancel(); Db.requeueRunning(); stopNow() }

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
    private fun startFg(text: String, pct: Int) {
        val n = builder().setContentTitle("MeConverter").setContentText(text).apply { if (pct >= 0) setProgress(100, pct, false) }.build()
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(1, n, type)
    }
    private var lastNote = 0L
    private fun notifyText(text: String, pct: Int, paused: Boolean = Jobs.paused) {
        val n = builder(paused).setContentTitle("MeConverter").setContentText(text).apply { if (pct >= 0) setProgress(100, pct, false) }.build()
        nm.notify(1, n)
    }
    private fun notifyStage(name: String, s: Stage, p: Float) {
        if (Jobs.paused) return
        val now = System.currentTimeMillis(); if (now - lastNote < 1500) return; lastNote = now
        val st = when (s) { Stage.ANALYZE -> t("วิเคราะห์", "Analysing"); Stage.ENCODE -> t("กำลังบีบ", "Converting")
            Stage.VERIFY -> t("ตรวจไฟล์", "Checking"); Stage.SAVE -> t("บันทึก", "Saving") }
        notifyText("${Jobs.doneThisRun + 1}/${Jobs.totalThisRun.coerceAtLeast(Jobs.doneThisRun + 1)} · $st ${(p * 100).toInt()}% · $name", (p * 100).toInt())
    }
    private fun measuringText() = t("บีบเสร็จแล้ว · ", "Converted · ") + when (Jobs.qaWait) {
        "cool" -> t("รอเครื่องเย็นเพื่อตรวจคุณภาพ", "waiting for the phone to cool to check quality")
        else -> if (Jobs.qaPart.isNotEmpty()) t("ตรวจภาพ ${Jobs.qaPart} ชิ้น", "checking pictures ${Jobs.qaPart}")
            else t("ตรวจคุณภาพ ${(Jobs.qaPct * 100).toInt()}%", "checking quality ${(Jobs.qaPct * 100).toInt()}%") }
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
            .setContentText(t("เล็กลง ", "Smaller by ") + mb(Jobs.savedThisRun)).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
        nm.notify(2, n)
    }

    companion object {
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
        fun cancelFile(ctx: Context, itemId: Long) {
            ctx.startForegroundService(Intent(ctx, ConvertService::class.java).setAction("cancel").putExtra("id", itemId))
        }
        fun start(ctx: Context = appCtx, action: String? = null) {
            val i = Intent(ctx, ConvertService::class.java).apply { this.action = action }
            ctx.startForegroundService(i)
        }
    }
}
