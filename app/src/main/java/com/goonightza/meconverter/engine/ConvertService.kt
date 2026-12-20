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
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appCtx
import com.goonightza.meconverter.core.appScope
import com.goonightza.meconverter.core.mb
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the queue is doing right now, for the screens (Compose state). */
object Jobs {
    var running by mutableStateOf(false)
    var paused by mutableStateOf(false)
    /** "" · "charge" (waiting for the charger) · "hot" (phone too warm) · "space" (storage almost full) · "battery" (low, not charging) */
    var waiting by mutableStateOf("")
    var name by mutableStateOf("")
    var stage by mutableStateOf<Stage?>(null)
    var stagePct by mutableFloatStateOf(0f)
    var detail by mutableStateOf("")
    var night by mutableStateOf(false)
    var doneThisRun by mutableIntStateOf(0)
    var totalThisRun by mutableIntStateOf(0)
    var savedThisRun by mutableLongStateOf(0L)
    /** Bumped whenever a file finishes, so lists re-read the database. */
    var tick by mutableIntStateOf(0)
}

/**
 * Converts the queue in a foreground service (it keeps going with the screen off). Started only from the app's screen,
 * which Android requires for long work. Waits for the charger when asked, rests when the phone is hot, and puts an
 * interrupted file back in the queue. Android 15 limits this kind of work to about 6 hours a day: then it stops and
 * continues the next time it is started.
 */
