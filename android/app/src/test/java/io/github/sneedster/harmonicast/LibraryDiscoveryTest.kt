package io.github.sneedster.harmonicast

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import kotlin.random.Random

class LibraryDiscoveryTest {
    private val storage = object : ProfileStorage {
        private val values = mutableMapOf<String, String>()
        override fun read(key: String) = synchronized(values) { values[key] }
        override fun write(values: Map<String, String>) = synchronized(this.values) { this.values.putAll(values) }
    }
    private val source = PersonalPlexSource("token", "https://plex", "machine", "Server", "7", "Music")
    private fun song(n: Int, artist: String = "Artist") =
        Song("plex:machine:$n", "Track $n", artist, streamUri = "https://plex/part/$n")
    private fun row(n: Int, artist: Int = 10, section: String? = "7") = JSONObject()
        .put("ratingKey", n.toString()).put("type", "track").put("title", "Track $n")
        .put("grandparentTitle", "Artist $artist").put("grandparentRatingKey", artist.toString())
        .put("librarySectionID", section).put("distance", 0.15)
        .put("Media", JSONArray().put(JSONObject().put("Part", JSONArray().put(JSONObject().put("key", "/part/$n")))))
    private fun collection(vararg items: JSONObject, offset: Int = 0, total: Int = items.size) = JSONObject()
        .put("MediaContainer", JSONObject().put("totalSize", total).put("offset", offset)
            .put("Metadata", JSONArray(items.toList()))).toString()
    private fun artist(id: Int) = LibraryEntry("plex-collection:machine:7:$id", "Artist $id", "", null, BrowseKind.ARTISTS)
    private fun core(fetch: (URI) -> String) = LocalHarmonicastCore(source, storage,
        LocalPlexClient(storage, object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                assertEquals("GET", method)
                return fetch(URI(url))
            }
        }))

    @Test fun balancesArtistsAndSpreadsScarceTracksThroughTheMix() {
        val mix = buildArtistMix(listOf(
            "One" to (1..100).map { song(it, "One") },
            "Two" to (101..200).map { song(it, "Two") },
            "Three" to listOf(song(201, "Three")),
        ), 21, Random(45))
        assertEquals(21, mix.tracks.size)
        assertEquals(mapOf("One" to 10, "Two" to 10, "Three" to 1), mix.tracks.groupingBy { it.artist }.eachCount())
        assertEquals("Three", mix.tracks[10].artist)
        assertTrue(mix.tracks.all { it.origin == SongOrigin.ARTIST_MIX && it.isPlaylistTrack && it.isManual })
        assertEquals(mix.tracks.first(), decodeSong(encodeSong(mix.tracks.first())))
    }

    @Test fun cataloguesExcludeAliasesUnavailableSongsAndEmptyArtists() {
        val mix = buildArtistMix(listOf("One" to listOf(song(1), song(2).copy(title = "  TRACK  1 ")),
            "Empty" to listOf(song(4).copy(streamUri = null)), "Two" to listOf(song(3))), 40)
        assertEquals(2, mix.tracks.size)
        assertEquals(listOf("Empty"), mix.unavailable)
    }

    @Test fun albumMixBalancesPicksAfterForeignTracksAndThePerAlbumCap() = runBlocking {
        val library = core { url ->
            val key = url.path.removeSuffix("/children").substringAfterLast('/').toInt()
            when {
                !url.path.endsWith("/children") -> collection(JSONObject().put("type", "album").put("ratingKey", key).put("librarySectionID", "7"))
                url.rawQuery.contains("Start=0") -> collection(row(key).put("parentRatingKey", key), row(key + 1000, section = "9"), total = 5)
                else -> collection(row(key + 1).put("parentRatingKey", key), row(key + 2).put("parentRatingKey", 900),
                    row(key + 3).put("parentRatingKey", key).put("userRating", 1.5), total = 5, offset = 2)
            }
        }.library
        val entries = listOf(artist(10), artist(20)).map { it.copy(kind = BrowseKind.ALBUMS) }
        val all = library.albumMix(entries, 40)
        assertEquals(setOf(10, 11, 13, 20, 21, 23), all.tracks.map { it.id.substringAfterLast(':').toInt() }.toSet())
        val limited = library.albumMix(entries, 40, perAlbum = 1)
        assertEquals(2, limited.tracks.size)
        assertTrue(limited.tracks.all { it.origin == SongOrigin.ALBUM_MIX })
        assertEquals(setOf(1, 2), limited.tracks.map { it.id.substringAfterLast(':').toInt() / 10 }.toSet())
        MinimumRating(4).save(storage)
        val filtered = library.albumMix(entries, 40, includeRecent = true)
        assertEquals(setOf(10, 11, 20, 21), filtered.tracks.map { it.id.substringAfterLast(':').toInt() }.toSet())
        assertTrue(runCatching { library.albumMix(entries, 20, perAlbum = 0) }.isFailure)
        assertTrue(runCatching { library.artistMix(entries, 20) }.isFailure)
        assertTrue(runCatching { library.albumMix(entries.take(1) + entries.take(1), 10) }.isFailure)
    }

    @Test fun scarceSelectionsGetPriorityWhenRecordingsOverlap() {
        val selections = listOf("Compilation" to listOf(song(1), song(2), song(3)), "Single" to listOf(song(1)))
        val result = buildArtistMix(selections, 20, Random(52), limitPerSelection = 1)
        assertEquals(2, result.tracks.size)
        assertTrue(result.tracks.any { it.id == song(1).id })
        assertTrue(result.unavailable.isEmpty())
    }

    @Test fun multiArtistMixUsesEveryRawPageAndHonoursRecentPlaysAndRequests() = runBlocking {
        val libraryCore = core { url ->
            val artist = url.path.removeSuffix("/allLeaves").substringAfterLast('/').toInt()
            when {
                !url.path.endsWith("allLeaves") -> collection(JSONObject().put("type", "artist")
                    .put("ratingKey", artist).put("librarySectionID", "7"))
                url.rawQuery.contains("Start=0") -> collection(row(artist, artist, null), row(1000 + artist, artist, "8"), total = 4)
                else -> collection(row(100 + artist, artist, null), row(200 + artist, artist, null).put("userRating", 1.5), offset = 2, total = 4)
            }
        }
        RecentTrackPlays(storage).record(song(10).id, System.currentTimeMillis())
        libraryCore.queue.add(song(120))
        val artists = listOf(artist(10), artist(20))
        val mix = libraryCore.library.artistMix(artists, 20)
        assertEquals(setOf(20, 110, 210, 220), mix.tracks.map { it.id.substringAfterLast(':').toInt() }.toSet())
        val again = libraryCore.library.artistMix(artists, 20, includeRecent = true)
        assertEquals(5, again.tracks.size)
        MinimumRating(4).save(storage)
        val filtered = libraryCore.library.artistMix(artists, 20, includeRecent = true)
        assertEquals(setOf(10, 20, 110), filtered.tracks.map { it.id.substringAfterLast(':').toInt() }.toSet())
        assertEquals(7, ReplayWindow(storage).days)
    }

    @Test fun sonicJourneyUsesOrderedServerPathAndKeepsTheDestinationLast() = runBlocking {
        val app = core { url ->
            assertEquals("/library/sections/7/computePath", url.path)
            assertTrue(url.rawQuery.contains("startID=1&endID=3"))
            collection(row(1), row(2), row(2), row(3), row(4), row(3))
        }
        val journey = app.library.sonicJourney(song(1), song(3))
        assertEquals(listOf("Track 1", "Track 2", "Track 4", "Track 3"), journey.map { it.title })
        assertEquals(SongOrigin.JOURNEY_ENDPOINT, journey.first().origin)
        assertEquals(SongOrigin.JOURNEY_ENDPOINT, journey.last().origin)
        assertTrue(journey.drop(1).dropLast(1).all { it.origin == SongOrigin.JOURNEY })
        assertTrue(runCatching { app.library.sonicJourney(song(1), song(1)) }.isFailure)
        assertTrue(runCatching { app.library.sonicJourney(song(1), song(3).copy(id = "plex:other:3")) }.isFailure)
    }

    @Test fun journeysKeepTheTwoChosenSongsButSkipLowRatedIntermediates() = runBlocking {
        val app = core { collection(row(1).put("userRating", 0), row(2).put("userRating", 0.9),
            row(3).put("userRating", 1), row(4), row(5).put("userRating", 0.1)) }
        val journey = app.library.sonicJourney(song(1), song(5))
        app.queue.startSelection(journey)
        assertEquals(listOf(1, 3, 4, 5).map { "Track $it" }, List(4) { app.queue.dequeue().song?.title })
    }

    @Test fun unavailableOrForeignPathsAreNeverReplacedWithUnrelatedMusic() = runBlocking {
        for (invalid in listOf(collection(), collection(row(1), row(4), row(2)),
            collection(row(1), row(2, section = "8"), row(3)), collection(row(1), row(2).put("Media", JSONArray()), row(3)))) {
            assertTrue(core { invalid }.library.sonicJourney(song(1), song(3)).isEmpty())
        }
    }

    @Test fun continueFromCurrentLeavesCurrentAndPendingRequestsIntactAndRejectsStaleStart() = runBlocking {
        val app = core { error("No network expected") }
        app.playback.publish(song(1), true)
        app.queue.add(song(6))
        app.queue.addPlaylist(listOf(song(7)))
        app.queue.startSelection(listOf(song(2), song(3)), song(1).id)
        assertEquals(song(1), app.playback.snapshot().nowPlaying.song)
        assertEquals(listOf("Track 6", "Track 2", "Track 3"), app.queue.songs().map { it.title })
        assertTrue(runCatching { app.queue.startSelection(listOf(song(10)), song(4).id) }.isFailure)
        assertEquals(3, app.queue.songs().size)
        app.queue.startSelection(listOf(song(8), song(9)))
        assertEquals(listOf("Track 8", "Track 6", "Track 9"), app.queue.songs().map { it.title })
    }

    @Test fun connectToNextAddsOnlyFreshMiddleSongsAndKeepsBothDestinationCopies() = runBlocking {
        val app = core { error("No network expected") }
        app.playback.publish(song(1), true)
        app.queue.addPlaylist(listOf(song(9), song(7), song(9)))
        val before = app.queue.view()
        val target = checkNotNull(before.journeyAfter(song(1)))
        val path = target.preview(listOf(1, 2, 7, 2, 3, 9).map { song(it) }, before.songs)
        assertEquals(listOf(1, 2, 3, 9).map { song(it) }, path)
        assertTrue(app.queue.connectNext(target.rowId, path))
        assertFalse(app.queue.connectNext(target.rowId, path))
        val after = app.queue.view()
        assertEquals(listOf(2, 3, 9, 7, 9).map { song(it).id }, after.songs.map { it.id })
        assertEquals(listOf(2, 3, 4), before.songs.indices.map { after.indexOfRow(before.rowId(it)) })
        assertTrue(after.songs.take(2).all { it.inCollection && it.origin == SongOrigin.JOURNEY })
        assertNull(after.journeyAfter(song(1)))
        assertEquals(song(1), app.playback.snapshot().nowPlaying.song)
    }

    @Test fun aJourneyNeverOverridesARequestANewOccurrenceAnAlbumOrOfflinePlayback() = runBlocking {
        val app = core { error("No network expected") }
        app.playback.publish(song(1), true)
        app.queue.addPlaylist(listOf(song(4), song(4)))
        val row = app.queue.view().rowId(0)
        val path = listOf(1, 3, 4).map { song(it) }
        assertFalse(app.queue.connectNext(row, listOf(song(1), song(4))))
        assertFalse(app.queue.connectNext(row, listOf(song(1), song(2).copy(id = "plex:foreign:2"), song(4))))
        app.playback.publish(song(2), true)
        assertFalse(app.queue.connectNext(row, path))
        app.playback.publish(song(1), true)
        app.queue.add(song(8))
        assertNull(app.queue.view().journeyAfter(song(1)))
        assertFalse(app.queue.connectNext(row, path))
        assertEquals(song(8), app.queue.dequeue().song)
        app.queue.dequeue()
        assertEquals(song(4).id, app.queue.songs().single().id)
        assertFalse(app.queue.connectNext(row, path))
        app.queue.replace(app.queue.songs(), offline = true)
        assertFalse(app.queue.connectNext(app.queue.view().rowId(0), path))
        val album = "ordered"
        app.playback.publish(song(1).copy(albumSequenceId = album), true)
        app.queue.replace(listOf(song(4).copy(albumSequenceId = album)))
        assertNull(app.queue.view().journeyAfter(app.playback.snapshot().nowPlaying.song))
        assertFalse(app.queue.connectNext(app.queue.view().rowId(0), path))
    }

    @Test fun sonicRadioKeepsItsSeedOnRefillAndExcludesForeignAndRecentTracks() = runBlocking {
        var pass = 0
        val app = core { uri ->
            assertEquals("/library/metadata/1/nearest", uri.path)
            assertTrue(uri.rawQuery.contains("maxDistance=0.25"))
            if (++pass == 1) collection(row(1), row(2), row(3), row(4, section = "9"),
                row(5).put("distance", 0.42), row(6), row(7, artist = 5))
            else collection(row(2), row(3), row(8))
        }
        app.playback.publish(song(1), true)
        RecentTrackPlays(storage).record(song(3).id, System.currentTimeMillis())
        app.queue.add(song(6))
        assertEquals(2, app.queue.sonicRadio())
        assertEquals(song(6).id, app.queue.dequeue().song!!.id)
        repeat(2) {
            val next = app.queue.dequeue().song!!
            assertTrue(next.id in listOf(song(2).id, song(7).id))
            assertEquals(SongOrigin.SONIC_RADIO, next.origin)
            app.playback.publish(next, true, true)
        }
        assertEquals(song(8).id, app.queue.dequeueWithAutomaticFallback().song!!.id)
        assertEquals(2, pass)
        app.queue.clear()
        assertEquals("false", storage.read("local.sonicRadio"))
    }
}
