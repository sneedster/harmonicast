package io.github.sneedster.harmonicast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * A continuation belongs between two loaded parts of the queue. Its position
 * counts only collection tracks. Reordering a guest's lane or inserting a song
 * request therefore never changes which tracks belong before the continuation.
 */
internal data class PlaylistPageCursor(
    val order: String, val cursor: Int, val count: Int, val before: Int, val smart: Boolean,
    val beforeRequests: Boolean = false, val shuffled: Boolean = false,
) {
    val origin get() = playlistOrigin(smart, shuffled)

    init {
        require(order.isNotBlank() && order != SmartOrderStore.END)
        require(count in 1..ShuffleDeck.MAX_SIZE && cursor in 0 until count && before >= 0)
    }

    fun json() = JSONObject().put("order", order).put("cursor", cursor)
        .put("count", count).put("before", before).put("smart", smart)
        .apply {
            if (beforeRequests) put("beforeRequests", true)
            if (shuffled) put("shuffled", true)
        }
}

internal fun playlistOrigin(smart: Boolean, shuffled: Boolean) = when {
    smart -> SongOrigin.SMART_PLAYLIST
    shuffled -> SongOrigin.PLAYLIST_SHUFFLE
    else -> null
}

internal val Song.inCollection get() = isManual && !isIndividualRequest

internal data class PlaylistPages(
    val segments: List<PlaylistPageCursor> = emptyList(),
    val finite: Boolean = false,
    val incomplete: Boolean = false,
) {
    val pending: Int get() = segments.sumOf { it.count - it.cursor }
    val due: PlaylistPageCursor? get() = segments.firstOrNull()?.takeIf { it.before == 0 }

    /** Play next places a whole collection before the old queue. A later
     * individual request brings the request lanes back to the front. */
    fun dueBefore(head: Song?): PlaylistPageCursor? =
        due?.takeIf { it.beforeRequests || head?.isIndividualRequest != true }

    fun requestsFirst(): PlaylistPages =
        if (segments.none { it.beforeRequests }) this
        else copy(segments = segments.map { it.copy(beforeRequests = false) })

    fun encode(): String = when {
        segments.isEmpty() && !incomplete -> if (finite) SmartOrderStore.END else ""
        else -> JSONObject().put("finite", finite).put("incomplete", incomplete)
            .put("segments", JSONArray(segments.map { it.json() })).toString()
    }

    /** Add a collection before the current order or after all its remaining pages. */
    fun insert(next: Boolean, loaded: Int, existing: Int, more: PlaylistPageCursor?): PlaylistPages {
        val shifted = if (next) segments.map { it.copy(before = it.before + loaded) } else segments
        val extra = more?.copy(before = if (next) loaded else existing + loaded) ?: return copy(segments = shifted)
        return copy(segments = if (next) listOf(extra) + shifted else shifted + extra)
    }

    fun remove(tracks: List<Song>, index: Int): PlaylistPages {
        if (segments.isEmpty() || !tracks[index].inCollection) return this
        val position = tracks.subList(0, index).count { it.inCollection }
        return copy(segments = segments.map { if (it.before > position) it.copy(before = it.before - 1) else it })
    }

    /** The boundary counts collection tracks. A continuation from Play next
     * must land on the same side of existing requests as its first page. */
    fun boundary(tracks: List<Song>, page: PlaylistPageCursor): Int {
        var seen = 0
        for ((index, song) in tracks.withIndex()) {
            if (song.isIndividualRequest && !page.beforeRequests) continue
            if (seen >= page.before) return index
            if (song.inCollection) seen++
        }
        return tracks.size
    }

    fun breaks(tracks: List<Song>): Map<Int, Int> = segments.groupBy { boundary(tracks, it) }
        .mapValues { (_, pages) -> pages.sumOf { page -> page.count - page.cursor } }

    fun advance(batch: SmartBatch): PlaylistPages {
        val head = segments.first()
        require(batch.cursor in (head.cursor + 1)..head.count && batch.finished == (batch.cursor == head.count))
        val next = if (batch.finished) null else head.copy(cursor = batch.cursor, before = head.before + batch.songs.size)
        val later = segments.drop(1).map { it.copy(before = it.before + batch.songs.size) }
        return copy(segments = listOfNotNull(next) + later)
    }

    companion object {
        fun decode(value: String?): PlaylistPages {
            if (value.isNullOrEmpty() || value == SmartOrderStore.END) return PlaylistPages(finite = value == SmartOrderStore.END)
            val root = JSONObject(value)
            val data = root.getJSONArray("segments")
            val segments = List(data.length()) { i ->
                val row = data.getJSONObject(i)
                PlaylistPageCursor(row.getString("order"), row.getInt("cursor"),
                    row.getInt("count"), row.getInt("before"), row.getBoolean("smart"), row.optBoolean("beforeRequests"),
                    row.optBoolean("shuffled"))
            }
            require(segments.zipWithNext().all { (a, b) -> a.before <= b.before })
            return PlaylistPages(segments, root.getBoolean("finite"), root.optBoolean("incomplete"))
        }

        fun read(storage: ProfileStorage): PlaylistPages {
            val value = storage.read(SmartOrderStore.ORDER)
            return try { decode(value) } catch (_: Exception) {
                // Keep already loaded tracks and requests. An unreadable
                // continuation never authorizes an automatic replacement mix.
                PlaylistPages(finite = true, incomplete = true)
            }
        }
        fun files(value: String?): Set<String> {
            if (value?.startsWith("file-") == true) return setOf(value)
            return runCatching { decode(value).segments.mapNotNull { it.order.takeIf { id -> id.startsWith("file-") } }.toSet() }
                .getOrDefault(emptySet())
        }
    }
}

