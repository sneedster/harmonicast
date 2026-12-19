package io.github.sneedster.harmonicast

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

internal data class SelectionReason(val name: String, val detail: String)

/** A mode captured at selection time is more reliable than the current settings. */
internal fun Song.selectionReason(): SelectionReason = when (origin) {
    SongOrigin.SHUFFLE -> SelectionReason("Shuffle library",
        "Drawn from the full library in random order. Every eligible track has the same chance. Your minimum rating and repeat window still apply.")
    SongOrigin.STANDARD -> SelectionReason("Your automatic mix",
        "This mix balances rated and unrated songs using your preferences. It favors higher ratings and spreads songs from the same album when possible.")
    SongOrigin.FORGOTTEN -> SelectionReason("Forgotten favorites",
        "Rated at least 7 out of 10 and last heard at least 90 days before this selection.")
    SongOrigin.UNDERPLAYED -> SelectionReason("Underplayed tracks",
        "Plex reported between one and three plays when this track was picked.")
    SongOrigin.UNPLAYED -> SelectionReason("Never played",
        "Plex had no recorded plays for this track when the mix was built.")
    SongOrigin.ARTIST_MIX -> SelectionReason("Artist mix",
        "From one of your selected artists. The mix takes turns across their available catalogs without repeating track IDs.")
    SongOrigin.JOURNEY_ENDPOINT, SongOrigin.JOURNEY -> SelectionReason("Sonic journey",
        "Part of the path between two selected songs. Plex uses its audio analysis to choose the steps.")
    SongOrigin.SONIC_RADIO -> SelectionReason("Sonic Radio",
        "Plex found a sonic match for the station’s starting track. This station can cross artist boundaries.")
    SongOrigin.DETOUR -> SelectionReason("Sonic detour",
        "A more distant match outside the nearest group of songs. Your station continues after the detour.")
    SongOrigin.SMART_PLAYLIST -> SelectionReason("Smart playlist",
        "Matched your filters when you started the list. That order stays fixed until you start a new selection.")
    SongOrigin.ALBUM_MIX -> SelectionReason("Album mix",
        "Drawn from one of your selected albums. Each album gets a turn before the next round.")
    SongOrigin.PLAYLIST_SHUFFLE -> SelectionReason("Shuffled playlist", "Drawn from the playlist you chose to shuffle.")
    SongOrigin.DOWNLOAD_SHUFFLE -> SelectionReason("Shuffled downloads", "Drawn from the songs saved on this device.")
    SongOrigin.DOWNLOADS -> SelectionReason("Downloads", "Part of the offline selection on this device.")
    SongOrigin.ALBUM_SHUFFLE -> SelectionReason("Shuffled album", "Drawn from the album you chose to shuffle.")
    null -> when {
        albumSequenceId != null -> SelectionReason("Album order", "Queued in release order. Harmonicast preserves the joins between consecutive album tracks.")
        isRadio -> SelectionReason("Artist Radio", "A sonic match from the seed artist or one of the related artists Plex identified.")
        isPlaylistTrack -> SelectionReason("Playlist", "Part of a selected playlist or collection. Individual requests take priority over the remaining tracks.")
        !isManual -> SelectionReason("Automatic selection", "The specific mix was not recorded for this older selection.")
        else -> SelectionReason("Direct selection", "Played directly or added as an individual request. Repeat protection applies to automatic picks.")
    }
}

internal data class ListeningEvent(val song: Song, val at: Long, val completed: Boolean)
internal data class RankedListen(val name: String, val detail: String, val count: Int)
internal data class DayCount(val date: LocalDate, val played: Int, val skipped: Int)
internal data class ListeningStats(
    val days: List<DayCount>, val distinctSongs: Int, val distinctArtists: Int, val lastWeek: Int?,
    val artists: List<RankedListen>, val tracks: List<RankedListen>, val albums: List<RankedListen>,
    val origins: List<RankedListen>, val events: List<ListeningEvent>, val atLimit: Boolean,
) {
    val played get() = days.sumOf { it.played }
    val skipped get() = days.sumOf { it.skipped }
}

/** Bounded, per-library device history. Preserve neither private stream URLs
 * nor names of the people who made requests, including when importing old rows. */
internal class ListeningHistory(private val storage: ProfileStorage) {
    private fun rows() = storage.read(KEY)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: JSONArray()

    fun append(song: Song, event: String, progress: Double, at: Long) = synchronized(lock) {
        storage.write(mapOf(KEY to extended(rows(), song, event, progress, at)))
    }

