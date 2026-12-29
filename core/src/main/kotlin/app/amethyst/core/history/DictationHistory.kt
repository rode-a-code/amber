package app.amethyst.core.history

import app.amethyst.core.audio.PcmAudio
import app.amethyst.core.text.CleanupMiss
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.GeneralSecurityException
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** How long the history keeps a dictation: the choice under Settings → History. */
enum class HistoryKeep(val hours: Int) {
    OFF(0),
    DAY(24),
    WEEK(24 * 7),
    ;

    val millis: Long get() = hours * 3_600_000L
}

/** How many dictations the history keeps at most, on top of the time [HistoryKeep] allows. */
enum class HistoryLimit(val count: Int) {
    FIVE(5),
    TEN(10),
    TWENTY_FIVE(25),
    FIFTY(50),
}

/**
 * One dictation in the history: its words, the app it went into (a package, null: none known)
 * and when the recording began ([atMillis], also its id and the day its key belongs to).
 */
data class HistoryEntry(
    val atMillis: Long,
    val text: String,
    val app: String?,
    /** Why it went in as recognized although a cleanup was to run; null when it ran or none was to. */
    val cleanupMiss: CleanupMiss? = null,
    /** Recognition failed and [text] is the failure message; the entry can be transcribed again. */
    val failed: Boolean = false,
    /** Whether its recording is still kept, to play and to transcribe again. */
    val hasAudio: Boolean = false,
)

/**
 * The keys the history is sealed with: one per day ([HistoryRetention.day]), so a day's words can
 * be made unreadable for good by destroying its key once the day is past keeping - also what is
 * left of them on the flash, where a deleted file is not overwritten at once. Sealing and opening
 * fail - null - when the key cannot be used now: in the app, while the phone is locked (a
 * keystore key that needs it unlocked), or when there is no key. Then nothing is written, and
 * nothing can be read.
 */
interface HistoryLock {
    /** [plain] sealed with [day]'s key, made the first time it is needed. */
    fun seal(day: Long, plain: ByteArray, associated: ByteArray): ByteArray?

    /** [sealed] opened with [day]'s key; null when there is none, or it cannot be used now. */
    fun open(day: Long, sealed: ByteArray, associated: ByteArray): ByteArray?

    /** The days a key exists for. */
    fun days(): Set<Long>

    /** Destroys [day]'s key: whatever was sealed with it can never be opened again. */
    fun destroy(day: Long)

    /**
     * Whether a key turned out unusable for good since this was last asked - in the app,
     * Android's KeyPermanentlyInvalidatedException. What it sealed can never be opened again.
     */
    fun takeInvalidated(): Boolean
}

/**
 * AES-GCM with a key per day, [key] - in the app keys in Android's keystore that only work while
 * the phone is unlocked; in the tests ones made on the spot. [key] makes the day's key when
 * [create] says so and there is none. The nonce is the cipher's own, random each time (a keystore
 * key insists on that), and goes before the sealed bytes. [days] lists the days a key exists for,
 * [destroyKey] deletes one.
 */
class AesGcmLock(
    private val key: (day: Long, create: Boolean) -> SecretKey?,
    private val days: () -> Set<Long>,
    private val destroyKey: (day: Long) -> Unit,
) : HistoryLock {

    @Volatile
    private var invalidated = false

    override fun seal(day: Long, plain: ByteArray, associated: ByteArray): ByteArray? = guarded {
        val key = key(day, true) ?: return@guarded null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(associated)
        val sealed = cipher.doFinal(plain)
        val iv = cipher.iv
        if (iv == null || iv.size != IV_BYTES) null else iv + sealed
    }

    override fun open(day: Long, sealed: ByteArray, associated: ByteArray): ByteArray? {
        if (sealed.size <= IV_BYTES) return null
        return guarded {
            val key = key(day, false) ?: return@guarded null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
            cipher.updateAAD(associated)
            cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
        }
    }

    override fun days(): Set<Long> = days.invoke()

    override fun destroy(day: Long) = destroyKey(day)

    override fun takeInvalidated(): Boolean = invalidated.also { invalidated = false }

    /**
     * [action], null when it throws: a keystore that refuses (the phone locked) may throw an
     * unchecked exception of its own. One that says the key is unusable for good is noted.
     */
    private fun guarded(action: () -> ByteArray?): ByteArray? = try {
        action()
    } catch (e: GeneralSecurityException) {
        noteInvalidated(e)
        null
    } catch (e: RuntimeException) {
        noteInvalidated(e)
        null
    }

    /** Android's KeyPermanentlyInvalidatedException, known by its name: :core has no Android classes. */
    private fun noteInvalidated(e: Throwable) {
        if (generateSequence(e) { it.cause }.take(MAX_CAUSES).any { it.javaClass.simpleName == INVALIDATED }) invalidated = true
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val INVALIDATED = "KeyPermanentlyInvalidatedException"
        const val MAX_CAUSES = 8
    }
}

