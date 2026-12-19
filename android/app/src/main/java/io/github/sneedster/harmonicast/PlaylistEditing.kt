package io.github.sneedster.harmonicast

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** A track's library ID repeats. Only the playlist occurrence identifies the copy to edit. */
data class PlaylistOccurrence(val itemId: Long, val songId: String, val position: Int)

sealed interface PlaylistEdit {
    data class Create(val title: String, val songId: String) : PlaylistEdit
    sealed interface Existing : PlaylistEdit { val list: PlexPlaylist }
    data class Rename(override val list: PlexPlaylist, val title: String) : Existing
    data class Append(override val list: PlexPlaylist, val songId: String) : Existing
    data class Remove(override val list: PlexPlaylist, val entry: PlaylistOccurrence) : Existing
    data class Move(override val list: PlexPlaylist, val entry: PlaylistOccurrence, val neighbor: PlaylistOccurrence) : Existing
}

internal class PlaylistChanged : IllegalStateException("This playlist has changed. Refresh and try again.")

internal fun playlistKey(source: PersonalPlexSource, id: String): String {
    val prefix = "plex-playlist:${encode(source.machineIdentifier)}:"
    require(id.startsWith(prefix)) { "Plex playlist belongs to another server" }
    return id.removePrefix(prefix).takeIf { it.toLongOrNull()?.let { n -> n > 0 } == true && it.all(Char::isDigit) }
        ?: throw IllegalArgumentException("Invalid Plex playlist id")
}

internal fun JSONObject.playlist(source: PersonalPlexSource): PlexPlaylist? {
    val key = optString("ratingKey")
    val title = optString("title")
    if (!key.matches(Regex("[0-9]+")) || title.isBlank() || optString("playlistType", "audio") != "audio") return null
    // Some servers report a different updatedAt when reading the index and
    // the individual playlist. Never treat that value as an edit revision.
    // Compare the playlist identity and content fields, then check the actual
    // row IDs at the requested positions before a move or removal.
    return PlexPlaylist("plex-playlist:${encode(source.machineIdentifier)}:$key", title, optInt("leafCount"),
        smart = optBoolean("smart") || optInt("smart") == 1,
        guid = optString("guid").takeUnless { isNull("guid") || it.isBlank() },
        durationMs = optLong("duration", -1).takeIf { it >= 0 },
        addedAt = optLong("addedAt").takeIf { it > 0 })
}

internal fun JSONObject.occurrence(source: PersonalPlexSource, position: Int): PlaylistOccurrence? {
    val itemId = optLong("playlistItemID", -1)
    val song = optString("ratingKey")
    if (optString("librarySectionID") != source.libraryKey || itemId <= 0 || !song.matches(Regex("[0-9]+")) ||
        (optString("type") != "track" && optInt("type") != 10)) return null
    return PlaylistOccurrence(itemId, "plex:${encode(source.machineIdentifier)}:$song", position)
}

/**
 * No playlist deletion, metadata deletion or bulk replacement. Re-read the
 * destination and the relevant positions before issuing exactly one edit.
 * The authority check runs again after every potentially slow server lookup.
 */
