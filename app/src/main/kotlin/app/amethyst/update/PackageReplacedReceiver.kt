package app.amethyst.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Android replaced sayEmber: the notice of the new version goes, and a quiet one says which
 * version is on the phone now; a tap opens the app.
 */
class PackageReplacedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val notifier = UpdateNotifier(context)
        notifier.cancel()
        notifier.cancelInstallPrompt()
        notifier.postUpdated(app.amethyst.BuildConfig.VERSION_NAME)
    }
}
