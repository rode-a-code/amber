package app.amethyst.core.engine

import app.amethyst.core.settings.AmethystSettings
import app.amethyst.core.settings.AppEngineMode
import app.amethyst.core.settings.AppProfiles
import app.amethyst.core.settings.EngineConfig

/**
 * Which speech recognition hears one dictation: the app's own, while it is there and ready,
 * else the one for every app ([AmethystSettings.activeEngine]). An app's own that is not usable
 * any more - removed, switched off, its key gone, its model not on the phone - falls back to the
 * default, and the diagnostics say so instead of a silent change of speech recognition. The
 * default itself is taken as it is: what is wrong with it is what the dictation reports.
 *
 * While "recognize on this phone only" is on ([AmethystSettings.phoneOnly]) none of that
 * counts: a model on the phone hears every dictation ([phoneEngine]), whatever is active or an
 * app's own - never a server, never Android's recognizer.
 */
object EngineRouting {

    /** Why an app's own speech recognition was passed over. */
    enum class NotUsable(val words: String) {
        REMOVED("was removed"),
        SWITCHED_OFF("is switched off"),
        NOT_SET_UP("is not set up"),
        NO_MODEL("has no model on the phone yet"),
    }

    /**
     * The speech recognition to use - null when none is chosen at all. [app] is the label of the
     * app whose own setting was asked: set when its own is used ([fromApp]) or passed over
     * ([passedOver], [ownName]).
     */
    data class Decision(
        val engine: EngineConfig?,
        val fromApp: Boolean = false,
        val app: String? = null,
        val passedOver: NotUsable? = null,
        val ownName: String? = null,
        /**
         * Decided by "recognize on this phone only" ([AmethystSettings.phoneOnly]): a model on
         * the phone hears the dictation, whatever is active or an app's own.
         */
        val phoneOnly: Boolean = false,
    ) {
        /** [phoneOnly] with no model on the phone ready ([phoneEngine]): nothing may hear the dictation, so it is refused, not sent anywhere. */
        val noPhoneModel: Boolean get() = phoneOnly && engine == null

        /**
         * The diagnostics line: which speech recognition, and whether the app's own setting
         * chose it or why it did not. [namesApps] false says "the app" for its label, for a log
         * a release build keeps. Null when there is none. Names and reasons only, no words.
         */
        fun line(namesApps: Boolean = true): String? {
            val name = engine?.displayName ?: return if (phoneOnly) "speech recognition on this phone only: no model on the phone yet" else null
            val whose = if (namesApps && app != null) "$app's" else "the app's"
            return when {
                fromApp -> "speech recognition $name, $whose own"
                passedOver != null -> {
                    val own = ownName?.let { " ($it)" }.orEmpty()
                    "speech recognition $name: $whose own$own ${passedOver.words}"
                }
                phoneOnly -> "speech recognition $name, on this phone only"
                else -> "speech recognition $name"
            }
        }
    }

    /**
     * Whether a model on the phone is downloaded among the configured speech recognitions:
     * what "recognize on this phone only" could recognize with, and what its switch needs
     * ([phoneEngine]).
     */
    fun anyPhoneModelReady(settings: AmethystSettings, modelReady: (EngineConfig) -> Boolean): Boolean =
        settings.engines.any { ReadyFallback.isLocal(it) && modelReady(it) }

    /**
     * The speech recognition while "recognize on this phone only" is on
     * ([AmethystSettings.phoneOnly]): the active one if it runs on a model on the phone - taken
     * as it is, as any default is - else the first configured one whose model is downloaded,
     * Parakeet before Whisper. Never a server nor Android's recognizer, whatever is active or an
     * app's own. Null when no model on the phone is ready: nothing hears the dictation then
     * ([Decision.noPhoneModel]).
     */
    fun phoneEngine(settings: AmethystSettings, modelReady: (EngineConfig) -> Boolean): EngineConfig? {
        settings.activeEngine?.takeIf(ReadyFallback::isLocal)?.let { return it }
        return settings.engines
            .filter(ReadyFallback::isLocal)
            .sortedBy { if (it.kind == EngineKind.LOCAL_SHERPA) 0 else 1 }
            .firstOrNull(modelReady)
    }

    /**
     * Why [engine] cannot hear a dictation now, or null when it can. [hasKey] says whether a key
     * is stored under an alias; [modelReady] whether a model on the phone is downloaded (true for
     * an engine elsewhere).
     */
    fun notUsable(
        engine: EngineConfig,
        hasKey: (String?) -> Boolean,
        modelReady: (EngineConfig) -> Boolean,
    ): NotUsable? = when {
        !engine.enabled -> NotUsable.SWITCHED_OFF
        !EngineConfigValidator.isReady(engine, engine.apiKeyAlias != null && hasKey(engine.apiKeyAlias)) -> NotUsable.NOT_SET_UP
        !modelReady(engine) -> NotUsable.NO_MODEL
        else -> null
    }

    /** The speech recognition for a dictation into [packageName] (null: no app known). */
    fun decide(
        settings: AmethystSettings,
        packageName: String?,
        hasKey: (String?) -> Boolean,
        modelReady: (EngineConfig) -> Boolean,
    ): Decision {
        if (settings.phoneOnly) return Decision(phoneEngine(settings, modelReady), phoneOnly = true)
        val default = settings.activeEngine
        val profile = AppProfiles.forPackage(settings.profiles, packageName) ?: return Decision(default)
        val own = profile.appEngine
        if (own.mode != AppEngineMode.ENGINE || own.engineId == null) return Decision(default)
        val engine = settings.engines.firstOrNull { it.id == own.engineId }
            ?: return Decision(default, app = profile.label, passedOver = NotUsable.REMOVED)
        val problem = notUsable(engine, hasKey, modelReady)
            ?: return Decision(engine, fromApp = true, app = profile.label)
        return Decision(default, app = profile.label, passedOver = problem, ownName = engine.displayName)
    }
}
