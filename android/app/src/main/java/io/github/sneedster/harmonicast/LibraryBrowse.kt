package io.github.sneedster.harmonicast

/** Collection metadata stays in-process; never exposed through the guest room router. */
enum class BrowseKind(val plexType: Int, val label: String) { ALBUMS(9, "Albums"), ARTISTS(8, "Artists") }
enum class BrowseOrder(val plexSort: String, val label: String) {
    RECENT("addedAt:desc", "Recently added"), TITLE("titleSort:asc", "A–Z"), REVERSE_TITLE("titleSort:desc", "Z–A"), PLAYED("lastViewedAt:desc", "Recently played")
}
data class LibraryEntry(val id: String, val title: String, val subtitle: String, val artwork: String?, val kind: BrowseKind, val year: Int? = null, val summary: String = "")
data class LibraryPage(val entries: List<LibraryEntry>, val nextOffset: Int?, val total: Int? = null)

/** Raw position and expected occurrence guard a Play from here against stale pages. */
data class PlaylistStart(val position: Int, val songId: String, val itemId: Long? = null)

/** Offset counts raw Plex entries, including unplayable entries and repeated tracks. */
data class PlaylistTrackPage(val tracks: List<Song>, val nextOffset: Int?,
    val occurrences: List<PlaylistOccurrence?> = List(tracks.size) { null }, val total: Int? = null,
    val positions: List<Int> = tracks.indices.toList())

internal fun List<Song>.albumSelection(id: String, shuffle: Boolean): List<Song> {
    val playable = filter { it.streamUri != null }
    return if (shuffle) playable.shuffled().map { it.copy(origin = SongOrigin.ALBUM_SHUFFLE, albumSequenceId = null) }
    else playable.map { it.copy(albumSequenceId = id) }
}