    /** Serialize the history on a worker. Keep the commit on the calling player
     * dispatcher, and reject an event across a profile switch or Clear history. */
    suspend fun appendOnWorker(song: Song, event: String, progress: Double, at: Long, active: () -> Boolean) {
        val generation = storage.read(GENERATION)
        writer.withLock {
            if (!active() || generation != storage.read(GENERATION)) return@withLock
            val before = storage.read(KEY)
            val json = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val history = before?.let { runCatching { JSONArray(it) }.getOrNull() } ?: JSONArray()
                extended(history, song, event, progress, at)
            }
            synchronized(lock) {
                if (active() && generation == storage.read(GENERATION) && storage.read(KEY) == before)
                    storage.updatePlayback(mapOf(KEY to json))
            }
        }
    }

    private fun extended(history: JSONArray, song: Song, event: String, progress: Double, at: Long): String {
        val track = JSONObject().put("id", song.id).put("title", song.title).put("artist", song.artist)
            .put("album", song.album).put("albumArtist", song.albumArtist).put("duration", song.duration)
            .put("year", song.year).put("isManual", song.isManual).put("isRadio", song.isRadio)
            .put("isPlaylistTrack", song.isPlaylistTrack).put("origin", song.origin?.name)
            .put("albumOrder", song.albumSequenceId != null)
        val item = JSONObject().put("song", track).put("event", event)
            .put("progress", progress.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.0).put("at", at)
        val bounded = JSONArray()
        for (index in maxOf(0, history.length() - LIMIT + 1) until history.length()) {
            val past = history.optJSONObject(index) ?: continue
            val recorded = past.optJSONObject("song") ?: continue
            // Strip obsolete credentials even if they came from an earlier build.
            recorded.remove("streamUri")
            recorded.remove("artworkUri")
            recorded.remove("addedByEmail")
            bounded.put(past)
        }
        bounded.put(item)
        return bounded.toString()
    }

    fun clear(now: Long) = synchronized(lock) {
        // Preserve the independent 30-day repeat clock on an upgraded installation.
        RecentTrackPlays(storage).snapshot(now)
        storage.write(mapOf(KEY to "[]", GENERATION to java.util.UUID.randomUUID().toString()))
    }

    fun read(now: Long, zone: ZoneId = ZoneId.systemDefault()): ListeningStats {
        val history = rows()
        // A burst of transport commands can share a millisecond. Keep the
        // last appended event first when the stable time sort sees a tie.
        val events = (history.length() - 1 downTo maxOf(0, history.length() - LIMIT)).mapNotNull { i ->
            val row = history.optJSONObject(i) ?: return@mapNotNull null
            val at = row.optLong("at").takeIf { it in 1..now } ?: return@mapNotNull null
            val completed = when (row.optString("event")) {
                "complete", "completed" -> true
                "skip" -> false
                else -> return@mapNotNull null
            }
            val track = row.optJSONObject("song") ?: return@mapNotNull null
            val safe = Song(track.optString("id"), track.optString("title"), track.optString("artist"),
                track.optString("album"), year = track.optInt("year").takeIf { it > 0 },
                isManual = track.optBoolean("isManual", true), isRadio = track.optBoolean("isRadio"),
                isPlaylistTrack = track.optBoolean("isPlaylistTrack"), albumArtist = track.optString("albumArtist"),
                albumSequenceId = if (track.optBoolean("albumOrder")) "ordered" else null,
                origin = SongOrigin.entries.firstOrNull { it.name == track.optString("origin") })
            if (safe.id.isBlank() || safe.title.isBlank()) return@mapNotNull null
            ListeningEvent(safe, at, completed)
        }.sortedByDescending { it.at }
        fun date(t: Long) = Instant.ofEpochMilli(t).atZone(zone).toLocalDate()
        val today = date(now)
        val start = today.minusDays(6)
        val previous = start.minusDays(7)
        val byDate = events.groupBy { date(it.at) }
        val days = (0L..6L).map { offset ->
            val day = start.plusDays(offset)
            val items = byDate[day].orEmpty()
            val played = items.count { it.completed }
            DayCount(day, played, items.size - played)
        }
        val atLimit = history.length() >= LIMIT
        val oldest = events.lastOrNull()?.let { date(it.at) }
        val compare = if (atLimit && (oldest == null || !oldest.isBefore(previous))) null
            else byDate.filterKeys { !it.isBefore(previous) && it.isBefore(start) }.values.sumOf { group -> group.count { it.completed } }
        val played = events.filter { it.completed && !date(it.at).isBefore(start) }.map { it.song }
        fun normalized(value: String) = value.trim().lowercase(Locale.ROOT)
        fun rank(songs: List<Song>, key: (Song) -> String, label: (Song) -> String, detail: (Song) -> String = { "" }) =
            songs.groupBy(key).values.map { group -> RankedListen(label(group.first()), detail(group.first()), group.size) }
                .sortedByDescending { it.count }
        val artists = rank(played.filter { it.artist.isNotBlank() }, { normalized(it.artist) }, { it.artist })
        val tracks = rank(played, Song::id, Song::title, Song::artist)
        fun by(song: Song) = song.albumArtist.orEmpty().ifBlank { song.artist }
        val albums = rank(played.filter { it.album.isNotBlank() }, {
            normalized(by(it)) + "\u0000" + normalized(it.album) + "\u0000" + it.year
        }, Song::album, ::by)
        val sources = rank(played, { it.selectionReason().name }, { it.selectionReason().name })
        return ListeningStats(days, tracks.size, artists.size, compare, artists, tracks, albums, sources, events, atLimit)
    }

    companion object {
        const val KEY = "local.playbackHistory"
        const val GENERATION = "local.listeningHistoryGeneration"
        private val writer = Mutex()
        const val LIMIT = 500
        private val lock = Any()
    }
}

internal data class ListeningSnapshot(val stats: ListeningStats, val deck: ShuffleDeck?, val batch: ShuffleReport?)
