package com.goonightza.meconverter.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.goonightza.meconverter.R
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.appScope
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** "Check converted files" and its repair in a foreground service: it carries on when the app is swiped away (3.14). */
class CheckService : Service() {
    private var job: Job? = null
    override fun onBind(intent: Intent?): IBinder? = null
    private val nm get() = getSystemService(NotificationManager::class.java)
    private fun note(text: String, pct: Int): Notification {
        nm.createNotificationChannel(NotificationChannel("convert", t("การบีบวิดีโอ", "Video conversion"), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 4, Intent(this, MainActivity::class.java).putExtra("go", "settings"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, "convert").setSmallIcon(R.drawable.ic_notif).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setContentTitle("MeConverter").setContentText(text).setProgress(100, pct, pct < 0).build()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try { startForeground(4, note(t("ตรวจไฟล์ที่บีบแล้ว…", "Checking converted files…"), -1), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
        catch (e: Throwable) { CrashLog.record(e, "check.fgs"); stopSelf(); return START_NOT_STICKY }
        if (job?.isActive == true) return START_NOT_STICKY
        val repair = intent?.action == "repair"
        var last = 0L
        val onP: (Float, String) -> Unit = { p, name -> val now = System.currentTimeMillis(); if (now - last > 1000) { last = now
            nm.notify(4, note((if (repair) t("ซ่อม ", "Repairing ") else t("ตรวจ ", "Checking ")) + "${(p * 100).toInt()}% · $name", (p * 100).toInt())) } }
        job = appScope.launch {
            try { if (repair) Recheck.repair(this@CheckService, onP) else Recheck.scan(this@CheckService, onP) }
            finally { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { job?.cancel(); super.onDestroy() }
    companion object {
        fun start(ctx: Context, action: String) = ctx.startForegroundService(Intent(ctx, CheckService::class.java).setAction(action))
    }
}
