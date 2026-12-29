package app.amethyst.core.engine

/**
 * What is going on while a dictation waits for its text once the recording has ended - the
 * steps of the wait, in order, as a value the app words in the phone's language ([Texts.stage])
 * and the bubble shows as a caption beside its ring. Which engine does the work decides the
 * bubble's look ([TranscribeStages.onPhone]): a model on the phone, or a server.
 */
enum class TranscribeStage {
    /** The server is being reached; nothing of the recording has gone out yet. */
    CONNECTING,

    /** The recording is on its way to the server. */
    SENDING,

    /** An Amber server is loading its speech model for the recording ([ServerModelState]). */
    SERVER_LOADING_MODEL,

    /** The server has the recording and is recognizing it. */
    SERVER_TRANSCRIBING,

    /** The engine that had the recording failed; another one is about to take it. */
    FALLING_BACK,

    /** A model on the phone is being loaded into memory before it recognizes. */
    PHONE_LOADING_MODEL,

    /** A model on the phone is recognizing the recording. */
    PHONE_TRANSCRIBING,

    /** The words are there; the cleanup is tidying them. */
    CLEANING_UP,
}

/**
 * The stages of one run's wait, and how long each took - for the caption on the bubble and
 * for the log server ([app.amethyst.core.dictation.LogBuffer]). The upload's progress is
 * reported from another thread, so every change is synchronized; what is still on show is the
 * caller's to decide (the run may have ended meanwhile).
 */
class TranscribeStages(private val clock: () -> Long) {

    /** A stage that ended, with how long it ran and where the work was done. */
    class Finished(val stage: TranscribeStage, val onPhone: Boolean?, val ms: Long)

    var stage: TranscribeStage? = null
        private set

    /**
     * Whether the stage on show runs on the phone (true) or on a server (false); null while
     * nothing is known yet, and while it changes - connecting before the first byte, a fallback
     * between two engines - so the bubble keeps the look it had.
     */
    var onPhone: Boolean? = null
        private set

    private var since = 0L
    private val done = ArrayList<String>()

    /** A stage begins; the one before it ended, with its duration - null for the first. */
    @Synchronized
    fun enter(stage: TranscribeStage, onPhone: Boolean? = this.onPhone): Finished? {
        val now = clock()
        val finished = this.stage?.let { Finished(it, this.onPhone, (now - since).coerceAtLeast(0)) }
        finished?.let { done += "${it.stage.name.lowercase()} ${it.ms}" }
        this.stage = stage
        this.onPhone = onPhone
        since = now
        return finished
    }

    /** The stages that ended so far, each with its ms ("connecting 300, sending 2100"), for a line in the log; null before the first ended. */
    @Synchronized
    fun line(): String? = done.takeIf { it.isNotEmpty() }?.joinToString(", ")

    /** The wait is over: the stage that was on, ended; null when none was. */
    @Synchronized
    fun end(): Finished? {
        val finished = stage?.let { Finished(it, onPhone, (clock() - since).coerceAtLeast(0)) }
        finished?.let { done += "${it.stage.name.lowercase()} ${it.ms}" }
        stage = null
        onPhone = null
        return finished
    }

    companion object {
        /**
         * The stage once [sent] of [total] bytes of the recording have gone out: null before the
         * first byte (connecting goes on), [TranscribeStage.SENDING] while they go, and
         * [TranscribeStage.SERVER_TRANSCRIBING] once they are out.
         */
        fun afterUpload(sent: Long, total: Long): TranscribeStage? = when {
            sent <= 0 -> null
            total in 1..sent -> TranscribeStage.SERVER_TRANSCRIBING
            else -> TranscribeStage.SENDING
        }

        /**
         * What an Amber server says of its speech model while its answer is awaited: loading it
         * is worth showing; everything else - ready, not loaded yet, nothing readable - is the
         * plain wait for the server's text.
         */
        fun whileWaiting(model: ServerModelState?): TranscribeStage =
            if (model == ServerModelState.LOADING) TranscribeStage.SERVER_LOADING_MODEL else TranscribeStage.SERVER_TRANSCRIBING
    }
}