class ConvertService : Service() {
    private var job: Job? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForeground first, always: returning before it crashes the app (MeBrown 1.46–1.47 lesson)
        try { startFg(t("เตรียมบีบวิดีโอ…", "Getting ready…"), -1) } catch (e: Throwable) { CrashLog.record(e, "fgs.start"); Diag.count("fgs.start_fail"); stopSelf(); return START_NOT_STICKY }
        Convert.gate = { need -> gate(need) }
        when (intent?.action) {
            // pause: FFmpeg is frozen where it is (nothing is lost); other steps stop at their next check
            "pause" -> { setPaused(true); Ff.freeze(); try { wake?.release() } catch (_: Throwable) {}; Diag.count("queue.pause")
                if (job?.isActive != true) job = appScope.launch { loop() }
                notifyText(pausedText(), -1, paused = true); return START_NOT_STICKY }
            // stop: the queue and every finished piece stay; the piece in progress is redone next time
            "stop" -> { setPaused(false); Ff.thaw(); job?.cancel(); job = null; Db.requeueRunning(); Diag.count("queue.stop"); stopNow(); return START_NOT_STICKY }
            else -> { if (Jobs.paused) Diag.count("queue.resume"); setPaused(false); Ff.thaw(); holdWake() }
        }
        if (job?.isActive != true) job = appScope.launch { loop() }
        return START_NOT_STICKY
    }

    private fun setPaused(p: Boolean) { Jobs.paused = p; Prefs.set("paused", p) }
    private fun pausedText() = t("พักไว้", "Paused") + (if (Jobs.name.isNotEmpty()) " · ${Jobs.name} ${(Jobs.stagePct * 100).toInt()}%" else "")
    private fun holdWake() {
        if (wake?.isHeld == true) return
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "meconverter:convert").apply { acquire(6 * 3600_000L) }
    }
    private fun batteryPct(): Int = try { (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } catch (_: Throwable) { 100 }
    private var lowBattery = false

    /** Waits while paused, while free space is short, while the battery is low (not charging) and while the phone is hot. */
    private suspend fun gate(need: Long) {
        var counted = ""
        while (true) {
            if (Jobs.paused) { Jobs.waiting = ""; delay(500); continue }
            val why = when {
                need > 0 && Convert.freeBytes(Work.base(this)) < need -> "space"
                !charging() && batteryPct().let { b -> if (lowBattery) b < 25 else b < 20 } -> { lowBattery = true; "battery" }
                thermal() >= PowerManager.THERMAL_STATUS_SEVERE -> "hot"
                else -> { lowBattery = false; "" }
            }
            if (why.isEmpty()) { Jobs.waiting = ""; return }
            Jobs.waiting = why
            if (counted != why) { Diag.count("queue.wait_$why"); counted = why
                notifyText(when (why) { "space" -> t("พื้นที่ใกล้เต็ม · พักรอ (ลบไฟล์เพื่อทำต่อ)", "Storage almost full · waiting (free some space)")
                    "battery" -> t("แบตต่ำ · รอชาร์จ", "Battery low · waiting for the charger"); else -> t("เครื่องร้อน · พักรอ", "Phone is hot · resting") }, -1) }
            delay(15_000)
        }
    }

    private fun charging() = (getSystemService(BATTERY_SERVICE) as BatteryManager).isCharging
    private fun thermal(): Int = try { (getSystemService(POWER_SERVICE) as PowerManager).currentThermalStatus } catch (_: Throwable) { 0 }

    private suspend fun loop() {
        Jobs.running = true; Jobs.doneThisRun = 0; Jobs.savedThisRun = 0; Jobs.totalThisRun = Db.queued().size
        if (!Jobs.paused) holdWake()
        Db.requeueRunning()
        try {
            while (true) {
                gate(0)
                val night = Db.nextQueued() == null
                val item = Db.nextQueued() ?: if (Prefs.night) Db.nightPending().firstOrNull() else null
                if (item == null) break
                // wait for the charger (setting, smallest mode, and always for the night pass)
                while ((Prefs.chargingOnly || night || item.mode == "small") && !charging()) { Jobs.waiting = "charge"; notifyText(t("รอเสียบชาร์จ", "Waiting for the charger"), -1); delay(15_000) }
                Jobs.waiting = ""
                Jobs.name = item.name; Jobs.night = night; Jobs.stage = Stage.ANALYZE; Jobs.stagePct = Db.job(item.id)?.pct ?: 0f; Jobs.detail = ""
                if (!night) Db.save(item.copy(status = "running")); Jobs.tick++
                Convert.onStage = { s, p, d -> Jobs.stage = s; Jobs.stagePct = p; if (d.isNotEmpty()) Jobs.detail = d; notifyStage(item.name, s, p) }
                val t0 = System.currentTimeMillis()
                val mode = if (night) "small" else item.mode
                val o = Convert.run(this, item, mode, night)
                val saved: com.goonightza.meconverter.core.Item
                if (night) {
                    // the night pass only replaces the earlier file when it really is smaller
                    saved = if (o.status == "done" && o.outSize < item.outSize) item.copy(outUri = o.outUri, outSize = o.outSize, outFp = o.outFp, crf = o.crf, vmaf = o.vmaf,
                        outCodec = o.codec, outW = o.w, outH = o.h, mode = "small", nightDone = 1, ts = System.currentTimeMillis()) else item.copy(nightDone = 1)
                    Diag.count("night.${o.status}")
                } else {
                    saved = item.copy(status = o.status, reason = o.reason, fp = o.fp.ifEmpty { item.fp }, outUri = o.outUri, outSize = o.outSize, outFp = o.outFp, crf = o.crf, vmaf = o.vmaf,
                        outCodec = o.codec, outW = o.w, outH = o.h, mode = o.mode.ifEmpty { item.mode }, ts = System.currentTimeMillis(),
                        srcW = if (o.srcW > 0) o.srcW else item.srcW, srcH = if (o.srcH > 0) o.srcH else item.srcH, srcCodec = o.srcCodec.ifEmpty { item.srcCodec })
                    if (o.status == "done") { Jobs.savedThisRun += item.size - o.outSize; Library.learnSpeed(mode, System.currentTimeMillis() - t0, item.durMs) }
                    Diag.count("queue.${o.status}")
                }
                Db.save(saved)
                // original to the trash only after every check passed and the new file was saved and read back
                Originals.mark(saved); Originals.trySilent(this)
                Jobs.doneThisRun++; Jobs.tick++
                if (thermal() >= PowerManager.THERMAL_STATUS_MODERATE) delay(20_000)
            }
            notifyDone()
        } catch (e: CancellationException) { Db.requeueRunning(); throw e }
        catch (e: Throwable) { CrashLog.record(e, "queue"); Db.requeueRunning() }
        finally {
            Jobs.running = false; Jobs.stage = null; Jobs.waiting = ""; Jobs.tick++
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
        val st = when (s) { Stage.ANALYZE -> t("วิเคราะห์", "Analysing"); Stage.TEST -> t("ทดสอบคุณภาพ", "Testing quality"); Stage.ENCODE -> t("กำลังบีบ", "Converting")
            Stage.VERIFY -> t("ตรวจไฟล์", "Checking"); Stage.SAVE -> t("บันทึก", "Saving") }
        notifyText("${Jobs.doneThisRun + 1}/${Jobs.totalThisRun.coerceAtLeast(Jobs.doneThisRun + 1)} · $st ${(p * 100).toInt()}% · $name", (p * 100).toInt())
    }
    /**
     * Android lets an app move other apps' videos to the trash only while it is on screen. Originals still waiting get
     * one tap-to-finish notification; opening the app does it (no dialog when "Media management" is allowed).
     */
    private fun notifyTrashWaiting() {
        val n = Db.trashPending().size; if (n == 0) return
        val note = Notification.Builder(this, "convert").setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(t("ต้นฉบับ $n ไฟล์รอย้ายไปถังขยะ", "$n originals waiting for the trash"))
            .setContentText(t("แตะเพื่อเปิดแอปแล้วย้ายให้เสร็จ", "Tap to open the app and finish")).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java).putExtra("go", "history"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
        nm.notify(3, note); Diag.count("trash.waiting_note")
    }
    private fun notifyDone() {
        notifyTrashWaiting()
        stopForeground(STOP_FOREGROUND_REMOVE)
        val n = Notification.Builder(this, "convert").setSmallIcon(R.drawable.ic_notif).setContentTitle(t("บีบเสร็จแล้ว", "All done"))
            .setContentText(t("ได้พื้นที่คืน ", "Space freed ") + mb(Jobs.savedThisRun)).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
        nm.notify(2, n)
    }

    companion object {
        fun start(ctx: Context = appCtx, action: String? = null) {
            val i = Intent(ctx, ConvertService::class.java).apply { this.action = action }
            ctx.startForegroundService(i)
        }
    }
}
