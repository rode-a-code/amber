package app.amethyst.data

import android.app.KeyguardManager
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import app.amethyst.core.audio.PcmAudio
import app.amethyst.core.history.AesGcmLock
import app.amethyst.core.history.DictationHistory
import app.amethyst.core.history.HeldHistory
import app.amethyst.core.history.HistoryAudio
import app.amethyst.core.history.HistoryEntry
import app.amethyst.core.history.HistoryKeep
import app.amethyst.core.history.HistoryLimit
import app.amethyst.core.history.HistoryLock
import app.amethyst.core.text.CleanupMiss
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * The history of recent dictations on this phone ([DictationHistory]): sealed with AES-GCM keys
 * in Android's keystore, one per day, that work only while the phone is unlocked
 * (setUnlockedDeviceRequired), so a locked phone can neither read it nor write to it. A day's key
 * is deleted once the day is past keeping, so what is left of its words on the flash cannot be
 * read. In noBackupFilesDir: never in a cloud backup or a transfer to a new phone, and the
 * keystore keys could not go along anyway.
 *
 * Every call touches the file or the keystore: not on the main thread.
 */
class HistoryStore(private val context: Context) {

    /**
     * The history's keys, one per day: also what a running dictation's recording is sealed with
     * on disk ([app.amethyst.core.dictation.RecordingSpool]), so it goes with them - a day past
     * keeping, "Delete all", the history off.
     */
    val lock: HistoryLock = AesGcmLock(::key, ::days, ::deleteKey)

    private val history = DictationHistory(File(context.noBackupFilesDir, "history/dictations"), lock)

    /** What could not be written while the phone was locked, in order; see [HeldHistory]. */
    private val held = HeldHistory(history, ::locked) { message -> Log.w(TAG, message) }

    /** Taken where a dictation is decided on; a [deleteAll] before any later write refuses it ([DictationHistory.ticket]). Any thread. */
    fun ticket(): Long = history.ticket()

    /** Writes what was held while the phone was locked, in order; nothing while it still is. */
    @Synchronized
    fun flush() {
        held.flush()
    }

    /** Whether a dictation's history entry or words still wait in memory for unlock. */
    fun hasHeldWork(): Boolean = held.hasPending()

    /**
     * Keeps a dictation's text for [keep] as a text-only entry (a Try again whose entry is gone):
     * false when not kept - off, or a [deleteAll] after [ticket]. While the phone is locked the
     * words wait in memory and are written by [flush] on unlock.
     */
    @Synchronized
    fun add(text: String, app: String?, ticket: Long, miss: CleanupMiss? = null, keep: () -> HistoryKeep, limit: () -> HistoryLimit): Boolean =
        held.add(text, app, ticket, miss, keep, limit)

    /**
     * Begins the entry for the recording begun [id] when its recording ended: the text is blank
     * until [finishEntry], or the failure message. Its recording is [spoolFile] (moved into the
     * history) or [audio] (sealed when no sealed file is there). While the phone is locked the
     * entry and its recording are held in memory and written by [flush] on unlock.
     */
    @Synchronized
    fun beginEntry(
        id: Long,
        app: String?,
        ticket: Long,
        audio: PcmAudio?,
        spoolFile: File?,
        keep: () -> HistoryKeep,
        limit: () -> HistoryLimit,
    ): Boolean = held.beginEntry(id, app, ticket, audio, spoolFile, keep, limit)

    /**
     * Gives the entry [id] its [text], or the failure message with [failed]. Never inserts an
     * entry; a failure does not replace words already there. While locked, held for [flush].
     */
    @Synchronized
    fun finishEntry(
        id: Long,
        text: String,
        miss: CleanupMiss? = null,
        failed: Boolean = false,
        ticket: Long,
        app: String? = null,
    ): Boolean = held.finishEntry(id, text, miss, failed, ticket, app)

    /** Deletes one entry and its recording; also while locked. Any work still held for it goes too. */
    @Synchronized
    fun deleteEntry(id: Long) = held.deleteEntry(id)

