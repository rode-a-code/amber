package app.amethyst.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.net.toUri
import app.amethyst.R
import app.amethyst.core.update.ReleaseApk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** What the update installer is doing, for the Updates page. */
sealed interface UpdateInstallState {
    data object Idle : UpdateInstallState

    /** Downloading the release APK; [percent] runs 0 to 100. */
    data class Downloading(val percent: Int) : UpdateInstallState

    /** Written into Android's installer and waiting for it. */
    data object Installing : UpdateInstallState

    /** Android's permission to install apps from sayEmber is not granted yet. */
    data object NeedsPermission : UpdateInstallState

    /** Android asked the user to confirm the install; [confirm] opens that question again. */
    data class AwaitingConfirmation(val sessionId: Int, val confirm: Intent) : UpdateInstallState

    /** Failed; [reason] is what to show. */
    data class Failed(val reason: String) : UpdateInstallState
}

/**
 * Downloads a GitHub release's APK into `cacheDir/updates/`, checks its size, SHA-256 and package
 * against the installed sayEmber, and hands it to Android's [PackageInstaller]. One install at a
 * time, never committed while a dictation runs (or its words are held for the locked screen) -
 * installing kills the process. Failures leave no APK behind; leftovers of a process that died
 * are removed, and its sessions abandoned, at the next start.
 */