/**
 * The history of recent dictations - their words, app and time - kept only sealed ([HistoryLock])
 * in [file], and only for as long as [HistoryKeep] and [HistoryLimit] say. Each entry can also
 * have its recording ([HistoryAudio]), sealed with the same keys, pruned and deleted with it.
 *
 * One line per dictation: its time in the clear, so what is past its time can go without the
 * key - also while the phone is locked - and then its words and app, sealed with the key of its
 * day, the time bound to them so a line cannot be given another one. New lines are added at the
 * end without opening the others.
 *
 * What is past its time goes whenever the history is touched - a dictation added, counted, read,
 * pruned - and with it the key of every day that is wholly past ([HistoryRetention.dayPast]).
 * "Now" for that is never earlier than the newest dictation kept or the newest day with a key
 * ([HistoryRetention.now]): a clock set back does not bring anything back.
 *
 * Every call holds the lock and touches the file: not on the main thread.
 */
class DictationHistory(
    private val file: File,
    private val lock: HistoryLock,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** [miss]: a [CleanupMiss] by name, left out when none - older lines have none. [failed]: [text] is a failure message. */
    @Serializable
    private class Sealed(val text: String, val app: String? = null, val miss: String? = null, val failed: Boolean = false)

    /** The recordings kept for the entries, one sealed file each, pruned and deleted with them. */
    private val audio = HistoryAudio(File(file.parentFile, "audio"), lock)

    /** Counts every [deleteAll]: a dictation decided on before one is not added after it ([ticket]). */
    private val generation = AtomicLong()

    /**
     * Taken where a dictation is decided on, before its [add] runs elsewhere, later: a [deleteAll]
     * in between - "Delete all", the security mode switched on - and the add is refused. Read
     * without the lock, so any thread may take one.
     */
    fun ticket(): Long = generation.get()

    /** Keeps [text], dictated into [app], for [keep] - [add] with a ticket taken now. */
    fun add(text: String, app: String?, keep: HistoryKeep, miss: CleanupMiss? = null, max: HistoryLimit = HistoryLimit.FIVE): Boolean =
        add(text, app, ticket(), miss, max) { keep }

    /**
     * Keeps [text], dictated into [app], for as long as [keep] says - asked here, under the lock
     * [deleteAll] takes, so what it says is what holds when the line is written. False when it
     * was not kept: [ticket] is from before a [deleteAll], the history is off, nothing was said,
     * the clock is set back past what is kept, or the key cannot be used now (the phone is
     * locked) - then nothing at all is written, and nobody is told. A key unusable for good
     * ([HistoryLock.takeInvalidated]) takes everything with it, and the dictation is sealed anew.
     */
    @Synchronized
    fun add(text: String, app: String?, ticket: Long, miss: CleanupMiss? = null, max: HistoryLimit = HistoryLimit.FIVE, keep: () -> HistoryKeep): Boolean {
        if (ticket != generation.get()) return false
        val keeping = keep()
        if (keeping == HistoryKeep.OFF || text.isBlank()) return false
        pruneLocked(keeping, max)
        val at = clock()
        if (!HistoryRetention.kept(at, HistoryRetention.keptFrom(now(), keeping))) return false
        val sealed = sealOrReset(at, Sealed(text, app, miss?.name)) ?: return false
        appendRaw(at, sealed)
        return true
    }

    /**
     * Begins an entry for the recording begun [id] (its start, also its id and key day), before
     * its words are known: the text is blank until [finish] gives it or the failure message.
     * Its recording is kept separately ([adoptAudio], [writeAudio]). False when not kept:
     * [ticket] is from before a [deleteAll], the history is off, or the recording's start is
     * past what is kept now - nothing is written, and nobody is told.
     */
    @Synchronized
    fun create(id: Long, app: String?, ticket: Long, max: HistoryLimit = HistoryLimit.FIVE, keep: () -> HistoryKeep): Boolean {
        if (ticket != generation.get()) return false
        val keeping = keep()
        if (keeping == HistoryKeep.OFF) return false
        pruneLocked(keeping, max)
        if (!HistoryRetention.kept(id, HistoryRetention.keptFrom(now(), keeping))) return false
        val sealed = sealOrReset(id, Sealed("", app)) ?: return false
        appendRaw(id, sealed)
        return true
    }

    /**
     * Gives the entry [id] its [text] - the words recognized, or with [failed] the message why
     * they did not come. Only an entry that exists is changed, never inserted: False when there
     * is none, [ticket] is from before a [deleteAll], or the key cannot be used now. A failure
     * never replaces words already there ([failed] on an entry that had words) - the entry is
     * left as it was. [app] replaces the app when given.
     */
    @Synchronized
    fun finish(id: Long, text: String, miss: CleanupMiss? = null, failed: Boolean = false, ticket: Long, app: String? = null): Boolean {
        if (ticket != generation.get() || !file.exists()) return false
        val lines = rawLines()
        var changed = false
        val next = ArrayList<String>(lines.size)
        for (line in lines) {
            val at = line.substringBefore(SEPARATOR, "").toLongOrNull()
            if (at != id) {
                next += line
                continue
            }
            val sealed = decode(line.substringAfter(SEPARATOR, "")) ?: return false
            val plain = lock.open(HistoryRetention.day(at), sealed, associated(at))
            if (plain == null) {
                if (lock.takeInvalidated()) deleteAll()
                return false
            }
            val current = runCatching { json.decodeFromString(Sealed.serializer(), String(plain)) }.getOrNull() ?: return false
            if (failed && current.text.isNotBlank() && !current.failed) return false
            val updated = Sealed(text, app ?: current.app, miss?.name, failed)
            val sealedNext = lock.seal(
                HistoryRetention.day(at),
                json.encodeToString(Sealed.serializer(), updated).toByteArray(),
                associated(at),
            ) ?: run {
                // A key unusable for good: what it held can never be opened again, and goes now.
                if (lock.takeInvalidated()) deleteAll()
                return false
            }
            next += "$at$SEPARATOR${Base64.getEncoder().encodeToString(sealedNext)}"
            changed = true
        }
        if (!changed) return false
        writeLines(next)
        return true
    }

    /** Deletes the entry [id] and its recording, without opening anything and also while locked. */
    @Synchronized
    fun remove(id: Long): Boolean {
        audio.delete(id)
        if (!file.exists()) return false
        val lines = rawLines()
        val kept = lines.filterNot { it.substringBefore(SEPARATOR, "").toLongOrNull() == id }
        if (kept.size == lines.size) return false
        if (kept.isEmpty()) file.delete() else writeLines(kept)
        return true
    }

    /** Whether [id]'s recording is still kept. */
    @Synchronized
    fun hasAudio(id: Long): Boolean = audio.has(id)

    /** Keeps [source], the finished sealed spool file of the recording begun [id], as its entry's audio. */
    @Synchronized
    fun adoptAudio(id: Long, source: File): Boolean = audio.adopt(id, source)

    /** Seals [audio] as the entry [id]'s recording. */
    @Synchronized
    fun writeAudio(id: Long, audio: PcmAudio): Boolean = this.audio.write(id, audio)

    /** The entry [id]'s recording in blocks, for a transcription; null when none or it cannot be opened now. */
    @Synchronized
    fun openAudio(id: Long): PcmAudio? = audio.open(id)

    /** The entry [id]'s recording chunk by chunk, for playback; null when none. */
    @Synchronized
    fun streamAudio(id: Long): HistoryAudio.Stream? = audio.stream(id)

    /**
     * The dictations kept for [keep], newest first - what is past its time is deleted first
     * ([prune]). A line that cannot be opened (the phone locked, a key gone) is left out.
     *
     * A history that can never be opened again starts over - every line and key deleted: when a
     * key turned out unusable for good ([HistoryLock.takeInvalidated]), or when, the phone
     * [unlocked], not one line opens while a test with today's key does - the keys are gone or
     * broken, not merely locked. Otherwise what nobody could read would stay until its time is up.
     */
    @Synchronized
    fun entries(keep: HistoryKeep, max: HistoryLimit = HistoryLimit.FIVE, unlocked: Boolean = true): List<HistoryEntry> {
        pruneLocked(keep, max)
        val lines = lines()
        val opened = lines.mapNotNull { (at, sealed) ->
            val plain = lock.open(HistoryRetention.day(at), sealed, associated(at)) ?: return@mapNotNull null
            runCatching { json.decodeFromString(Sealed.serializer(), String(plain)) }.getOrNull()
                ?.let { HistoryEntry(at, it.text, it.app, CleanupMiss.named(it.miss), it.failed, audio.has(at)) }
        }
        if (lock.takeInvalidated() || (unlocked && lines.isNotEmpty() && opened.isEmpty() && keysWork())) {
            deleteAll()
            return emptyList()
        }
        return opened.sortedByDescending { it.atMillis }
    }

    /** Whether the keys can be used now: something sealed with today's key opens again. */
    private fun keysWork(): Boolean {
        val at = clock()
        val probe = PROBE.toByteArray()
        val sealed = lock.seal(HistoryRetention.day(at), probe, PROBE.toByteArray()) ?: return false
        return lock.open(HistoryRetention.day(at), sealed, PROBE.toByteArray())?.contentEquals(probe) == true
    }

    /** How many dictations are kept for [keep], without opening any - what is past its time goes first. */
    @Synchronized
    fun count(keep: HistoryKeep, max: HistoryLimit = HistoryLimit.FIVE): Int {
        pruneLocked(keep, max)
        return lines().size
    }

    /**
     * Deletes what is older than [keep] allows, without the key, and destroys the key of every
     * day wholly past it; [HistoryKeep.OFF] deletes all ([deleteAll]). More than [max] keeps
     * only the newest. Their recordings go with them. The file is written anew, never edited
     * in place.
     */
    @Synchronized
    fun prune(keep: HistoryKeep, max: HistoryLimit = HistoryLimit.FIVE) = pruneLocked(keep, max)

    private fun pruneLocked(keep: HistoryKeep, max: HistoryLimit) {
        if (keep == HistoryKeep.OFF) {
            deleteAll()
            return
        }
        val from = HistoryRetention.keptFrom(now(), keep)
        val all = rawLines()
        val newEnough = all.map { it to (it.substringBefore(SEPARATOR, "").toLongOrNull() ?: Long.MIN_VALUE) }
            .filter { (_, at) -> HistoryRetention.kept(at, from) }
        val keptIds = newEnough.sortedByDescending { it.second }.take(max.count).map { it.second }.toSet()
        val kept = all.filter { line -> line.substringBefore(SEPARATOR, "").toLongOrNull()?.let { it in keptIds } == true }
        if (kept.isEmpty()) {
            file.delete()
        } else if (kept.size != all.size) {
            writeLines(kept)
        }
        audio.keepOnly(keptIds)
        lock.days().filter { HistoryRetention.dayPast(it, from) }.forEach(lock::destroy)
    }

    /**
     * Deletes every dictation and its recording, and every key they were sealed with: what may
     * be left on the flash cannot be opened. A dictation decided on before is not added after
     * ([ticket]).
     */
    @Synchronized
    fun deleteAll() {
        generation.incrementAndGet()
        file.delete()
        File(file.path + ".new").delete()
        audio.deleteAll()
        lock.days().forEach(lock::destroy)
    }

    /** Now, for what is kept: the clock, but never earlier than what the history has seen ([HistoryRetention.now]). */
    private fun now(): Long = HistoryRetention.now(clock(), lines().maxOfOrNull { it.first }, lock.days().maxOrNull())

    private fun rawLines(): List<String> = if (file.exists()) file.readLines().filter { it.isNotBlank() } else emptyList()

    private fun decode(text: String): ByteArray? =
        runCatching { Base64.getDecoder().decode(text) }.getOrNull()

    private fun lines(): List<Pair<Long, ByteArray>> = rawLines().mapNotNull { line ->
        val at = line.substringBefore(SEPARATOR, "").toLongOrNull() ?: return@mapNotNull null
        val sealed = decode(line.substringAfter(SEPARATOR, "")) ?: return@mapNotNull null
        at to sealed
    }

    private fun sealOrReset(at: Long, sealed: Sealed): ByteArray? {
        val plain = json.encodeToString(Sealed.serializer(), sealed).toByteArray()
        return lock.seal(HistoryRetention.day(at), plain, associated(at))
            ?: if (lock.takeInvalidated()) {
                deleteAll()
                lock.seal(HistoryRetention.day(at), plain, associated(at))
            } else {
                null
            }
    }

    private fun appendRaw(at: Long, sealed: ByteArray) {
        file.parentFile?.mkdirs()
        file.appendText("$at$SEPARATOR${Base64.getEncoder().encodeToString(sealed)}\n")
    }

    private fun writeLines(lines: List<String>) {
        if (lines.isEmpty()) {
            file.delete()
            return
        }
        val fresh = File(file.path + ".new")
        fresh.writeText(lines.joinToString("") { "$it\n" })
        if (!fresh.renameTo(file)) {
            file.delete()
            fresh.renameTo(file)
        }
    }

    private fun associated(at: Long): ByteArray = "amber-history:$at".toByteArray()

    private companion object {
        const val SEPARATOR = ' '
        const val PROBE = "amber-history-probe"
        val json = Json { ignoreUnknownKeys = true }
    }
}

