package app.amethyst.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import app.amethyst.AmethystApp
import app.amethyst.R

/**
 * Android's answer to the installer session: asks the user to confirm (starting Android's
 * confirmation while sayEmber is in front, else posting a notification that opens it), or reports
 * how the install ended and hands failures to [UpdateInstaller]. Answers for an abandoned session
 * are ignored.
 */
class UpdateInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val app = context.applicationContext as? AmethystApp ?: return
        val installer = app.graph.updateInstaller
        val notifier = UpdateNotifier(context)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = confirmation(intent)
                if (confirm == null) {
                    installer.onStatus(PackageInstaller.STATUS_FAILURE, context.getString(R.string.update_failed_prompt), sessionId)
                    return
                }
                if (!installer.onStatus(status, message, sessionId, confirm)) return
                val opened = app.appInFront &&
                    runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
                if (!opened && !notifier.postInstallPrompt(confirm)) {
                    installer.onStatus(PackageInstaller.STATUS_FAILURE, context.getString(R.string.update_failed_prompt), sessionId)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                if (!installer.onStatus(status, message, sessionId)) return
                notifier.cancelInstallPrompt()
            }
            else -> {
                if (!installer.onStatus(status, message, sessionId)) return
                notifier.cancelInstallPrompt()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun confirmation(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        }
}