class UpdateInstaller(
    private val context: Context,
    private val scope: CoroutineScope,
    /** The app's HTTP client made for downloads ([app.amethyst.core.net.OkHttpTransport.downloadClient]); asked on the first download. */
    private val http: () -> OkHttpClient,
    /** Whether a dictation is running or its words still wait for the screen: installing kills the process. */
    private val dictating: () -> Boolean,
    /** Remembers the SHA-256 of an APK a user declined or whose install failed, for the idle job. */
    private val rememberSkipped: suspend (String) -> Unit,
) {

    private val _state = MutableStateFlow<UpdateInstallState>(UpdateInstallState.Idle)
    val state: StateFlow<UpdateInstallState> = _state.asStateFlow()

    private val directory = File(context.cacheDir, "updates")
    private val busy = AtomicBoolean(false)
    private val files = Any()

    /** The update waiting for Android's install permission or a new attempt; null when none is. */
    @Volatile
    private var pending: ReleaseApk? = null

    /** The session Android is working on now; status broadcasts of any other session are stale. */
    @Volatile
    private var currentSession = -1

    /** The Updates page's "Update". Opens Android's permission page when it is missing. */
    fun start(apk: ReleaseApk) {
        if (!busy.compareAndSet(false, true)) return
        abandonCurrentSession()
        pending = apk
        if (!canInstall()) {
            busy.set(false)
            _state.value = UpdateInstallState.NeedsPermission
            openPermissionSettings()
            return
        }
        scope.launch(Dispatchers.IO) { execute(apk) }
    }

    /** Back in sayEmber: the permission was granted meanwhile, so the pending update goes on. */
    fun onResumed() {
        val apk = pending ?: return
        if (_state.value != UpdateInstallState.NeedsPermission || !canInstall()) return
        if (!busy.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) { execute(apk) }
    }

    /** The idle job's install: no settings page from the background; NeedsPermission waits for the user. */
    suspend fun installWhileIdle(apk: ReleaseApk): UpdateInstallState {
        if (!busy.compareAndSet(false, true)) return _state.value
        abandonCurrentSession()
        pending = apk
        if (!canInstall()) {
            busy.set(false)
            _state.value = UpdateInstallState.NeedsPermission
            return _state.value
        }
        execute(apk)
        return _state.value
    }

    /** Opens Android's page to allow sayEmber to install apps. */
    fun requestPermission() = openPermissionSettings()

    /** The Updates page's "Continue": opens Android's confirmation for the waiting session again. */
    fun continueConfirmation() {
        val waiting = _state.value as? UpdateInstallState.AwaitingConfirmation ?: return
        val intent = Intent(waiting.confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "install confirmation not opened: ${it.javaClass.simpleName}") }
    }

    /** Removes APKs and install sessions an earlier process left behind (a crash or a kill). */
    fun clearLeftovers() {
        synchronized(files) {
            if (!busy.get() && currentSession < 0) {
                directory.listFiles()?.forEach { runCatching { it.delete() } }
                abandonOtherSessions()
                UpdateNotifier(context).cancelInstallPrompt()
            }
        }
    }

    /**
     * Android's answer to the installer session, handed over by [UpdateInstallReceiver]. False
     * for a status of an earlier session: abandoning one sends a second "aborted" broadcast.
     */
    fun onStatus(status: Int, message: String?, sessionId: Int, confirm: Intent? = null): Boolean {
        if (sessionId != currentSession) return false
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (confirm == null) {
                    abandonCurrentSession()
                    fail(context.getString(R.string.update_failed_prompt), skip = true)
                } else {
                    _state.value = UpdateInstallState.AwaitingConfirmation(sessionId, confirm)
                }
                busy.set(false)
            }
            PackageInstaller.STATUS_SUCCESS -> {
                currentSession = -1
                pending = null
                _state.value = UpdateInstallState.Idle
                busy.set(false)
            }
            else -> {
                abandonCurrentSession()
                fail(
                    message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.update_failed_android, status),
                    skip = true,
                )
                busy.set(false)
            }
        }
        return true
    }

    private suspend fun execute(apk: ReleaseApk) {
        val file = apkFile()
        try {
            synchronized(files) {
                directory.mkdirs()
                file.delete()
            }
            if (apk.size <= 0 || apk.sha256.length != 64 || !apk.url.startsWith("https://", ignoreCase = true)) {
                fail(context.getString(R.string.update_failed_download))
                return
            }
            // Installing kills the process, taking a running or held dictation with it.
            if (dictating()) {
                fail(context.getString(R.string.update_failed_dictation))
                return
            }
            if (!download(apk, file)) return
            if (!verifyArchive(apk, file)) return
            currentCoroutineContext().ensureActive()
            if (dictating()) {
                fail(context.getString(R.string.update_failed_dictation))
                return
            }
            _state.value = UpdateInstallState.Installing
            commit(file)
        } catch (e: CancellationException) {
            pending = null
            _state.value = UpdateInstallState.Idle
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "update install failed: ${e.javaClass.simpleName}")
            fail(
                context.getString(R.string.update_failed_unexpected),
                skip = _state.value is UpdateInstallState.Installing,
            )
        } finally {
            file.delete()
            // A committed session stays busy until Android reports its end.
            if (_state.value !is UpdateInstallState.Installing) busy.set(false)
        }
    }

    private suspend fun download(apk: ReleaseApk, file: File): Boolean {
        _state.value = UpdateInstallState.Downloading(0)
        val call = try {
            http().newCall(
                Request.Builder()
                    .url(apk.url)
                    .header("Accept", "application/octet-stream")
                    .build(),
            )
        } catch (e: Exception) {
            Log.w(TAG, "update download not started: ${e.javaClass.simpleName}")
            fail(context.getString(R.string.update_failed_download))
            return false
        }
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    fail(context.getString(R.string.update_failed_http, response.code))
                    return false
                }
                val body = response.body ?: run {
                    fail(context.getString(R.string.update_failed_download))
                    return false
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L
                var lastPercent = -1
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                FileOutputStream(file).use { output ->
                    body.byteStream().use { input ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            written += read
                            if (written > apk.size) {
                                fail(context.getString(R.string.update_failed_size), skip = true)
                                return false
                            }
                            val percent = ((written * 100) / apk.size).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                _state.value = UpdateInstallState.Downloading(percent)
                            }
                        }
                    }
                }
                if (written != apk.size) {
                    fail(context.getString(R.string.update_failed_size), skip = true)
                    return false
                }
                val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                if (!sha.equals(apk.sha256, ignoreCase = true)) {
                    fail(context.getString(R.string.update_failed_checksum), skip = true)
                    return false
                }
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "update download failed: ${e.javaClass.simpleName}")
            fail(context.getString(R.string.update_failed_download))
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyArchive(apk: ReleaseApk, file: File): Boolean {
        if (file.length() != apk.size) {
            fail(context.getString(R.string.update_failed_size), skip = true)
            return false
        }
        val pm = context.packageManager
        val archive = runCatching { pm.getPackageArchiveInfo(file.absolutePath, 0) }.getOrNull()
        if (archive == null || archive.packageName != context.packageName) {
            fail(context.getString(R.string.update_failed_package), skip = true)
            return false
        }
        val installed = runCatching { pm.getPackageInfo(context.packageName, 0).longVersionCode }.getOrNull()
        if (installed == null || archive.longVersionCode <= installed) {
            fail(context.getString(R.string.update_failed_version), skip = true)
            return false
        }
        return true
    }

    private fun commit(file: File) {
        val manager = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            // No setPackageSource: a named source makes Android 13+ demand "Allow restricted settings".
        }
        abandonOtherSessions()
        val id = manager.createSession(params)
        currentSession = id
        var committed = false
        try {
            val session = manager.openSession(id)
            try {
                val out = session.openWrite("base.apk", 0, file.length())
                try {
                    file.inputStream().use { input -> input.copyTo(out) }
                    session.fsync(out)
                } finally {
                    out.close()
                }
                // Checked again right before the commit: a dictation may have started during the copy.
                if (dictating()) {
                    fail(context.getString(R.string.update_failed_dictation))
                    return
                }
                val status = Intent(context, UpdateInstallReceiver::class.java)
                    .setAction(ACTION_INSTALL_STATUS)
                    .putExtra(PackageInstaller.EXTRA_SESSION_ID, id)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val sender = PendingIntent.getBroadcast(context, id, status, flags).intentSender
                session.commit(sender)
                committed = true
            } finally {
                session.close()
            }
        } finally {
            if (!committed) {
                if (currentSession == id) currentSession = -1
                runCatching { manager.abandonSession(id) }
            }
        }
    }

    private fun abandonCurrentSession() {
        val id = currentSession
        currentSession = -1
        if (id >= 0) {
            UpdateNotifier(context).cancelInstallPrompt()
            runCatching { context.packageManager.packageInstaller.abandonSession(id) }
        }
    }

    private fun abandonOtherSessions() {
        runCatching {
            val installer = context.packageManager.packageInstaller
            installer.mySessions.forEach { session ->
                if (session.sessionId != currentSession) runCatching { installer.abandonSession(session.sessionId) }
            }
        }.onFailure { Log.w(TAG, "install sessions not read: ${it.javaClass.simpleName}") }
    }

    private fun fail(reason: String, skip: Boolean = false) {
        apkFile().delete()
        val apk = pending
        pending = null
        if (skip && apk != null) {
            val sha256 = apk.sha256
            scope.launch(Dispatchers.IO) {
                try {
                    rememberSkipped(sha256)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "skipped update not stored: ${e.javaClass.simpleName}")
                }
            }
        }
        _state.value = UpdateInstallState.Failed(reason)
    }

    private fun apkFile(): File = File(directory, "update.apk")

    private fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    private fun openPermissionSettings() {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "install permission page not opened: ${it.javaClass.simpleName}") }
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "app.amethyst.action.INSTALL_STATUS"
        private const val TAG = "Embersay"
    }
}
