package app.amethyst.data

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * Plays a history entry's recording, sealed on disk ([HistoryStore.streamAudio]): read and
 * opened chunk by chunk on one thread of its own and written to [AudioTrack] as it comes, so an
 * hour's recording is never held in memory whole. One entry at a time; [stop] stops it. Holds
 * audio focus while playing and stops when another app takes it.
 */
class HistoryAudioPlayer(private val history: HistoryStore, context: Context) {

    private val _playing = MutableStateFlow<Long?>(null)

    /** The entry whose recording is playing, or null. */
    val playing: StateFlow<Long?> = _playing.asStateFlow()

    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "amber-history-play").apply { isDaemon = true } }
    private val lock = Any()
    private val audioManager: AudioManager? = context.getSystemService(AudioManager::class.java)
    private val focusLock = Any()
    private var focusSerial = 0L
    private var focusSession = 0L

    private val focusRequest: AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            // Another app taking the audio over - a call, a voice assistant - ends the recording.
            .setOnAudioFocusChangeListener { change -> if (change < 0) stop() }
            .build()

    @Volatile
    private var wanted: Long? = null
    private var track: AudioTrack? = null

    /** Plays [id], or stops it when it is already playing. */
    fun toggle(id: Long) {
        if (wanted == id) stop() else play(id)
    }

    fun play(id: Long) {
        stop()
        val session = requestFocus()
        if (session == 0L) return
        wanted = id
        _playing.value = id
        worker.execute {
            try {
                run(id)
            } catch (e: Exception) {
                Log.w(TAG, "recording not played: ${e.javaClass.simpleName}")
            } finally {
                if (wanted == id) {
                    wanted = null
                    _playing.value = null
                }
                abandonFocus(session)
            }
        }
    }

    fun stop() {
        wanted = null
        _playing.value = null
        abandonFocus()
        synchronized(lock) {
            track?.let { current ->
                runCatching { current.pause() }
                runCatching { current.flush() }
            }
        }
    }

    /** Stops when [id] is playing or wanted. */
    fun stopIf(id: Long) {
        if (wanted == id || _playing.value == id) stop()
    }

    /** Asks for the audio focus for playback; 0 when another app holds it and nothing may play. */
    private fun requestFocus(): Long = synchronized(focusLock) {
        val audio = audioManager
        val granted = audio == null || runCatching { audio?.requestAudioFocus(focusRequest) }
            .onFailure { Log.w(TAG, "audio focus request failed: ${it.javaClass.simpleName}") }
            .getOrNull() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!granted) return 0L
        focusSession = ++focusSerial
        focusSession
    }

    /** Gives the audio focus back when [session] is still the current one (no newer playback took it). */
    private fun abandonFocus(session: Long? = null) {
        synchronized(focusLock) {
            if (focusSession == 0L) return
            if (session != null && session != focusSession) return
            focusSession = 0L
            runCatching { audioManager?.abandonAudioFocusRequest(focusRequest) }
                .onFailure { Log.w(TAG, "audio focus release failed: ${it.javaClass.simpleName}") }
        }
    }

    private fun run(id: Long) {
        val stream = history.streamAudio(id) ?: return
        try {
            val minBytes = AudioTrack.getMinBufferSize(
                stream.sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBytes <= 0) return
            val audio = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(stream.sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(minBytes, stream.sampleRate * 2))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull() ?: return
            synchronized(lock) {
                if (wanted != id) {
                    runCatching { audio.release() }
                    return
                }
                track = audio
            }
            audio.play()
            // A fifth of a second at a time: a stop is heard at once, not after a whole chunk.
            val pieceBytes = maxOf(2, stream.sampleRate / 5 * 2)
            var writtenFrames = 0L
            while (wanted == id) {
                val chunk = stream.next() ?: break
                val bytes = ByteBuffer.allocate(chunk.size * 2).order(ByteOrder.LITTLE_ENDIAN).also { it.asShortBuffer().put(chunk) }.array()
                var offset = 0
                while (offset < bytes.size && wanted == id) {
                    val written = audio.write(bytes, offset, minOf(bytes.size - offset, pieceBytes), AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    offset += written
                    writtenFrames += written / 2
                }
            }
            // A stream starts only once its buffer is full: a clip shorter than that is filled up
            // with silence, or it would never sound.
            val unfilled = audio.bufferSizeInFrames - writtenFrames
            if (wanted == id && unfilled > 0) {
                val silence = ByteArray(unfilled.toInt() * 2)
                audio.write(silence, 0, silence.size, AudioTrack.WRITE_BLOCKING)
            }
            if (wanted == id) {
                // release() drops what is still queued: wait for the playback head to reach every
                // recorded frame, so the end is heard. Bounded, and given up the moment playback
                // is stopped.
                val head = unsigned(audio.playbackHeadPosition)
                val remainingMs = (writtenFrames - head).coerceAtLeast(0L) * 1_000 / stream.sampleRate
                val deadline = SystemClock.elapsedRealtime() + minOf(remainingMs + DRAIN_MARGIN_MS, DRAIN_MAX_MS)
                while (wanted == id && unsigned(audio.playbackHeadPosition) < writtenFrames) {
                    if (SystemClock.elapsedRealtime() >= deadline) break
                    try {
                        Thread.sleep(DRAIN_POLL_MS)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                runCatching { audio.stop() }
            }
            synchronized(lock) {
                if (track === audio) track = null
                runCatching { audio.release() }
            }
        } finally {
            stream.close()
        }
    }

    private fun unsigned(position: Int): Long = position.toLong() and 0xFFFF_FFFFL

    private companion object {
        const val TAG = "Embersay"
        /** How long a drain may last past the recording's own remaining length. */
        const val DRAIN_MARGIN_MS = 1_500L
        const val DRAIN_MAX_MS = 5_000L
        const val DRAIN_POLL_MS = 20L
    }
}
