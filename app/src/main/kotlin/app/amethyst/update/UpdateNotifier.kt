package app.amethyst.update

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import app.amethyst.R
import app.amethyst.core.update.UpdateNotice
import app.amethyst.ui.MainActivity

/**
 * The notifications about sayEmber itself, on the quiet channel "Updates": a new release (a tap
 * opens the Updates page), an update that was just installed, and Android asking to confirm an
 * install while sayEmber is not in front. Posted only with the notification permission the
 * microphone notice already asks for; without it the hints in the app still show.
 */
class UpdateNotifier(private val context: Context) {

    private val manager: NotificationManager? get() = context.getSystemService(NotificationManager::class.java)

    /** Allowed to post: the permission on Android 13+, and notifications not switched off for Amber. */
    fun canNotify(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return manager?.areNotificationsEnabled() == true
    }

    /** Posts the notice; false when it could not be - no permission, or the system refused it. */
    fun post(notice: UpdateNotice): Boolean {
        val manager = manager ?: return false
        if (!canNotify()) return false
        createChannel(manager)
        val open = PendingIntent.getActivity(
            context,
            REQUEST_CODE,
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_UPDATES, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.update_available_title, notice.version))
            .setContentText(context.getString(R.string.update_available_text))
            .setSmallIcon(R.drawable.ic_amber)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        // One id: a newer version replaces the notice of an older one.
        return runCatching { manager.notify(NOTIFICATION_ID, notification) }
            .onFailure { Log.w("Embersay", "update notification not posted: ${it.javaClass.simpleName}") }
            .isSuccess
    }

    /** A quiet notice that sayEmber was just updated to [version]; a tap opens the app. */
    fun postUpdated(version: String): Boolean {
        val manager = manager ?: return false
        if (!canNotify()) return false
        createChannel(manager)
        val open = PendingIntent.getActivity(
            context,
            REQUEST_CODE_UPDATED,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.update_installed_title, version))
            .setContentText(context.getString(R.string.update_installed_text))
            .setSmallIcon(R.drawable.ic_amber)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        return runCatching { manager.notify(UPDATED_NOTIFICATION_ID, notification) }
            .onFailure { Log.w("Embersay", "updated notification not posted: ${it.javaClass.simpleName}") }
            .isSuccess
    }

    /** Android asks to confirm an install while sayEmber is not in front: a tap opens that question. */
    fun postInstallPrompt(confirm: Intent): Boolean {
        val manager = manager ?: return false
        if (!canNotify()) return false
        createChannel(manager)
        val open = PendingIntent.getActivity(
            context,
            REQUEST_CODE_INSTALL,
            Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.update_install_title))
            .setContentText(context.getString(R.string.update_install_text))
            .setSmallIcon(R.drawable.ic_amber)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        return runCatching { manager.notify(INSTALL_NOTIFICATION_ID, notification) }
            .onFailure { Log.w("Embersay", "install prompt not posted: ${it.javaClass.simpleName}") }
            .isSuccess
    }

    /** Takes back a notice that is out of date; nothing happens when there is none. */
    fun cancel() {
        runCatching { manager?.cancel(NOTIFICATION_ID) }
    }

    /** Takes back the "confirm the update" notice once Android has answered. */
    fun cancelInstallPrompt() {
        runCatching { manager?.cancel(INSTALL_NOTIFICATION_ID) }
    }

    /** Low importance: in the shade and the status bar, without sound or a pop-up. */
    private fun createChannel(manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.update_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.update_channel_description)
                setShowBadge(true)
            },
        )
    }

    companion object {
        /** Set on the intent a new-version notification opens: the app shows the Updates page. */
        const val EXTRA_OPEN_UPDATES = "app.amethyst.extra.OPEN_UPDATES"

        private const val CHANNEL_ID = "amber_updates"
        private const val NOTIFICATION_ID = 1002
        private const val UPDATED_NOTIFICATION_ID = 1003
        private const val INSTALL_NOTIFICATION_ID = 1004
        private const val REQUEST_CODE = 1002
        private const val REQUEST_CODE_UPDATED = 1003
        private const val REQUEST_CODE_INSTALL = 1004
    }
}
