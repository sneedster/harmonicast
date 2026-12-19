package io.github.sneedster.harmonicast

/** The destination is a specific queued occurrence, even when the same
 * recording occurs twice. Both endpoints already belong to playback. */
internal data class QueueJourney(val from: Song, val to: Song, val rowId: String) {
    fun matches(other: QueueJourney?) =
        other != null && other.rowId == rowId && other.from.id == from.id && other.to.id == to.id

    /** Omit any intermediates that are already waiting. Keep the two
     * endpoints in the preview so the route remains easy to understand. */
    fun preview(path: List<Song>, waiting: List<Song>): List<Song> {
        if (path.size < 3 || path.first().id != from.id || path.last().id != to.id) return emptyList()
        val seen = waiting.mapTo(mutableSetOf(from.id, to.id)) { it.id }
        val middle = path.subList(1, path.lastIndex).filter { !it.streamUri.isNullOrBlank() && seen.add(it.id) }
        return if (middle.isEmpty()) emptyList() else listOf(path.first()) + middle + path.last()
    }
}

/** A connection must never delay an individual request, divide a continuous
 * album or insert extra songs into an earlier connection. */
internal fun QueueView.journeyAfter(current: Song?): QueueJourney? {
    if (current == null) return null
    val next = songs.firstOrNull() ?: return null
    if (current.id == next.id || next.isIndividualRequest || next.origin == SongOrigin.JOURNEY ||
        (current.albumSequenceId != null && current.albumSequenceId == next.albumSequenceId)) return null
    return QueueJourney(current, next, rowId(0))
}
