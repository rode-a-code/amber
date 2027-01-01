package app.amethyst.core.history

import app.amethyst.core.audio.PcmAudio
import app.amethyst.core.text.CleanupMiss
import java.io.File

/**
 * The history's writes held while the phone was locked (screen off): the history can write only
 * while its keys work ([HistoryLock]), which needs the phone unlocked. Held in order - an
 * entry's creation with its recording, the text or failure message that came later, a recording
 * still to seal, or text-only words - and written once it is unlocked ([flush]).
 *
 * A flush that fails because the phone locked again puts that operation and every operation
 * after it back, in order: nothing is lost to a lock in the middle, and an entry's words still
 * meet its line. A recording's spool file goes only when the history refuses the entry for good
 * (a [DictationHistory.deleteAll] after its ticket, the history off, or a refusal once unlocked),
 * never because the phone locked.
 *
 * Every call holds this one's lock; [history]'s calls touch files: not on the main thread.
 */
class HeldHistory(
    private val history: DictationHistory,
    private val locked: () -> Boolean,
    private val warn: (String) -> Unit = {},
) {

    private sealed interface Op {
        class Create(
            val id: Long,
            val app: String?,
            val ticket: Long,
            val audio: PcmAudio?,
            val spoolFile: File?,
            val keep: () -> HistoryKeep,
            val limit: () -> HistoryLimit,
        ) : Op

        class Update(
            val id: Long,
            val text: String,
            val app: String?,
            val miss: CleanupMiss?,
            val failed: Boolean,
            val ticket: Long,
        ) : Op

        /** A recording still to seal or move into the history, its entry already written. */
        class Recording(val id: Long, val audio: PcmAudio?, val spoolFile: File?) : Op

        class AddText(
            val text: String,
            val app: String?,
            val miss: CleanupMiss?,
            val ticket: Long,
            val keep: () -> HistoryKeep,
            val limit: () -> HistoryLimit,
        ) : Op
    }

    private val pending = mutableListOf<Op>()

    /** Whether anything still waits in memory for the phone to be unlocked ([flush]). */
    @Synchronized
    fun hasPending(): Boolean = pending.isNotEmpty()

    /** Writes what was held while the phone was locked, in order; nothing while it still is. */
    @Synchronized
    fun flush() {
        if (!locked()) flushLocked()
    }

    private fun flushLocked() {
        if (pending.isEmpty()) return
        val ops = pending.toList()
        pending.clear()
        for (index in ops.indices) {
            when (val op = ops[index]) {
                is Op.Create -> {
                    if (refused(op.ticket, op.keep)) {
                        deleteSpool(op.spoolFile)
                        continue
                    }
                    val created = guarded(false) { history.create(op.id, op.app, op.ticket, op.limit(), op.keep) }
                    if (!created) {
                        if (locked()) {
                            putBack(ops, index)
                            return
                        }
                        deleteSpool(op.spoolFile)
                        continue
                    }
                    // The entry is written; its recording may still wait if the phone locked again.
                    if (!deliverAudio(op.id, op.audio, op.spoolFile, preferAudio = op.audio != null)) {
                        putBack(ops, index + 1, Op.Recording(op.id, op.audio, op.spoolFile))
                        return
                    }
                }
                is Op.Update -> {
                    if (op.ticket != history.ticket()) continue
                    val updated = guarded(false) { history.finish(op.id, op.text, op.miss, op.failed, op.ticket, op.app) }
                    if (!updated && locked()) {
                        putBack(ops, index)
                        return
                    }
                }
                is Op.Recording -> {
                    if (!deliverAudio(op.id, op.audio, op.spoolFile, preferAudio = op.audio != null)) {
                        putBack(ops, index)
                        return
                    }
                }
                is Op.AddText -> {
                    if (refused(op.ticket, op.keep)) continue
                    val added = guarded(false) { history.add(op.text, op.app, op.ticket, op.miss, op.limit(), op.keep) }
                    if (!added && locked()) {
                        putBack(ops, index)
                        return
                    }
                }
            }
        }
    }

    /** A [DictationHistory.deleteAll] after [ticket], or the history switched off: a refusal for good. */
    private fun refused(ticket: Long, keep: () -> HistoryKeep): Boolean =
        ticket != history.ticket() || keep() == HistoryKeep.OFF

    /** Puts [first] and the operations from [from] on back in order, ahead of anything added meanwhile. */
    private fun putBack(ops: List<Op>, from: Int, first: Op? = null) {
        val back = ArrayList<Op>((if (first != null) 1 else 0) + (ops.size - from))
        if (first != null) back += first
        back.addAll(ops.subList(from, ops.size))
        pending.addAll(0, back)
    }

    /**
     * Seals [audio] or moves [spoolFile] into the history as entry [id]'s recording; true when
     * the recording is in the history or there was none to keep. False when the phone locked
     * (or the key could not be used) and what is left has to be tried again.
     */
    private fun deliverAudio(id: Long, audio: PcmAudio?, spoolFile: File?, preferAudio: Boolean): Boolean {
        val recorded = audio?.takeUnless { it.isEmpty() }
        if (preferAudio && recorded != null && writeAudio(id, recorded)) {
            deleteSpool(spoolFile)
            return true
        }
        if (spoolFile != null && spoolFile.isFile && adoptAudio(id, spoolFile)) {
            deleteSpool(spoolFile)
            return true
        }
        if (recorded != null && writeAudio(id, recorded)) {
            deleteSpool(spoolFile)
            return true
        }
        if (recorded != null || (spoolFile != null && spoolFile.isFile)) return false
        deleteSpool(spoolFile)
        return true
    }

    private fun writeAudio(id: Long, audio: PcmAudio): Boolean = guarded(false) { history.writeAudio(id, audio) }

    private fun adoptAudio(id: Long, source: File): Boolean = guarded(false) { history.adoptAudio(id, source) }

    private fun deleteSpool(file: File?) {
        runCatching { file?.delete() }
    }

    /**
     * Keeps a dictation's text for [keep] as a text-only entry (a Try again whose entry is gone):
     * false when not kept - off, or a [DictationHistory.deleteAll] after [ticket]. While the
     * phone is locked the words wait in memory and are written by [flush] on unlock.
     */
    @Synchronized
    fun add(
        text: String,
        app: String?,
        ticket: Long,
        miss: CleanupMiss? = null,
        keep: () -> HistoryKeep,
        limit: () -> HistoryLimit,
    ): Boolean {
        if (text.isBlank() || ticket != history.ticket()) return false
        if (locked()) {
            pending += Op.AddText(text, app, miss, ticket, keep, limit)
            return true
        }
        flushLocked()
        val added = guarded(false) { history.add(text, app, ticket, miss, limit(), keep) }
        if (!added && locked() && ticket == history.ticket() && keep() != HistoryKeep.OFF) {
            pending += Op.AddText(text, app, miss, ticket, keep, limit)
            return true
        }
        return added
    }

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
    ): Boolean {
        if (ticket != history.ticket()) {
            deleteSpool(spoolFile)
            return false
        }
        if (locked()) {
            pending += Op.Create(id, app, ticket, audio, spoolFile, keep, limit)
            return true
        }
        flushLocked()
        val created = guarded(false) { history.create(id, app, ticket, limit(), keep) }
        if (created) {
            if (!deliverAudio(id, audio, spoolFile, preferAudio = false)) {
                pending += Op.Recording(id, audio, spoolFile)
            }
            return true
        }
        if (locked() && ticket == history.ticket() && keep() != HistoryKeep.OFF) {
            pending += Op.Create(id, app, ticket, audio, spoolFile, keep, limit)
            return true
        }
        deleteSpool(spoolFile)
        return false
    }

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
    ): Boolean {
        if (locked()) {
            queueUpdate(id, text, app, miss, failed, ticket)
            return true
        }
        flushLocked()
        val updated = guarded(false) { history.finish(id, text, miss, failed, ticket, app) }
        if (!updated && locked() && ticket == history.ticket()) {
            queueUpdate(id, text, app, miss, failed, ticket)
            return true
        }
        return updated
    }

    private fun queueUpdate(id: Long, text: String, app: String?, miss: CleanupMiss?, failed: Boolean, ticket: Long) {
        val last = pending.indexOfLast { it is Op.Update && it.id == id }
        if (last >= 0) {
            pending[last] = Op.Update(id, text, app, miss, failed, ticket)
        } else {
            pending += Op.Update(id, text, app, miss, failed, ticket)
        }
    }

    /** Deletes one entry and its recording; also while locked. Any work still held for it goes too. */
    @Synchronized
    fun deleteEntry(id: Long) {
        pending.removeAll { op ->
            val mine = when (op) {
                is Op.Create -> op.id == id
                is Op.Update -> op.id == id
                is Op.Recording -> op.id == id
                is Op.AddText -> false
            }
            if (mine) discard(op)
            mine
        }
        guarded(Unit) { history.remove(id) }
    }

    /** Drops everything held, with the spool files of entries not written yet - history off, "Delete all". */
    @Synchronized
    fun clear() {
        pending.forEach(::discard)
        pending.clear()
    }

    private fun discard(op: Op) {
        when (op) {
            is Op.Create -> deleteSpool(op.spoolFile)
            is Op.Recording -> deleteSpool(op.spoolFile)
            is Op.Update -> Unit
            is Op.AddText -> Unit
        }
    }

    private fun <T> guarded(otherwise: T, action: () -> T): T = try {
        action()
    } catch (e: Exception) {
        warn("history not written: ${e.javaClass.simpleName}")
        otherwise
    }
}
