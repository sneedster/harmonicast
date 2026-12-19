package io.github.sneedster.harmonicast

import org.json.JSONArray
import java.util.IdentityHashMap
import java.util.UUID

/**
 * A track can be in the queue twice. Its Plex ID, value equality and present
 * index are all ambiguous after a request or a removal. Keep one opaque ID
 * per occurrence in the local queue only. The car can return it verbatim.
 */
class QueueView internal constructor(
    val songs: List<Song>,
    private val tokens: List<String> = songs.indices.map { "initial-$it" },
) {
    fun rowId(index: Int) = PREFIX + tokens[index]
    fun indexOfRow(id: String): Int? = if (!id.startsWith(PREFIX)) null else
        tokens.indexOf(id.removePrefix(PREFIX)).takeIf { it >= 0 }

    /** A rating edit changes metadata, never the identity or order of a row. */
    internal fun withRating(id: String, rating: Double): String? {
        if (songs.none { it.id == id && it.rating != rating }) return null
        val rows = JSONArray()
        songs.forEachIndexed { index, song ->
            val updated = if (song.id == id) song.copy(rating = rating) else song
            rows.put(encodeSong(updated).put(ROW, tokens[index]))
        }
        return rows.toString()
    }

    /** Queue edits retain existing Song objects. A newly added occurrence,
     * even a copy with identical metadata, receives a different identifier. */
    internal fun encode(next: List<Song>): String {
        val existing = IdentityHashMap<Song, String>()
        songs.forEachIndexed { index, track -> existing[track] = tokens[index] }
        val rows = JSONArray()
        next.forEach { track ->
            val token = existing.remove(track) ?: UUID.randomUUID().toString()
            rows.put(encodeSong(track).put(ROW, token))
        }
        return rows.toString()
    }

    companion object {
        const val PREFIX = "harmonicast:queued:"
        private const val ROW = "queueEntry"
        private val valid = Regex("initial-[0-9]+|[a-f0-9-]{36}")

        internal fun decode(raw: String): QueueView {
            val rows = JSONArray(raw)
            val seen = mutableSetOf<String>()
            val tokens = List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                // Old installations stored automatic rows without provenance.
                if (!row.has("isManual")) row.put("isManual", false)
                val token = row.optString(ROW).ifBlank { "initial-$index" }
                if (valid.matches(token) && seen.add(token)) token else UUID.randomUUID().toString()
            }
            return QueueView(decodeSongs(rows), tokens)
        }
    }
}
