package io.github.sneedster.harmonicast

/** In-process contracts. Remote transport and JSON belong in adapters, not callers. */
interface MusicLibrary {
    suspend fun randomTracks(limit: Int = 100): List<Song> = emptyList()
    suspend fun recentTracks(): List<Song> = emptyList()
    suspend fun recentlyPlayedTracks(limit: Int = 20): List<Song> = emptyList()
    suspend fun mixPreview(mode: MixDiscovery): List<Song> = emptyList()
    suspend fun letterIndex(kind: BrowseKind): List<LibraryLetter> = emptyList()
    suspend fun browse(kind: BrowseKind, order: BrowseOrder, offset: Int = 0, parent: String? = null, query: String = ""): LibraryPage = LibraryPage(emptyList(), null)
    suspend fun albumTracks(id: String): List<Song> = emptyList()
    suspend fun searchPage(query: String, offset: Int, limit: Int): TrackSearchPage {
        val songs = search(query)
        return TrackSearchPage(songs.drop(offset).take(limit), songs.size, (offset + limit).takeIf { it < songs.size })
    }
    /** Indexed, paged title search for a personal screen, independent of voice results. */
    suspend fun findTracks(query: String, offset: Int = 0): TrackSearchPage = searchPage(query, offset, 40)
    suspend fun search(query: String): List<Song>
    suspend fun searchForBrowsing(query: String): List<Song> = search(query)
    /** Album-title matches plus releases by matching artists, with shared albums deduplicated. */
    suspend fun searchAlbums(query: String): List<LibraryEntry> {
        val albums = browse(BrowseKind.ALBUMS, BrowseOrder.TITLE, query = query).entries.toMutableList()
        val artists = browse(BrowseKind.ARTISTS, BrowseOrder.TITLE, query = query).entries
        for (artist in artists) {
            var offset = 0
            do {
                val page = browse(BrowseKind.ALBUMS, BrowseOrder.TITLE, offset = offset, parent = artist.id)
                albums += page.entries
                val next = page.nextOffset ?: break
                if (next <= offset) break
                offset = next
            } while (true)
        }
        return albums.distinctBy { it.id }.sortedWith(compareBy<LibraryEntry> { it.year?.takeIf { y -> y > 0 } ?: Int.MAX_VALUE }.thenBy { it.title.lowercase() })
    }
    suspend fun track(id: String): Song?
    suspend fun artistMix(artists: List<LibraryEntry>, count: Int, includeRecent: Boolean = false,
        perArtist: Int? = null): ArtistMix = ArtistMix(emptyList())
    suspend fun albumMix(albums: List<LibraryEntry>, count: Int, includeRecent: Boolean = false,
        perAlbum: Int? = null): ArtistMix = ArtistMix(emptyList())
    suspend fun sonicJourney(from: Song, to: Song): List<Song> = emptyList()
    suspend fun artist(query: String): LibraryArtistBrowse?
    suspend fun discovery(song: Song): ArtistDiscovery
    suspend fun scanShuffle(progress: (Int, Int) -> Unit): ShuffleReport = error("Library scan is unavailable")
    suspend fun smartPage(rules: SmartRules, offset: Int): TrackSearchPage = TrackSearchPage(emptyList(), 0)
    suspend fun smartTags(tag: SmartTag): List<LibraryTag> = emptyList()
    suspend fun playlists(): List<PlexPlaylist> = emptyList()
    suspend fun playlistTracks(id: String): List<Song> = emptyList()
    suspend fun playlistPage(id: String, offset: Int = 0): PlaylistTrackPage = PlaylistTrackPage(emptyList(), null)
    suspend fun editPlaylist(action: PlaylistEdit): String? = error("Plex playlist editing is unavailable")
    fun streamUrl(song: Song): String
    fun artworkUrl(song: Song): String?
}

