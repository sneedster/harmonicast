package io.github.sneedster.harmonicast


data class Song(
    val id: String,
    val title: String,
    /** Track artist used by all playback surfaces. */
    val artist: String,
    val album: String = "",
    val duration: Int = 0,
    val coverArt: String = "",
    val rating: Double? = null,
    val addedByEmail: String = "",
    val isManual: Boolean = true,
    val isRadio: Boolean = false,
    val year: Int? = null,
    val streamUri: String? = null,
    val artworkUri: String? = null,
    val viewCount: Int = 0,
    /** Plex lastViewedAt converted from epoch seconds; null means no known Plex play. */
    val lastPlayedAtMillis: Long? = null,
    /** Plex album organization; null identifies metadata saved before track-artist separation. */
    val albumArtist: String? = "",
    /** A track queued as part of a playlist, with lower priority than individual requests. */
    val isPlaylistTrack: Boolean = false,
    /** Only set when an album was queued in release order. */
    val albumSequenceId: String? = null,
    val origin: SongOrigin? = null,
)
data class NowPlaying(val song: Song? = null, val isPlaying: Boolean = false)
data class ArtistDiscovery(val name: String, val bio: String, val genres: List<String>, val similarArtists: List<String>, val albumName: String, val albumYear: Int?, val albumSummary: String, val artistArtworkUri: String? = null)
data class PlexConnection(val uri: String, val local: Boolean, val relay: Boolean)
data class PlexServer(
    val machineIdentifier: String,
    val name: String,
    val connections: List<PlexConnection> = emptyList(),
    val owned: Boolean = true,
    val accessToken: String? = null,
)
data class PlexLibrary(val key: String, val title: String, val uuid: String? = null)
data class PlexPlaylist(
    val id: String, val title: String, val trackCount: Int = 0, val smart: Boolean = false,
    val guid: String? = null, val durationMs: Long? = null, val addedAt: Long? = null,
)
data class LibraryArtistBrowse(val name: String, val songs: List<Song>)

class SharedPreferencesProfileStorage(
    private val prefs: android.content.SharedPreferences,
    context: android.content.Context? = null,
) : ProfileStorage {
    internal val smartOrders = SmartOrderStore(context?.let { java.io.File(it.noBackupFilesDir, "smart-orders") })
        .also { it.removeAbandoned(prefs.getString(SmartOrderStore.ORDER, null)) }
    override fun read(key: String) = prefs.getString(key, null)
    override fun updatePlayback(values: Map<String, String>) {
        val editor = prefs.edit()
        values.forEach { (key, value) -> editor.putString(key, value) }
        editor.apply()
    }
    override fun write(values: Map<String, String>) {
        val next = values[SmartOrderStore.ORDER]
        val old = next?.let { read(SmartOrderStore.ORDER) }
        val editor = prefs.edit()
        values.forEach { (key, value) -> editor.putString(key, value) }
        check(editor.commit()) { "Could not save home profile" }
        if (old != null && old != next) {
            (PlaylistPages.files(old) - PlaylistPages.files(next)).forEach(smartOrders::discard)
        }
    }
}

class AppStorage(prefs: android.content.SharedPreferences, context: android.content.Context? = null) {
    internal val offline = context?.let { OfflineStore(it.applicationContext) }
    val storage = SharedPreferencesProfileStorage(prefs, context)
    val profile = HomeProfileStore(storage)
}

data class LibraryLetter(val title: String, val offset: Int, val count: Int)

data class TrackSearchPage(val songs: List<Song>, val total: Int, val nextOffset: Int? = null)
