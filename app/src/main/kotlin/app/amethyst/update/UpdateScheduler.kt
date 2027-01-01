package app.amethyst.update

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * The periodic [UpdateJobService] job of "Install updates automatically": about every 12 hours,
 * only on a network and only while the phone is not in use (required to be idle). Scheduling is
 * idempotent: a job already pending keeps its period, and switching the mode off cancels it.
 */
class UpdateScheduler(context: Context) {

    private val appContext = context.applicationContext
    private val jobs: JobScheduler? = appContext.getSystemService(JobScheduler::class.java)

    /** Schedules the job while [enabled], cancels it otherwise; a pending job's period is left alone. */
    fun setEnabled(enabled: Boolean) {
        val scheduler = jobs ?: return
        if (!enabled) {
            scheduler.cancel(JOB_ID)
            return
        }
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(appContext, UpdateJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setRequiresDeviceIdle(true)
            .setPeriodic(INTERVAL_MS)
            .build()
        val result = scheduler.schedule(job)
        if (result != JobScheduler.RESULT_SUCCESS) Log.w(TAG, "automatic update job not scheduled ($result)")
    }

    private companion object {
        const val TAG = "Embersay"
        const val JOB_ID = 1004
        const val INTERVAL_MS = 12 * 60 * 60 * 1000L
    }
}