interface MusicQueue {
    suspend fun songs(): List<Song>
    suspend fun view(): QueueView = QueueView(songs())
    suspend fun dequeue(): QueueSelection
    suspend fun add(song: Song)
    suspend fun addOnce(requestId: String, song: Song) = add(song)
    suspend fun addGuest(song: Song, pending: () -> Int = { 0 }) {
        if (songs().count { it.isManual && it.addedByEmail == song.addedByEmail } + pending() >= 5)
            throw AcquisitionFailure(429, "You already have 5 songs queued or being acquired")
        add(song)
    }
    suspend fun addAll(songs: List<Song>, next: Boolean = false) {
        songs.forEach { add(it) }
    }
    suspend fun remove(id: String)
    /** A stale tap must not remove a different occurrence of the same song. */
    suspend fun removeAt(index: Int, expected: Song, rowId: String? = null): Boolean = false
    suspend fun clear()
    suspend fun replace(songs: List<Song>, offline: Boolean = false) {
        clear()
        addAll(songs)
    }
    /** Install an explicit selection, keeping individual requests ahead of the remainder. */
    suspend fun startSelection(songs: List<Song>, continueFromId: String? = null) = replace(songs)
    /** Insert only the intermediate songs of a preview before the same queue row. */
    suspend fun connectNext(destinationRow: String, path: List<Song>): Boolean = false
    suspend fun loadPlaylist(id: String, action: PlaylistAction, start: PlaylistStart? = null, smart: Boolean = false,
        progress: (Int, Int) -> Unit = { _, _ -> }): Int = 0
    suspend fun startSmart(rules: SmartRules, shuffle: Boolean, fromId: String? = null,
        progress: (Int, Int) -> Unit = { _, _ -> }): Int = 0
    suspend fun resetAutomaticTail(mode: MixDiscovery? = null) = Unit
    suspend fun somewhereDifferent(): Int = 0
    suspend fun radio(): Int
    suspend fun sonicRadio(): Int = 0
    /** Load metadata across the next playlist boundary without advancing playback. */
    suspend fun prefetchPlaylist(ahead: Int) = Unit
    suspend fun enableAutomaticPlayback()
    suspend fun ratedTrackShare(): Int
    suspend fun setRatedTrackShare(value: Int)
}

data class QueueSelection(val song: Song?, val isManual: Boolean = true)

internal suspend fun MusicQueue.addPlaylist(tracks: List<Song>, next: Boolean = false) {
    addAll(tracks.map { it.copy(isManual = true, isPlaylistTrack = true, isRadio = false) }, next)
}

/** Explicit mix starts leave radio/offline mode while preserving manual requests. */
suspend fun MusicQueue.startAutomaticMix(mode: MixDiscovery? = null): QueueSelection {
    resetAutomaticTail(mode)
    return dequeueWithAutomaticFallback()
}

/** Consume the current queue, seeding the automatic mix only when nothing is waiting. */
suspend fun MusicQueue.dequeueWithAutomaticFallback(): QueueSelection {
    val waiting = dequeue()
    if (waiting.song != null) return waiting
    enableAutomaticPlayback()
    return dequeue()
}

data class PlaybackSnapshot(
    val nowPlaying: NowPlaying,
    val positionSeconds: Double = 0.0,
    val isAutoQueue: Boolean = false,
)

interface PlaybackState {
    suspend fun snapshot(): PlaybackSnapshot
    suspend fun claim()
    suspend fun skip()
    suspend fun isActivePlayer(): Boolean
    suspend fun publish(song: Song?, isPlaying: Boolean, isAutoQueue: Boolean = false)
    /** Always carry the media clock when IDs can repeat across two occurrences. */
    suspend fun publishAt(song: Song, isPlaying: Boolean, isAutoQueue: Boolean, seconds: Double) {
        publish(song, isPlaying, isAutoQueue)
        savePosition(seconds)
    }
    suspend fun savePosition(seconds: Double)
    suspend fun scrobble(id: String, submission: Boolean)
    fun canReportTimeline(): Boolean = false
    suspend fun reportTimeline(timeline: PlexPlaybackTimeline) = Unit
    suspend fun recordEvent(song: Song, event: String, progress: Double)
}

/** The local playback host owns these permissions. */
data class GuestPolicy(
    val isHost: Boolean,
    val isActivePlayer: Boolean,
    val configured: Boolean,
    val needsPlexSetup: Boolean,
    val isSetupOwner: Boolean,
)

interface GuestControl {
    suspend fun policy(): GuestPolicy
    suspend fun vote(up: Boolean)
    suspend fun roomVote(up: Boolean) = vote(up)
}

enum class CoreEvent { QUEUE_CHANGED, FORCE_SKIP, PLAYER_SESSION_CHANGED, CHANGED }
fun interface CoreSubscription { fun close() }

interface HarmonicastCore {
    fun observe(onEvent: (CoreEvent) -> Unit, onDisconnected: () -> Unit): CoreSubscription
    val library: MusicLibrary
    val queue: MusicQueue
    val playback: PlaybackState
    val guests: GuestControl
}

/** Upgrade saved compilation metadata on playback; a temporary Plex failure must not discard a track. */
internal suspend fun MusicLibrary.refreshLegacyArtist(song: Song): Song {
    if (song.albumArtist != null) return song
    return try {
        track(song.id)?.let { fresh ->
            song.copy(artist = fresh.artist, albumArtist = fresh.albumArtist, rating = fresh.rating)
        } ?: song
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        song
    }
}
