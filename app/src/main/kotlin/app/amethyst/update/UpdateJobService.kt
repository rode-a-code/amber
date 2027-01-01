package app.amethyst.update

import android.app.job.JobParameters
import android.app.job.JobService
import android.util.Log
import app.amethyst.AmethystApp
import app.amethyst.core.update.UpdatePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The idle job of "Install updates automatically": checks GitHub, then downloads, verifies and
 * hands a newer release to Android's installer. Scheduled by [UpdateScheduler], only while the
 * phone is idle and on a network.
 */
class UpdateJobService : JobService() {

    @Volatile
    private var scope: CoroutineScope? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = jobScope
        jobScope.launch {
            try {
                run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "automatic update failed: ${e.javaClass.simpleName}")
            } finally {
                if (scope === jobScope) scope = null
                // Stopped by the system (onStopJob) means it reschedules itself by its period.
                if (jobScope.isActive) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        scope?.cancel()
        scope = null
        return false
    }

    override fun onDestroy() {
        scope?.cancel()
        scope = null
        super.onDestroy()
    }

    private suspend fun run() {
        val graph = AmethystApp.graph(this)
        val build = graph.updates.build.filterNotNull().first()
        val settings = graph.loadedSettings.filterNotNull().first()
        if (!UpdatePolicy.installsAutomatically(build.channel, settings.updates)) {
            graph.updateScheduler.setEnabled(false)
            return
        }
        val notice = graph.updates.checkForJob() ?: return
        // The switch may have been turned off or the APK declined while the check was on its way.
        val current = graph.loadedSettings.value ?: settings
        val apk = UpdatePolicy.automaticInstall(build.channel, current.updates, notice)?.apk ?: return
        graph.updateInstaller.installWhileIdle(apk)
    }

    private companion object {
        const val TAG = "Embersay"
    }
}