internal class PlaylistEditor(
    private val source: PersonalPlexSource,
    private val storage: ProfileStorage,
    private val client: LocalPlexClient,
    private val write: suspend (String, String) -> String,
) {
    private fun requireOwner() {
        val active = HomeProfileStore(storage).personalSource
        check(active == source && PlexAccessPolicy.forSource(active).canWriteToPlex) { "Select your own Plex server to edit playlists" }
    }

    private suspend fun read(path: String): JSONObject {
        requireOwner()
        return client.serverContainer(source.baseUrl, source.token, path).also { requireOwner() }
    }

    private suspend fun send(method: String, path: String): String {
        currentCoroutineContext().ensureActive()
        requireOwner()
        return write(method, path).also { requireOwner() }
    }

    private fun encodedTitle(name: String): String {
        val clean = name.trim()
        require(clean.isNotEmpty() && clean.length <= 128 && clean.none(Char::isISOControl)) { "Check the playlist name" }
        return encode(clean)
    }

    private suspend fun encodedTrack(songId: String): String {
        require(source.machineIdentifier.matches(Regex("[A-Za-z0-9._-]+"))) { "Invalid server ID" }
        requireOwner()
        val track = client.track(source, songId)
        check(track?.id == songId && track.streamUri != null) { "Select a playable song in this library" }
        val key = songId.substringAfterLast(':')
        return encode("server://${source.machineIdentifier}/com.plexapp.plugins.library/library/metadata/$key")
    }

    private suspend fun verify(path: String, target: PlexPlaylist) {
        val row = read(path).optJSONArray("Metadata")?.optJSONObject(0) ?: throw PlaylistChanged()
        if (row.optString("playlistType") != "audio" || row.optString("smart") !in setOf("false", "0") ||
            row.playlist(source) != target) throw PlaylistChanged()
    }

    /** Return the occurrence to follow, or null for a move to the beginning. */
    private suspend fun anchor(path: String, entry: PlaylistOccurrence, neighbor: PlaylistOccurrence?): Long? {
        require(entry.position >= 0 && entry.itemId > 0)
        val up = neighbor != null && neighbor.position < entry.position
        if (neighbor != null) require(neighbor.itemId > 0 && neighbor.itemId != entry.itemId &&
            neighbor.position >= 0 && kotlin.math.abs(neighbor.position - entry.position) == 1)
        val start = if (up) maxOf(entry.position - 2, 0) else entry.position
        val end = if (neighbor == null || up) entry.position else neighbor.position
        val response = read("$path/items?X-Plex-Container-Start=$start&X-Plex-Container-Size=${end - start + 1}")
        if (response.optInt("offset", start) != start) throw PlaylistChanged()
        val rows = response.optJSONArray("Metadata") ?: throw PlaylistChanged()
        fun item(position: Int) = rows.optJSONObject(position - start)?.occurrence(source, position)
            ?: throw PlaylistChanged()
        if (item(entry.position) != entry) throw PlaylistChanged()
        if (neighbor == null) return null
        if (item(neighbor.position) != neighbor) throw PlaylistChanged()
        if (!up) return neighbor.itemId
        return if (neighbor.position == 0) null else item(neighbor.position - 1).itemId
    }

    /** Returns a newly created playlist's ID when supplied by Plex. */
    suspend fun edit(action: PlaylistEdit): String? = mutex.withLock {
        requireOwner()
        when (action) {
            is PlaylistEdit.Create -> {
                val name = encodedTitle(action.title)
                val track = encodedTrack(action.songId)
                val response = send("POST", "/playlists?type=audio&smart=0&title=$name&uri=$track")
                runCatching { JSONObject(response).getJSONObject("MediaContainer").getJSONArray("Metadata")
                    .getJSONObject(0).playlist(source)?.id }.getOrNull()
            }
            is PlaylistEdit.Existing -> {
                require(!action.list.smart) { "Smart Plex playlists are read-only" }
                val path = "/playlists/${playlistKey(source, action.list.id)}"
                verify(path, action.list)
                when (action) {
                    is PlaylistEdit.Append -> send("PUT", "$path/items?uri=${encodedTrack(action.songId)}")
                    is PlaylistEdit.Rename -> send("PUT", "$path?title=${encodedTitle(action.title)}")
                    is PlaylistEdit.Remove -> {
                        anchor(path, action.entry, null)
                        send("DELETE", "$path/items/${action.entry.itemId}")
                    }
                    is PlaylistEdit.Move -> {
                        val after = anchor(path, action.entry, action.neighbor)
                        val suffix = after?.let { "?after=$it" }.orEmpty()
                        send("PUT", "$path/items/${action.entry.itemId}/move$suffix")
                    }
                }
                action.list.id
            }
        }
    }

    companion object { private val mutex = Mutex() }
}
