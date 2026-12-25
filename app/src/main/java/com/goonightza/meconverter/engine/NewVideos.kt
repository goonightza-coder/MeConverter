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
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import com.goonightza.meconverter.R
import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appScope
import com.goonightza.meconverter.core.launchSafe
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.ui.MainActivity

/**
 * "Convert new videos by themselves": Android wakes the app when its video list changes (a JobScheduler content
 * trigger, so nothing runs in between), the new videos worth converting are queued, and the converter starts.
 * Nothing leaves the phone; the usual rules (charger, battery, heat, pause) still apply in the converter.
 */
class NewVideos : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        if (params.jobId == KEEP) { appScope.launchSafe("keepgoing") { try { goOn(applicationContext) } finally { jobFinished(params, false) } }; return true }
        appScope.launchSafe("newvideos") {
            try { run(applicationContext) } finally { schedule(applicationContext); jobFinished(params, false) }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean = false

    companion object {
        private const val ID = 7301
        private const val KEEP = 7303

        /**
         * 3.33: while a queue is being worked through, Android looks in every quarter of an hour (also after a restart of the
         * phone): when the phone closed the app in the middle of the night, the queue goes on without anyone opening it.
         */
        fun keepGoing(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (!Prefs.bool("queueActive", false)) { js.cancel(KEEP); return }
            if (js.getPendingJob(KEEP) != null) return
            try { js.schedule(JobInfo.Builder(KEEP, ComponentName(ctx, NewVideos::class.java)).setPeriodic(15 * 60_000L).setPersisted(true).build()) }
            catch (e: Throwable) { CrashLog.record(e, "keepgoing.schedule") }
        }
        internal suspend fun goOn(ctx: Context) {
            kotlinx.coroutines.withTimeoutOrNull(60_000) { com.goonightza.meconverter.core.App.ready.await() }
            if (!Prefs.bool("queueActive", false) || Prefs.paused || Jobs.running) return
            if (com.goonightza.meconverter.core.Db.queued().isEmpty()) { Prefs.putBool("queueActive", false); keepGoing(ctx); return }
            // Android's time for today is used up: not again for a few hours
            if (System.currentTimeMillis() - Prefs.long("fgsOutAt", 0) < 3 * 3600_000L) return
            Diag.count("queue.went_on"); QueueLog.put("went on by itself")
            try { ConvertService.start(ctx) } catch (e: Throwable) { Diag.count("queue.go_on_refused"); ConvertService.notifyGoOn(ctx, t("เครื่องปิดแอประหว่างบีบ", "The phone closed the app in the middle")) }
        }

        /** Armed while the setting is on (called at app start and when the setting changes). */
        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (!Prefs.autoNew) { js.cancel(ID); return }
            try {
                val job = JobInfo.Builder(ID, ComponentName(ctx, NewVideos::class.java))
                    .addTriggerContentUri(JobInfo.TriggerContentUri(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
                    // a minute of quiet first: a camera or download is finished writing the file by then
                    .setTriggerContentUpdateDelay(60_000).setTriggerContentMaxDelay(10 * 60_000)
                    .build()
                js.schedule(job)
            } catch (e: Throwable) { CrashLog.record(e, "newvideos.schedule") }
        }

        private suspend fun run(ctx: Context) {
            if (!Prefs.autoNew) return
            val perm = if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_VIDEO else android.Manifest.permission.READ_EXTERNAL_STORAGE
            if (ctx.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) return
            Library.scan(ctx)
            val fresh = Library.fresh
            if (fresh.isEmpty()) return
            Library.enqueue(fresh); Library.seenNew(); Jobs.tick++
            Diag.count("auto.new_queued"); Diag.note("auto.new", "${fresh.size} new videos queued")
            if (Prefs.paused) return
            // the app may start its converter from here (it is allowed to run in the background); if Android says no,
            // a notification lets the user start it with one tap
            try { ConvertService.start(ctx) } catch (e: Throwable) {
                Diag.count("auto.start_refused")
                val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
                nm.createNotificationChannel(NotificationChannel("convert", t("การบีบวิดีโอ", "Video conversion"), NotificationManager.IMPORTANCE_LOW))
                val open = PendingIntent.getActivity(ctx, 9, Intent(ctx, MainActivity::class.java).putExtra("go", "queue"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                nm.notify(9, Notification.Builder(ctx, "convert").setSmallIcon(R.drawable.ic_notif)
                    .setContentTitle(t("มีวิดีโอใหม่ ${fresh.size} คลิปในคิว", "${fresh.size} new videos queued"))
                    .setContentText(t("แตะเพื่อเริ่มบีบ", "Tap to start converting")).setContentIntent(open).setAutoCancel(true).build())
            }
        }
    }
}
