package app.amethyst.core.engine

import app.amethyst.core.privacy.TrustLevel
import app.amethyst.core.settings.AmethystSettings
import app.amethyst.core.settings.EngineConfig
import app.amethyst.core.settings.FallbackMode

/**
 * Why another engine did not take a recording its own engine could not, although another
 * engine could have helped - a value, worded by the app ([Texts.fallbackToast], [Texts.fallbackNote])
 * and kept in Diagnostics and the log as its [line]. Without it the first engine's error stands
 * and nobody learns that the phone could have stepped in, nor what to do about it.
 */
sealed interface FallbackBlock {

    /** The fallback is switched off ([FallbackMode.OFF]). */
    data object Off : FallbackBlock

    /** Nothing to step in: no speech recognition that runs on the phone is added - only Android's own, or servers. */
    data object NoPhoneModel : FallbackBlock

    /** The speech recognition picked as the one to step in is no longer among them. */
    data class PickedRemoved(val engineId: String) : FallbackBlock

    /** The one picked to step in is less private than the engine that failed ([Fallback.choices]). */
    data class PickedLessPrivate(val engine: EngineConfig) : FallbackBlock

    /** [engine] is picked to step in but does not run on the phone, which "recognize on this phone only" allows alone ([AmethystSettings.phoneOnly]). */
    data class NotOnPhone(val engine: EngineConfig) : FallbackBlock

    /** [engine] is added, but its model is not downloaded. */
    data class NotDownloaded(val engine: EngineConfig) : FallbackBlock

    /** After a model on the phone ran out of memory, [engine]'s would not fit either ([Fallback.fitAfter]). */
    data class TooBigForMemory(val engine: EngineConfig) : FallbackBlock

    /** [engine]'s model was prepared on the phone while a server recorded and failed with [problem]; it is not tried again. */
    data class PreparedFailed(val engine: EngineConfig, val problem: Problem) : FallbackBlock

    /** [engine] took the recording after the first engine failed, and failed with [problem] itself. */
    data class Failed(val engine: EngineConfig, val problem: Problem) : FallbackBlock

    /** One line for Diagnostics and the log: English, ids and the problem's type only. */
    fun line(): String = when (this) {
        Off -> "fallback off"
        NoPhoneModel -> "no speech model on the phone to step in"
        is PickedRemoved -> "picked fallback ${engineId.ifEmpty { "(none)"}} removed"
        is PickedLessPrivate -> "picked fallback ${engine.id} is less private, left out"
        is NotOnPhone -> "picked fallback ${engine.id} is not on the phone, left out"
        is NotDownloaded -> "fallback ${engine.id}: model not downloaded"
        is TooBigForMemory -> "fallback ${engine.id}: too big for the phone's memory"
        is PreparedFailed -> "fallback ${engine.id}, prepared on the phone, failed: ${problem.typeName()}"
        is Failed -> "fallback ${engine.id} failed: ${problem.typeName()}"
    }

    companion object {
        /**
         * The engines that may step in for a recording under [settings]: every speech
         * recognition, but while "recognize on this phone only" is on
         * ([AmethystSettings.phoneOnly]) only those that run on a model on the phone - never a
         * server, never Android's recognizer, whoever is picked to step in ([Fallback.candidates]).
         */
        private fun allowed(settings: AmethystSettings): List<EngineConfig> =
            Servers.recognizers(settings).let { if (settings.phoneOnly) it.filter(ReadyFallback::isLocal) else it }

        /**
         * Why [Fallback.candidates] came out empty for [primary] under [settings]: the one
         * picked is gone, not on the phone or less private ([picked]), or no model on the phone
         * is added at all. Null when there are candidates.
         */
        fun noCandidate(settings: AmethystSettings, primary: EngineConfig, trustOf: (EngineConfig) -> TrustLevel): FallbackBlock? =
            when (settings.fallback.mode) {
                FallbackMode.ENGINE -> picked(settings, primary, trustOf)
                FallbackMode.OFF -> Off
                FallbackMode.AUTOMATIC ->
                    if (settings.engines.any { it.id != primary.id && (it.kind == EngineKind.LOCAL_SHERPA || it.kind == EngineKind.WHISPER_CPP) }) null else NoPhoneModel
            }

        /**
         * With an engine picked to step in ([FallbackMode.ENGINE]): why it cannot for [primary] -
         * gone from the speech recognitions, not on the phone while only that may step in, or
         * less private than the one that failed. Null when it can, or when another mode is set.
         */
        fun picked(settings: AmethystSettings, primary: EngineConfig, trustOf: (EngineConfig) -> TrustLevel): FallbackBlock? {
            if (settings.fallback.mode != FallbackMode.ENGINE) return null
            val id = settings.fallback.engineId ?: return PickedRemoved("")
            val picked = Servers.recognizers(settings).firstOrNull { it.id == id } ?: return PickedRemoved(id)
            if (settings.phoneOnly && !ReadyFallback.isLocal(picked)) return NotOnPhone(picked)
            return if (trustOf(picked).strictness > trustOf(primary).strictness) PickedLessPrivate(picked) else null
        }

        /**
         * Why nothing can step in for a recording [primary] could not take ([failure]: one another
         * engine could fix), before anything is tried: the fallback is switched off - said only
         * where another engine could step in at all - no engine to take it ([noCandidate]), the
         * one prepared alongside failed ([prepared]: its engine and problem), a model on the
         * phone not downloaded ([notReady]) or too big for its memory after it ran out
         * ([tooBig]). Null when an engine is left to try, or when [failure] needs the user, not a detour.
         */
        fun noneLeft(
            settings: AmethystSettings,
            primary: EngineConfig,
            failure: SttFailure,
            trustOf: (EngineConfig) -> TrustLevel,
            notReady: List<EngineConfig> = emptyList(),
            tooBig: List<EngineConfig> = emptyList(),
            prepared: Pair<EngineConfig, Problem>? = null,
        ): FallbackBlock? {
            if (!Fallback.anotherCouldHelp(failure)) return null
            val others = allowed(settings).filter { it.id != primary.id && trustOf(it).strictness <= trustOf(primary).strictness }
            if (others.isEmpty()) return NoPhoneModel
            if (settings.fallback.mode == FallbackMode.OFF) return Off
            return noCandidate(settings, primary, trustOf)
                ?: notReady.firstOrNull()?.let(::NotDownloaded)
                ?: tooBig.firstOrNull()?.let(::TooBigForMemory)
                ?: prepared?.let { (engine, problem) -> PreparedFailed(engine, problem) }
        }

        /**
         * The deepest of [blocks], for when every engine tried was left behind: one that ran
         * and failed says most, then one not downloaded, then one too big for the phone.
         */
        fun deepest(blocks: List<FallbackBlock>): FallbackBlock? = blocks.minByOrNull {
            when (it) {
                is PreparedFailed, is Failed -> 0
                is NotDownloaded -> 1
                is TooBigForMemory -> 2
                else -> 3
            }
        }
    }
}

/** A problem's type for a line: its class, never its message. */
private fun Problem.typeName(): String = this::class.simpleName.orEmpty()
