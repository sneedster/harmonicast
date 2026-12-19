package io.github.sneedster.harmonicast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile

/**
 * A smart list changes as songs are played. Snapshot only numeric IDs at
 * launch so a shrinking 'unplayed' filter cannot shift later pages underneath
 * the listener. Larger snapshots stay out of the frequently written preferences.
 */
internal class SmartOrderStore(private val directory: File?) {
    /** Called by the first app storage instance in this process. An order
     * file is created before its preference commit, so a process death can
     * leave an unreferenced snapshot. Never sweep a second live writer. */
    fun removeAbandoned(saved: String?) {
        val dir = directory ?: return
        synchronized(opened) {
            if (!opened.add(dir.absolutePath)) return
            dir.listFiles()?.forEach { file ->
                if (file.isFile && FILE_NAME.matches(file.name) && saved?.contains(file.name) != true)
                    file.delete()
            }
        }
    }

    fun create(ids: List<Long>): String {
        require(ids.all { it > 0 })
        if (ids.isEmpty()) return END
        if (directory == null || ids.size <= BATCH_SIZE) return ids.joinToString(",")
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory) { "Could not store playlist order" }
        val token = "file-" + java.util.UUID.randomUUID()
        val target = file(token)
        try {
            DataOutputStream(target.outputStream().buffered()).use { out -> ids.forEach(out::writeLong) }
        } catch (e: Exception) {
            target.delete()
            throw e
        }
        return token
    }

    fun batch(token: String, offset: Int, expected: Int? = null): List<Long> {
        require(offset >= 0)
        if (token == END) return emptyList()
        if (!token.startsWith("file-")) {
            val ids = token.split(',')
            if (expected != null && ids.size != expected) throw MissingPlaylistOrder()
            return ids.drop(offset).take(BATCH_SIZE).map {
                it.toLongOrNull()?.takeIf { key -> key > 0 } ?: throw MissingPlaylistOrder()
            }
        }
        if (directory == null || !FILE_NAME.matches(token)) throw MissingPlaylistOrder()
        val path = file(token)
        if (!path.isFile) throw MissingPlaylistOrder()
        return RandomAccessFile(path, "r").use { input ->
            val size = input.length()
            if (size % 8 != 0L || offset > size / 8 || (expected != null && expected * 8L != size))
                throw MissingPlaylistOrder()
            input.seek(offset * 8L)
            List(minOf(BATCH_SIZE.toLong(), size / 8 - offset).toInt()) {
                input.readLong().takeIf { it > 0 } ?: throw MissingPlaylistOrder()
            }
        }
    }

    fun discard(token: String?) {
        if (token != null && token.startsWith("file-")) runCatching { file(token).delete() }
    }

    private fun file(token: String): File {
        require(FILE_NAME.matches(token))
        return File(checkNotNull(directory), token)
    }

    companion object {
        private val opened = mutableSetOf<String>()
        private val FILE_NAME = Regex("file-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        const val ORDER = "local.smartOrder"
        const val END = "finished"
        const val BATCH_SIZE = 40
    }
}

internal class MissingPlaylistOrder : IllegalStateException("Saved playlist order is unavailable. Open the playlist again.")

internal data class SmartBatch(val songs: List<Song>, val cursor: Int, val finished: Boolean)

internal suspend fun LocalPlexClient.smartBatch(source: PersonalPlexSource, store: SmartOrderStore,
    order: String, offset: Int, count: Int, origin: SongOrigin?, minimum: MinimumRating,
    requestedId: String? = null): SmartBatch = withContext(Dispatchers.IO) {
    var position = offset
    val songs = mutableListOf<Song>()
    while (position < count && songs.isEmpty()) {
        currentCoroutineContext().ensureActive()
        val keys = store.batch(order, position, count)
        check(keys.isNotEmpty() && keys.size <= count - position) { "The playlist order has changed. Open the playlist again." }
        val response = try {
            serverContainer(source.baseUrl, source.token, "/library/metadata/${keys.distinct().joinToString(",")}")
        } catch (e: PlexRequestFailure) {
            // PMS omits missing IDs in a mixed response, but replies 404
            // when none survive. Other failures must preserve this cursor.
            if (e.status != 404 && e.status != 410) throw e
            position += keys.size
            continue
        }
        val rows = response.optJSONArray("Metadata")
        val byKey = (0 until (rows?.length() ?: 0)).mapNotNull { rows?.optJSONObject(it) }
            .filter { it.optString("type") == "track" || it.optInt("type") == 10 }
            .filter { it.optString("librarySectionID", response.optString("librarySectionID")) == source.libraryKey }
            .associateBy { it.optLong("ratingKey") }
        // The server can return these in a different order or omit a deleted track.
        for ((index, key) in keys.withIndex()) {
            val song = byKey[key]?.let { mapSong(source, it) } ?: continue
            if (song.streamUri == null) continue
            val requested = position == 0 && index == 0 && song.id == requestedId
            if (origin != null && !requested && !minimum.accepts(song.rating)) continue
            songs += song.copy(isManual = true, isPlaylistTrack = true, origin = if (requested) null else origin)
        }
        position += keys.size
    }
    SmartBatch(songs, position, position >= count)
}

