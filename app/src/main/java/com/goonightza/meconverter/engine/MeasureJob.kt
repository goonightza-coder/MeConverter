package com.goonightza.meconverter.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.goonightza.meconverter.R
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appScope
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 3.22: finishes quality measuring that is still waiting when the converter is gone (the app swiped away, closed by the
 * phone, or the phone restarted). Android starts it by itself; it measures without a foreground service, which an app
 * may not start from the background. While the converter runs, the converter measures and this only looks in again later.
 */
class MeasureJob : JobService() {
    private var job: Job? = null
    /** This look is over: Android ending it now (the next one was just asked for) must not add a second, earlier one. */
    @Volatile private var over = false

    override fun onStartJob(params: JobParameters): Boolean {
        over = false
        job = appScope.launch(Dispatchers.IO) {
            val more = try { work(applicationContext) } catch (e: CancellationException) { throw e }
                catch (e: Throwable) { CrashLog.record(e, "measurejob"); Db.qaCount() > 0 }
            over = true; jobFinished(params, false)
            // the same job number: asked for again only after this run is over (asking earlier would stop it)
            if (more) schedule(applicationContext, LATER_MS)
        }
        return true
    }

    /** Android wants the time back (its limit is about 10 minutes): the file being measured is measured again next time. */
    override fun onStopJob(params: JobParameters): Boolean { if (over) return false; job?.cancel(); Diag.count("measurejob.stopped"); return true }

    companion object {
        private const val ID = 7302
        private const val NOTE = 5
        private const val FIRST_MS = 5 * 60_000L
        private const val LATER_MS = 10 * 60_000L
        /** A phone that stays warm (hot weather, a game): measured anyway after this many looks, about an hour. */
        private const val WARM_LOOKS = 6
        /** Off only in tests that look at the waiting list themselves. */
        @Volatile var on = true

        /** Something waits to be measured: make sure Android comes back for it. Leaves a job already asked for alone. */
        fun ensure(ctx: Context) {
            if (!on) return
            if (Db.qaCount() == 0) { done(ctx); return }
            if (ctx.getSystemService(JobScheduler::class.java)?.getPendingJob(ID) == null) schedule(ctx, FIRST_MS)
        }

        fun schedule(ctx: Context, delayMs: Long) {
            if (!on) return
            try {
                ctx.getSystemService(JobScheduler::class.java)?.schedule(JobInfo.Builder(ID, ComponentName(ctx, MeasureJob::class.java))
                    .setMinimumLatency(delayMs).setRequiresBatteryNotLow(true).setRequiresCharging(Prefs.chargingOnly)
                    .setPersisted(true).build())   // still asked for after a restart
            } catch (e: Throwable) { CrashLog.record(e, "measurejob.schedule") }
        }

        /** Nothing left to measure. */
        fun done(ctx: Context) {
            Prefs.putInt("qaWarmLooks", 0)
            try { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTE) } catch (_: Throwable) {}
        }

        /** Measures what waits. True = something still waits, come back later. */
        private suspend fun work(ctx: Context): Boolean {
            if (!on) return false   // asked for before a test switched it off
            if (Db.qaCount() == 0) { done(ctx); return false }
            if (Jobs.running || Prefs.paused) return true
            val looks = Prefs.int("qaWarmLooks", 0)
            val patient = looks < WARM_LOOKS
            if (Quality.warmNow() && patient) {
                Prefs.putInt("qaWarmLooks", looks + 1); Diag.count("measurejob.warm")
                note(ctx, t("รอเครื่องเย็น แล้วจะตรวจต่อเอง · ไฟล์ใหม่ใช้ดูได้แล้ว", "Waiting for the phone to cool, then it carries on · the new file is ready to watch"), false)
                return true
            }
            Diag.count("measurejob.run")
            val before = Db.nextQueued()   // waiting files only: one being made has its converter
            note(ctx, t("กำลังตรวจ… ต้นฉบับยังอยู่ครบ", "Checking… the originals are still in place"), true)
            // the picture check stops at a warm phone or a new file and carries on at the next look
            Quality.drain(gated = false, stop = { Jobs.running || Prefs.paused || (patient && Quality.warmNow()) }) { id -> Db.get(id)?.let { Originals.mark(it) }; Originals.trySilent(ctx); Jobs.tick++ }
            val left = Db.qaCount() > 0
            if (!left) { done(ctx); ConvertService.notifyTrashWaiting(ctx) }
            // a file off its original was queued to be made again: started here only when nothing else was waiting (a queue
            // the user stopped stays stopped); if Android refuses a start from the background, opening the app does it
            if (before == null && !Jobs.running && Db.nextQueued() != null) { Prefs.putBool("queueActive", true)
                try { ConvertService.start(ctx) } catch (_: Throwable) { Diag.count("measurejob.start_refused") } }
            return left
        }

        private fun note(ctx: Context, text: String, busy: Boolean) {
            try {
                val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
                nm.createNotificationChannel(NotificationChannel("convert", t("การบีบวิดีโอ", "Video conversion"), NotificationManager.IMPORTANCE_LOW))
                val open = PendingIntent.getActivity(ctx, 10, Intent(ctx, MainActivity::class.java).putExtra("go", "queue"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                nm.notify(NOTE, Notification.Builder(ctx, "convert").setSmallIcon(R.drawable.ic_notif).setOnlyAlertOnce(true).setContentIntent(open)
                    .setContentTitle(t("ตรวจคุณภาพ ${Db.qaCount()} ไฟล์", "Quality check · ${Db.qaCount()} files")).setContentText(text)
                    .apply { if (busy) setProgress(0, 0, true) }.build())
            } catch (e: Throwable) { CrashLog.record(e, "measurejob.note") }
        }
    }
}
