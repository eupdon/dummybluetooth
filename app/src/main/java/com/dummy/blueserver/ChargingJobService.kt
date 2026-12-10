package com.dummy.blueserver

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat

class ChargingJobService : JobService() {

    companion object {
        private const val TAG = "ChargingJobService"
        private const val JOB_ID = 2001
        private const val PERIOD_MS = 15 * 60 * 1000L

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val component = ComponentName(context, ChargingJobService::class.java)
            val job = JobInfo.Builder(JOB_ID, component)
                .setRequiresCharging(true)
                .setPersisted(true)
                .setPeriodic(PERIOD_MS)
                .build()

            try {
                scheduler.schedule(job)
                Log.d(TAG, "Charging watchdog job scheduled")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to schedule charging watchdog job", e)
            }
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
            Log.w(TAG, "Battery optimization is not ignored; skipping service start")
            return false
        }

        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, HidForegroundService::class.java)
            )
            Log.d(TAG, "HID service start requested by charging watchdog")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start HID service from charging watchdog", e)
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