internal suspend fun LocalPlexClient.smartTags(source: PersonalPlexSource, type: SmartTag): List<LibraryTag> {
    val rows = serverContainer(source.baseUrl, source.token,
        "/library/sections/${source.libraryKey}/${type.field.substringAfter('.')}?type=${type.type}").optJSONArray("Directory")
        ?: return emptyList()
    return (0 until rows.length()).mapNotNull { i ->
        val row = rows.optJSONObject(i) ?: return@mapNotNull null
        val id = row.optString("key").takeIf { it.matches(Regex("[0-9]+")) } ?: return@mapNotNull null
        val title = row.optString("title").trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        LibraryTag(id, title)
    }.distinctBy { it.id }.sortedBy { it.name.lowercase() }
}

internal const val ID_PROJECTION = "&excludeElements=Media,Image,Genre,Mood,Collection,Guid,Role,Label,Style" +
    "&excludeFields=addedAt,art,duration,grandparentArt,grandparentGuid,grandparentKey,grandparentRatingKey," +
    "grandparentThumb,grandparentTitle,guid,index,key,musicAnalysisVersion,parentGuid,parentIndex,parentKey," +
    "parentRatingKey,parentStudio,parentThumb,parentTitle,parentYear,ratingCount,summary,thumb,title,updatedAt," +
    "viewCount,lastViewedAt,lastRatedAt,skipCount,lastSkippedAt,originalTitle,year,mediaCount,mediaCountOptimized"

private data class SmartRows(val records: List<JSONObject>, val total: Int, val next: Int?)

private suspend fun LocalPlexClient.filtered(source: PersonalPlexSource, rules: SmartRules, offset: Int, idsOnly: Boolean): SmartRows {
    require(offset >= 0)
    val size = if (idsOnly) 1000 else 60
    val query = rules.path(source.libraryKey) + "&X-Plex-Container-Start=$offset&X-Plex-Container-Size=$size" +
        if (idsOnly) ID_PROJECTION else ""
    val page = serverContainer(source.baseUrl, source.token, query)
    require(page.optInt("offset", offset) == offset) { "Plex returned a different playlist page" }
    require(page.optString("librarySectionID", source.libraryKey) == source.libraryKey) { "Plex library changed" }
    val rows = page.optJSONArray("Metadata")
    val rawCount = rows?.length() ?: 0
    val cursor = Math.addExact(offset, rawCount)
    val total = page.optInt("totalSize", if (rawCount < size) cursor else -1)
    require(total >= cursor && (cursor >= total || rawCount > 0)) { "Plex did not return a complete playlist page" }
    val records = (0 until rawCount).mapNotNull { rows?.optJSONObject(it) }.filter { row ->
        (row.optString("type") == "track" || row.optInt("type") == 10) &&
            row.optString("librarySectionID", source.libraryKey) == source.libraryKey
    }
    return SmartRows(records, total, cursor.takeIf { it < total })
}

internal suspend fun LocalPlexClient.smartPage(source: PersonalPlexSource, rules: SmartRules, offset: Int): TrackSearchPage =
    withContext(Dispatchers.IO) {
        val page = filtered(source, rules, offset, idsOnly = false)
        val tracks = page.records.mapNotNull { mapSong(source, it) }.filter { it.streamUri != null }
        TrackSearchPage(tracks, page.total, page.next)
    }

/** Sort once by the chosen stable library order. Shuffle locally after all pages
 * have arrived. Paging a random Plex sort can repeat or omit entire groups. */
internal suspend fun LocalPlexClient.smartKeys(source: PersonalPlexSource, rules: SmartRules, shuffle: Boolean,
    minimum: MinimumRating = MinimumRating(), requestedId: String? = null, progress: (Int, Int) -> Unit): List<Long> {
    var offset = 0
    var count: Int? = null
    val keys = linkedSetOf<Long>()
    while (true) {
        currentCoroutineContext().ensureActive()
        val page = withContext(Dispatchers.IO) { filtered(source, rules, offset, idsOnly = true) }
        check(count == null || page.total == count) { "The library changed. Run the playlist again." }
        count = page.total
        page.records.mapNotNullTo(keys) { row ->
            val key = row.optString("ratingKey").toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNullTo null
            key.takeIf { minimum.accepts(row.trackRating()) || requestedId == "plex:${encode(source.machineIdentifier)}:$key" }
        }
        progress(page.next ?: page.total, page.total)
        offset = page.next ?: break
    }
    return withContext(Dispatchers.Default) { if (shuffle) keys.shuffled() else keys.toList() }
}