/** What the history keeps: the dictations after [keptFrom], and the keys of the days not [dayPast]. */
object HistoryRetention {

    const val DAY_MS = 86_400_000L

    /** The day a dictation made [at] is sealed under: whole days since 1970 in UTC, so a trip or a change of time zone moves nothing. */
    fun day(at: Long): Long = Math.floorDiv(at, DAY_MS)

    /**
     * Now, for deciding what is past its time: the [clock], but never earlier than the [newest]
     * dictation kept or the start of the newest day that has a key ([newestKeyDay]). A clock set
     * back - to read what should be gone - is taken for what it is: what was seen later stands.
     */
    fun now(clock: Long, newest: Long?, newestKeyDay: Long?): Long =
        maxOf(clock, newest ?: Long.MIN_VALUE, newestKeyDay?.let { it * DAY_MS } ?: Long.MIN_VALUE)

    /** The time after which a dictation is still kept at [now] for [keep]; for [HistoryKeep.OFF], none is. */
    fun keptFrom(now: Long, keep: HistoryKeep): Long =
        if (keep == HistoryKeep.OFF) Long.MAX_VALUE else now - keep.millis

    /** Whether a dictation made [at] is still kept: made after [from] ([keptFrom]) - one exactly 24 hours old is gone. */
    fun kept(at: Long, from: Long): Boolean = at > from

    /** Whether all of [day] is past keeping at [from] ([keptFrom]): its key can go, and with it whatever it sealed. */
    fun dayPast(day: Long, from: Long): Boolean = !kept((day + 1) * DAY_MS - 1, from)
}
