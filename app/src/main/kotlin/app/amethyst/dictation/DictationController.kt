package app.amethyst.dictation

import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import app.amethyst.DebugLog
import app.amethyst.Graph
import app.amethyst.R
import app.amethyst.Texts
import app.amethyst.accessibility.FieldEditor
import app.amethyst.accessibility.TextInserter
import app.amethyst.capture.AudioCapture
import app.amethyst.capture.PhoneCall
import app.amethyst.capture.MicForegroundService
import app.amethyst.capture.MediaPause
import app.amethyst.capture.MicProxyActivity
import app.amethyst.capture.RecordingSounds
import app.amethyst.core.audio.DiscardReason
import app.amethyst.core.audio.PcmAudio
import app.amethyst.core.audio.StopReason
import app.amethyst.core.bubble.BubbleEvent
import app.amethyst.core.bubble.DeliveryLook
import app.amethyst.core.bubble.SecretField
import app.amethyst.core.bubble.TextFieldKind
import app.amethyst.core.capture.CallWatch
import app.amethyst.core.capture.LoudnessLog
import app.amethyst.core.capture.MicrophoneRoute
import app.amethyst.core.capture.MicrophoneRouter
import app.amethyst.core.capture.ProxyHandover
import app.amethyst.core.capture.RecordingLimit
import app.amethyst.core.capture.RecordingCue
import app.amethyst.core.capture.StartToneMute
import app.amethyst.core.capture.RecordingPause
import app.amethyst.core.capture.RunLimit
import app.amethyst.core.capture.TriggerSource
import app.amethyst.core.capture.withPausableTimeout
import app.amethyst.core.commands.Command
import app.amethyst.core.commands.CommandChain
import app.amethyst.core.commands.CommandLanguages
import app.amethyst.core.commands.CommandOutcome
import app.amethyst.core.commands.CommandTrace
import app.amethyst.core.commands.CommandTrigger
import app.amethyst.core.commands.GlobalAction
import app.amethyst.core.commands.RunMode
import app.amethyst.core.commands.Understanding
import app.amethyst.core.commands.VoiceCommands
import app.amethyst.core.dictation.Anonymize
import app.amethyst.core.dictation.BubbleTap
import app.amethyst.core.dictation.CancelledRun
import app.amethyst.core.dictation.CleanupRace
import app.amethyst.core.dictation.KeptDictation
import app.amethyst.core.dictation.RecordingSpool
import app.amethyst.core.dictation.NotInserted
import app.amethyst.core.dictation.RunStop
import app.amethyst.core.dictation.ScreenOff
import app.amethyst.core.engine.AmberCatalogs
import app.amethyst.core.engine.ChunkedTranscription
import app.amethyst.core.engine.CleanupRouting
import app.amethyst.core.engine.EngineKind
import app.amethyst.core.engine.EnginePresets
import app.amethyst.core.engine.EngineRouting
import app.amethyst.core.engine.EngineTrust
import app.amethyst.core.engine.Fallback
import app.amethyst.core.engine.FallbackBlock
import app.amethyst.core.engine.FallbackNotice
import app.amethyst.core.engine.ListenCallbacks
import app.amethyst.core.engine.LiveDictation
import app.amethyst.core.engine.OpenAiCompatibleEngine
import app.amethyst.core.engine.Problem
import app.amethyst.core.engine.ReadyFallback
import app.amethyst.core.engine.SelfCapturingSttEngine
import app.amethyst.core.engine.ServerModelState
import app.amethyst.core.engine.ServerModelWatch
import app.amethyst.core.engine.Servers
import app.amethyst.core.engine.SttEngine
import app.amethyst.core.engine.SttFailure
import app.amethyst.core.engine.TranscribeOptions
import app.amethyst.core.engine.TranscribeStage
import app.amethyst.core.engine.TranscribeStages
import app.amethyst.core.engine.WaitProgress
import app.amethyst.core.engine.afterLiveAudio
import app.amethyst.core.engine.sherpa.ParakeetEngine
import app.amethyst.core.engine.sherpa.ParakeetModels
import app.amethyst.core.engine.whisper.WhisperCppEngine
import app.amethyst.core.engine.whisper.WhisperModels
import app.amethyst.core.insert.InputProbe
import app.amethyst.core.insert.InputTarget
import app.amethyst.core.insert.InsertionOutcome
import app.amethyst.core.insert.TargetCheck
import app.amethyst.core.insert.UndoLast
import app.amethyst.core.history.HistoryKeep
import app.amethyst.core.privacy.SecurityMode
import app.amethyst.core.net.ConnectionWarmUp
import app.amethyst.core.privacy.TrustLevel
import app.amethyst.core.settings.AmethystSettings
import app.amethyst.core.settings.AppProfiles
import app.amethyst.core.settings.CaptureSettings
import app.amethyst.core.settings.CleanupChoice
import app.amethyst.core.settings.EngineConfig
import app.amethyst.core.settings.LanguageList
import app.amethyst.core.settings.WritingStyle
import app.amethyst.core.stats.DictationStat
import app.amethyst.core.stats.ServerCost
import app.amethyst.core.stats.countWords
import app.amethyst.core.text.ChatCleanup
import app.amethyst.core.text.CleanupMiss
import app.amethyst.core.text.LanguageGuess
import app.amethyst.core.text.Transcript
import app.amethyst.core.text.ScratchThat
import app.amethyst.core.text.TranscriptNormalizer
import app.amethyst.data.PhoneLocales
import app.amethyst.engine.AndroidOnDeviceEngine
import app.amethyst.engine.EngineFactory
import app.amethyst.engine.LiveOpusEncoder
import app.amethyst.engine.ModelDownloads
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Drives one dictation from tap to inserted text.
 *
 * Two shapes of engine have to be handled: ones that take a PCM buffer (every HTTP and local
 * model engine) and ones that own the microphone themselves (Android's recognizer). The
 * branch is explicit rather than hidden behind a wrapper, because the two paths differ in who
 * decides when speaking has stopped.
 */
class DictationController(
    private val context: Context,
    private val graph: Graph,
    private val scope: CoroutineScope,
) {

    private val _state = MutableStateFlow<DictationState>(DictationState.Idle)
    val state: StateFlow<DictationState> = _state.asStateFlow()

    private val capture = AudioCapture()

    /** Whether a call rings or runs: a recording ends when one begins. */
    private val phoneCall by lazy { PhoneCall(context) }

    /** The stop a tap asks of the run in progress; a run that ended late never clears a later one's. */
    private val runStop = RunStop()

    /** This run's pause from the bubble's menu ([pause]); a new one for every run. */
    @Volatile
    private var recordingPause = RecordingPause()

    /** This run's time limit, from its start to the text in the field; null before the first run. */
    @Volatile
    private var runLimit: RunLimit? = null

    @Volatile
    private var job: Job? = null

    /**
     * The recognizer of the run in progress, if it records by itself: a tap is passed on to
     * it. Taken back only by the run that set it ([run]).
     */
    private val selfCapturing = AtomicReference<SelfCapturingSttEngine?>(null)

    /**
     * Completed when this run's text is to go in as recognized - "No cleanup" or "As
     * recognized" from the bubble's quick menu. A cleanup on its way is dropped at that moment.
     */
    @Volatile
    private var skipCleanup = CompletableDeferred<Unit>()

    /** Timing of the current run; created at the first start(), kept across the proxy hop. */
    @Volatile
    private var trace: RunTrace? = null

    /**
     * The app whose field had focus when the dictation started. Text is only typed into that
     * app: if the user switched meanwhile, it would land in another chat - maybe to someone
     * else. Kept across the proxy activity's re-entry, which itself has focus.
     */
    private var startTarget: InputTarget? = null

    /**
     * The node of [startTarget]'s field, when Android's focus lookup returned an editable one:
     * found again by it when Android has lost track of the focus by the time the text is ready.
     */
    private var startNode: AccessibilityNodeInfo? = null

    /**
     * The probe of the running dictation's start field, while it records and transcribes
     * ([InputProbe]) - each run's own, with the trace its account goes into, so the end of an
     * earlier run never writes into a newer one's. Stopped as soon as the words are there,
     * by [cancel] and with the run; [pause] and [resume] go for it too. Null when none runs.
     */
    @Volatile
    private var runProbe: RunProbe? = null

    /** One run's input probe and the trace it reports into. */
    private class RunProbe(val probe: InputProbe, val trace: RunTrace?) {
        fun stop() {
            probe.stop()?.let { trace?.probe = it }
        }
    }

    /** The app in front at the start: where a dictation started without a field may end. */
    private var startApp: String? = null

    /** The local engine that took over this dictation from an unreachable server, if any. */
    private var fellBack: String? = null

    /** How far the wait after this run's recording has come, for the progress ring. */
    @Volatile
    private var wait: WaitProgress? = null

    /**
     * What is going on while this run waits for its text, stage by stage with their durations
     * ([TranscribeStages]) - for the bubble's caption ([working]) and the log server. A new one
     * for every run ([resetRunState]).
     */
    @Volatile
    private var stages: TranscribeStages = TranscribeStages(SystemClock::elapsedRealtime)

    /** How the text prepared on the phone during a server's recording failed, if it did ([raceWithPrepared]). */
    @Volatile
    private var preparedFailure: SttFailure? = null

    /**
     * This dictation's recording once it is complete - what "Try again" gets, should recognition
     * fail. Only for as long as its run lasts: the run lets go of it when it ends.
     */
    @Volatile
    private var runAudio: PcmAudio? = null

    /** This run's history entry, once its recording ended: its id is the recording's start. */
    @Volatile
    private var runHistoryId: Long? = null

    /** The history ticket taken when this run's recording began; a "Delete all" later refuses updates. */
    @Volatile
    private var runHistoryTicket: Long = 0

    /** This run reuses an entry an earlier failed dictation saved ([tryAgain]); a cancel leaves it. */
    @Volatile
    private var runHistoryAdopted = false

    /** The history entry of the recording kept for "Try again" (a retry updates it, never adds one). */
    @Volatile
    private var keptHistoryId: Long? = null

    /** The history ticket of that kept recording's entry. */
    @Volatile
    private var keptHistoryTicket: Long = 0

    /** This run transcribes a history entry again: no microphone, no field, no kept recording touched. */
    @Volatile
    private var retranscribing = false

    /**
     * This run's words are going into the field ([beginDelivery]): from there nothing stops
     * them, so a cancel keeps no recording that "Try again" would type a second time, and a new
     * dictation waits until they are in ([CancelledRun]). Set under [deliveryLock].
     */
    @Volatile
    private var delivering = false

    /** Taken by [cancel] and [beginDelivery]: a cancel comes either before the words go in, or after. */
    private val deliveryLock = Any()

    /** What is kept of a failed dictation for "Try again"; see [KeptDictation]. */
    private val kept: KeptDictation get() = graph.memory.kept

    /** The engine that failed when [fellBack] took over. */
    private var fellBackFrom: String? = null

    /**
     * A run handed to the proxy activity, until the activity calls back in: a cancel or start
     * over meanwhile decides whether it may record then.
     */
    private val handover = ProxyHandover(lostAfterMs = PROXY_HANDOVER_TIMEOUT_MS)

    /**
     * How this run gets at the microphone - "direct" or "proxy" - and why, for the one logcat
     * line and the Diagnostics line that say so when the microphone opens ([microphoneOpening]).
     * Kept across the proxy activity's re-entry, which records for the run that handed over.
     */
    @Volatile
    private var micRoute = "direct"

    @Volatile
    private var micWhy = ""

    /** Counts runs, so a timer from an earlier run never acts on a later one. */
    @Volatile
    private var runSerial = 0

    private val _mode = MutableStateFlow(RunMode.DICTATION)

    /** Whether the run in progress is a dictation or a voice command; the bubble looks the part. */
    val mode: StateFlow<RunMode> = _mode.asStateFlow()

    val isRunning: Boolean
        get() = job?.isActive == true

    /** When a tap last stopped a command (uptime), so the second tap of that double tap starts nothing. */
    private var commandStoppedAt: Long? = null

    /** A tap stopped this run's command: Diagnostics say so instead of nothing. */
    @Volatile
    private var stoppedByTap = false

    /** Warm-ups per server; one still running is joined, so rapid taps do not queue HEADs. */
    private val warmUps by lazy { ConnectionWarmUp.Pool(graph.appScope) }

    /**
     * This run's recording on its way to the user's own server while it is made, when the
     * server takes that and nothing else stands by ([LiveDictation], [recordThenTranscribe]);
     * null otherwise, and once the run ended. Each run also keeps its own, so a late end can
     * never cancel a newer run's stream.
     */
    private val live = AtomicReference<LiveDictation?>(null)

    /** Ends the run's shared stream to the server, if one runs, and lets go of it. */
    private fun endLive() {
        val streaming = synchronized(live) { live.getAndSet(null) }
        streaming?.cancel()
    }

    /** This run's server connection, opened while the user speaks; null for a model on the phone. */
    @Volatile
    private var connectionWarmUp: ConnectionWarmUp? = null

    /** The cleanup whose server connection this run opened at its start, and how that went. */
    @Volatile
    private var cleanupWarmUp: Pair<CleanupChoice, ConnectionWarmUp>? = null

    /** The engine this run recognizes with, for a command's Diagnostics when it fails before it is read. */
    @Volatile
    private var runEngineId: String? = null

    /**
     * The app this run dictates into, as known at its start - its own speech recognition, if it
     * has one, hears the run ([EngineRouting]). Kept across the proxy activity's re-entry.
     */
    @Volatile
    private var runPackage: String? = null

    /**
     * The speech recognition this run uses and why: the app's own or the one for every app.
     * The fallback works from it, never from the default.
     */
    @Volatile
    private var runRouting: EngineRouting.Decision? = null

    /**
     * This run was started inside Amber (the test field on Home): it is for Amber's own field,
     * whatever app Android last named as the one in front.
     */
    @Volatile
    private var runInAmber = false

    /**
     * The app this run's text is for, whose own speech recognition and cleanup apply: the one
     * whose field had focus at the start, else the one Android names now - after the proxy
     * activity, only known once focus is back. Amber's own for a run started inside Amber: the
     * app named last would be the one before it, which never stores Amber itself.
     */
    private fun targetApp(): String? =
        if (runInAmber) context.packageName else startTarget?.packageName ?: graph.accessibilityService?.targetPackage()

    /**
     * The steps of this run's command once its recognition began - each language it was heard
     * in ([recognizeCommand]) - or once its words are there ([runCommand]); null before. A
     * failure that comes after - the time limit - still shows them.
     */
    @Volatile
    private var commandSteps: CommandTrace? = null

    /** This run's command has its record in Diagnostics: a tap after that adds none. */
    @Volatile
    private var commandRecorded = false

    /**
     * This dictation's words once recognized - after its cleanup, the cleaned ones - until they
     * went into the field or into the record ([fail] with their text). Once words exist they are
     * never thrown away: the run's time limit inserts them as recognized, an unexpected error
     * keeps them for Insert again and Copy last ([run]).
     */
    @Volatile
    private var runWords: Transcript? = null

    /**
     * Sets back what one run keeps for itself, before a new one begins - a dictation, a Try
     * again, the debug build's typed command. [handedOver]: the proxy activity's re-entry, which
     * goes on with the run handed to it - its serial, its "As recognized" from the quick menu
     * and its target stay; only what its first attempt at recording may have left goes.
     * [engineId]: the speech recognition the run is routed to, as known now.
     */
    private fun resetRunState(engineId: String?, handedOver: Boolean = false) {
        if (!handedOver) {
            synchronized(live) { runSerial++ }
            retryForHistory = false
            skipCleanup = CompletableDeferred()
            fellBack = null
            fellBackFrom = null
            runHistoryId = null
            runHistoryAdopted = false
            retranscribing = false
        }
        runEngineId = engineId
        recordingPause = RecordingPause()
        runLimit = null
        wait = null
        stages = TranscribeStages(SystemClock::elapsedRealtime)
        preparedFailure = null
        runAudio = null
        runWords = null
        delivering = false
        // A run cancelled while its recognizer listened left its microphone counted as open.
        cue.ended()
        stoppedByTap = false
        commandSteps = null
        commandRecorded = false
    }

    /**
     * What the bubble does on a tap, and what it came to ([BubbleTap.Result]): a recording
     * started, something stopped, or - while a dictation is being written - nothing, said with
     * the hint how to cancel.
     * While a command is being carried out a tap stops it at once - a misheard "zwanzigmal
     * lauter" must have a way out - and the second tap of a double tap given for that is no
     * new recording.
     */
    fun toggle(): BubbleTap.Result {
        val now = SystemClock.uptimeMillis()
        val state = _state.value
        // A run that is still starting - its microphone being opened, nothing working on it
        // yet - is a run: a tap then is its stop, not another start ([BubbleTap]).
        val action = BubbleTap.onTap(
            working = isRunning,
            starting = state is DictationState.Starting,
            listening = state is DictationState.Listening,
            mode = _mode.value,
            secondTapOfStop = CommandTrigger.isSecondTapOfStop(commandStoppedAt, now),
        )
        when (action) {
            BubbleTap.Action.STOP_RECORDING -> stop()
            BubbleTap.Action.CANCEL_COMMAND -> {
                commandStoppedAt = now
                stoppedByTap = true
                cancel()
                Log.i(TAG, "command stopped by a tap")
                graph.messages.show("Command stopped.")
            }
            BubbleTap.Action.NOTHING -> Unit
            BubbleTap.Action.STILL_WORKING -> {
                toast(R.string.toast_still_working)
                return BubbleTap.Result.STILL_WORKING
            }
            BubbleTap.Action.START -> {
                start()
                return if (_state.value is DictationState.Starting) BubbleTap.Result.STARTED else BubbleTap.Result.HANDLED
            }
        }
        return BubbleTap.Result.HANDLED
    }

    fun start(source: TriggerSource = TriggerSource.BUBBLE) {
        // The proxy activity records only for a run that still waits for it - not after a
        // cancel - and brings along a release that came while it was on its way.
        val stoppedDuringHandover = if (source == TriggerSource.PROXY_ACTIVITY) {
            val arrival = handover.arrive()
            if (arrival == null) {
                Log.i(TAG, "mic proxy activity arrived with no dictation waiting for it")
                return
            }
            // The run that handed over - its own recording failed a moment ago - may still be
            // letting go of its engine. Returning here would leave the bubble on "starting"
            // until the handover's watch said the microphone never opened: the activity waits
            // for that run instead, and records once it is over.
            val previous = job
            if (previous?.isActive == true) {
                awaitPreviousRun(previous, arrival)
                return
            }
            arrival.stopped
        } else {
            if (isRunning) return
            // A cancelled run whose words are still going in: its "done" would land on this run.
            if (!CancelledRun.mayBegin(retry = false, previousEnded = job?.isCompleted != false, previousDelivering = delivering)) {
                Log.i(TAG, "not starting: the dictation before is still being inserted")
                toast(R.string.toast_last_run_ending)
                return
            }
            false
        }
        // The app being dictated into picks the speech recognition: its own, or the one for
        // every app. Taken once, at the start; the proxy activity's re-entry keeps it.
        if (source != TriggerSource.PROXY_ACTIVITY) {
            takeStartTarget()
            if (!TargetCheck.mayStart(startTarget)) {
                refuseSecretField()
                return
            }
            runInAmber = source == TriggerSource.IN_APP
            runPackage = targetApp()
        }
        val engineDecision = graph.engineFor(runPackage)
        val routed = engineDecision.engine
        // "On this phone only" with no model on the phone: nothing hears it, so nothing is recorded.
        if (engineDecision.noPhoneModel) {
            notice(context.getString(R.string.toast_phone_only_no_model))
            if (source == TriggerSource.PROXY_ACTIVITY) _state.value = DictationState.Idle
            return
        }
        // The engine chosen in the introduction may still be downloading: say so and record
        // nothing, rather than taking the words and failing - and never hand them to another engine.
        routed?.takeIf(ModelDownloads::downloadsModel)?.let(graph.modelDownloads::forEngine)?.let { download ->
            notice(Texts.downloadAtStart(context, download))
            // A run handed to the proxy activity ends here: "starting" would keep the activity
            // up and have the handover's watch say the microphone never opened.
            if (source == TriggerSource.PROXY_ACTIVITY) _state.value = DictationState.Idle
            return
        }
        resetRunState(routed?.id, handedOver = source == TriggerSource.PROXY_ACTIVITY)
        if (source != TriggerSource.PROXY_ACTIVITY) {
            _mode.value = CommandTrigger.modeAtStart(
                source,
                commandsOn = graph.settings.value.commandsEnabled,
                textFieldFocused = graph.accessibilityService?.editableFieldFocused == true,
            )
            if (_mode.value == RunMode.COMMAND) capCommand()
        }

        val decision = MicrophoneRouter.route(
            source = source,
            hasPermission = hasMicrophonePermission(),
            sdk = Build.VERSION.SDK_INT,
            accessibilityConnected = graph.accessibilityService != null,
        )
        trace = if (source == TriggerSource.PROXY_ACTIVITY && trace != null) {
            trace
        } else {
            RunTrace("${source.name}/${decision.route.name}")
        }
        // The proxy's re-entry records for the run that handed over: its route and reason stand.
        if (source != TriggerSource.PROXY_ACTIVITY) {
            micRoute = "direct"
            micWhy = decision.why
        }

        when (decision.route) {
            MicrophoneRoute.NEEDS_PERMISSION -> {
                fail(say(R.string.dictation_mic_permission), details = listOf("microphone permission missing"))
                return
            }

            MicrophoneRoute.VIA_PROXY_ACTIVITY -> {
                // Nothing gives this process the microphone in the background, so hand over to
                // the invisible activity and let it call back in.
                handToProxy(decision.why)
                return
            }

            // The foreground service comes up with the microphone ([microphoneOpening]).
            MicrophoneRoute.DIRECT -> Unit
        }

        // Recording directly: an activity still on its way starts nothing when it arrives.
        if (source != TriggerSource.PROXY_ACTIVITY) handover.cancel()
        graph.dictationStarting(routed)

        // Re-entry from the proxy keeps a stop that came while it was starting - otherwise a
        // tap that stopped the dictation meanwhile would leave it recording until the cap.
        // From here this run is the current one: an earlier run still unwinding - cancelled
        // during a recognition that cannot be aborted - no longer touches the stop.
        val token = runStop.begin(stoppedBefore = stoppedDuringHandover)
        // Also set here, synchronously: anything watching the state must see the dictation
        // begin before the coroutine gets its first dispatch.
        _state.value = DictationState.Starting
        job = scope.launch { run(source, token) }
    }

    /**
     * The proxy activity arrived while [previous] - the run that handed over to it - is still
     * ending: the activity waits for it, as it waited for the handover ([ProxyHandover.waitAgain]),
     * then calls in again. A cancel meanwhile ends the wait, a tap is kept as the stop.
     */
    private fun awaitPreviousRun(previous: Job, arrival: ProxyHandover.Arrival) {
        Log.i(TAG, "mic proxy activity arrived while the run before is still ending - waiting for it")
        handover.waitAgain(arrival, SystemClock.elapsedRealtime())
        scope.launch {
            previous.join()
            withContext(Dispatchers.Main) { start(TriggerSource.PROXY_ACTIVITY) }
        }
    }

    /**
     * Working or stuck: once this run's wait passes twice its estimate ([WaitProgress.stuck]),
     * one toast says how to cancel - the ring says it too, pulsing slower. Ends with the run.
     */
    private suspend fun watchStuck() {
        while (true) {
            delay(STUCK_CHECK_MS)
            val waiting = wait
            if (_state.value is DictationState.Transcribing && waiting?.stuck() == true) {
                Log.i(TAG, "still working past twice the estimate")
                toast(R.string.toast_still_working)
                return
            }
        }
    }

    /**
     * Hands the run to the invisible activity, which calls back in ([start] from
     * [TriggerSource.PROXY_ACTIVITY]) once it is up. Until then the run is "starting" with
     * nothing working on it: a tap is kept as its stop ([stop]), a cancel as its end. The last
     * fallback ([MicrophoneRouter]): [why] says what made it necessary.
     */
    private fun handToProxy(why: String) {
        micRoute = "proxy"
        micWhy = why
        Log.i(TAG, "handing the microphone to the proxy activity: $why")
        // Set synchronously, before the activity exists. The activity waits for the run to
        // *leave* this state; seeing Idle it would finish during its own onCreate - before
        // AudioRecord opened - and the anchor it exists to provide would be gone again.
        _state.value = DictationState.Starting
        // A start over during a handover takes the activity on its way: never two.
        if (handover.begin(SystemClock.elapsedRealtime())) {
            MicProxyActivity.launch(context)
            watchProxyHandover()
        }
    }

    /**
     * Background activity launches are dropped on some vendor builds. When that happens the
     * proxy never calls back and a bubble tap would do nothing at all - no state change, no
     * message. So say something after a moment instead of staying silent.
     */
    private fun watchProxyHandover() {
        scope.launch {
            delay(PROXY_HANDOVER_TIMEOUT_MS)
            if (!isRunning && _state.value is DictationState.Starting) {
                handover.lost()
                fail(
                    say(R.string.dictation_mic_not_opened),
                    details = listOf("the invisible microphone activity did not start within $PROXY_HANDOVER_TIMEOUT_MS ms"),
                )
            }
        }
    }

    /**
     * The second tap of a double tap: the recording the first tap just started becomes a voice
     * command instead of being stopped. False when there is nothing to turn - commands off, or
     * no recording that is still listening.
     */
    fun commandInstead(): Boolean {
        if (!graph.settings.value.commandsEnabled || runStop.requested) return false
        val state = _state.value
        if (state !is DictationState.Starting && state !is DictationState.Listening) return false
        if (_mode.value != RunMode.COMMAND) {
            _mode.value = RunMode.COMMAND
            // A command is not a dictation: no entry in the history, nor its recording, nor
            // the stream to the server - a command goes to its engine whole.
            deleteRunHistory()
            endLive()
            capCommand()
        }
        return true
    }

    /**
     * A command is a few words: this run's recording is stopped after
     * [CommandTrigger.COMMAND_MAX_MS] if it is still going - never a later run's.
     */
    private fun capCommand() {
        val serial = runSerial
        scope.launch {
            delay(CommandTrigger.COMMAND_MAX_MS.toLong())
            val state = _state.value
            if (runSerial == serial && (state is DictationState.Starting || state is DictationState.Listening)) stop()
        }
    }

    /** Finish the current recording and transcribe what was captured. */
    fun stop() {
        runStop.request()
        // Before the recording began: kept by whatever starts it - the activity on its way
        // (nothing if none is), or the run itself when it gets to its recorder or recognizer.
        if (_state.value is DictationState.Starting) handover.stop()
        selfCapturing.get()?.let { engine ->
            engine.requestStop()
            // Its recording ends with this tap: the run's limit no longer covers the longest one.
            runLimit?.let { it.recordingEnded(graph.settings.value.capture.afterRecordingMs(it.elapsedMs())) }
        }
    }

    /**
     * Throw the current recording away - also one still being handed to the proxy activity.
     * Once the recording has ended (the bubble is working on it) it is kept for "Try again"
     * instead ([Problem.Cancelled]): true then, for the caller to say so. A cancel while
     * listening is the user ending the recording on purpose: nothing is kept, nor with
     * [keepRecording] false (start over). Nor once the words are going into the field
     * ([delivering]): nothing stops them there, and "Try again" would type them twice.
     */
    fun cancel(keepRecording: Boolean = true): Boolean {
        handover.cancel()
        // Its account goes into the run's trace while that is still this run's.
        runProbe?.stop()
        // The stream to the server, if one runs, ends here: nothing more of the recording goes out.
        endLive()
        // A history entry being transcribed again is not this dictation's: stopping leaves it.
        if (retranscribing) {
            job?.cancel()
            _state.value = DictationState.Idle
            return false
        }
        // Under the lock [beginDelivery] takes: a cancel comes either before the words go in -
        // the recording kept, the insertion stopped there - or after, keeping nothing.
        val keptNow = synchronized(deliveryLock) {
            val keep = CancelledRun.keepsRecording(keepRecording, working = _state.value is DictationState.Transcribing, delivering = delivering) &&
                keepForRetry(Problem.Cancelled)
            job?.cancel()
            keep
        }
        // A cancelled dictation leaves no entry in the history, nor its recording - one it
        // adopted from an earlier failed dictation ([tryAgain]) stays for another go.
        if (runHistoryAdopted) {
            runHistoryId = null
            runHistoryTicket = 0
            runHistoryAdopted = false
        } else {
            // The entry goes, so "Try again" must not take it over.
            if (keptHistoryId == runHistoryId) keptHistoryId = null
            deleteRunHistory()
        }
        _state.value = DictationState.Idle
        return keptNow
    }

    /** Deletes this run's history entry and its recording, if it has one yet. */
    private fun deleteRunHistory() {
        val id = runHistoryId ?: return
        runHistoryId = null
        graph.deleteHistoryEntry(id)
    }

    /**
     * The screen went off - the power button: a dictation's recording ends here as a tap would
     * end it, instead of running on in the pocket ([ScreenOff]). Its text is kept when it is
     * ready ([deliver]). Main thread.
     */
    fun screenOff() {
        val state = _state.value
        val recording = state is DictationState.Starting || state is DictationState.Listening
        when (ScreenOff.onScreenOff(recording, begun = isRunning, mode = _mode.value)) {
            ScreenOff.Action.NOTHING -> Unit
            ScreenOff.Action.STOP_RECORDING -> {
                Log.i(TAG, "the screen went off - the recording ends here")
                trace?.ended = "ended when the screen went off"
                stop()
            }
            ScreenOff.Action.CANCEL -> {
                Log.i(TAG, "the screen went off - the run is dropped")
                cancel()
            }
        }
    }

    /** A dictation's text was kept because the screen was off or locked, and nobody was told yet. */
    @Volatile
    var keptWhileScreenOff = false
        private set

    /**
     * The screen is on again and the phone unlocked: says, once, that a dictation was kept
     * meanwhile and how to get it - the note at the time was shown to a dark screen.
     */
    fun screenBack() {
        // The phone is unlocked again: what the history held while it was locked is written now.
        graph.flushHistory()
        if (!keptWhileScreenOff) return
        keptWhileScreenOff = false
        // The security mode kept no copy: nothing to insert again.
        val kept = SecurityMode.keepsWords(graph.loadedSettings.value)
        toast(if (kept) R.string.toast_screen_off_insert_again else R.string.toast_screen_off_not_kept)
    }

    /** For the record and Amber's screen: why the text did not go in. */
    private fun notInsertedWhileScreenOff(context: Context): String =
        context.getString(R.string.dictation_not_inserted, context.getString(R.string.dictation_why_screen_off))

    /**
     * A dictation's words that did not go in for [why]: the reason goes to the record and
     * Amber's screen - with how the field was looked for, [insertionTrace], when a write was
     * tried - and the toast says the way out ([NotInserted.hint]): Insert again where the field
     * was gone or left, Copy last where the field itself refused the text.
     */
    private fun notInserted(why: NotInserted.Why, engineId: String, text: String, onClipboard: Boolean = false, insertionTrace: String? = null) {
        val reason = when (why) {
            NotInserted.Why.PASSWORD -> R.string.dictation_why_password
            NotInserted.Why.NO_FIELD -> R.string.dictation_why_no_field
            NotInserted.Why.SWITCHED -> R.string.dictation_why_switched
            NotInserted.Why.SCREEN_OFF -> R.string.dictation_why_screen_off
            NotInserted.Why.REFUSED -> R.string.dictation_no_field_accepted
            NotInserted.Why.UNCERTAIN -> R.string.dictation_typed_never_showed
        }
        // The trace names the app and its field: not in the security mode ([DictationLog.namesApps]).
        val fieldTrace = insertionTrace?.takeIf { graph.memory.log.namesApps }
        val words: Words = { context ->
            context.getString(if (onClipboard) R.string.dictation_on_clipboard_instead else R.string.dictation_not_inserted, context.getString(reason)) +
                fieldTrace?.let { " [$it]" }.orEmpty()
        }
        val hint = NotInserted.hint(why, onClipboard, kept = SecurityMode.keepsWords(graph.loadedSettings.value))
        val toast = if (retryForHistory && why == NotInserted.Why.NO_FIELD && SecurityMode.historyKeep(graph.loadedSettings.value) != HistoryKeep.OFF) R.string.toast_in_history else when (hint) {
            NotInserted.Hint.INSERT_AGAIN -> R.string.toast_insert_again
            NotInserted.Hint.COPY -> R.string.toast_copy_last
            NotInserted.Hint.ON_CLIPBOARD -> R.string.toast_on_clipboard
            NotInserted.Hint.MAY_ARRIVE -> R.string.toast_may_arrive
            NotInserted.Hint.MAY_ARRIVE_ON_CLIPBOARD -> R.string.toast_may_arrive_on_clipboard
            NotInserted.Hint.NONE -> R.string.toast_not_inserted_password
            NotInserted.Hint.NOT_KEPT -> R.string.toast_not_kept
            NotInserted.Hint.MAY_ARRIVE_NOT_KEPT -> R.string.toast_may_arrive_not_kept
        }
        // Logcat gets the reason, never the field's trace, which names the app.
        fail(
            words, engineId, brief = say(toast), logAs = english.getString(R.string.dictation_not_inserted, english.getString(reason)), text = text,
            // Words that met a password field may be one: never into the history.
            history = why != NotInserted.Why.PASSWORD,
        )
    }

    /** Whether a text may go into a field now: the screen is on and the phone unlocked. */
    private fun mayInsertNow(): Boolean = ScreenOff.mayInsert(
        screenOn = context.getSystemService(PowerManager::class.java)?.isInteractive != false,
        locked = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true,
    )

    /**
     * Throws the recording away and starts a new one - once the old run has let go of the
     * microphone, so the two never share it. During a handover to the proxy activity the new
     * run takes the activity already on its way ([ProxyHandover.begin]).
     */
    fun startOver() {
        val old = job
        // Starting over is asking for a new recording: the old one is not kept.
        cancel(keepRecording = false)
        if (old == null) {
            start()
            return
        }
        scope.launch {
            old.join()
            withContext(Dispatchers.Main) { if (!isRunning) start() }
        }
    }

    /**
     * Whether the recording in progress can pause: Amber's own recorder holds the microphone
     * (Android's recognizer does not stop listening on request), and it is a dictation.
     */
    val canPause: Boolean
        get() = _state.value is DictationState.Listening && selfCapturing.get() == null && _mode.value == RunMode.DICTATION

    /**
     * Pauses the recording: the microphone stays open - going on needs no new start from the
     * background - but nothing it hears is kept, sent or counted toward stopping on silence
     * or the time limits. A tap still ends the recording and sends what came before.
     */
    fun pause(): Boolean {
        if (!canPause || !recordingPause.pause(SystemClock.elapsedRealtime())) return false
        runProbe?.probe?.pause()
        updateListening { it.copy(paused = true, amplitude = 0f) }
        Log.i(TAG, "recording paused")
        return true
    }

    /** Goes on recording after [pause], seamlessly: the text is what was said before and after. */
    fun resume(): Boolean {
        if (_state.value !is DictationState.Listening || !recordingPause.resume(SystemClock.elapsedRealtime())) return false
        runProbe?.probe?.resume()
        updateListening { it.copy(paused = false) }
        Log.i(TAG, "recording resumed")
        return true
    }

    /** Ends the recording; the words go in as recognized, without the cleanup. */
    fun sendWithoutCleanup() {
        skipCleanup.complete(Unit)
        stop()
    }

    /** The text goes in as recognized: a cleanup still to come is skipped, one under way dropped. */
    fun keepAsRecognized() {
        skipCleanup.complete(Unit)
    }

    /**
     * Insert again or Undo last on its way: it finds the field, types or deletes, and checks its
     * work for up to seconds. Main thread.
     */
    @Volatile
    private var quickWork: Job? = null

    /**
     * Whether Insert again or Undo last may run now. Not while a dictation runs, nor while one
     * that was cancelled has not ended: its words may still be going in, and the last dictation
     * would then be the one before it, maybe for another chat. Nor while the last of the two is
     * still at work: a second tap would type the words twice, or take out what was just put in.
     */
    private fun mayRunQuick(): Boolean = job?.isCompleted != false && quickWork?.isActive != true

    /** The insertion "Undo last" may take out again: its app and exactly what went in ([graph]'s memory). */
    private fun remember(insertion: InsertionOutcome) {
        val app = insertion.targetPackage
        val fragment = insertion.fragment
        graph.memory.inserted(if (insertion.insertedIntoField && app != null && !fragment.isNullOrEmpty()) UndoLast.Insertion(app, fragment) else null)
    }

    /**
     * Takes the last dictation out of the field again, while it still stands right before the
     * cursor ([UndoLast]); says what happened in a toast. False when there is nothing to undo.
     */
    fun undoLast(): Boolean {
        // Each refusal logged too: only a haptic tells the user, and logcat must say why.
        if (isRunning) return false.also { Log.i(TAG, "undo not run: a dictation is running") }
        if (!mayRunQuick()) return false.also { Log.i(TAG, "undo not run: a dictation or Insert again is still going in") }
        val last = graph.memory.lastInsertion ?: return false.also { Log.i(TAG, "undo not run: nothing to undo") }
        val service = graph.accessibilityService ?: return false.also { Log.i(TAG, "undo not run: no accessibility service") }
        quickWork = scope.launch {
            val result = service.fieldEditor.undo(last)
            if (result == FieldEditor.Undo.DONE) graph.memory.undone()
            toast(
                when (result) {
                    FieldEditor.Undo.DONE -> R.string.undo_done
                    FieldEditor.Undo.CHANGED -> R.string.undo_changed
                    FieldEditor.Undo.FAILED -> R.string.undo_failed
                },
            )
        }
        return true
    }

    /**
     * The last dictation of this session (any app) typed again into the field that has focus
     * now - never into a password field. False with nothing to insert or no service to do it;
     * otherwise a toast says what came of it once it is done.
     */
    fun insertAgain(): Boolean {
        if (!mayRunQuick()) return false.also { Log.i(TAG, "insert again not run: a dictation or the last quick action is still at work") }
        val text = graph.memory.sessionDictation()?.text ?: return false
        val service = graph.accessibilityService ?: return false
        // Off the main thread, as undoLast: finding the field walks the window's nodes (up to
        // 1500), and the insertion checks its work in short sleeps for up to seconds - on the
        // quick menu's touch handler the bubble and the app in front would freeze meanwhile.
        quickWork = scope.launch {
            val target = service.focusedTarget()
            if (target == null || target.kind == TextFieldKind.SECRET) {
                toast(R.string.dictation_no_field)
                return@launch
            }
            val settings = graph.settings.value
            // Nothing is kept of the dictation's language: the words alone lean one way or none.
            val language = LanguageGuess.forSeam(text, detected = null, engineTag = null)
            val insertion = service.textInserter.insert(text, settings.insertion.toSpliceOptions(language), allowClipboard = SecurityMode.mayUseClipboard(graph.loadedSettings.value), expectedPackage = target.packageName)
            Log.i(TAG, "inserted again via ${insertion.strategy} into ${DebugLog.redact(insertion.targetPackage)}: field=${insertion.insertedIntoField}")
            remember(insertion)
            when {
                insertion.insertedIntoField -> toast(R.string.quick_done_inserted)
                // On the clipboard instead: the inserter's own toast says so.
                insertion.copiedToClipboard -> Unit
                else -> toast(R.string.dictation_not_inserted_here)
            }
        }
        return true
    }

    /**
     * The last dictation of this session onto the clipboard, marked sensitive so it stays out
     * of clipboard previews and history - asked for by the user, so whatever the clipboard
     * fallback setting says.
     */
    fun copyLast(): Boolean {
        // The security mode never writes the clipboard; it keeps no last dictation either.
        if (!SecurityMode.mayCopy(graph.loadedSettings.value)) return false
        val text = graph.memory.sessionDictation()?.text ?: return false
        val inserter = graph.accessibilityService?.textInserter ?: return false
        if (!inserter.copyToClipboard(text)) return false
        // From Android 13 the system confirms a copy itself.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
            toast(R.string.dictation_copied)
        }
        return true
    }

    /**
     * [token]: this run's, from [RunStop.begin] - what it may clear when it ends. [retry]: the
     * kept recording to recognize again ([tryAgain]) instead of recording.
     */
    private suspend fun run(source: TriggerSource, token: Int, retry: PcmAudio? = null) {
        // This run's own, though a run cancelled late may still finish after a newer one began:
        // its stages and log lines stay its own.
        val serial = runSerial
        val runStages = stages
        _state.value = if (retry == null) DictationState.Starting else working(runStages = runStages)
        // This run's, set back by whatever started it ([resetRunState]).
        val pause = recordingPause

        val settings = graph.settings.value
        // Watches this run's wait, and ends with the run.
        val stuckWatch = scope.launch { watchStuck() }
        currentCoroutineContext()[Job]?.invokeOnCompletion { stuckWatch.cancel() }
        // For the catch and the finally: what the setup got as far as. The setup is inside the
        // try - a throw there (the routing, the settings, a model's state) otherwise ended the
        // job with the bubble left on "starting", for good.
        var engineId: String? = null
        var openedEngine: SttEngine? = null
        // This run's recording on disk, while the history is on ([SpoolWriter]); only a recording run's.
        var spool: SpoolWriter.Run? = null
        // This run's probe of its start field; stopped by its end at the latest.
        var probe: RunProbe? = null
        // This run's stream to its server, when one runs - its own, for its end.
        var ownLive: LiveDictation? = null
        try {
            val routing = graph.engineFor(runPackage)
            runRouting = routing
            trace?.routing = routing
            val engineConfig = routing.engine
            runEngineId = engineConfig?.id
            if (engineConfig == null) {
                // On this phone only without a model on the phone: said as that, not as a missing choice.
                if (routing.noPhoneModel) fail(say(R.string.toast_phone_only_no_model), details = listOf("on this phone only: no model on the phone"))
                else fail(say(R.string.dictation_no_engine), details = listOf("no engine selected"))
                return
            }
            engineId = engineConfig.id
            // Where the wait will begin once the recording is in; a kept recording recognized
            // again waits from here ([working]).
            beginStages(engineConfig, serial, runStages)
            graph.logUpload.log(
                "run_start", "run" to runSerial, "engine" to engineConfig.id, "kind" to engineConfig.kind.name, "model" to engineConfig.modelId,
                "again" to (retry != null), "command" to (_mode.value == RunMode.COMMAND), "prepare_on" to (_mode.value == RunMode.DICTATION && settings.fallback.prepare),
            )

            val engine = graph.engineFactory.create(engineConfig).getOrElse { error ->
                fail(failureOf(error), remedy = remedyOf(error), details = listOf("engine ${engineConfig.id} could not be set up: ${technicalOf(error)}"))
                return
            }
            openedEngine = engine
            // Only to save time later: a warm-up that throws - a key the encrypted store
            // refuses to read - costs the dictation nothing. The cleanup meets the same
            // problem on its own and goes on with the words as recognized ([cleanUp]).
            runCatching { warmUpConnections(engine, engineConfig, settings) }
                .onFailure { Log.w(TAG, "warming up the connections failed: ${it::class.java.name}") }

            val options = TranscribeOptions(languageTag = LanguageList.forDictation(engineConfig), vocabularyHint = settings.words.hint())
            val appLabels = appLabelsOnce()
            if (engine is ParakeetEngine) {
                val model = ParakeetModels.byId(engineConfig.modelId)
                trace?.modelWarm = model != null && graph.sherpaRuntime.isLoaded(graph.parakeetModels.dirOf(model).path)
            }
            if (engine is WhisperCppEngine) {
                val modelId = engineConfig.modelId ?: WhisperModels.default.id
                trace?.modelWarm = graph.whisperRuntime.isLoaded(graph.whisperModels.fileFor(modelId).path)
                // From here on the timings are this run's.
                graph.whisperRuntime.takeTimings()
            }

            // A recognizer that never calls back, or a server that accepts the upload and
            // goes quiet, would otherwise leave the bubble spinning with no way out but
            // force-stopping the app. Time spent paused does not count.
            // While it records, the limit is that of the longest recording; once the recording
            // has ended, what that recording can still need ([RunLimit]).
            val limit = RunLimit(settings.capture.effectiveTotalTimeoutMs(), pause, SystemClock::elapsedRealtime).also { runLimit = it }
            // Set as the work's last step: its outcome - in the field, in the record, a failure -
            // is reported. The limit cancels the work but waits for it, and an insertion that
            // blocks (its checks sleep) still ends with the words in: then the limit has
            // nothing left to do - no "timed out", no recording kept for a second insertion.
            var outcomeReported = false
            // Only a dictation that records now: a command is not dictated into a field, and a
            // kept recording recognized again has no field of its own this time.
            if (_mode.value == RunMode.DICTATION && retry == null) probe = startInputProbe()
            // A kept recording recognized again: its file on disk stays while this run uses it,
            // for as long as an hour takes on the phone ([RecordingSpool.using]).
            retry?.let { graph.spoolWriter.using(it) }
            val finished = withPausableTimeout(limit) {
                val estimateKey = "${engineConfig.id}/${engineConfig.modelId}"
                val transcript = when {
                    // Android's recognizer listens by itself: it cannot take the kept recording,
                    // which stays kept for another speech recognition - as it was, its time not
                    // started again, and not offered again for this one ([KeptDictation.worthTryingAgain]).
                    retry != null && engine is SelfCapturingSttEngine -> {
                        failRecognition(
                            SttFailure(Problem.RecordsByItself(engineConfig.displayName), "the kept recording cannot go to a recognizer that records by itself"),
                            details = emptyList(),
                            serial = serial, runStages = runStages,
                        )
                        null
                    }
                    retry != null -> recognizeKept(engine, options, retry, estimateKey, appLabels, limit, serial, runStages)
                    engine is SelfCapturingSttEngine -> listenWithEngine(engine, options, source, limit, serial, runStages)
                    else -> {
                        // A dictation's recording goes to the disk as it is made, sealed - not a command's, which is said again.
                        if (_mode.value == RunMode.DICTATION) {
                            // Taken now, so a "Delete all" or the security mode before its end refuses the entry.
                            runHistoryTicket = graph.history.ticket()
                            spool = graph.spoolWriter.begin(SecurityMode.historyKeep(graph.loadedSettings.value))
                        }
                        recordThenTranscribe(engine, engineConfig, options, source, estimateKey, appLabels, pause, limit, spool, serial, runStages) { ownLive = it }
                    }
                } ?: run {
                    // The failure was already reported.
                    outcomeReported = true
                    return@withPausableTimeout Unit
                }

                // The words are there: the field is about to be typed into, and the probe's
                // account belongs in the trace the insertion is logged with.
                probe?.stop()
                if (_mode.value == RunMode.COMMAND) {
                    runCommand(transcript, appLabels)
                } else {
                    scratched(transcript, settings)?.let { words ->
                        runWords = words
                        val cleaned = cleanUp(words, serial, runStages)
                        runWords = cleaned
                        deliver(cleaned, settings, engineConfig.id)
                    }
                }
                outcomeReported = true
            }

            if (finished == null && !outcomeReported) {
                val words = runWords
                if (words != null) {
                    // The words were there when the time ran out - in the cleanup, or while the
                    // field was looked for: they go in now, as far as they came, rather than
                    // being dropped. Outside the limit; the insertion bounds its own waits.
                    Log.i(TAG, "the run's time limit ran out after the words came - inserting them as they are")
                    trace?.ended = "the run's time limit of ${limit.limitMs} ms ran out after the words came: inserted as they were"
                    deliver(words, settings, engineConfig.id)
                } else {
                    val keptNow = keepForRetry(null)
                    fail(
                        say(R.string.dictation_timed_out),
                        engineConfig.id,
                        brief = say(if (keptNow) R.string.toast_timed_out_try_again else R.string.dictation_timed_out),
                        details = listOf("stopped: the run's time limit of ${limit.limitMs} ms ran out"),
                    )
                }
            }
        } catch (e: CancellationException) {
            // A command a tap stopped that has no record yet - while it was still being
            // recognized, or anywhere runCommand did not keep one: exactly one record, with
            // the steps so far.
            if (stoppedByTap && _mode.value == RunMode.COMMAND && !commandRecorded) {
                commandRecorded = true
                val steps = commandSteps
                graph.memory.log.recordFailure(
                    "Stopped by a tap.", engineId, trace?.summary(namesApps = graph.memory.log.namesApps), command = true, appLabels = runAppLabels(),
                    details = if (steps == null) listOf("stopped by a tap before the command ran")
                    else steps.apply { note("stopped by a tap") }.lines,
                )
            }
            // cancel() already set the state, and a cancelled parent scope is not a dictation
            // error. Rethrow so structured concurrency still sees it.
            throw e
        } catch (e: Throwable) {
            // Not only exceptions: an Error from a native engine or the memory running out
            // would otherwise end the process, and the dictation with it.
            // Its message may hold a server's answer or what was heard: a release build logs
            // the class only.
            if (DebugLog.enabled) Log.e(TAG, "dictation failed", e) else Log.e(TAG, "dictation failed: ${e::class.java.name}")
            // Nothing recognized is lost to it: words that came are kept in the record for
            // Insert again and Copy last - as delivering would have put them, where that works;
            // before them, the recording is kept for Try again.
            val words = runWords?.let { held -> runCatching { normalized(held, settings, engineId.orEmpty()) }.getOrDefault(held.text) }.orEmpty()
            val keptNow = words.isBlank() && keepForRetry(null)
            val brief = when {
                words.isNotBlank() -> if (SecurityMode.keepsWords(graph.loadedSettings.value)) R.string.toast_insert_again else R.string.toast_not_kept
                keptNow -> R.string.toast_unexpected_try_again
                else -> R.string.toast_unexpected
            }
            fail(
                // The message may be long and technical: the screen and the toast say where it
                // is, Diagnostics keep it.
                say(R.string.toast_unexpected),
                engineId,
                brief = say(brief),
                recordAs = english.getString(R.string.dictation_unexpected, e.message ?: e::class.simpleName.orEmpty()),
                logAs = english.getString(R.string.dictation_unexpected, e::class.java.name),
                details = listOf("unexpected ${e::class.java.name}"),
                text = words,
            )
        } finally {
            // Only what is still this run's. After a cancel during a recognition on the phone,
            // which cannot be aborted, this runs seconds late - a new dictation may be
            // recording by then, and its recognizer and the tap that stopped it are not ours.
            (openedEngine as? SelfCapturingSttEngine)?.let { selfCapturing.compareAndSet(it, null) }
            // This run's own: its recording leaves the disk unless it is kept for "Try again" now.
            graph.spoolWriter.ended(spool)
            // The recording had its chance to be kept for "Try again" ([keepForRetry]): what
            // is not in [kept] now is let go, not held in memory until the next dictation. A
            // run another has followed leaves alone what is that one's.
            if (runStop.end(token)) {
                runAudio = null
                // A cancel set the bubble to rest from the main thread while this run may have
                // been about to show "listening" or "working": the last word is the cancel's,
                // or the bubble spins on and the screen stays awake. Not once a newer run began -
                // also not one still being handed to the proxy activity, whose "starting" it is.
                val busy = _state.value.let { it is DictationState.Starting || it is DictationState.Listening || it is DictationState.Transcribing }
                if (currentCoroutineContext()[Job]?.isCancelled == true && busy && !handover.pending) _state.value = DictationState.Idle
            }
            openedEngine?.let { runCatching { it.close() } }
            endStages(serial, runStages)
            graph.logUpload.flush()
            graph.scheduleModelRelease()
            // A run that ended without words - failed, cancelled, timed out - stops its probe
            // too, into its own trace only.
            probe?.stop()
            if (runProbe === probe) runProbe = null
            retry?.let { graph.spoolWriter.released(it) }
            // Whatever way the run ended, nothing of it streams on - its own stream only: a
            // newer run may have begun while this one was unwinding.
            ownLive?.let { streaming ->
                streaming.cancel()
                synchronized(live) { if (live.get() === streaming) live.set(null) }
            }
        }
    }

    /** The probe of this run's start field, started; see [runProbe]. Null without a field or a service. */
    private fun startInputProbe(): RunProbe? {
        val target = startTarget ?: return null
        val service = graph.accessibilityService ?: return null
        val probe = InputProbe(scope, Dispatchers.IO, SystemClock::elapsedRealtime) { TextInserter.probeInputMethod(service, target) }
        return RunProbe(probe, trace).also {
            runProbe = it
            it.probe.start()
        }
    }

    /** When this run's tones are due; see [RecordingCue]. */
    private val cue = RecordingCue()

    /** Plays the start and stop tones when the setting is on ([RecordingSounds]). */
    private val sounds = RecordingSounds()

    /** Holds the audio focus while the microphone is open, when music is to pause ([MediaPause]). */
    private val mediaPause by lazy { MediaPause(context) }

    /**
     * The microphone is about to open: music pauses now, before the first word, if wanted. The
     * recording's foreground service starts with it - best effort, the recording does not wait
     * for it ([MicForegroundService]) - and logcat and Diagnostics get the line that says how
     * this dictation got at the microphone and why.
     */
    private fun microphoneOpening() {
        if (graph.settings.value.feedback.pauseMedia) mediaPause.hold()
        val refused = MicForegroundService.start(context)
        val route = if (refused == null) "$micRoute+service" else "$micRoute (foreground service refused: $refused)"
        Log.i(TAG, "microphone route: $route - $micWhy")
        trace?.microphone = "microphone $route - $micWhy"
    }

    /**
     * Android refused the recording's foreground service after it was asked for - from the
     * background on Android 12+, or the microphone type without while-in-use access on 14+. The
     * recording reads the microphone without it; Diagnostics say so. Main thread.
     */
    fun foregroundServiceRefused(technical: String) {
        Log.i(TAG, "microphone route: $micRoute (foreground service refused: $technical) - $micWhy; the recording goes on without it")
        trace?.microphone = "microphone $micRoute (foreground service refused: $technical) - $micWhy"
    }

    /**
     * The microphone is really open - the recorder records, the recognizer listens: the bubble
     * stops showing the dim opening look and burns (it watches [DictationState.Listening.open]), and the start tone plays if wanted -
     * its beep silenced in Amber's own recording ([StartToneMute]).
     */
    private fun microphoneOpen() {
        updateListening { it.copy(open = true) }
        if (cue.opened() != null && graph.settings.value.feedback.sounds) sounds.play(RecordingSounds.Tone.START)
    }

    /** The recording ended, however: the stop tone, once, if the microphone had opened. */
    private fun microphoneClosed() {
        // The recording's notification goes with the recording.
        MicForegroundService.stop(context)
        // The focus goes back first: the music is on again as the stop tone plays.
        mediaPause.release()
        if (cue.ended() != null && graph.settings.value.feedback.sounds) sounds.play(RecordingSounds.Tone.STOP)
    }

    /** What the bubble's level was fed in this dictation, for the log ([LoudnessLog]). */
    @Volatile
    private var loudness: LoudnessLog? = null

    private fun noteLoudness(amplitude: Float) {
        loudness?.let { log -> synchronized(log) { log.add(amplitude, SystemClock.elapsedRealtime()) } }
    }

    private suspend fun listenWithEngine(
        engine: SelfCapturingSttEngine,
        options: TranscribeOptions,
        source: TriggerSource,
        limit: RunLimit,
        serial: Int,
        runStages: TranscribeStages,
    ): Transcript? {
        selfCapturing.set(engine)
        // A tap that came while the run was starting found no recognizer to stop: it is due
        // now, and the engine keeps it until its recognizer listens ([ListenStop]).
        if (runStop.requested) engine.requestStop()
        _state.value = DictationState.Listening()
        // Recognition overlaps with listening here; the whole call counts as both.
        trace?.recordingStarts()
        trace?.transcribingStarts()
        loudness = LoudnessLog()

        microphoneOpening()
        // Android's recognizer records by itself, so no recorder looks for a call: looked for
        // here, as sayEmber's own recorder does ([CallWatch]), or it writes down the call.
        var endedByCall = false
        // Whether the recognizer got the microphone open: a failure before that may be Android
        // refusing it in the background, which the proxy activity can mend.
        var opened = false
        val result = try {
            coroutineScope {
                val calls = launch {
                    val watch = CallWatch()
                    while (!watch.began(phoneCall.on())) delay(CallWatch.CHECK_MS)
                    endedByCall = true
                    Log.i(TAG, "a call started during the recording - stopping Android's speech recognition")
                    // As a tap: the recognizer delivers what it heard before the call.
                    engine.requestStop()
                    limit.recordingEnded(graph.settings.value.capture.afterRecordingMs(limit.elapsedMs()))
                }
                try {
                    engine.listen(
                        options,
                        ListenCallbacks(
                            onAmplitude = { amplitude -> noteLoudness(amplitude); updateListening { it.copy(amplitude = amplitude) } },
                            onPartial = { partial -> updateListening { it.copy(partial = partial) } },
                            onReady = {
                                opened = true
                                microphoneOpen()
                            },
                        ),
                    )
                } finally {
                    calls.cancel()
                }
            }
        } finally {
            microphoneClosed()
        }

        trace?.recordingEnds()
        trace?.transcribingEnds()
        // Also when the recognizer ended by itself, with no tap that told the limit.
        limit.recordingEnded(graph.settings.value.capture.afterRecordingMs(limit.elapsedMs()))
        // The words are Android's own; what is left is the cleanup, if one runs.
        enterStage(TranscribeStage.CLEANING_UP, serial, runStages, onPhone = null)
        showWorking(serial, runStages)
        if (endedByCall) {
            trace?.ended = "ended: a call started during the recording"
            // Said as the call, also when the recognizer then found nothing: that is why.
            if (result.isSuccess) toast(R.string.dictation_call_ended_sent)
        }
        return result.getOrElse { error ->
            if (MicrophoneRouter.proxyAfterRecognizerFailure(source, opened, endedByCall, (error as? SttFailure)?.problem) && hasMicrophonePermission()) {
                // Never heard anything: as the recorder's refused start, once more through the activity.
                handToProxy("Android's speech recognition could not open the microphone directly: ${technicalOf(error)}")
                return null
            }
            if (endedByCall) {
                fail(say(R.string.dictation_call_ended), details = listOf("a call started during the recording; recognition then: ${technicalOf(error)}"))
            } else {
                fail(failureOf(error), remedy = remedyOf(error), details = listOf("recognition failed: ${technicalOf(error)}"))
            }
            null
        }
    }

    /**
     * A forgotten pause ran out with nothing worth sending: no error, the bubble just rests
     * again - and Diagnostics say why the recording ended.
     */
    private fun endQuietlyAfterPause(pause: RecordingPause) {
        val now = SystemClock.elapsedRealtime()
        trace?.recordingEnds()
        trace?.pausedMs = pause.pausedMs(now)
        trace?.paused = pause.summary(now)
        Log.i(TAG, "recording ended: paused too long, nothing recorded")
        graph.memory.log.recordFailure(
            "Paused for more than ${RecordingPause.MAX_PAUSE_MS / 60_000} minutes with nothing recorded - the recording ended.",
            timing = trace?.summary(namesApps = graph.memory.log.namesApps),
            appLabels = runAppLabels(),
        )
        _state.value = DictationState.Idle
    }

    private suspend fun recordThenTranscribe(
        engine: SttEngine,
        engineConfig: EngineConfig,
        options: TranscribeOptions,
        source: TriggerSource,
        /** Engine and model, for learning how long recognition takes here. */
        estimateKey: String,
        /** The installed apps' labels for a command's app names, read once per run ([appLabelsOnce]). */
        appLabels: () -> List<String>,
        /** This run's pause from the bubble's menu. */
        pause: RecordingPause,
        /** This run's time limit, cut down to the recording's length once it has ended. */
        limit: RunLimit,
        /** Where the recording goes on disk as it is made; null for none. */
        spool: SpoolWriter.Run?,
        /** This run's serial and stages, so a late callback changes no other run's. */
        serial: Int,
        runStages: TranscribeStages,
        /** This run's stream to its server, once made; the run keeps its own reference. */
        onLive: (LiveDictation?) -> Unit,
    ): Transcript? {
        _state.value = DictationState.Listening()
        loudness = LoudnessLog()

        trace?.recordingStarts()
        val vadConfig = graph.settings.value.capture.let { capture ->
            // A command started as one ends when the words do, whatever the user chose for
            // dictations. One a double tap turned into a command keeps the recording it began
            // with: it ends on silence if dictations do, else by a tap or after the cap.
            if (_mode.value == RunMode.COMMAND) capture.copy(autoStopOnSilence = true, maxDurationMs = CommandTrigger.COMMAND_MAX_MS) else capture
        }.toVadConfig()
        // Finished parts of a longer dictation are recognized while the user is still speaking,
        // so stopping leaves only the last part to wait for.
        // A child of this dictation's job: cancelling the dictation stops the chunk work too.
        val captureSettings = graph.settings.value.capture
        val chunked = if (_mode.value == RunMode.DICTATION && captureSettings.chunking && engine.capabilities.chunkable) {
            ChunkedTranscription(engine, options, CoroutineScope(currentCoroutineContext()))
        } else {
            null
        }
        // A server dictation whose fallback is a model on the phone may have it recognize the
        // recording alongside, so its text is there the moment the server fails or hangs.
        val prepared = if (_mode.value == RunMode.DICTATION && chunked == null) prepareFallback(engineConfig) else null
        val chunkSink = chunked ?: prepared?.chunks
        // A dictation to the user's own sayEmber server that takes a recording while it is made,
        // with no model on the phone standing by: the audio is streamed as it is kept
        // ([LiveDictation]), so at the stop only the last page is left to send.
        // Once a process, a server whose list says nothing of it is asked again: a list fetched
        // before the server could is no answer ([AmberCatalogRefresher.refresh]).
        if (engine is OpenAiCompatibleEngine && AmberCatalogs.isCandidate(engineConfig) && graph.settings.value.catalogFor(engineConfig)?.live != true &&
            LIVE_LIST_ASKED.compareAndSet(false, true)
        ) {
            graph.amberCatalogs.refresh(engineConfig, force = true)
        }
        val live = if (_mode.value == RunMode.DICTATION && prepared == null && engine is OpenAiCompatibleEngine && AmberCatalogs.isLive(graph.settings.value, engineConfig)) {
            startLive(engine, engineConfig)
        } else {
            null
        }
        onLive(live)
        val current = synchronized(this.live) {
            if (runSerial == serial) {
                this.live.set(live)
                true
            } else {
                false
            }
        }
        if (!current) {
            // A newer run began while this one was still setting up: its stream is not ours.
            live?.cancel()
        }
        // The sign that the longest recording is near, for a dictation; a command is short.
        var limitLeft: Float? = null
        microphoneOpening()
        val outcome = try {
            capture.record(
                config = vadConfig,
                stopRequested = { runStop.requested },
                onAmplitude = { amplitude ->
                    noteLoudness(amplitude)
                    updateListening { it.copy(amplitude = amplitude, limitLeft = limitLeft) }
                },
                onRecorded = { ms ->
                    limitLeft = if (_mode.value == RunMode.DICTATION) RecordingLimit.left(ms, vadConfig.maxDurationMs) else null
                },
                onChunk = chunkSink?.let { sink -> { audio, pauseMs -> sink.submit(audio, pauseMs) } },
                minChunkMs = captureSettings.chunkMinMs ?: (prepared?.engine ?: engine).capabilities.minChunkMs,
                pause = pause,
                onStarted = ::microphoneOpen,
                // The start tone plays as the microphone opens: its beep is not to be recognized.
                silenceFirstMs = if (graph.settings.value.feedback.sounds) StartToneMute.START_TONE_MS else 0,
                // A call that begins ends the recording: it must not write down the call.
                inCall = phoneCall::on,
                // The bubble's direct start: silence from it means the proxy activity is needed.
                probeMs = MicrophoneRouter.startProbeMs(source),
                // The recording on disk, when the history keeps one, and the stream to the server
                // when there is one - fed the same kept frames either way.
                onKept = if (live == null) {
                    spool?.let { it::frame }
                } else if (spool == null) {
                    live::feed
                } else {
                    { frame: ShortArray, count: Int ->
                        spool.frame(frame, count)
                        live.feed(frame, count)
                    }
                },
            )
        } catch (e: Throwable) {
            chunked?.cancel()
            prepared?.drop()
            live?.cancel()
            throw e
        } finally {
            microphoneClosed()
        }
        if (outcome !is AudioCapture.Outcome.Captured || outcome.chunks == 0) chunked?.cancel()
        if (outcome !is AudioCapture.Outcome.Captured) prepared?.drop()
        // Nothing captured is nothing to stream; a captured recording's stream waits for its recognition.
        if (outcome !is AudioCapture.Outcome.Captured) live?.cancel()
        // Its last part to the disk; the run's end decides whether it stays there ([SpoolWriter.ended]).
        spool?.recorded((outcome as? AudioCapture.Outcome.Captured)?.audio ?: (outcome as? AudioCapture.Outcome.Discarded)?.audio)

        // The recording ended: its history entry begins now, before recognition, with its
        // recording - its words or the failure message follow. A command, a recording paused
        // away and one too short for a history leave none; a cancelled run deletes its own.
        val recordedAudio = (outcome as? AudioCapture.Outcome.Captured)?.audio ?: (outcome as? AudioCapture.Outcome.Discarded)?.audio
        val run = spool
        val keepsEntry = _mode.value == RunMode.DICTATION && run != null &&
            (outcome is AudioCapture.Outcome.Captured ||
                (outcome is AudioCapture.Outcome.Discarded && outcome.reason != DiscardReason.PAUSED_TOO_LONG && outcome.reason != DiscardReason.TOO_SHORT))
        if (keepsEntry && run != null) {
            val file = graph.spoolWriter.handOff(run)
            val id = run.startedAt
            runHistoryId = id
            // Once begun it completes: a cancel meanwhile deletes the entry after it is written.
            val kept = withContext(NonCancellable) {
                graph.beginHistoryEntry(id, startTarget?.packageName, runHistoryTicket, recordedAudio, file)
            }
            if (!kept) runHistoryId = null
            if (!currentCoroutineContext().isActive) {
                runHistoryId = null
                graph.deleteHistoryEntry(id)
                currentCoroutineContext().ensureActive()
            }
        }

        when (outcome) {
            is AudioCapture.Outcome.Discarded -> {
                if (outcome.reason == DiscardReason.PAUSED_TOO_LONG) {
                    endQuietlyAfterPause(pause)
                    return null
                }
                // Never silent:
                trace?.pausedMs = pause.pausedMs(SystemClock.elapsedRealtime())
                trace?.paused = pause.summary(SystemClock.elapsedRealtime())
                // Never silent: a dictation that ends with no tick and no text and no word why
                // looks exactly like a bug. Both cases get a message and a diagnostics line.
                // A microphone another app holds delivers silence: said as that, or the user
                // would move closer to the phone and try again in vain.
                // Nothing heard in a recording of more than a second: kept for "Try again" (the
                // user may have thought first, or spoken too quietly), and the message says so.
                val keptUnheard = outcome.reason == DiscardReason.NO_SPEECH && keepUnheardForRetry(outcome.audio)
                fail(
                    when (outcome.reason) {
                        DiscardReason.TOO_SHORT -> say(R.string.dictation_too_short)
                        DiscardReason.NO_SPEECH, DiscardReason.PAUSED_TOO_LONG ->
                            say(if (keptUnheard) R.string.dictation_nothing_heard_kept else R.string.dictation_nothing_heard)
                        DiscardReason.MIC_SILENCED -> said(Problem.MicrophoneTaken)
                        DiscardReason.MIC_LOST -> said(Problem.MicrophoneUnreadable)
                        DiscardReason.CALL -> say(R.string.dictation_call_ended)
                    },
                    details = listOf(
                        when (outcome.reason) {
                            DiscardReason.TOO_SHORT -> "recording discarded: too short"
                            DiscardReason.NO_SPEECH, DiscardReason.PAUSED_TOO_LONG -> "recording discarded: no speech detected"
                            DiscardReason.MIC_SILENCED, DiscardReason.MIC_LOST, DiscardReason.CALL ->
                                "recording discarded: ${outcome.technical ?: "the microphone was lost"}"
                        },
                    ),
                )
                return null
            }

            is AudioCapture.Outcome.Failed -> {
                Log.w(TAG, "capture failed: ${outcome.technical}")
                // Android refused the recorder, or the direct start delivered only silence:
                // the microphone is blocked for this process in the background. Nothing worth
                // keeping was recorded (words would have come as Captured), so retry once
                // through the activity before giving up.
                if (source.mayUseProxyFallback) {
                    // Starting again, as at the first handover: a tap meanwhile is this run's
                    // stop, and an activity that never comes is said after a moment - the
                    // bubble no longer stays on "listening" with nothing behind it.
                    handToProxy("the direct start failed: ${outcome.technical}")
                } else {
                    fail(say(outcome.message), details = listOf("capture failed: ${outcome.technical}"))
                }
                return null
            }

            is AudioCapture.Outcome.Captured -> {
                trace?.recordingEnds()
                // From here the run needs what this recording takes, not what the longest would.
                limit.recordingEnded(captureSettings.afterRecordingMs(outcome.audio.durationMs))
                // Sent as a tap would, all of it; the diagnostics say why it ended there.
                if (outcome.reason == StopReason.MAX_DURATION) {
                    trace?.ended = "ended at the longest recording, ${vadConfig.maxDurationMs / 1000} s"
                }
                // The microphone went away mid-dictation - another app took it, it could no
                // longer be read, or a call began: what was said before is recognized, and the
                // user is told why the recording ended without their tap.
                val endedWhy = when (outcome.reason) {
                    StopReason.MIC_SILENCED -> R.string.dictation_mic_taken_sent
                    StopReason.MIC_LOST -> R.string.dictation_mic_lost_sent
                    StopReason.CALL -> R.string.dictation_call_ended_sent
                    else -> null
                }
                if (endedWhy != null) {
                    trace?.ended = "ended: ${outcome.technical ?: "the microphone was lost"}"
                    toast(endedWhy)
                }
                // Ended while paused: the pause ends with the recording.
                pause.resume(SystemClock.elapsedRealtime())
                trace?.pausedMs = pause.pausedMs(SystemClock.elapsedRealtime())
                trace?.paused = pause.summary(SystemClock.elapsedRealtime())
                // Decided now, not when recording began: a double tap may have turned the
                // dictation into a command meanwhile. A command is heard whole, a language at
                // a time, so chunks the dictation began with are dropped - and stopped before
                // the engine gets the command.
                val command = _mode.value == RunMode.COMMAND
                if (command) chunked?.cancelAndJoin()
                // A command is heard by its engine alone; nothing prepared stands in for it. The
                // prepared model is another engine than the command's: no need to wait for it.
                if (command) prepared?.drop()
                // A command goes to its engine whole; the stream was ended by the double tap.
                if (command) live?.cancel()
                // Kept for "Try again" should its recognition fail; a command is said again instead.
                if (!command) runAudio = outcome.audio
                return recognize(engine, options, outcome, chunked, prepared, command, estimateKey, appLabels, serial, runStages, live)
            }
        }
    }

    /** The ring's steps ahead: the upload, when there is one, the recognition, and a dictation's cleanup. */
    private fun ringSteps(upload: Boolean, uploadMs: Long, recognizeMs: Long, cleanupMs: Long?): Array<Pair<WaitProgress.Step, Long>> =
        listOfNotNull(
            (WaitProgress.Step.UPLOAD to uploadMs).takeIf { upload },
            WaitProgress.Step.RECOGNIZE to recognizeMs,
            cleanupMs?.let { WaitProgress.Step.CLEANUP to it },
        ).toTypedArray()

    /** The key a server's model load is learned under ([RecognitionEstimate], for no audio at all): per server. */
    private fun serverLoadKey(config: EngineConfig): String = "load/${config.id}/server"

    /** How long the server loads its speech model: what it took before, else the typical [SERVER_LOAD_MS]. */
    private fun serverLoadMs(config: EngineConfig): Long = graph.recognitionEstimate.expectedMs(serverLoadKey(config), 0, 0.0, SERVER_LOAD_MS)

    /** The key a phone model's load is learned under: per engine and model. */
    private fun phoneLoadKey(config: EngineConfig): String = "load/${config.id}/${config.modelId}"

    /** How long the model loads on the phone: what it took before, else the typical [MODEL_LOAD_MS]. */
    private fun phoneLoadMs(config: EngineConfig): Long = graph.recognitionEstimate.expectedMs(phoneLoadKey(config), 0, 0.0, MODEL_LOAD_MS)

    /**
     * The wait for a server's answer, as [ServerModelWatch] sees it: while the server loads its
     * model the stage says so and the ring re-plans with the load's expected time
     * ([serverLoadMs]); how long the load took is learned, and the wait is then no measure of
     * the recognition ([modelLoaded]). The state counts only once the recording is out and the
     * answer is awaited ([awaiting]): before that, the stage is the upload's.
     */
    private inner class ServerWait(
        private val config: EngineConfig,
        private val wait: WaitProgress,
        /** The recognition's expected milliseconds, as the ring plans them. */
        private val recognizeMs: Long,
        private val cleanupMs: Long?,
        private val serial: Int,
        private val runStages: TranscribeStages,
    ) {
        /** Set once the recording is out and the answer is awaited. */
        val awaiting = AtomicBoolean(false)

        /** The server loaded its model during the wait. */
        val modelLoaded = AtomicBoolean(false)

        // When the recognition is expected to end, and since when the model loads.
        private val recognizeUntil = AtomicLong(SystemClock.elapsedRealtime() + recognizeMs)
        private val loadingSince = AtomicLong(0L)
        private val loadLearned = AtomicBoolean(false)

        /** The recognition is expected to end [ms] from now: the wait begins, or begins again. */
        fun expectEnd(ms: Long) {
            recognizeUntil.set(SystemClock.elapsedRealtime() + ms)
        }

        /** The watch on the server, in [CoroutineScope]; null when there is no address to ask. */
        fun watch(scope: CoroutineScope): Job? {
            val apiRoot = config.baseUrl?.let(OpenAiCompatibleEngine::apiRoot) ?: return null
            return scope.launch { ServerModelWatch(graph.httpTransport).watch(apiRoot, ::onState) }
        }

        /** What the server said of its model; from the watch's thread. */
        private fun onState(model: ServerModelState) {
            if (!awaiting.get()) return
            enterStage(TranscribeStages.whileWaiting(model), serial, runStages, onPhone = false)
            val now = SystemClock.elapsedRealtime()
            if (model == ServerModelState.LOADING) {
                modelLoaded.set(true)
                if (loadingSince.compareAndSet(0L, now)) {
                    // The load comes on top of the wait: the ring plans its expected time.
                    val left = (recognizeUntil.get() - now).coerceAtLeast(1L)
                    wait.plan(*ringSteps(upload = false, uploadMs = 0, recognizeMs = left + serverLoadMs(config), cleanupMs = cleanupMs))
                }
            } else {
                // Loaded, and it took this long: learned for the next dictation.
                loadingSince.getAndSet(0L).takeIf { it > 0L }?.let { learnLoad(now - it) }
            }
        }

        /** The answer came, or the wait was given up: a load still running took at most as long as the wait since it began. */
        fun ended() {
            awaiting.set(false)
            loadingSince.getAndSet(0L).takeIf { it > 0L }?.let { learnLoad(SystemClock.elapsedRealtime() - it) }
            if (loadLearned.get()) graph.saveEstimates()
        }

        private fun learnLoad(tookMs: Long) {
            graph.recognitionEstimate.learn(serverLoadKey(config), 0, tookMs, SERVER_LOAD_MS)
            loadLearned.set(true)
        }
    }

    /**
     * The stream of this dictation's recording to the user's own server ([LiveDictation]), on
     * the engine's own terms: the server transcribes finished pieces while the body still comes
     * when "Recognize while you speak" is on ([CaptureSettings.chunking]), else once it ended.
     * Null when this phone cannot encode - Android 9 - or its encoder did not start; then the
     * recording goes up whole, as every dictation does.
     */
    private suspend fun startLive(engine: OpenAiCompatibleEngine, config: EngineConfig): LiveDictation? {
        if (!LiveOpusEncoder.available()) return null
        val live = engine.liveDictation(
            scope = CoroutineScope(currentCoroutineContext()),
            parts = graph.settings.value.capture.chunking,
            encoderFactory = { sink -> LiveOpusEncoder(sink) },
            sampleRate = PcmAudio.DEFAULT_SAMPLE_RATE,
        )
        if (live.start()) return live
        Log.i(TAG, "live stream to ${config.id} not started: ${live.gaveUp?.technical}")
        return null
    }

    /**
     * The recording of a dictation that failed, kept for "Try again" ([KeptDictation]),
     * recognized once more with the speech recognition set now - no microphone, the rest as a
     * dictation goes: the progress ring, the fallback, the cleanup, the field in focus now.
     */
    private suspend fun recognizeKept(
        engine: SttEngine,
        options: TranscribeOptions,
        audio: PcmAudio,
        estimateKey: String,
        appLabels: () -> List<String>,
        limit: RunLimit,
        serial: Int,
        runStages: TranscribeStages,
    ): Transcript? {
        runAudio = audio
        trace?.kept = "recognized again from the kept recording, ${ms(audio.durationMs)}"
        limit.recordingEnded(graph.settings.value.capture.afterRecordingMs(audio.durationMs))
        val captured = AudioCapture.Outcome.Captured(audio, StopReason.MANUAL, tail = null, chunks = 0)
        return recognize(engine, options, captured, chunked = null, prepared = null, command = false, estimateKey, appLabels, serial, runStages)
    }

    /**
     * A finished recording to text: with chunks, only what is left after the stop; with a
     * fallback prepared on the phone, raced against it; on a server's failure, by the fallback.
     * Null when it failed - the failure was said.
     */
    private suspend fun recognize(
        engine: SttEngine,
        options: TranscribeOptions,
        outcome: AudioCapture.Outcome.Captured,
        chunked: ChunkedTranscription?,
        prepared: Prepared?,
        command: Boolean,
        estimateKey: String,
        appLabels: () -> List<String>,
        serial: Int,
        runStages: TranscribeStages,
        /** The stream to the server this dictation's recording went through while it was made; null for none. */
        live: LiveDictation? = null,
    ): Transcript? {
        val ready = prepared.takeUnless { command }
        // Chunks only count for a dictation that made some.
        val chunks = chunked.takeIf { !command && outcome.chunks > 0 }
        // What is left to recognize after the stop: with chunks, only the unfinished
        // ones and the tail.
        val pendingMs = if (chunks != null) {
            chunks.pendingAudioMs + (outcome.tail?.durationMs ?: 0L)
        } else {
            outcome.audio.durationMs
        }
        val caps = engine.capabilities
        val coldModel = trace?.modelWarm == false
        val estimate = graph.recognitionEstimate
        // A model on the phone that is not in memory yet is loaded first: as long as that took
        // before, learned around its warm-ups ([phoneLoadMs]), not a fixed guess.
        val overheadMs = caps.overheadMs + if (coldModel) (runRouting?.engine?.let(::phoneLoadMs) ?: MODEL_LOAD_MS) else 0L
        val server = engine is OpenAiCompatibleEngine
        // The recording went out while it was made ([LiveDictation]): nothing is left to upload,
        // and the server transcribed its finished pieces already when "Recognize while you speak"
        // is on, so only the last part is waited for. Its fallback is the whole upload.
        val livePath = live != null
        val liveParts = livePath && graph.settings.value.capture.chunking
        val uploadKey = "upload/$estimateKey"
        val liveKey = "$estimateKey/live"
        val livePartsKey = "$estimateKey/live-parts"
        val wholeRecognizeMs = estimate.expectedMs(estimateKey, pendingMs, caps.typicalRate, overheadMs)
        val recognizeMs = if (livePath) {
            val audioMs = if (liveParts) minOf(pendingMs, LIVE_PARTS_AUDIO_MS) else pendingMs
            // Never below the server's typical wait: the give-up deadline is that same maximum
            // ([OpenAiCompatibleEngine.liveAnswerDeadlineMs]), so the ring ends no later than it.
            maxOf(
                estimate.expectedMs(if (liveParts) livePartsKey else liveKey, audioMs, EngineFactory.SERVER_RATE, EngineFactory.SERVER_OVERHEAD_MS),
                EngineFactory.typicalServerMs(pendingMs),
            )
        } else {
            wholeRecognizeMs
        }
        val uploadMs = if (server) estimate.expectedMs(uploadKey, outcome.audio.durationMs, UPLOAD_RATE, 0) else 0L
        val cleanupMs = if (command) null else expectedCleanupMs(graph.settings.value, (outcome.audio.durationMs * CHARS_PER_AUDIO_MS).toLong(), fellBackFrom = null)
        // One ring from the release to the text in the field: upload, recognition, cleanup.
        val wait = WaitProgress(SystemClock::elapsedRealtime).also { this.wait = it }
        wait.plan(*ringSteps(upload = server && !livePath, uploadMs, recognizeMs, cleanupMs))
        // The server's model state while the answer is awaited ([ServerWait]); none for a command.
        val serverWait = if (server && !command) runRouting?.engine?.let { ServerWait(it, wait, recognizeMs, cleanupMs, serial, runStages) } else null
        // The bytes sent fill the upload's share; once they are out, the server recognizes.
        val uploadFrom = AtomicLong(0)
        val uploadTo = AtomicLong(0)
        val serverOptions = if (!server) options else options.copy(
            onUpload = { sent, total ->
                // From OkHttp's thread: the stage changes atomically, and only while this run waits.
                TranscribeStages.afterUpload(sent, total)?.let { enterStage(it, serial, runStages, onPhone = false) }
                uploadFrom.compareAndSet(0, SystemClock.elapsedRealtime())
                if (total > 0) wait.report(WaitProgress.Step.UPLOAD, sent.toFloat() / total)
                if (total in 1..sent) {
                    uploadTo.compareAndSet(0, SystemClock.elapsedRealtime())
                    wait.begin(WaitProgress.Step.RECOGNIZE)
                    // Out: the answer is awaited from now, and the server's model state counts.
                    serverWait?.expectEnd(recognizeMs)
                    serverWait?.awaiting?.set(true)
                }
            },
        )
        // Each chunk done is a real step of the recognition.
        if (chunks != null && pendingMs > 0) {
            chunks.onChunkDone = { left -> wait.report(WaitProgress.Step.RECOGNIZE, 1f - left.toFloat() / pendingMs, upTo = 1f) }
        }
        // A model not in memory yet is loaded first, as its own stage. The bubble waits from the
        // first moment, so a cancel meanwhile sees it transcribing and keeps the recording
        // ([CancelledRun]), and the loading stage shows while the model loads.
        showWorking(serial, runStages, wait)
        if (!server && coldModel && ready == null) {
            enterStage(TranscribeStage.PHONE_LOADING_MODEL, serial, runStages, onPhone = true)
            // How long that took is what the ring shows next time ([phoneLoadMs]).
            val loadFrom = SystemClock.elapsedRealtime()
            engine.warmUp()
            runRouting?.engine?.let { estimate.learn(phoneLoadKey(it), 0, SystemClock.elapsedRealtime() - loadFrom, MODEL_LOAD_MS) }
            graph.saveEstimates()
        }
        // A recording that went out while it was made is on the server already: it transcribes.
        enterStage(
            if (livePath) TranscribeStage.SERVER_TRANSCRIBING else if (server) TranscribeStage.SENDING else TranscribeStage.PHONE_TRANSCRIBING,
            serial, runStages, onPhone = if (server) false else true,
        )
        trace?.transcribingStarts()
        trace?.connection = connectionWarmUp?.describe()
        var startedAt = SystemClock.elapsedRealtime()
        var passes = 1
        // The text prepared on the phone that stood in, and the engine that prepared it.
        var tookOver: Pair<ReadyFallback.Outcome.Local, EngineConfig>? = null
        // The server answered the stream: its time is the live ring's measure, not a whole upload's after it.
        var liveAnswered = false
        val streamed = coroutineScope {
            // The server is asked how its model is doing while its answer is awaited - only for
            // as long as the request runs: cancelled with it, whatever it changes nothing of
            // the outcome.
            val watch = serverWait?.watch(this)
            try {
                when {
                    chunks != null -> chunks.finish(outcome.tail, outcome.audio).also { trace?.chunks = chunks.chunkCount }
                    command -> recognizeCommand(engine, outcome.audio, options, appLabels).also { passes = it.passes }.result
                    live != null -> {
                        serverWait?.awaiting?.set(true)
                        val answer = live.finish(outcome.audio.durationMs, (engine as OpenAiCompatibleEngine).liveAnswerDeadlineMs(outcome.audio.durationMs))
                        if (answer != null) {
                            liveAnswered = true
                            answer
                        } else {
                            // Given up: the recording goes up whole, as every dictation does - and
                            // from now, so the wait that failed teaches the upload's estimate nothing.
                            val why = live.gaveUp
                            Log.i(TAG, "live path given up, the recording goes up whole: ${why?.technical}")
                            // A server that answers the live route with 404 or 405 although its
                            // list offered it gets no more streams until its list is fetched again.
                            if (why?.statusCode == 404 || why?.statusCode == 405) {
                                runRouting?.engine?.baseUrl?.let { url -> runRouting?.engine?.let { graph.amberCatalogs.liveRefused(it.id, url) } }
                            }
                            serverWait?.awaiting?.set(false)
                            serverWait?.expectEnd(wholeRecognizeMs)
                            startedAt = SystemClock.elapsedRealtime()
                            enterStage(TranscribeStage.SENDING, serial, runStages, onPhone = false)
                            wait.plan(*ringSteps(upload = true, uploadMs, wholeRecognizeMs, cleanupMs))
                            engine.transcribe(outcome.audio, serverOptions)
                        }
                    }
                    ready != null -> when (val race = raceWithPrepared(engine, serverOptions, outcome, ready, uploadMs + recognizeMs)) {
                        is ReadyFallback.Outcome.Server -> race.result
                        is ReadyFallback.Outcome.Local -> Result.success(race.transcript).also { tookOver = race to ready.config }
                    }
                    else -> engine.transcribe(outcome.audio, serverOptions)
                }
            } finally {
                watch?.cancel()
                serverWait?.ended()
            }
        }
        // Audio that went out live reached the server, whatever the failure says of connecting.
        val result = streamed.afterLiveAudio(live?.flushedBytes ?: 0L)
        // A model the server loaded during the wait is the load's measure, not the recognition's.
        val modelLoadedDuringWait = serverWait?.modelLoaded?.get() == true
        trace?.transcribingEnds()
        trace?.upload = result.getOrNull()?.upload?.summary()
        // What the stop-to-answer of a live dictation took is what its ring learns - unless the
        // server loaded its model meanwhile, which the load's own estimate learns instead.
        if (liveAnswered && result.isSuccess && !modelLoadedDuringWait) {
            live?.let { stream ->
                estimate.learn(if (liveParts) livePartsKey else liveKey, if (liveParts) minOf(pendingMs, LIVE_PARTS_AUDIO_MS) else pendingMs, stream.answerMs, EngineFactory.SERVER_OVERHEAD_MS)
                graph.saveEstimates()
            }
        }
        // A cold model's load time would teach the wrong rate, and so would a command
        // heard in several languages, or a text the phone recognized instead - a server's
        // model load during the wait, and a live dictation, which learns under its own key. The
        // upload is learned on its own: on the road it can take longer than the server.
        if (result.isSuccess && !coldModel && passes == 1 && tookOver == null && !modelLoadedDuringWait && !liveAnswered) {
            val upload = if (uploadTo.get() > 0) uploadTo.get() - uploadFrom.get() else 0L
            estimate.learn(estimateKey, pendingMs, SystemClock.elapsedRealtime() - startedAt - upload, caps.overheadMs)
            if (upload > 0) estimate.learn(uploadKey, outcome.audio.durationMs, upload, 0)
            graph.saveEstimates()
        }
        if (engine is WhisperCppEngine) {
            trace?.whisperScheduling = graph.whisperRuntime.schedulingSummary()
            trace?.whisperTimings = graph.whisperRuntime.takeTimings()?.summary()
        }
        tookOver?.let { (local, config) -> return tookOverFromServer(local, config, engine.capabilities.trustLevel) }
        // A model on the phone that ran out of memory or failed is let go of at once: the
        // fallback below, or "Try again" later, loads into the room it held - never two.
        val onPhone = engine.capabilities.trustLevel == TrustLevel.ON_DEVICE
        if (onPhone) (result.exceptionOrNull() as? SttFailure)?.let { releaseFailedModel(runRouting?.engine, it) }
        if (onPhone) runRouting?.engine?.let { countModel(it, result) }
        // No signal, a timeout, a server down, a model on the phone that gave up: the
        // recording is still here, so another engine can take it instead of the dictation
        // being lost - not the one prepared alongside, whose text did not come.
        val failure = result.exceptionOrNull() as? SttFailure
        val failed = failure?.problem
        val settings = graph.settings.value
        val primary = runRouting?.engine
        // Left out before any was tried ([FallbackBlock.NotDownloaded], [FallbackBlock.TooBigForMemory]).
        val notReady = ArrayList<EngineConfig>()
        val tooBig = ArrayList<EngineConfig>()
        val fallbacks = fallbacksFor(skip = ready?.config?.id)
            .let { all -> if (onPhone) all.filter { graph.modelReady(it).also { ready -> if (!ready) notReady += it } } else all }
            .let { all -> if (onPhone) fittingAfter(failed, all).also { fitting -> tooBig.addAll(all.filter { it !in fitting }) } else all }
        val recoverable = Fallback.recoverable(failure, engine.capabilities.trustLevel, settings.fallback.mode, fallbacks)
        // Why nothing steps in, when nothing does - said with the error ([failRecognition]),
        // kept in Diagnostics and the log: the fallback off, no model on the phone that could,
        // the one picked gone, the one prepared alongside failed.
        var block: FallbackBlock? = null
        if (failure != null && primary != null) {
            block = FallbackBlock.noneLeft(
                settings, primary, failure, ::trustOf, notReady, tooBig,
                preparedFailure?.let { problem -> ready?.config?.let { it to problem.problem } },
            )
        }
        // Kept for "Try again" before another model loads, not after: a fallback that fails
        // in a way no catch sees still leaves it - and with the history on, the run's file
        // stays on disk for Home should Android end sayEmber meanwhile.
        // Once the fallback's words are safe, [wordsKept] lets it go again.
        val keptEarly = recoverable?.let { keepForRetry(it.problem) } == true
        val recovered = recoverable
            ?.let { recognizeElsewhere(outcome.audio, it, engine.capabilities.trustLevel, fallbacks, serial, runStages) { block = it } }
            ?.also { if (keptEarly) trace?.kept = null }
            ?.let { Result.success(it) } ?: result
        return recovered.getOrElse { error ->
            failRecognition(error, details = listOf("recognition failed: ${technicalOf(error)}"), serial = serial, runStages = runStages, block = block)
            null
        }
    }

    /**
     * Recognition failed for [error]: said, and - for a dictation whose recording is here and
     * worth another go ([KeptDictation.worthTryingAgain]) - the recording kept for "Try again",
     * which the toast then names as the way out; after a refused key, once the fix it names
     * first is made ([KeptDictation.toastSaysTryAgain]). A missing language pack's toast over
     * another app names its way out instead: sayEmber, where Home gets it.
     */
    private fun failRecognition(
        error: Throwable,
        details: List<String>,
        serial: Int,
        runStages: TranscribeStages,
        block: FallbackBlock? = null,
    ) {
        // Not a problem Amber knows (null): nothing says another go would help.
        val problem = (error as? SttFailure)?.problem
        val brief: Words? = when {
            problem == null || !keepForRetry(problem) -> null
            KeptDictation.toastSaysTryAgain(problem) -> { it -> it.getString(R.string.toast_try_again, Texts.failure(it, error).trimEnd('.')) }
            problem is Problem.KeyRejected -> { it -> Texts.keyRejectedTryAgain(it, problem) }
            else -> null
        }
        // A missing language pack is got in sayEmber, not in the app in front: its toast says
        // where. Not for a dictation in sayEmber itself - Home's test field, the introduction's
        // practice - whose page shows "Get language pack" under the same message; and only
        // where Home can ask Android about the pack and keep the way to it (Android 13 and up).
        val namesHome = targetApp() != context.packageName && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val wayOut: Words? = say(R.string.toast_get_language_pack).takeIf { remedyOf(error) == SttFailure.Remedy.INSTALL_LANGUAGE && namesHome }
        // Structured only: the type, the HTTP status, the stages - never the message, which may quote a server's body.
        graph.logUpload.log(
            "failure", "run" to serial, "engine" to runEngineId, "problem" to problem?.let { it::class.simpleName }, "http" to (error as? SttFailure)?.statusCode,
            "block" to block?.line(), "stages" to runStages.line(),
        )
        graph.logUpload.flush()
        if (block == null) {
            fail(failureOf(error), remedy = remedyOf(error), brief = brief ?: wayOut ?: failureOf(error), details = details)
            return
        }
        // With no other engine to step in: why, and the way out - said with the error on the screen, in the toast
        // over the app in front, kept in Diagnostics.
        trace?.fallbackBlock = block
        val plain = brief ?: wayOut ?: failureOf(error)
        fail(
            { it -> Texts.failure(it, error) + "\n" + Texts.fallbackNote(it, block) },
            remedy = remedyOf(error),
            brief = { it -> plain(it).trimEnd('.') + ". " + Texts.fallbackToast(it, block) },
            recordAs = Texts.failure(english, error) + " " + Texts.fallbackNote(english, block),
            details = details + listOf("no fallback: ${block.line()}"),
        )
    }

    /**
     * Keeps [audio], in which no speech was heard, for "Try again" ([KeptDictation.keepUnheard]) -
     * only a dictation's. True when it is kept now; its time is watched like [keepForRetry]'s.
     */
    private fun keepUnheardForRetry(audio: PcmAudio?): Boolean {
        if (_mode.value != RunMode.DICTATION || audio == null || !kept.keepUnheard(audio)) return false
        keptHistoryId = runHistoryId
        keptHistoryTicket = runHistoryTicket
        trace?.kept = "recording kept for Try again, ${ms(audio.durationMs)}, no speech heard"
        Log.i(TAG, "recording kept for Try again (${audio.durationMs} ms, no speech heard)")
        scope.launch {
            delay(kept.keepMs)
            kept.expire()
        }
        return true
    }

    /**
     * Keeps this run's recording for "Try again" when [why] leaves it worth another go (null:
     * the run's time limit) - only a dictation's, only while keeping is on.
     * True when it is kept now; its time is watched, so the memory goes back when it is up.
     */
    private fun keepForRetry(why: Problem?): Boolean {
        if (_mode.value != RunMode.DICTATION) return false
        val audio = runAudio ?: return false
        if (!kept.keepRecording(audio, why)) return false
        keptHistoryId = runHistoryId
        keptHistoryTicket = runHistoryTicket
        trace?.kept = "recording kept for Try again, ${ms(audio.durationMs)}"
        Log.i(TAG, "recording kept for Try again (${audio.durationMs} ms)")
        scope.launch {
            delay(kept.keepMs)
            kept.expire()
        }
        return true
    }

    /**
     * "Recover last recording" on Home: the recording an earlier process left on disk when it
     * was ended ([RecordingSpool]) is opened, kept for "Try again" as a failed one is, and
     * recognized at once with the speech recognition set now - into Home's test field, which
     * has focus. Not while a dictation runs. Main thread.
     */
    fun recover(leftover: RecordingSpool.Leftover) {
        // A second tap while the first opens it: one recovery.
        if (isRunning || recovering) return
        recovering = true
        scope.launch {
            val audio = withContext(Dispatchers.IO) {
                try {
                    graph.spool.recover(leftover, kept::keepRecovered)
                } catch (e: Exception) {
                    Log.w(TAG, "the recording on disk was not opened: ${e.javaClass.simpleName}")
                    null
                }
            }
            if (audio == null) {
                Log.i(TAG, "a recording left by an earlier process could not be opened")
                toast(R.string.toast_recording_not_recovered)
                return@launch
            }
            Log.i(TAG, "a recording left by an earlier process was recovered (${audio.durationMs} ms)")
            keptHistoryId = null
            keptHistoryTicket = 0
            launch {
                delay(kept.keepMs)
                kept.expire()
            }
            withContext(Dispatchers.Main) { tryAgain(inAmber = true) }
        }.invokeOnCompletion { recovering = false }
    }

    /** A recording left on disk is being opened for [recover]. */
    @Volatile
    private var recovering = false

    /**
     * Tried again from the History page ([tryAgain] forHistory): with no field there, the words
     * land in the history, and the toast says so instead of pointing to a field.
     */
    @Volatile
    private var retryForHistory = false

    /**
     * "Try again" from the quick menu: the kept recording of a dictation that failed is
     * recognized again with the speech recognition set now, and goes into the field in focus
     * now as a dictation would. False with nothing kept, or while a dictation runs.
     * [inAmber]: from Home, for its test field, as the dictation that failed there was.
     */
    fun tryAgain(forHistory: Boolean = false, inAmber: Boolean = false): Boolean {
        if (isRunning) return false
        val audio = kept.recording() ?: return false
        // A cancelled run still recognizing or inserting: how it ends decides whether this
        // recording is still wanted, and its last steps must not land on the retry.
        if (!CancelledRun.mayBegin(retry = true, previousEnded = job?.isCompleted != false, previousDelivering = delivering)) {
            Log.i(TAG, "Try again waits: the dictation before has not ended yet")
            toast(R.string.toast_last_run_ending)
            return false
        }
        takeStartTarget()
        // The kept recording stays kept: Try again works once a text field has focus.
        if (!TargetCheck.mayStart(startTarget)) {
            refuseSecretField()
            return false
        }
        runInAmber = inAmber
        runPackage = targetApp()
        val decision = graph.engineFor(runPackage)
        val routed = decision.engine
        // "On this phone only" with no model on the phone: nothing hears it; the recording stays kept.
        if (decision.noPhoneModel) {
            notice(context.getString(R.string.toast_phone_only_no_model))
            return false
        }
        // A model still downloading: said, and the recording stays kept.
        routed?.takeIf(ModelDownloads::downloadsModel)?.let(graph.modelDownloads::forEngine)?.let { download ->
            notice(Texts.downloadAtStart(context, download))
            return false
        }
        resetRunState(routed?.id)
        retryForHistory = forHistory
        // A failed dictation's entry in the history is the one its words go to now.
        runHistoryId = keptHistoryId
        runHistoryTicket = keptHistoryTicket
        // It was saved by the earlier run: a cancel leaves it there.
        runHistoryAdopted = runHistoryId != null
        _mode.value = RunMode.DICTATION
        handover.cancel()
        trace = RunTrace("TRY_AGAIN")
        graph.dictationStarting(routed)
        val token = runStop.begin()
        // Where the wait begins, said from the first moment: connecting, or the phone's model.
        val runStages = stages
        routed?.let { beginStages(it, runSerial, runStages) }
        _state.value = working(runStages = runStages)
        job = scope.launch { run(TriggerSource.BUBBLE, token, retry = audio) }
        return true
    }

    /**
     * Transcribes a kept history entry again, with the speech recognition [engineId] the user
     * chose: on its own, not as a dictation - no microphone, no field, and no kept recording
     * touched. The new words replace the entry's text ([app.amethyst.data.HistoryStore.finishEntry]);
     * a failure leaves words already there. False while a run is going or the engine is gone.
     */
    fun transcribeAgain(entryId: Long, engineId: String): Boolean {
        if (isRunning) return false
        val settings = graph.settings.value
        val config = settings.engines.firstOrNull { it.id == engineId } ?: return false
        // "Recognize on this phone only" never uploads a kept recording, even to a server the
        // history's list was built with before the switch was turned on.
        if (settings.phoneOnly && !ReadyFallback.isLocal(config)) return false
        resetRunState(config.id)
        retranscribing = true
        runHistoryId = entryId
        runHistoryTicket = graph.history.ticket()
        // No field and no old target: the cleanup (if any) uses Amber's own or the one for every app.
        startTarget = null
        startNode = null
        startApp = null
        runInAmber = true
        runPackage = null
        _mode.value = RunMode.DICTATION
        handover.cancel()
        trace = RunTrace("TRANSCRIBE_AGAIN")
        graph.dictationStarting(config)
        runStop.begin()
        val runStages = stages
        beginStages(config, runSerial, runStages)
        _state.value = working(runStages = runStages)
        job = scope.launch { retranscribe(entryId, config) }
        return true
    }

    /** One history entry's recording recognized again with [config]; its words replace the entry's text. */
    private suspend fun retranscribe(entryId: Long, config: EngineConfig) {
        val settings = graph.settings.value
        val serial = runSerial
        val runStages = stages
        val limit = RunLimit(settings.capture.effectiveTotalTimeoutMs(), recordingPause, SystemClock::elapsedRealtime).also { runLimit = it }
        val wait = WaitProgress(SystemClock::elapsedRealtime).also { this.wait = wait }
        try {
            val audio = withContext(Dispatchers.IO) { graph.history.openAudio(entryId) }
            if (audio == null) {
                runHistoryId = null
                _state.value = DictationState.Idle
                graph.messages.show(R.string.history_audio_gone)
                return
            }
            limit.recordingEnded(settings.capture.afterRecordingMs(audio.durationMs))
            val engine = graph.engineFactory.create(config).getOrElse { error ->
                fail(failureOf(error), remedy = remedyOf(error), details = listOf("engine ${config.id} could not be set up: ${technicalOf(error)}"))
                return
            }
            try {
                val options = TranscribeOptions(languageTag = LanguageList.forDictation(config), vocabularyHint = settings.words.hint())
                val caps = engine.capabilities
                val server = engine is OpenAiCompatibleEngine
                val cold = !server && localModelWarm(config) == false
                // The whole recording at this model's rate may need longer than the server's
                // usual limit allows ([RunLimit.fallbackNeeds]).
                if (!server) limit.fallbackNeeds(CaptureSettings.fallbackMs(audio.durationMs, caps.typicalRate))
                // A model on the phone that is not in memory yet is loaded first: as long as
                // that took before, learned around its warm-ups ([phoneLoadMs]).
                val loadMs = if (cold) phoneLoadMs(config) else 0L
                val recognizeMs = graph.recognitionEstimate.expectedMs("${config.id}/${config.modelId}", audio.durationMs, caps.typicalRate, caps.overheadMs + loadMs)
                val serverWait = if (server) ServerWait(config, wait, recognizeMs, cleanupMs = null, serial, runStages) else null
                val serverOptions = if (!server) options else options.copy(
                    onUpload = { sent, total ->
                        // From OkHttp's thread: the stage changes atomically, and only while this run waits.
                        TranscribeStages.afterUpload(sent, total)?.let { enterStage(it, serial, runStages, onPhone = false) }
                        // Out: the answer is awaited from now, and the server's model state counts.
                        if (total in 1..sent) {
                            serverWait?.expectEnd(recognizeMs)
                            serverWait?.awaiting?.set(true)
                        }
                    },
                )
                wait.plan(WaitProgress.Step.RECOGNIZE to recognizeMs)
                if (cold) {
                    enterStage(TranscribeStage.PHONE_LOADING_MODEL, serial, runStages, onPhone = true)
                    val loadFrom = SystemClock.elapsedRealtime()
                    engine.warmUp()
                    graph.recognitionEstimate.learn(phoneLoadKey(config), 0, SystemClock.elapsedRealtime() - loadFrom, MODEL_LOAD_MS)
                    graph.saveEstimates()
                }
                enterStage(if (server) TranscribeStage.SENDING else TranscribeStage.PHONE_TRANSCRIBING, serial, runStages, onPhone = if (server) false else true)
                showWorking(serial, runStages, wait)
                val result = coroutineScope {
                    val watch = serverWait?.watch(this)
                    try {
                        withPausableTimeout(limit) { engine.transcribe(audio, serverOptions) }
                    } finally {
                        watch?.cancel()
                        serverWait?.ended()
                    }
                }
                if (result == null) {
                    fail(say(R.string.dictation_timed_out), config.id, details = listOf("stopped: the run's time limit ran out"))
                    return
                }
                if (caps.trustLevel == TrustLevel.ON_DEVICE) {
                    (result.exceptionOrNull() as? SttFailure)?.let { releaseFailedModel(config, it) }
                    countModel(config, result)
                }
                val transcript = result.getOrElse { error ->
                    fail(failureOf(error), remedy = remedyOf(error), details = listOf("recognition failed: ${technicalOf(error)}"))
                    return
                }
                val cleaned = cleanUp(transcript, serial, runStages)
                val words = normalized(cleaned, settings, config.id)
                if (words.isBlank()) {
                    fail(said(Problem.NothingRecognized), config.id)
                    return
                }
                val id = runHistoryId
                runHistoryId = null
                if (id != null) graph.finishHistoryEntry(id, words, cleaned.cleanupMiss, false, runHistoryTicket, null)
                if (runSerial == serial) _state.value = DictationState.Idle
            } finally {
                runCatching { engine.close() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (DebugLog.enabled) Log.e(TAG, "transcribing again failed", e) else Log.e(TAG, "transcribing again failed: ${e::class.java.name}")
            fail(
                say(R.string.toast_unexpected),
                config.id,
                recordAs = english.getString(R.string.dictation_unexpected, e.message ?: e::class.simpleName.orEmpty()),
                logAs = english.getString(R.string.dictation_unexpected, e::class.java.name),
                details = listOf("unexpected ${e::class.java.name}"),
            )
        } finally {
            if (runHistoryId == entryId) runHistoryId = null
            if (runSerial == serial) {
                endStages(serial, runStages)
                retranscribing = false
                if (_state.value is DictationState.Transcribing) _state.value = DictationState.Idle
            }
            graph.scheduleModelRelease()
        }
    }

    /**
     * A fallback on the phone recognizing this recording alongside the server ([ReadyFallback]),
     * its loading and its chunks in [work] - a scope of its own, which [drop] lets go of.
     */
    private class Prepared(
        val config: EngineConfig,
        val engine: SttEngine,
        val options: TranscribeOptions,
        val chunks: ChunkedTranscription,
        val work: CoroutineScope,
    ) {
        /** Nothing more is wanted of it: its loading and its chunks are cancelled, and nobody waits for them. */
        fun drop() = work.cancel()
    }

    /**
     * The fallback model to prepare while [primary] records, if the user switched preparing on
     * and the model is downloaded: it starts loading now, and finished chunks of the recording
     * go to it. Null otherwise - and always for an engine on the phone.
     */
    private suspend fun prepareFallback(primary: EngineConfig): Prepared? {
        val config = ReadyFallback.engineToPrepare(graph.settings.value, primary, ::trustOf, graph::modelReady) ?: return null
        val engine = graph.engineFactory.create(config).getOrNull() ?: return null
        // A scope of its own in the app's, as Graph.prepareForDictation loads a model - not a
        // child of the run: a cold Parakeet takes seconds to load, and a run that waited for it
        // (or for a chunk still being recognized) after its text was in stayed "working" - a
        // tap said "still working", Insert again, Undo and Try again refused. A native load or
        // recognition cannot be aborted; it ends by itself, and nobody waits for it.
        val work = CoroutineScope(graph.appScope.coroutineContext + SupervisorJob(graph.appScope.coroutineContext[Job]))
        // Let go of with the run, whichever way it ends; the race lets go of it sooner.
        currentCoroutineContext()[Job]?.invokeOnCompletion { work.cancel() }
        // The model loads while the user speaks; a failure shows when it is asked for text.
        work.launch { engine.warmUp() }
        val options = TranscribeOptions(languageTag = LanguageList.forDictation(config), vocabularyHint = graph.settings.value.words.hint())
        return Prepared(config, engine, options, ChunkedTranscription(engine, options, work), work)
    }

    private fun trustOf(config: EngineConfig): TrustLevel =
        EngineTrust.forDisplay(config, onDeviceSpeech = AndroidOnDeviceEngine.onDeviceSpeech)

    /** Whether a model on the phone is in memory already; null for an engine elsewhere. */
    private fun localModelWarm(config: EngineConfig): Boolean? = when (config.kind) {
        EngineKind.LOCAL_SHERPA -> ParakeetModels.byId(config.modelId)?.let { graph.sherpaRuntime.isLoaded(graph.parakeetModels.dirOf(it).path) } ?: false
        EngineKind.WHISPER_CPP -> graph.whisperRuntime.isLoaded(graph.whisperModels.fileFor(config.modelId ?: WhisperModels.default.id).path)
        else -> null
    }

    /**
     * The server's answer against the text [ready] prepares on the phone ([ReadyFallback.race]):
     * the rest of the recording is recognized there while the server works. Whatever comes of
     * it, the work on the phone stops when this returns. Diagnostics get one line on it.
     */
    private suspend fun raceWithPrepared(
        engine: SttEngine,
        options: TranscribeOptions,
        captured: AudioCapture.Outcome.Captured,
        ready: Prepared,
        expectedServerMs: Long,
    ): ReadyFallback.Outcome {
        val stoppedAt = SystemClock.elapsedRealtime()
        val localDoneAt = AtomicLong(0)
        val localOk = AtomicBoolean(false)
        val localFailure = AtomicReference<SttFailure?>(null)
        // In the prepared work's scope: once the server's answer stands, the run goes on without
        // waiting for a recognition on the phone that cannot be aborted.
        val local = ready.work.async {
            try {
                if (captured.chunks > 0) {
                    ready.chunks.finish(captured.tail, captured.audio)
                } else {
                    ready.chunks.cancel()
                    ready.engine.transcribe(captured.audio, ready.options)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // An OutOfMemoryError copying the samples on a small phone included: the phone's
                // text failed, and the server's answer still counts ([ReadyFallback.race]).
                Result.failure(e)
            }.also {
                localOk.set(it.isSuccess)
                localDoneAt.set(SystemClock.elapsedRealtime())
                localFailure.set(it.exceptionOrNull() as? SttFailure)
            }
        }
        val deadlineMs = ReadyFallback.deadlineMs(expectedServerMs)
        try {
            // The server's request in the prepared work's scope too: once the phone's text wins,
            // the run goes on without waiting for a request stuck in the enclave check.
            val outcome = ReadyFallback.race(
                { engine.transcribe(captured.audio, options) },
                local,
                deadlineMs,
                { Fallback.recoverable(it, engine.capabilities.trustLevel, graph.settings.value.fallback.mode) },
                serverScope = ready.work,
            )
            val readyAfter = localDoneAt.get().takeIf { it > 0 }?.let { at ->
                val text = if (localOk.get()) "ready" else "failed"
                "$text ${ms(at - stoppedAt)} after stop"
            } ?: "not ready yet"
            val who = when (outcome) {
                is ReadyFallback.Outcome.Server -> if (outcome.result.isSuccess) "the server answered first" else "the server's error stands"
                is ReadyFallback.Outcome.Local ->
                    if (outcome.serverTooSlow) "the server took over ${ms(deadlineMs)}, the phone's text was used"
                    else "the server failed, the phone's text was used"
            }
            trace?.prepared = "prepared on the phone with ${ready.config.displayName}, ${ready.chunks.chunkCount} chunks, $readyAfter; $who"
            return outcome
        } finally {
            preparedFailure = localFailure.get()
            ready.drop()
        }
    }

    /**
     * The text prepared on the phone took over from the server: labelled with where the
     * recording may have gone, said in a toast and in Diagnostics, as any fallback is.
     */
    private fun tookOverFromServer(local: ReadyFallback.Outcome.Local, config: EngineConfig, serverTrust: TrustLevel): Transcript {
        val transcript = local.transcript
        val trust = local.serverFailure?.let { Fallback.trustAfter(it, serverTrust, transcript.trustLevel) }
            ?: Fallback.trustAfterSlowServer(serverTrust, transcript.trustLevel)
        val primary = runRouting?.engine
        fellBack = config.displayName
        fellBackFrom = primary?.id
        val refused = local.serverFailure?.takeIf { it.serverCannotServe }
        val why = if (local.serverTooSlow) "server too slow" else refused?.let(::cannotServe) ?: "server unreachable"
        trace?.fallback = "$why, recognized by ${config.displayName} during the recording, label $trust"
        graph.messages.show(Texts.fallbackNotice(context, FallbackNotice.afterRace(local, trust), by = config, from = primary))
        return transcript.copy(trustLevel = trust)
    }

    /** For Diagnostics: a server that answered but cannot serve - what it said, in English, without its body. */
    private fun cannotServe(failure: SttFailure): String =
        "server cannot serve (HTTP ${failure.statusCode}: ${Texts.problem(english, failure.problem)})"

    /**
     * How long the cleanup chosen for this dictation's app should take for about [chars]
     * characters, learned per cleanup model; null when it gets none.
     */
    private fun expectedCleanupMs(settings: AmethystSettings, chars: Long, fellBackFrom: String?): Long? {
        val target = targetApp()
        val choice = CleanupRouting.decide(settings, target, fellBackFrom) { graph.secretStore.has(it) }.choice ?: return null
        return graph.recognitionEstimate.expectedMs(cleanupKey(choice), chars, CLEANUP_RATE, CLEANUP_OVERHEAD_MS)
    }

    private fun cleanupKey(choice: CleanupChoice) = "cleanup/${choice.engineId}/${choice.model}"

    /**
     * A command's words: where the engine takes a language per request, heard a language at a
     * time - the phone's first - until the rules understand them (CommandLanguages). Every pass
     * goes to Diagnostics as it ends, never to logcat.
     */
    private suspend fun recognizeCommand(
        engine: SttEngine,
        audio: PcmAudio,
        options: TranscribeOptions,
        appLabels: () -> List<String>,
    ): CommandLanguages.Recognition = CommandLanguages.recognize(
        engine,
        audio,
        options,
        phoneLanguage = phoneLanguage(),
        appLabels = appLabels,
        readOn = Dispatchers.IO,
        // The trace begins with the first pass: a tap before it still reads "before the command ran".
        note = { line -> (commandSteps ?: CommandTrace().also { commandSteps = it }).note(line) },
    )

    /**
     * Opens the server connections this run will need while the user is still speaking: the
     * speech engine's - for an enclave the attestation and the pinned connection - and, for a
     * dictation, that of the cleanup chosen for the app being written in. Off the main thread
     * and in the app's scope, so nothing waits for them. A HEAD to the API root with no
     * Authorization header and no audio - an Amber PC or Server has its key in the address's
     * path, so it goes there as with every request, never logged - and a failure changes
     * nothing ([ConnectionWarmUp]). One per server at a time: a warm-up still running for the
     * same API root - an earlier tap's, or the speech engine's for a cleanup on its server - is
     * joined ([ConnectionWarmUp.Pool]). A model on the phone needs none.
     */
    private fun warmUpConnections(engine: SttEngine, engineConfig: EngineConfig, settings: AmethystSettings) {
        connectionWarmUp = null
        cleanupWarmUp = null
        val server = engine as? OpenAiCompatibleEngine
        val serverUrl = engineConfig.baseUrl
        if (server != null && serverUrl != null) {
            connectionWarmUp = warmUps.start(OpenAiCompatibleEngine.apiRoot(serverUrl)) {
                withContext(Dispatchers.IO) { server.warmUp().isSuccess }
            }
        }
        if (_mode.value != RunMode.DICTATION) return
        val target = targetApp()
        val choice = CleanupRouting.decide(settings, target, fellBackFrom = null) { graph.secretStore.has(it) }.choice ?: return
        val cleanupUrl = settings.engines.firstOrNull { it.id == choice.engineId }?.baseUrl ?: return
        val cleanup = graph.engineFactory.cleanupFor(choice, settings) ?: return
        cleanupWarmUp = choice to warmUps.start(OpenAiCompatibleEngine.apiRoot(cleanupUrl)) {
            withContext(Dispatchers.IO) { cleanup.warmUp() }
        }
    }

    /** The language the phone is set to ("de") - not Amber's own, should it have one. */
    private fun phoneLanguage(): String? =
        Resources.getSystem().configuration.locales.takeUnless { it.isEmpty }?.get(0)?.language

    /**
     * The names the run's apps have in Amber, each with its package, which its timing may use:
     * the app it started in ("WhatsApp's own speech recognition") and the one its cleanup was
     * chosen for ("cleanup off for Signal") - after a switch with no field focused at the start,
     * another app. A copied report gives each the alias of its package
     * ([app.amethyst.core.dictation.AppAliases]).
     */
    private fun runAppLabels(): Map<String, String> {
        val profiles = graph.settings.value.profiles
        return listOfNotNull(runPackage, trace?.cleanupPackage).distinct()
            .mapNotNull { pkg -> AppProfiles.forPackage(profiles, pkg)?.label?.let { it to pkg } }
            .toMap()
    }

    /**
     * The installed apps' launcher labels, for a bare app name: taken once per command when the
     * rules first need them - picking a language, then running the command - and not at all
     * while commands are off. Asked for on the IO pool only; the list itself is the process's
     * one ([app.amethyst.apps.LauncherList]), read again only after a package changed.
     */
    private fun appLabelsOnce(): () -> List<String> {
        val enabled = graph.settings.value.commandsEnabled
        val labels by lazy { if (enabled) graph.launcherList.appsBlocking().map { it.label } else emptyList() }
        return { labels }
    }

    /**
     * The engines that would take this run's recording if its own failed ([Fallback.candidates]),
     * but [skip] - the one prepared alongside, whose text did not come.
     */
    private fun fallbacksFor(skip: String?): List<EngineConfig> {
        val settings = graph.settings.value
        val primary = runRouting?.engine ?: return emptyList()
        return Fallback.candidates(settings.fallback, Servers.recognizers(settings), primary, ::trustOf, phoneOnly = settings.phoneOnly)
            .filter { it.id != skip }
    }

    /**
     * [candidates] for a recording whose model on the phone failed for [problem]
     * ([Fallback.fitAfter]): after running out of memory, none too big for the phone - its load
     * would only get sayEmber ended, and the recording with it.
     */
    private suspend fun fittingAfter(problem: Problem?, candidates: List<EngineConfig>): List<EngineConfig> {
        if (problem != Problem.OutOfMemory || candidates.isEmpty()) return candidates
        val ramMb = withContext(Dispatchers.IO) { graph.totalRamMb() }
        val fitting = Fallback.fitAfter(problem, candidates, ramMb)
        val left = candidates.filter { it !in fitting }
        if (left.isNotEmpty()) {
            val line = "fallback ${left.joinToString { it.id }} left out after running out of memory: too big for $ramMb MB"
            Log.i(TAG, line)
            trace?.let { it.fallback = listOfNotNull(it.fallback, line).joinToString(", ") }
        }
        return fitting
    }

    /**
     * Lets go of the model [config] runs on the phone after it ran out of memory or failed
     * ([SttFailure.localModelFailed]), so the next one loads into its room ([Graph.releaseModelOf]).
     * Nothing after any other failure, or for an engine elsewhere.
     */
    private suspend fun releaseFailedModel(config: EngineConfig?, failure: SttFailure) {
        if (config == null || !failure.localModelFailed) return
        val line = "model of ${config.id} let go of after ${failure.problem::class.simpleName}"
        Log.i(TAG, line)
        // The model that failed first and a fallback's that failed too: both said.
        trace?.let { it.modelReleased = listOfNotNull(it.modelReleased, line).joinToString(", ") }
        try {
            graph.releaseModelOf(config)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The class only, as elsewhere: the dictation goes on, the idle release frees it later.
            Log.w(TAG, "letting go of the model failed: ${e::class.java.name}")
        }
    }

    /**
     * What came of [config]'s model on the phone, for [app.amethyst.core.engine.ModelLoadGuard]: one that failed twice
     * in a row is not loaded again until its files are checked ([Graph.modelFailed]), and a
     * success starts the count over. After [releaseFailedModel], so a check that deletes a
     * broken file finds the model let go of. Nothing for an engine elsewhere; a trouble with
     * the guard's files never costs the dictation.
     */
    private suspend fun countModel(config: EngineConfig, result: Result<*>) {
        try {
            when (val error = result.exceptionOrNull()) {
                null -> graph.modelWorked(config)
                is SttFailure -> graph.modelFailed(config, error.problem)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "counting the model's result failed: ${e::class.java.name}")
        }
    }

    /**
     * The fallback the user chose (by default the best local model that is ready - Parakeet,
     * then Whisper) for a recording the server - or the model on the phone - could not take,
     * from [candidates] ([fallbacksFor]). Null when none is ready or none recognized it; the
     * original error then stands. A model on the phone that fails here as well is let go of
     * before the next one loads.
     */
    private suspend fun recognizeElsewhere(
        audio: PcmAudio,
        cause: SttFailure,
        serverTrust: TrustLevel,
        candidates: List<EngineConfig>,
        serial: Int,
        runStages: TranscribeStages,
        blocked: (FallbackBlock) -> Unit = {},
    ): Transcript? {
        val settings = graph.settings.value
        val primary = runRouting?.engine ?: return null
        // Said at once: the engine that had the recording is done, another is about to take it.
        enterStage(TranscribeStage.FALLING_BACK, serial, runStages)
        graph.logUpload.log(
            "fallback_start", "run" to serial, "from" to primary.id, "problem" to cause.problem::class.simpleName, "http" to cause.statusCode, "candidates" to candidates.map { it.id },
        )
        // What kept each one from taking over, for the error should none ([FallbackBlock.deepest]).
        val left = ArrayList<FallbackBlock>()
        for (config in candidates) {
            val other = graph.engineFactory.create(config).getOrNull()
            if (other == null) {
                Log.i(TAG, "fallback ${config.id}: its model is not ready on the phone")
                left += FallbackBlock.NotDownloaded(config)
                continue
            }
            val unavailable = if (cause.localModelFailed) "model on the phone failed" else "server unavailable"
            Log.i(TAG, "$unavailable (${Anonymize.line(cause.technical).take(80)}) - recognizing with ${config.id}")
            // The rest of the ring is this engine's recognition and the cleanup after it, and
            // the run may take as long as that is at this engine's rate ([RunLimit.fallbackNeeds]).
            val caps = other.capabilities
            val cold = localModelWarm(config) == false
            runLimit?.fallbackNeeds(CaptureSettings.fallbackMs(audio.durationMs, caps.typicalRate))
            // A model on the phone that is not in memory yet is loaded first: as long as that
            // took before, learned around its warm-ups ([phoneLoadMs]).
            val loadMs = if (cold) phoneLoadMs(config) else 0L
            val recognizeMs = graph.recognitionEstimate.expectedMs("${config.id}/${config.modelId}", audio.durationMs, caps.typicalRate, caps.overheadMs + loadMs)
            val cleanupMs = expectedCleanupMs(settings, (audio.durationMs * CHARS_PER_AUDIO_MS).toLong(), fellBackFrom = primary.id)
            val wait = wait ?: WaitProgress(SystemClock::elapsedRealtime).also { wait = it }
            wait.plan(*listOfNotNull(WaitProgress.Step.RECOGNIZE to recognizeMs, cleanupMs?.let { WaitProgress.Step.CLEANUP to it }).toTypedArray())
            // A server is asked how its model is doing while its answer is awaited ([ServerWait]).
            val serverWait = if (other is OpenAiCompatibleEngine) ServerWait(config, wait, recognizeMs, cleanupMs, serial, runStages) else null
            val fallbackOptions = TranscribeOptions(languageTag = LanguageList.forDictation(config), vocabularyHint = settings.words.hint())
                .let { options ->
                    if (serverWait == null) options else options.copy(
                        onUpload = { sent, total ->
                            // From OkHttp's thread. Out: the answer is awaited from now, and the
                            // server's model state counts.
                            if (total in 1..sent) {
                                serverWait.expectEnd(recognizeMs)
                                serverWait.awaiting.set(true)
                            }
                        },
                    )
                }
            enterStage(if (cold) TranscribeStage.PHONE_LOADING_MODEL else TranscribeStage.PHONE_TRANSCRIBING, serial, runStages, onPhone = workOnPhone(config))
            showWorking(serial, runStages, wait)
            // A model not in memory yet is loaded first, as its own stage; how long that took is
            // what the ring shows next time.
            if (cold) {
                val loadFrom = SystemClock.elapsedRealtime()
                other.warmUp()
                graph.recognitionEstimate.learn(phoneLoadKey(config), 0, SystemClock.elapsedRealtime() - loadFrom, MODEL_LOAD_MS)
                graph.saveEstimates()
                enterStage(TranscribeStage.PHONE_TRANSCRIBING, serial, runStages, onPhone = workOnPhone(config))
            }
            val result = try {
                coroutineScope {
                    val watch = serverWait?.watch(this)
                    try {
                        other.transcribe(audio, fallbackOptions)
                    } finally {
                        watch?.cancel()
                        serverWait?.ended()
                    }
                }
            } finally {
                runCatching { other.close() }
            }
            (result.exceptionOrNull() as? SttFailure)?.let { releaseFailedModel(config, it) }
            countModel(config, result)
            result.exceptionOrNull()?.let { error ->
                val failure = error as? SttFailure
                val problem = failure?.problem ?: if (workOnPhone(config) == true) Problem.LocalModelFailed else Problem.AnswerUnreadable(config.displayName)
                graph.logUpload.log("fallback_failed", "run" to serial, "engine" to config.id, "problem" to problem::class.simpleName, "http" to failure?.statusCode)
                left += FallbackBlock.Failed(config, problem)
            }
            result.getOrNull()?.let { transcript ->
                // A read timeout or a 5xx came after the upload: the recording may be the
                // first server's too - and the label says so, as it says the fallback's own.
                val trust = Fallback.trustAfter(cause, serverTrust, transcript.trustLevel)
                fellBack = config.displayName
                fellBackFrom = primary.id
                val why = when {
                    cause.serverCannotServe -> cannotServe(cause)
                    cause.localModelFailed -> "model on the phone failed (${cause.problem::class.simpleName})"
                    else -> "server unreachable"
                }
                trace?.fallback = "$why, recognized by ${config.displayName}, label $trust"
                val notice = FallbackNotice.afterFailure(cause, trust, recognizedOnPhone = transcript.trustLevel == TrustLevel.ON_DEVICE)
                graph.messages.show(Texts.fallbackNotice(context, notice, by = config, from = primary))
                return transcript.copy(trustLevel = trust)
            }
        }
        val why = FallbackBlock.deepest(left) ?: return null
        trace?.fallbackBlock = why
        blocked(why)
        return null
    }

    /**
     * Runs the cleanup chosen for the target app (its own, else the one for every app) over
     * the transcript, if any. Never fails the dictation: on an error, a timeout or an
     * implausible answer the transcript is kept as recognized, and the diagnostics say why.
     * The bubble stays on "working" meanwhile.
     */
    private suspend fun cleanUp(transcript: Transcript, serial: Int, runStages: TranscribeStages): Transcript = try {
        // The words are there; what is left is the cleanup, if one runs.
        enterStage(TranscribeStage.CLEANING_UP, serial, runStages, onPhone = null)
        cleanUpOrThrow(transcript)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Reading its key (the encrypted store can refuse), building the prompt, checking the
        // reply: whatever throws on the way, the words go in as recognized - a failed cleanup
        // must never cost the dictation. The class only: a message may quote the words.
        Log.w(TAG, "cleanup failed: ${e::class.java.name}")
        trace?.cleanup = "cleanup skipped: unexpected ${e::class.java.name}"
        transcript.copy(cleanupMiss = CleanupMiss.DID_NOT_RUN)
    }

    private suspend fun cleanUpOrThrow(transcript: Transcript): Transcript {
        // Both the cleanup and the style belong to the app whose field gets the text; after
        // the proxy activity that is only known once focus is back.
        awaitFocusReturn()
        val settings = graph.settings.value
        val target = targetApp()
        val decision = CleanupRouting.decide(settings, target, fellBackFrom) { graph.secretStore.has(it) }
        // May name the app (its style's label), so the trace keeps it apart from the rest.
        trace?.cleanupNote = decision.note
        trace?.cleanupPackage = target
        val choice = decision.choice ?: return transcript
        val skip = skipCleanup
        if (skip.isCompleted) {
            trace?.cleanup = "cleanup skipped from the quick menu"
            return transcript
        }
        val cleanup = graph.engineFactory.cleanupFor(choice, settings)
            ?: return transcript.copy(cleanupMiss = CleanupMiss.DID_NOT_RUN).also { trace?.cleanup = "cleanup ${choice.model} could not be set up" }
        // Once asked, the text may have reached the cleanup's server even when nothing useful
        // came back - a timeout, a rejected reply, the quick menu's "As recognized" mid-way: the
        // label then counts that server too, never claiming more than is true.
        val cleanupTrust = settings.engines.firstOrNull { it.id == choice.engineId }?.let(::trustOf) ?: TrustLevel.CLOUD
        fun sentOff(words: Transcript) = words.copy(trustLevel = listOf(words.trustLevel, cleanupTrust).maxBy { it.strictness })
        val profile = AppProfiles.forPackage(settings.profiles, target)
        val style = profile?.style ?: WritingStyle.AS_SPOKEN
        // Whether its server connection was opened at the start - only for the cleanup chosen then.
        val connection = cleanupWarmUp?.takeIf { it.first == choice }?.let { ", ${it.second.describe()}" }.orEmpty()
        // The rest of the ring: a streamed reply fills it as it comes, else the clock against
        // what this model took here before.
        val key = cleanupKey(choice)
        val chars = transcript.text.length.toLong()
        wait?.plan(WaitProgress.Step.CLEANUP to graph.recognitionEstimate.expectedMs(key, chars, CLEANUP_RATE, CLEANUP_OVERHEAD_MS))
        // Named in the prompt and checked in the reply: what the engine detected or the one
        // language it was set to, any language; between German and English the words decide.
        // Unsure, none is named - a wrong name gets a translation ([LanguageGuess.forDictation]).
        val language = LanguageGuess.forDictation(
            transcript.text,
            transcript.detectedLanguage,
            settings.engines.firstOrNull { it.id == transcript.engineId }?.let { LanguageList.spokenHint(it, PhoneLocales.tags()) },
        )
        // A long text takes its time to be written back; past it, it goes in as recognized. So
        // it does when the run's own time limit is near: the cleanup ends first, with time left
        // for the words to go in, rather than the limit taking the whole dictation.
        val ownMs = ChatCleanup.timeoutMs(transcript.text.length)
        val budgetMs = runLimit?.budgetMs(ownMs, DELIVERY_RESERVE_MS) ?: ownMs
        if (budgetMs <= 0) {
            trace?.cleanup = "cleanup skipped: the run's time limit is near (${cleanup.model})"
            return transcript.copy(cleanupMiss = CleanupMiss.NO_ANSWER)
        }
        // "As recognized" from the quick menu and the time limit win over a cleanup still on its
        // way - at that moment, not once the cleanup has ended: one stuck in the enclave check
        // on a bad network does not end on a cancel ([CleanupRace]). The ring is this run's: a
        // cleanup left behind must not fill a later run's.
        val ring = wait
        val result = CleanupRace.run(graph.appScope, budgetMs, skip) {
            cleanup.clean(
                transcript.text,
                style,
                instruction = profile?.instruction,
                generalInstruction = settings.cleanupInstruction,
                language = language,
            ) { done -> ring?.report(WaitProgress.Step.CLEANUP, done) }
        }
        if (result == null) {
            trace?.cleanup = when {
                skip.isCompleted -> "cleanup dropped from the quick menu (${cleanup.model})"
                budgetMs < ownMs -> "cleanup stopped at the run's time limit (${cleanup.model})"
                else -> "cleanup timed out (${cleanup.model})"
            }
            // "As recognized" from the quick menu is the user's choice, not a miss.
            return if (skip.isCompleted) sentOff(transcript) else sentOff(transcript).copy(cleanupMiss = CleanupMiss.NO_ANSWER)
        }
        return result.fold(
            onSuccess = { cleaned ->
                val styleNote = if (style == WritingStyle.AS_SPOKEN) "" else ", ${style.name.lowercase()}"
                val languageNote = language?.let { ", $it" }.orEmpty()
                val secondTry = if (cleaned.secondTry) ", second try" else ""
                trace?.cleanup = "cleanup ${cleaned.latencyMs} ms (${cleanup.model}$styleNote$languageNote$connection$secondTry)"
                // A second try's time is a stuck server's, not this model's: the ring would learn to wait.
                if (!cleaned.secondTry) {
                    graph.recognitionEstimate.learn(key, chars, cleaned.latencyMs, CLEANUP_OVERHEAD_MS)
                    graph.saveEstimates()
                }
                trace?.cleanupModel = cleanup.model
                trace?.cleanupEngineId = choice.engineId
                graph.cleanupTrouble.succeeded()
                transcript.copy(
                    text = cleaned.text,
                    formatted = true,
                    // The text is only as trustworthy as the weaker of the two trips it made.
                    trustLevel = listOf(transcript.trustLevel, cleaned.trust).maxBy { it.strictness },
                )
            },
            onFailure = { error ->
                trace?.cleanup = "cleanup skipped: ${Texts.failure(english, error)}"
                // The error's own text may quote the model's reply, i.e. the dictation.
                Log.w(TAG, "cleanup failed: ${(error as? SttFailure)?.technical?.let { Anonymize.line(it, listOf(transcript.text)).take(80) } ?: error.javaClass.simpleName}")
                // A refused key, no credit, an unknown model: said once a session, and on top
                // of Settings until a cleanup runs again. Anything else stays silent.
                (error as? SttFailure)?.problem?.let { problem ->
                    val service = settings.engines.firstOrNull { it.id == choice.engineId }?.displayName ?: choice.engineId
                    graph.cleanupTrouble.failed(problem, service, choice)?.let { open ->
                        graph.messages.show(context.getString(R.string.toast_cleanup_did_not_run, Texts.cleanupTrouble(context, open)))
                    }
                }
                val problem = (error as? SttFailure)?.problem
                (if (CleanupMiss.mayHaveSent(problem)) sentOff(transcript) else transcript).copy(cleanupMiss = CleanupMiss.of(problem))
            },
        )
    }

    /**
     * A recognized command: understood by the rules, carried out by the accessibility service
     * (which refuses while commands are off), kept in Diagnostics - never typed anywhere and
     * not counted in the statistics. Several commands said in one go run one after another
     * ([CommandChain]), each through the service's gate and field check, until one is not done.
     * Diagnostics get what the rules made of the words and every step the executor took
     * ([CommandTrace]); logcat gets neither.
     */
    private suspend fun runCommand(transcript: Transcript, appLabels: () -> List<String> = appLabelsOnce()) {
        // After the proxy activity, "back" would close the proxy instead of the user's screen.
        awaitFocusReturn()
        // Recognition may have begun the trace with the languages the words were heard in.
        val steps = commandSteps ?: CommandTrace().also { commandSteps = it }
        val heard = transcript.text.trim()
        if (heard.isEmpty()) {
            fail(plain("Nothing heard - say the command again."), transcript.engineId, details = listOf("the engine recognized no words"))
            return
        }
        // A bare app name ("WhatsApp") is a command only if it names an installed app ([appLabels]:
        // read once, and not while commands are off).
        val enabled = graph.settings.value.commandsEnabled
        // From reading the words to the last step, a tap may stop it: the record then says so.
        var chain: CommandChain.Run? = null
        val (understanding, outcome) = try {
            val parsed = withContext(Dispatchers.IO) {
                VoiceCommands.parse(heard, appLabels).also { steps.addAll(VoiceCommands.explain(heard, appLabels)) }
            }
            if (!enabled && parsed is Understanding.NotUnderstood) steps.note("voice commands are off: no app list was read for bare names")
            parsed to when (parsed) {
                is Understanding.NotUnderstood -> CommandOutcome.Failed(
                    "Not a command: \u201C${heard.take(SHOWN_CHARS)}\u201D. Try \u201Copen WhatsApp\u201D or \u201Cgo back\u201D.",
                )
                is Understanding.Understood -> {
                    val executor = graph.accessibilityService?.commands
                    if (executor == null) {
                        CommandOutcome.Failed("sayEmber's accessibility service is off.").also { steps.note("accessibility service: off - nothing done") }
                    } else {
                        // A text command changes only the field it was started in, checked as a dictation's
                        // text is (EditTarget) - recognition took seconds, the user may be in another chat
                        // now. Each of several commands is checked against that same field.
                        CommandChain.run(parsed.commands, steps, pause = { delay(it) }) { command ->
                            executor.execute(command, startedIn = startTarget, steps)
                        }.also { chain = it }.outcome
                    }
                }
            }
        } catch (e: CancellationException) {
            // The trace says how far it got.
            if (stoppedByTap && !commandRecorded) {
                commandRecorded = true
                steps.note("stopped by a tap")
                graph.memory.log.recordCommand(heard, CommandOutcome.Refused("Stopped by a tap."), transcript.engineId, trace?.summary(namesApps = graph.memory.log.namesApps), steps.lines, runAppLabels())
            }
            throw e
        }
        steps.note(
            chain?.line ?: ("outcome: " + when (outcome) {
                is CommandOutcome.Done -> "done"
                is CommandOutcome.Refused -> "refused"
                is CommandOutcome.Failed -> "failed"
            }),
        )
        commandRecorded = true
        graph.memory.log.recordCommand(heard, outcome, transcript.engineId, trace?.summary(namesApps = graph.memory.log.namesApps), steps.lines, runAppLabels())
        if (outcome !is CommandOutcome.Done) {
            // Logged just above, with what was heard.
            fail(plain(outcome.message), transcript.engineId, record = false, logAs = "command not done")
            return
        }
        _state.value = DictationState.Commanded(heard, outcome.message)
        // A toast would end up in the screenshot, and on the lock screen it says nothing new -
        // also when that was one of several commands.
        val actions = (understanding as? Understanding.Understood)?.commands.orEmpty().mapNotNull { (it as? Command.Navigate)?.action }
        if (GlobalAction.SCREENSHOT !in actions && GlobalAction.LOCK_SCREEN !in actions) {
            graph.messages.show("\u201C${heard.take(SHOWN_CHARS)}\u201D \u2192 ${outcome.message}")
        }
        restAfter<DictationState.Commanded>(DONE_DISPLAY_MS)
    }

    /**
     * A typed command through the same path, for the debug build's adb test hook (src/debug).
     * The field that has focus now counts as the one the command was started in.
     */
    internal suspend fun commandForTest(text: String) {
        _mode.value = RunMode.COMMAND
        resetRunState(engineId = "test")
        trace = RunTrace("TEST/COMMAND")
        takeStartTarget()
        runCommand(Transcript(text = text, engineId = "test", trustLevel = TrustLevel.ON_DEVICE, latencyMs = 0))
        _mode.value = RunMode.DICTATION
    }

    /**
     * A ready-made text through the same delivery a dictation takes - normalizing, the target
     * check, every insertion method - for the debug build's adb test hook (src/debug). The
     * field that has focus now counts as the one the dictation started in.
     */
    internal suspend fun deliverForTest(text: String, formatted: Boolean) {
        takeStartTarget()
        val transcript = Transcript(
            text = text,
            engineId = "debug-test",
            trustLevel = TrustLevel.ON_DEVICE,
            latencyMs = 0,
            formatted = formatted,
        )
        deliver(transcript, graph.settings.value, transcript.engineId)
    }

    /**
     * The field in focus is a password field - or one the tap's search could not settle in
     * time ([TargetCheck.mayStart]): no microphone opens, nothing goes to a speech recognition,
     * and a toast says why. Never the field's text or app in the log.
     */
    private fun refuseSecretField() {
        Log.i(TAG, "not starting: the field in focus is, or may be, a password field")
        toast(R.string.toast_no_dictation_password)
    }

    /** The field that has focus now is the one this run is for. */
    private fun takeStartTarget() {
        val service = graph.accessibilityService
        // The input type decides first; the bubble's own search has answered for the rest, and
        // a walk still needed is cut short - this runs on the tap.
        startTarget = service?.focusedTarget(budgetMs = SecretField.SEARCH_BUDGET_MS)
        startNode = startTarget?.let { service?.textInserter?.inputFocus() }
        startApp = service?.appInFront
    }

    /**
     * "Streich das" / "scratch that" at the end takes back the sentence before it ([ScratchThat]),
     * before a cleanup sees the text - with the spoken punctuation, under one switch. Null when
     * nothing is left: nothing is inserted, and a short toast says so.
     */
    private fun scratched(transcript: Transcript, settings: app.amethyst.core.settings.AmethystSettings): Transcript? {
        val result = ScratchThat.apply(transcript.text)
        // For Diagnostics, without the words: whether the phrase was there and what became of it.
        trace?.scratch = when {
            result.verdict == ScratchThat.Verdict.NOT_SAID -> null
            !settings.words.spokenPunctuation -> "scratch that: not applied, spoken punctuation is off"
            else -> when (result.verdict) {
                ScratchThat.Verdict.TOOK_BACK -> "scratch that: took back ${result.sentences} sentence" + if (result.sentences == 1) "" else "s"
                ScratchThat.Verdict.PART_OF_A_SENTENCE -> "scratch that: part of a sentence, kept"
                else -> "scratch that: something like it at the end, not taken"
            }
        }
        if (!settings.words.spokenPunctuation) return transcript
        if (!result.scratched) return transcript
        // Nothing left - or only marks: no cleanup gets anything to undo, nothing is inserted.
        if (!result.nothingLeft) return transcript.copy(text = result.text)
        Log.i(TAG, "scratched: nothing left to insert")
        toast(R.string.dictation_scratched)
        // Scratched away to nothing: no entry in the history, nor its recording.
        deleteRunHistory()
        _state.value = DictationState.Idle
        return null
    }

    private suspend fun deliver(
        transcript: Transcript,
        settings: app.amethyst.core.settings.AmethystSettings,
        engineId: String,
    ) {
        // A run cancelled while its words were being recognized ends here, its recording kept
        // by the cancel: neither typed nor put in the record, which would let go of it.
        currentCoroutineContext().ensureActive()
        // This run's: what it ends with touches no run that began after it.
        val serial = runSerial
        val cleaned = normalized(transcript, settings, engineId)
        if (cleaned.isBlank()) {
            fail(said(Problem.NothingRecognized), engineId)
            return
        }
        val inserter = graph.accessibilityService?.textInserter
        if (inserter == null) {
            // The words stay in the record: once the service is on again, Insert again and Copy
            // last take them.
            fail(say(R.string.dictation_service_off), engineId, text = cleaned)
            return
        }

        // The power button meanwhile: nothing is typed behind the lock screen or into one of
        // its fields. The words stay in the record, for Insert again; the toast waits until
        // someone can read it ([screenBack]).
        if (!mayInsertNow()) {
            Log.i(TAG, "not inserting: the screen is off or locked")
            keptWhileScreenOff = true
            fail(::notInsertedWhileScreenOff, engineId, text = cleaned, toast = false)
            return
        }

        awaitFocusReturn()
        // From here the words go in, with no point on the way where a cancel could stop them.
        beginDelivery()

        var now = graph.accessibilityService?.focusedTarget()
        var verdict = TargetCheck.verdict(startTarget, now, startApp)
        // Android may say no field has focus while the field is still there: the screen went
        // off during a long recording, the app ended input with the keyboard. The start field's
        // own node is looked for again - never another field, which could be another chat's.
        var refound: AccessibilityNodeInfo? = null
        if (verdict == TargetCheck.Verdict.NO_FIELD) {
            val found = inserter.refind(startTarget, startNode)
            trace?.refind = found.note
            Log.i(TAG, found.note)
            found.node?.let { node ->
                // Focused as a tap would: the app starts input again and the words are typed,
                // the way that keeps them. Where focus does not take, they go into the node.
                inserter.focus(node)
                // The words go in now whatever comes: a cancel here would lose them, kept nowhere.
                withContext(NonCancellable) { delay(FOCUS_SETTLE_MS) }
                now = graph.accessibilityService?.focusedTarget()
                verdict = TargetCheck.verdict(startTarget, now, startApp)
                if (verdict == TargetCheck.Verdict.NO_FIELD) {
                    refound = node
                    verdict = TargetCheck.Verdict.INSERT
                }
            }
        }
        if (verdict != TargetCheck.Verdict.INSERT) {
            Log.i(TAG, "not inserting: $verdict (start ${DebugLog.redact(startTarget?.packageName)}, now ${DebugLog.redact(now?.packageName)})")
            val why = NotInserted.beforeWrite(verdict)
            // Never into a password field, not even via the clipboard. Otherwise only when the
            // user allows the clipboard at all; else the text stays in the diagnostics.
            val copied = why != NotInserted.Why.PASSWORD &&
                SecurityMode.mayUseClipboard(graph.loadedSettings.value) && inserter.copyToClipboard(cleaned)
            notInserted(why, engineId, cleaned, onClipboard = copied)
            return
        }

        trace?.insertingStarts()
        // Which small words lose the recognizer's capital where the words land mid-sentence.
        val language = LanguageGuess.forSeam(
            transcript.text,
            transcript.detectedLanguage,
            settings.engines.firstOrNull { it.id == engineId }?.let { LanguageList.spokenHint(it, PhoneLocales.tags()) },
        )
        val insertion = inserter.insert(
            cleaned,
            settings.insertion.toSpliceOptions(language),
            allowClipboard = SecurityMode.mayUseClipboard(graph.loadedSettings.value),
            into = refound,
            expectedPackage = TargetCheck.expectedPackage(startTarget, startApp),
        )
        trace?.insertingEnds()
        Log.i(
            TAG,
            "insertion via ${insertion.strategy} into ${DebugLog.redact(insertion.targetPackage)}: " +
                "field=${insertion.insertedIntoField} clipboard=${insertion.copiedToClipboard} " +
                "(engine=${transcript.engineId}, trust=${transcript.trustLevel}, " +
                "${transcript.latencyMs}ms)",
        )

        if (!insertion.insertedIntoField && !insertion.copiedToClipboard) {
            // Neither the field nor the clipboard took it. The words stay in the record, so
            // they survive in the diagnostics card and Insert again and Copy last can take them.
            notInserted(NotInserted.afterWrite(insertion.refused, insertion.uncertain), engineId, cleaned, insertionTrace = inserter.lastTrace)
            return
        }

        remember(insertion)
        wordsKept(serial)
        trace?.servedBy = transcript.servedBy
        val finalTranscript = transcript.copy(text = cleaned)
        graph.memory.log.recordSuccess(
            transcript = finalTranscript,
            strategy = insertion.strategy,
            inserted = insertion.insertedIntoField,
            targetPackage = insertion.targetPackage,
            note = inserter.lastTrace,
            timing = trace?.summary(namesApps = graph.memory.log.namesApps),
            appLabels = runAppLabels(),
        )
        trace?.let { Log.i(TAG, "dictation timing: ${it.summary(namesApps = DebugLog.enabled)}") }
        loudness?.summary()?.let { Log.i(TAG, "bubble level: $it") }
        recordStat(finalTranscript, insertion.targetPackage, settings)
        graph.dictatedInto(startTarget?.packageName ?: insertion.targetPackage)
        val historyId = runHistoryId
        val app = startTarget?.packageName ?: insertion.targetPackage
        withContext(NonCancellable) {
            if (historyId != null) {
                runHistoryId = null
                val updated = graph.finishHistoryEntry(historyId, cleaned, finalTranscript.cleanupMiss, false, runHistoryTicket, app)
                // A Try again whose entry was removed meanwhile (a cancel): its words still belong
                // in the history, with the ticket that refuses them after "Delete all" or secure mode.
                if (!updated) graph.addHistoryText(cleaned, app, finalTranscript.cleanupMiss, runHistoryTicket)
            } else {
                // A recording without an entry (history off when it ended, or a recovered one):
                // the words are kept now as a dictation's are.
                graph.addHistoryText(cleaned, app, finalTranscript.cleanupMiss, graph.history.ticket())
            }
        }

        val done = DictationState.Done(
            transcript = finalTranscript,
            strategy = insertion.strategy,
            insertedIntoApp = insertion.targetPackage,
            copiedOnly = DeliveryLook.of(insertion.insertedIntoField, insertion.copiedToClipboard) == DeliveryLook.ON_CLIPBOARD,
        )
        if (runSerial == serial) _state.value = done
        // Only words in the field count as inserted (the practice step ticks on this).
        if (!done.copiedOnly) graph.bubbleEvents.tryEmit(BubbleEvent.DictationInserted)

        // Let the bubble show the result for a moment, then go back to resting. Launched
        // separately so this pause is not charged to the dictation's timeout.
        restAfter<DictationState.Done>(DONE_DISPLAY_MS, serial)
    }

    /**
     * The words are about to go in: a run cancelled before this ends here - its recording was
     * kept by the cancel - and from here a cancel keeps nothing ([delivering]). Under
     * [deliveryLock], so a cancel at this very moment is one or the other, never neither.
     */
    private suspend fun beginDelivery() {
        val context = currentCoroutineContext()
        synchronized(deliveryLock) {
            context.ensureActive()
            delivering = true
        }
    }

    /** The words as they go into a field: spoken punctuation, fillers, spacing ([TranscriptNormalizer]). */
    private fun normalized(transcript: Transcript, settings: AmethystSettings, engineId: String): String =
        TranscriptNormalizer.normalize(
            transcript.text,
            settings.normalizeOptions(),
            // As for the cleanup, between German and English the words first: a recognizer that
            // detects the language itself (Parakeet) is otherwise named by the phone's - English
            // on a phone set to English alone, where German "Komma" stayed a word and "um" went
            // as an English filler. Any other language keeps German and English rules off.
            language = LanguageGuess.forNormalizer(
                transcript.text,
                transcript.detectedLanguage,
                settings.engines.firstOrNull { it.id == engineId }?.let { LanguageList.spokenHint(it, PhoneLocales.tags()) },
            ),
            // Whether the field takes them is decided at insertion (InsertionEngine).
            keepLineBreaks = transcript.formatted,
        )

    /**
     * This dictation's words went into the field or into the record: the run holds them no
     * longer ([runWords]), and a recording kept from a failed dictation is not needed now -
     * these words are kept for Insert again and Copy last. Only here, once they are safe: words
     * that were dropped on the way would otherwise take the recording with them. This run's own
     * recording goes too: an error after this point must not keep it for a Try again that would
     * insert the same words a second time. [serial]: the run the words are of - one that ended
     * late, cancelled while they went in, leaves alone what a newer run holds.
     */
    private fun wordsKept(serial: Int = runSerial) {
        if (serial == runSerial) {
            runWords = null
            runAudio = null
        }
        if (_mode.value == RunMode.DICTATION) {
            kept.textRecognized()
            // The kept recording's entry is updated by these words now; a later Try again is another.
            keptHistoryId = null
        }
    }

    /**
     * The bubble goes back to resting after [ms] if it still shows [S] - this run's ([serial]).
     * A newer run meanwhile has its own result on show, which this run's timer must not end early.
     */
    private inline fun <reified S : DictationState> restAfter(ms: Long, serial: Int = runSerial) {
        scope.launch {
            delay(ms)
            if (runSerial == serial && _state.value is S) _state.value = DictationState.Idle
        }
    }

    /** One line for the statistics: counts and timings only, never the text. */
    private fun recordStat(
        transcript: Transcript,
        targetPackage: String?,
        settings: app.amethyst.core.settings.AmethystSettings,
    ) {
        if (!settings.stats.keep) return
        val config = settings.engines.firstOrNull { it.id == transcript.engineId }
        val audioMs = trace?.recordingMs ?: 0
        val now = System.currentTimeMillis()
        graph.stats.record(
            DictationStat(
                at = now,
                day = graph.stats.dayOf(now),
                engine = transcript.engineId,
                model = config?.modelId,
                trust = transcript.trustLevel,
                words = countWords(transcript.text),
                audioMs = audioMs,
                waitMs = trace?.sinceStopMs ?: transcript.latencyMs,
                // Never in the security mode: counts and times only.
                app = SecurityMode.statApp(graph.loadedSettings.value, (startTarget?.packageName ?: targetPackage)?.takeIf { it != context.packageName }),
                cleanupModel = trace?.cleanupModel,
                // Recognition and cleanup each priced by the provider that did it; an own server
                // gives null.
                costMicroUsd = run {
                    val speech = config?.takeIf { it.kind == EngineKind.OPENAI_COMPATIBLE }
                    val cleanupUrl = settings.engines.firstOrNull { it.id == trace?.cleanupEngineId }?.baseUrl
                    ServerCost.microUsd(speech?.baseUrl, speech?.modelId, audioMs, transcript.text.length, cleanupUrl, trace?.cleanupModel)
                },
            ),
        )
    }

    /**
     * The proxy activity finishes when listening ends, which is just before the text is ready.
     * Its window has to be gone, and focus back in the user's app, before anything can be
     * typed there - otherwise the search for the focused field finds the proxy.
     */
    private suspend fun awaitFocusReturn() {
        if (!MicProxyActivity.alive) return
        var waited = 0L
        while (MicProxyActivity.alive && waited < PROXY_EXIT_TIMEOUT_MS) {
            delay(PROXY_POLL_MS)
            waited += PROXY_POLL_MS
        }
        delay(FOCUS_SETTLE_MS)
        trace?.focusWait(waited + FOCUS_SETTLE_MS)
        Log.i(TAG, "waited ${waited + FOCUS_SETTLE_MS} ms for the proxy to hand focus back")
    }

    /** Atomic: the recorder's level and the menu's pause may arrive at once from two threads. */
    private fun updateListening(transform: (DictationState.Listening) -> DictationState.Listening) {
        _state.update { if (it is DictationState.Listening) transform(it) else it }
    }

    /** The bubble's "working" state with [runStages]' stage on show and the ring's progress. */
    private fun working(progress: WaitProgress? = wait, runStages: TranscribeStages = stages): DictationState.Transcribing =
        DictationState.Transcribing(progress, runStages.stage ?: TranscribeStage.CONNECTING, runStages.onPhone)

    /**
     * This run's "working" state with the ring's progress, only while this run is the one waiting
     * on show: after a cancel or a newer run it changes nothing.
     */
    private fun showWorking(serial: Int, runStages: TranscribeStages, progress: WaitProgress? = wait) {
        _state.update { state ->
            if (runSerial == serial && (state is DictationState.Listening || state is DictationState.Transcribing)) {
                working(progress, runStages)
            } else {
                state
            }
        }
    }

    /**
     * A stage of the wait begins ([TranscribeStage]): on show at once - atomically, and only
     * while [serial] still waits - and the one before it goes to the log with how long it took.
     * From the upload's thread and the poller's as well as the run's own; the run's [runStages]
     * and [serial] are passed in, so a run that ends late touches no newer one.
     */
    private fun enterStage(stage: TranscribeStage, serial: Int, runStages: TranscribeStages, onPhone: Boolean? = runStages.onPhone) {
        // The same stage again is no change: nothing to log, the caption stands.
        if (runStages.stage != stage || runStages.onPhone != onPhone) runStages.enter(stage, onPhone)?.let { logStage(serial, it) }
        _state.update { if (runSerial == serial && it is DictationState.Transcribing) it.copy(stage = stage, onPhone = onPhone) else it }
    }

    /** The wait is over: the last stage goes to the log too, with its duration. */
    private fun endStages(serial: Int, runStages: TranscribeStages) {
        runStages.end()?.let { logStage(serial, it) }
    }

    private fun logStage(run: Int, finished: TranscribeStages.Finished) {
        graph.logUpload.log(
            "stage", "run" to run, "stage" to finished.stage.name, "on" to finished.onPhone?.let { if (it) "phone" else "server" }, "ms" to finished.ms,
        )
    }

    /**
     * The first stage of a wait on [config]'s engine: connecting for a server; for a model on the
     * phone, loading it when it is not in memory yet, recognizing otherwise. Android's own
     * recognizer listens by itself, so by the time it waits only the cleanup is left.
     */
    private fun firstStage(config: EngineConfig): TranscribeStage = when (config.kind) {
        EngineKind.OPENAI_COMPATIBLE -> TranscribeStage.CONNECTING
        EngineKind.ANDROID_ON_DEVICE, EngineKind.ELEVENLABS_REALTIME -> TranscribeStage.CLEANING_UP
        else -> if (localModelWarm(config) == false) TranscribeStage.PHONE_LOADING_MODEL else TranscribeStage.PHONE_TRANSCRIBING
    }

    /** Whether [config]'s work is done on the phone: true for a model on it, false for a server, null for Android's own recognizer (it depends on the phone). */
    private fun workOnPhone(config: EngineConfig): Boolean? = when (config.kind) {
        EngineKind.LOCAL_SHERPA, EngineKind.WHISPER_CPP -> true
        EngineKind.OPENAI_COMPATIBLE -> false
        else -> null
    }

    /** The stage the wait begins with for [config], on show before anything else happens. */
    private fun beginStages(config: EngineConfig, serial: Int, runStages: TranscribeStages) =
        enterStage(firstStage(config), serial, runStages, workOnPhone(config))

    /** A short note over whatever app is open, from the quick menu's actions. */
    private fun toast(message: Int) = graph.messages.show(message)

    /** A toast without a failure: the state stays Idle, the bubble stays calm, nothing is logged. */
    private fun notice(message: String) {
        Log.i(TAG, "dictation not started: $message")
        graph.messages.show(message)
    }

    /**
     * [words] are put into words twice: in the phone's language for the bubble, the toast and
     * Amber's screen, in English for Diagnostics and logcat, which get shared.
     */
    private fun fail(
        words: Words,
        engineId: String? = null,
        remedy: SttFailure.Remedy? = null,
        // For the toast and logcat when the message quotes the dictated text: the toast is
        // drawn over whatever app is open, and the words stay private to Amber's own screen.
        brief: Words = words,
        record: Boolean = true,
        // Logcat never gets a heard command's words, which the message may quote.
        logAs: String = brief(english),
        // What Diagnostics keep, when they are to know more than the screen says.
        recordAs: String? = null,
        // For a command's Diagnostics: what went wrong before or around it, never logged.
        details: List<String> = emptyList(),
        // A dictation's words that were recognized but did not go in: kept in the record.
        text: String = "",
        // Off when nobody can read it now and it is said later instead.
        toast: Boolean = true,
        // Whether [text] may go into the history of recent dictations.
        history: Boolean = true,
    ) {
        val message = words(context)
        val logged = recordAs ?: words(english)
        // A message may quote a server's answer or what was heard: logcat gets it without.
        Log.w(TAG, "dictation failed: ${Anonymize.line(logAs, listOf(text))}")
        // This run's history entry gets what came: the words that did not go in, or the
        // message why there are none. A password field's words never go in (deleted instead).
        val historyEntry = runHistoryId
        if (historyEntry != null) {
            runHistoryId = null
            if (!history) {
                graph.deleteHistoryEntry(historyEntry)
            } else if (text.isNotBlank()) {
                graph.finishHistoryEntrySoon(historyEntry, text, null, false, runHistoryTicket, startTarget?.packageName)
            } else {
                graph.finishHistoryEntrySoon(historyEntry, message, null, true, runHistoryTicket, startTarget?.packageName)
            }
        } else if (history && text.isNotBlank() && !retranscribing && _mode.value != RunMode.COMMAND) {
            // Words that did not go in and had no entry yet (a recovered recording): kept now.
            graph.addHistoryTextSoon(text, startTarget?.packageName)
        }
        if (record) {
            val command = _mode.value == RunMode.COMMAND
            if (command) {
                // The steps so far, if the words were there, then what went wrong - noted on in
                // the same trace, so its bounds and its count of left-out lines stay exact.
                val steps = commandSteps ?: CommandTrace()
                details.forEach(steps::note)
                commandRecorded = true
                graph.memory.log.recordFailure(logged, engineId ?: runEngineId, trace?.summary(namesApps = graph.memory.log.namesApps), command = true, details = steps.lines, appLabels = runAppLabels())
            } else {
                graph.memory.log.recordFailure(logged, engineId, trace?.summary(namesApps = graph.memory.log.namesApps), text = text, appLabels = runAppLabels())
                if (text.isNotBlank()) wordsKept()
            }
        }
        _state.value = DictationState.Failed(message, remedy)

        // While dictating into another app the bubble is the only visible surface, and a red
        // ring does not say why. A toast does, without making the user switch back.
        if (toast) {
            graph.messages.show(brief(context))
        }

        restAfter<DictationState.Failed>(FAILED_DISPLAY_MS)
    }

    private fun remedyOf(error: Throwable): SttFailure.Remedy? = (error as? SttFailure)?.remedy

    /** What an engine said went wrong, for a command's Diagnostics - the technical side. */
    private fun technicalOf(error: Throwable): String = (error as? SttFailure)?.technical ?: error.toString()

    private fun failureOf(error: Throwable): Words = { Texts.failure(it, error) }

    private fun say(id: Int, vararg args: Any): Words = { it.getString(id, *args) }

    private fun said(problem: Problem): Words = { Texts.problem(it, problem) }

    /** For the voice commands, English while they are hidden (Features.VOICE_COMMANDS). */
    private fun plain(text: String): Words = { text }

    /** English resources, for Diagnostics and logcat. */
    private val english: Context by lazy { Texts.english(context) }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TAG = "Embersay"
        const val DONE_DISPLAY_MS = 1_200L

        /** Rough cost of loading a Whisper model that was not in memory, before the phone learned better. */
        const val MODEL_LOAD_MS = 1_000L

        /** Rough cost of a server loading its speech model, before this phone learned better. */
        const val SERVER_LOAD_MS = 4_000L

        /** A live dictation recognized in pieces waits, at most, for this much of audio: its last piece ([RecognitionEstimate], `/live-parts`). */
        const val LIVE_PARTS_AUDIO_MS = 25_000L

        /** Whether this process asked a server that said nothing of live recordings yet. */
        val LIVE_LIST_ASKED = AtomicBoolean(false)

        private fun ms(value: Long): String =
            if (value >= 1_000) "%.1f s".format(java.util.Locale.US, value / 1000.0) else "$value ms"

        /** Upload milliseconds per millisecond of audio before this phone taught better: WAV at about 5 Mbit/s. */
        const val UPLOAD_RATE = 0.05

        /** A cleanup's milliseconds per character, and its fixed cost, before this phone taught better. */
        const val CLEANUP_RATE = 8.0
        const val CLEANUP_OVERHEAD_MS = 500L

        /** About how many characters a millisecond of speech becomes - 15 a second - for planning the cleanup. */
        const val CHARS_PER_AUDIO_MS = 0.015

        const val PROXY_HANDOVER_TIMEOUT_MS = 3_000L
        const val FAILED_DISPLAY_MS = 3_500L

        /**
         * What a cleanup leaves of the run's time limit for the words to go in: the wait for the
         * proxy activity's window, a field looked for again, an insertion that checks its work.
         */
        const val DELIVERY_RESERVE_MS = 5_000L
        const val PROXY_EXIT_TIMEOUT_MS = 1_500L
        const val PROXY_POLL_MS = 50L
        const val FOCUS_SETTLE_MS = 200L

        /** How often a wait is looked at for being stuck. */
        const val STUCK_CHECK_MS = 500L

        /** How much of a heard command a toast or message quotes. */
        const val SHOWN_CHARS = 60
    }
}

/** A sentence for the user, put into words when shown: see DictationController.fail. */
private typealias Words = (Context) -> String
