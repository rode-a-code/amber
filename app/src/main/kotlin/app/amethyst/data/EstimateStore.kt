package app.amethyst.data

import android.content.Context
import app.amethyst.core.engine.RecognitionEstimate

/**
 * Persists what [RecognitionEstimate] learned - how long recognition, upload and cleanup take
 * per engine and model on this phone - so the progress ring is right from the first dictation
 * after a restart. [RecognitionEstimate.snapshot] and [RecognitionEstimate.restore] own the
 * string form: engine and model ids, never text or audio.
 */
class EstimateStore(context: Context) {

    private val prefs = context.getSharedPreferences("amethyst_estimates", Context.MODE_PRIVATE)

    fun load(): Map<String, String> =
        prefs.all.mapNotNull { (key, raw) -> (raw as? String)?.let { key to it } }.toMap()

    fun save(values: Map<String, String>) {
        prefs.edit().clear().apply {
            values.forEach { (key, value) -> putString(key, value) }
        }.apply()
    }
}
