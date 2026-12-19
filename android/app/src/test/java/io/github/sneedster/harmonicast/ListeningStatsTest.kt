package io.github.sneedster.harmonicast

import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class ListeningStatsTest {
    private val storage = object : ProfileStorage {
        val values = mutableMapOf<String,String>()
        override fun read(key: String) = values[key]
        override fun write(values: Map<String, String>) { this.values.putAll(values) }
    }
    private val source = PersonalPlexSource("secret", "https://plex", "machine", "Server", "1", "Music")
    private val home = HomeProfileStore(storage).apply { savePersonalSource(source) }
    private val history = ListeningHistory(storage)
    private val zone = ZoneId.of("America/Los_Angeles")
    private val now = Instant.parse("2026-11-04T01:00:00Z").toEpochMilli()
    private val day = ReplayWindow.DAY_MILLIS
    private fun song(i: Int) = Song("plex:machine:$i", "Song $i", "Singer", "Album", albumArtist = "Group",
        streamUri = "https://plex/song?X-Plex-Token=secret", addedByEmail = "private guest")


    @Test fun concurrentFinishesStayInOrderAndArePrivate() = runBlocking {
        val regular = LocalHarmonicastCore(source, storage, nowMillis = { now })
        val items = (1..24).map { id ->
            async(start = CoroutineStart.UNDISPATCHED) {
                regular.playback.recordEvent(song(id), "complete", 1.0)
            }
        }
        // Repeat protection must be up to date before the first background append finishes.
        assertEquals(24, RecentTrackPlays(storage).snapshot(now).size)
        items.awaitAll()
        val result = history.read(now, zone)
        assertEquals(24, result.played)
        assertEquals((24 downTo 1).map { song(it).id }, result.events.map { it.song.id })
        val rows = JSONArray(storage.read(ListeningHistory.KEY))
        assertEquals((1..24).map { song(it).id }, (0 until rows.length()).map { rows.getJSONObject(it).getJSONObject("song").getString("id") })
        assertFalse(rows.toString().contains("private guest"))
        assertFalse(rows.toString().contains("X-Plex-Token"))
    }

    @Test fun pendingEventsCannotUndoAnExplicitClearOrSignOut() = runBlocking {
        val regular = LocalHarmonicastCore(source, storage, nowMillis = { now })
        for (signOut in listOf(false, true)) {
            val jobs = (1..4).map { id ->
                launch(start = CoroutineStart.UNDISPATCHED) { regular.playback.recordEvent(song(id), "skip", .4) }
            }
            if (signOut) home.clearPersonalSource() else history.clear(now)
            jobs.joinAll()
            assertEquals("[]", storage.read(ListeningHistory.KEY))
        }
    }

    @Test fun theSameSongTwiceGetsTwoIndependentPlayheads() = runBlocking {
        val playback = LocalHarmonicastCore(source, storage, nowMillis = { now }).playback
        playback.publishAt(song(1), true, false, 235.1)
        assertEquals(235.1, playback.snapshot().positionSeconds, .0001)
        playback.publishAt(song(1), true, false, 0.0)
        assertEquals(0.0, playback.snapshot().positionSeconds, 0.0)
        playback.publishAt(song(2), true, true, 4.3)
        assertEquals(4.3, playback.snapshot().positionSeconds, .0001)
        assertTrue(playback.snapshot().isAutoQueue)
    }

    @Test fun localCalendarDaysIncludeTodayAndHandleTheFallTimeChange() {
        val start = LocalDate.of(2026, 10, 28).atStartOfDay(zone).toInstant().toEpochMilli()
        history.append(song(1), "complete", 1.0, start - 1)
        history.append(song(2), "complete", 1.0, start)
        history.append(song(2).copy(artist = "SINGER"), "completed", 1.0, now - day)
        history.append(song(3).copy(artist = "Other", origin = SongOrigin.SHUFFLE), "complete", 1.0, now - 1)
        history.append(song(4), "skip", 0.95, now)
        history.append(song(8), "complete", 1.0, now + 1)
        val stats = history.read(now, zone)
        assertEquals(3, stats.played)
        assertEquals(1, stats.skipped)
        assertEquals(2, stats.distinctSongs)
        assertEquals(2, stats.distinctArtists)
        assertEquals(1, stats.lastWeek)
        assertEquals(1, stats.days.first().played)
        assertEquals("Song 2", stats.tracks.first().name)
        assertEquals(2, stats.tracks.first().count)
        assertEquals(3, stats.albums.single().count)
        assertEquals("Group", stats.albums.single().detail)
        assertEquals(5, stats.events.size)
        assertTrue(stats.origins.any { it.name == "Shuffle library" })
        assertFalse(storage.read(ListeningHistory.KEY)!!.contains("private guest"))
        assertFalse(storage.read(ListeningHistory.KEY)!!.contains("secret"))
        assertTrue(stats.events.all { it.song.streamUri == null && it.song.addedByEmail.isEmpty() })
    }

    @Test fun boundedHistoryOmitsUnreliableComparisonAndCleansLegacyCredentials() {
        val legacy = JSONArray((1..500).map { i ->
            JSONObject().put("song", encodeSong(song(i))).put("at", now - i).put("event","complete")
        })
        storage.write(mapOf(ListeningHistory.KEY to legacy.toString()))
        history.append(song(501), "skip", Double.NaN, now)
        val stats = history.read(now, zone)
        assertEquals(500, stats.events.size)
        assertEquals(499, stats.played)
        assertNull(stats.lastWeek)
        assertTrue(stats.atLimit)
        assertFalse(storage.read(ListeningHistory.KEY)!!.contains("X-Plex-Token"))
        assertFalse(storage.read(ListeningHistory.KEY)!!.contains("private guest"))
        history.clear(now)
        assertTrue(history.read(now, zone).events.isEmpty())
        assertTrue(RecentTrackPlays(storage).snapshot(now).containsKey(song(501).id))
    }

    @Test fun invalidRowsAreIgnoredAndOldUnknownOriginsStayHonest() {
        storage.write(mapOf(ListeningHistory.KEY to """[null,{},{"event":"skip","at":1},{"event":"start"}]"""))
        history.append(song(5).copy(isManual = false), "complete", 1.0, now)
        val event = history.read(now, zone).events.single()
        assertEquals("Automatic selection", event.song.selectionReason().name)
        assertEquals("Album order", song(2).copy(albumSequenceId = "a").selectionReason().name)
        assertEquals("Artist Radio", song(2).copy(isRadio = true).selectionReason().name)
        assertEquals("Direct selection", song(2).selectionReason().name)
        for (origin in SongOrigin.entries) {
            val original = song(2).copy(origin = origin)
            assertEquals(original.selectionReason(), decodeSong(encodeSong(original)).selectionReason())
        }
    }

    @Test fun exclusionsAreDisjointAndMatchThePlaybackCutoffIncludingItsBoundary() {
        val tally = ShuffleTally(now, 7, song(1).id, listOf(song(2)), mapOf(song(3).id to now))
        assertFalse(tally.accept(song(1)))
        assertFalse(tally.accept(song(2)))
        assertFalse(tally.accept(song(3).copy(lastPlayedAtMillis = now)))
        assertFalse(tally.accept(song(4).copy(lastPlayedAtMillis = now - 7 * day + 1)))
        assertTrue(tally.accept(song(5).copy(lastPlayedAtMillis = now - 7 * day)))
        assertFalse(tally.accept(song(5)))
        assertFalse(tally.accept(null))
        val report = tally.report()
        assertEquals(ShuffleReport(now, 7, 7, 1, 1, 1, 1, 1, 1), report)
        assertEquals(1, report.eligible)
        val off = ShuffleTally(now, 0, null, emptyList(), mapOf(song(3).id to now))
        assertTrue(off.accept(song(3).copy(lastPlayedAtMillis = now)))
    }

    private var onRead: suspend () -> Unit = {}
    private var count = 6
    private val client = LocalPlexClient(storage, object : PlexHttp {
        override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
            assertEquals("GET", method)
            val request = url.toHttpUrl()
            assertEquals("/library/sections/1/all", request.encodedPath)
            val start = request.queryParameter("X-Plex-Container-Start")!!.toInt()
            val requested = request.queryParameter("X-Plex-Container-Size")!!.toInt()
            val size = if (request.queryParameter("excludeFields") != null) {
                val exclusions = request.queryParameter("excludeFields")!!.split(',')
                assertTrue(listOf("key", "title", "ratingKey", "lastViewedAt").none { it in exclusions })
                assertTrue("Media" !in request.queryParameter("excludeElements")!!.split(','))
                3
            } else requested
            onRead()
            val rows = JSONArray()
            for (i in start + 1..minOf(start + size, count)) {
                val row = JSONObject().put("type", "track").put("title", "Song $i").put("ratingKey", i.toString())
                if (i == 3) row.put("lastViewedAt", now / 1000)
                if (i != 5) row.put("Media", JSONArray().put(JSONObject().put("Part",
                    JSONArray().put(JSONObject().put("key", "/library/parts/$i.mp3")))))
                rows.put(row)
            }
            return JSONObject().put("MediaContainer", JSONObject().put("totalSize", count).put("offset", start)
                .put("Metadata", rows)).toString()
        }
    })
    private val core = LocalHarmonicastCore(source, storage, client, nowMillis = { now })

    @Test fun aReadOnlyWholeLibraryCheckLeavesTheDeckAndQueueUntouched() = runBlocking {
        core.playback.publish(song(1), false)
        core.queue.add(song(2))
        RecentTrackPlays(storage).record(song(4).id, now)
        val before = ShuffleDeck(6, 125, 2).encode()
        storage.write(mapOf(ShuffleDeck.KEY to before))
        val progress = mutableListOf<Int>()
        val report = core.library.scanShuffle { checked, total -> assertEquals(6, total); progress += checked }
        assertEquals(listOf(3, 6), progress)
        assertEquals(ShuffleReport(now, 7, 6, 1, 1, 1, 1, 1, 0), report)
        assertEquals(before, storage.read(ShuffleDeck.KEY))
        assertNull(ShuffleReport.read(storage))
        assertEquals(song(2).id, core.queue.songs().single().id)
    }

    @Test fun normalShuffleRecordsTrueBatchCountsAndPreservesACompletedPassForDisplay() = runBlocking {
        core.playback.publish(song(1), false)
        RecentTrackPlays(storage).record(song(4).id, now)
        core.queue.resetAutomaticTail(MixDiscovery.SHUFFLE)
        core.queue.enableAutomaticPlayback()
        val saved = ShuffleReport.read(storage)
        assertEquals(ShuffleReport(now, 7, 6, 1, 0, 1, 1, 1, 0, 2), saved)
        assertEquals(2, core.queue.songs().size)
        assertTrue(core.queue.songs().all { it.origin == SongOrigin.SHUFFLE })
        assertEquals(6, ShuffleDeck.progress(storage.read(ShuffleDeck.KEY))?.cursor)
        assertNull(ShuffleDeck.decode(storage.read(ShuffleDeck.KEY)))
        home.clearPersonalPlaybackState()
        assertNull(ShuffleReport.read(storage))
        assertNull(ShuffleDeck.progress(storage.read(ShuffleDeck.KEY)))
    }

    @Test fun partialOrCrossAccountScansNeverReturnAReport() = runBlocking {
        assertTrue(runCatching { core.library.scanShuffle { _, _ -> count++ } }.isFailure)
        count = 6
        onRead = { home.savePersonalSource(source.copy(libraryKey = "7")) }
        assertTrue(runCatching { core.library.scanShuffle { _, _ -> } }.isFailure)
        assertNull(ShuffleReport.read(storage))
    }
}
