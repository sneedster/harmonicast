package io.github.sneedster.harmonicast

import org.json.JSONObject
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/** Step indices are persisted; coefficients remain an implementation detail. */
internal data class MusicTuning(
    val completion: Int = 2,
    val repeat: Int = 2,
    val selection: Int = 2,
) {
    val completionMultiplier get() = completion.coerceIn(0, 4) * 0.5
    val repeatMultiplier get() = repeat.coerceIn(0, 4) * 0.5
    val selectionExponent get() = selection.coerceIn(0, 4) * 0.8
    val defaultRatings get() = completion == 2 && repeat == 2
    fun resetRatings() = copy(completion = 2, repeat = 2)

    fun encode(): String {
        require(listOf(completion, repeat, selection).all { it in 0..4 })
        return JSONObject().put("completion", completion).put("repeat", repeat).put("selection", selection).toString()
    }

    fun ratingAfterCompletion(rating: Double?, viewCount: Int): Double {
        val starting = (rating ?: 5.0).coerceIn(0.0, 10.0)
        val boost = (0.5 * completionMultiplier * (1 + repeatMultiplier * ln(viewCount.coerceAtLeast(0) + 1.0))).roundToInt()
        if (boost == 0) return starting
        return ((starting * 10).toInt() + boost).coerceAtMost(100) / 10.0
    }
}

internal class MusicTuningStore(private val storage: ProfileStorage) {
    fun read(): MusicTuning {
        val json = storage.read(KEY)?.let { runCatching { JSONObject(it) }.getOrNull() }
        fun step(name: String): Int = (json?.opt(name) as? Number)?.let {
            it.toInt().takeIf { value -> value in 0..4 && value.toDouble() == it.toDouble() }
        } ?: 2
        // Older profiles also stored a skip penalty. Ignore it even if it was enabled.
        return MusicTuning(completion = step("completion"), repeat = step("repeat"), selection = step("selection"))
    }

    fun write(value: MusicTuning) {
        storage.write(mapOf(KEY to value.encode()))
    }

    companion object { const val KEY = "local.musicTuning" }
}

internal fun selectionWeight(rating: Double?, tuning: MusicTuning): Double =
    (rating ?: 5.0).coerceAtLeast(0.1).pow(tuning.selectionExponent)
