package io.github.sneedster.harmonicast

import org.json.JSONObject

/** A listening preference, independent of permission to write ratings to Plex.
 * Store half points on Plex's ten-point scale. Step zero disables the filter. */
internal data class MinimumRating(val step: Int = 2) {
    init { require(step in 0..20) }

    val value = step / 2.0
    val label get() = LABELS[step]

    fun accepts(rating: Double?) = rating == null || rating >= value

    // Generated collections use the manual queue lane to preserve their order.
    // A specific requested track, ordered album or ordinary playlist stays intact.
    fun allowsQueued(song: Song) = !song.isAutomaticPick || accepts(song.rating)

    fun save(storage: ProfileStorage) {
        storage.write(mapOf(KEY to step.toString(), ReplayWindow.STATUS_KEY to ""))
    }

    companion object {
        const val KEY = "local.minimumRatingHalfPoints"
        val OFF = MinimumRating(0)
        val LABELS = (0..20).map { if (it == 0) "Off" else "${it / 2.0} / 10" }

        fun read(storage: ProfileStorage) = storage.read(KEY)?.toIntOrNull()
            ?.takeIf { it in LABELS.indices }?.let(::MinimumRating) ?: MinimumRating()
    }
}

internal val Song.isAutomaticPick: Boolean get() =
    !isManual || isRadio || (isPlaylistTrack && origin?.generated == true)

/** Missing/cleared Plex user ratings are unrated. An actual zero is a rating. */
internal fun JSONObject.trackRating(key: String = "userRating"): Double? =
    optDouble(key).takeIf { it.isFinite() && it >= 0.0 }?.coerceAtMost(10.0)