/** Get a compact, fixed order, keeping duplicate occurrences in regular playlists. */
internal suspend fun LocalPlexClient.playlistOrder(source: PersonalPlexSource, id: String, shuffle: Boolean,
    start: PlaylistStart? = null, minimum: MinimumRating = if (shuffle) MinimumRating() else MinimumRating.OFF,
    progress: (Int, Int) -> Unit): List<Long> {
    val key = playlistKey(source, id)
    val keys = mutableListOf<Long>()
    val base = start?.position ?: 0
    require(base in 0..ShuffleDeck.MAX_SIZE)
    var offset = base
    var total: Int? = null
    while (true) {
        currentCoroutineContext().ensureActive()
        val (count, size) = withContext(Dispatchers.IO) {
            val page = serverContainer(source.baseUrl, source.token,
                "/playlists/$key/items?X-Plex-Container-Start=$offset&X-Plex-Container-Size=1000$ID_PROJECTION")
            check(page.optInt("offset", offset) == offset) { "Plex returned a different playlist page" }
            val rows = page.optJSONArray("Metadata")
            val raw = rows?.length() ?: 0
            val size = page.optInt("totalSize", if (raw < 1000) offset + raw else -1)
            check(size in 0..ShuffleDeck.MAX_SIZE && (total == null || size == total) && raw <= size - offset &&
                (raw > 0 || offset == size)) { "The playlist changed. Try again." }
            if (start != null && offset == base) {
                val row = rows?.optJSONObject(0) ?: throw PlaylistChanged()
                val songId = "plex:${encode(source.machineIdentifier)}:${row.optString("ratingKey")}"
                if (songId != start.songId || row.optString("librarySectionID", source.libraryKey) != source.libraryKey ||
                    start.itemId != null && row.optLong("playlistItemID") != start.itemId) throw PlaylistChanged()
            }
            for (i in 0 until raw) {
                val row = rows?.optJSONObject(i) ?: continue
                if (row.optString("type") != "track" && row.optInt("type") != 10) continue
                if (row.optString("librarySectionID", source.libraryKey) != source.libraryKey) continue
                val requested = start != null && offset == base && i == 0
                if (!requested && !minimum.accepts(row.trackRating())) continue
                row.optString("ratingKey").toLongOrNull()?.takeIf { it > 0 }?.let(keys::add)
            }
            raw to size
        }
        offset += count
        total = size
        progress(offset - base, size - base)
        if (offset >= size) break
    }
    return withContext(Dispatchers.Default) { if (shuffle) keys.shuffled() else keys }
}