    /**
     * The dictations kept for [keep] and at most [limit], newest first; what is past its time
     * or the limit goes first, with its recording, and a history that can never be opened
     * again starts over ([DictationHistory.entries]).
     */
    @Synchronized
    fun entries(keep: HistoryKeep, limit: HistoryLimit): List<HistoryEntry> {
        val isLocked = locked()
        if (!isLocked) held.flush()
        return guarded(emptyList()) { history.entries(keep, limit, unlocked = !isLocked) }
    }

    /** How many dictations are kept for [keep] and [limit], without opening any; what is past its time goes first. */
    @Synchronized
    fun count(keep: HistoryKeep, limit: HistoryLimit): Int {
        if (!locked()) held.flush()
        return guarded(0) { history.count(keep, limit) }
    }

    /**
     * Deletes what is older than [keep] allows or beyond [limit], with its recording, and the
     * keys of the days past it; off, everything. Works while locked.
     */
    @Synchronized
    fun prune(keep: HistoryKeep, limit: HistoryLimit) {
        if (keep == HistoryKeep.OFF) {
            held.clear()
            guarded(Unit) { history.prune(keep, limit) }
            return
        }
        if (!locked()) held.flush()
        guarded(Unit) { history.prune(keep, limit) }
    }

    /** Deletes every dictation and its recording, and every key. */
    @Synchronized
    fun deleteAll() {
        held.clear()
        history.deleteAll()
    }

    /** The entry [id]'s recording chunk by chunk, for playback; null when none or it cannot be opened now. */
    fun streamAudio(id: Long): HistoryAudio.Stream? = guarded(null) { history.streamAudio(id) }

    /** The entry [id]'s recording in blocks, for transcribing again; null when none or it cannot be opened now. */
    fun openAudio(id: Long): PcmAudio? = guarded(null) { history.openAudio(id) }

    /** Whether the entry [id]'s recording is kept. */
    fun hasAudio(id: Long): Boolean = guarded(false) { history.hasAudio(id) }

    private fun locked(): Boolean = context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false

    private fun <T> guarded(otherwise: T, action: () -> T): T = try {
        action()
    } catch (e: Exception) {
        Log.w(TAG, "history not read: ${e.javaClass.simpleName}")
        otherwise
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    /**
     * [day]'s key, made when [create] says so and there is none. Null when the keystore refuses.
     * One at a time: the spool seals from its own thread while a history line seals on IO, and
     * two first seals of a day would each make the key - the second replaces the first in
     * AndroidKeyStore, and what the first sealed could never be opened.
     */
    @Synchronized
    private fun key(day: Long, create: Boolean): SecretKey? = try {
        val alias = PREFIX + day
        (keyStore().getKey(alias, null) as? SecretKey) ?: if (!create) null else KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    // A locked phone cannot use it: the history cannot be read while it is locked.
                    .setUnlockedDeviceRequired(true)
                    .build(),
            )
            generateKey()
        }
    } catch (e: Exception) {
        Log.w(TAG, "history key not available: ${e.javaClass.simpleName}")
        null
    }

    /**
     * The days a key exists for. The one key of the first builds, for every day at once, goes
     * here: what it sealed can no longer be read, and goes when the history is next read.
     */
    private fun days(): Set<Long> = try {
        val store = keyStore()
        val aliases = store.aliases().toList()
        if (LEGACY_ALIAS in aliases) store.deleteEntry(LEGACY_ALIAS)
        aliases.mapNotNull { it.removePrefix(PREFIX).takeIf { _ -> it.startsWith(PREFIX) }?.toLongOrNull() }.toSet()
    } catch (e: Exception) {
        Log.w(TAG, "history keys not listed: ${e.javaClass.simpleName}")
        emptySet()
    }

    @Synchronized
    private fun deleteKey(day: Long) {
        try {
            keyStore().deleteEntry(PREFIX + day)
        } catch (e: Exception) {
            Log.w(TAG, "history key not deleted: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "Embersay"
        const val KEYSTORE = "AndroidKeyStore"
        const val PREFIX = "amber.history.day."
        const val LEGACY_ALIAS = "amber.history"
    }
}
