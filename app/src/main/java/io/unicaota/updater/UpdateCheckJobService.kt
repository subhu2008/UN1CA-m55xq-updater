package io.unicaota.updater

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
import androidx.core.app.NotificationCompat
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class UpdateCheckJobService : JobService() {
    companion object {
        private const val JOB_ID = 4100
        private const val CHANNEL_AVAILABLE = "ota_available"
        private const val NOTIF_AVAILABLE_ID = 1003

        const val INTERVAL_OFF = 0
        const val INTERVAL_DAILY = 1
        const val INTERVAL_WEEKLY = 2

        fun schedule(context: Context, intervalMode: Int) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            scheduler.cancel(JOB_ID)
            val periodMs = when (intervalMode) {
                INTERVAL_DAILY -> 24L * 60L * 60L * 1000L
                INTERVAL_WEEKLY -> 7L * 24L * 60L * 60L * 1000L
                else -> return
            }
            val info = JobInfo.Builder(
                JOB_ID,
                ComponentName(context, UpdateCheckJobService::class.java)
            )
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(periodMs)
                .setPersisted(true)
                .build()
            scheduler.schedule(info)
        }
    }

    private val executor = Executors.newSingleThreadExecutor()

    override fun onStartJob(params: JobParameters?): Boolean {
        executor.execute {
            try {
                val info = DeviceInfo.read()
                val baseUrl = OtaPrefs.effectiveManifestBaseUrl(this)
                val url = "$baseUrl/${info.variant}.json"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 20_000
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/json")
                }
                val body = try {
                    if (conn.responseCode !in 200..299) {
                        jobFinished(params, true)
                        return@execute
                    }
                    conn.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    conn.disconnect()
                }
                val entries = UpdateManifest.parse(body)
                val best = UpdateManifest.selectBest(entries, info)
                OtaPrefs.recordChecked(this)
                if (best != null) {
                    val lastNotified = OtaPrefs.lastNotifiedId(this)
                    if (best.id != lastNotified) {
                        OtaPrefs.recordNotifiedId(this, best.id)
                        postAvailableNotification(best)
                    }
                }
                jobFinished(params, false)
            } catch (_: Throwable) {
                jobFinished(params, true)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun postAvailableNotification(entry: UpdateEntry) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_AVAILABLE,
            getString(R.string.channel_available_name),
            NotificationManager.IMPORTANCE_DEFAULT
        )
        nm.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this,
            202,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val text = buildString {
            append(entry.version)
            if (entry.size > 0L) append(" • ${OtaPaths.formatBytes(entry.size)}")
            if (entry.incremental) append(" • Incremental") else append(" • Full ROM")
        }
        val notif = NotificationCompat.Builder(this, CHANNEL_AVAILABLE)
            .setSmallIcon(R.drawable.ic_status_update)
            .setContentTitle(getString(R.string.notif_available_title))
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        nm.notify(NOTIF_AVAILABLE_ID, notif)
    }
}
