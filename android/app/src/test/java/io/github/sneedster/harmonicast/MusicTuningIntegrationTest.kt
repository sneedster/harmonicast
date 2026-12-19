package io.github.sneedster.harmonicast

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MusicTuningIntegrationTest {
    private class Storage : ProfileStorage {
        val values = mutableMapOf<String, String>()
        override fun read(key: String) = values[key]
        override fun write(values: Map<String, String>) { this.values.putAll(values) }
    }
    private val source = PersonalPlexSource("token", "https://plex", "machine", "Server", "7", "Music")
    private val song = Song("plex:machine:1", "Song", "Artist", rating = 5.0, streamUri = "https://plex/part/1")
    private fun metadata(rating: Double? = 5.0) = """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"1","librarySectionID":"7","title":"Song",${if (rating != null) "\"userRating\":$rating," else ""}"Media":[{"Part":[{"key":"/part/1"}]}]}]}}"""

    @Test fun skipsOnlyAffectHistoryAndRepeatProtectionEvenWithAnOldPenalty() = runBlocking {
        val now = 1_785_000_000_000L
        val storage = Storage()
        AutomaticPlexRatings(storage).enabled = true
        storage.write(mapOf(MusicTuningStore.KEY to """{"skip":4,"completion":3,"repeat":1,"selection":4}"""))
        val calls = mutableListOf<String>()
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                calls += method
                return metadata(null)
            }
        }
        val core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http), nowMillis = { now })
        val tracks = listOf(
            song.copy(isManual = false, origin = SongOrigin.SHUFFLE, rating = null),
            song.copy(isManual = false, origin = SongOrigin.STANDARD),
            song.copy(isManual = false, origin = SongOrigin.SONIC_RADIO, isRadio = true),
            song,
        )
        tracks.forEachIndexed { index, track ->
            core.playback.recordEvent(track, "skip", index / 4.0)
        }
        val stats = ListeningHistory(storage).read(now)
        assertEquals(tracks.size, stats.skipped)
        assertEquals(0, stats.played)
        assertEquals(now, RecentTrackPlays(storage).snapshot(now)[song.id])
        assertEquals("A skip must not even fetch Plex metadata for rating", emptyList<String>(), calls)
    }

    @Test fun thumbsDownOnAnAutomaticPickDeductsOnceAndTriggersOneSkip() = runBlocking {
        for (automaticRatings in listOf(false, true)) {
            val storage = Storage()
            AutomaticPlexRatings(storage).enabled = automaticRatings
            val ratings = mutableListOf<Double>()
            val http = object : PlexHttp {
                override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                    if (method == "PUT") ratings += url.substringAfter("rating=").substringBefore('&').toDouble()
                    return metadata(ratings.lastOrNull() ?: 5.0)
                }
            }
            val core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
            val current = song.copy(origin = SongOrigin.SHUFFLE, isManual = false)
            core.playback.publish(current, true, isAutoQueue = true)
            var skips = 0
            val subscription = core.observe({ if (it == CoreEvent.FORCE_SKIP) skips++ }, {})
            try {
                core.guests.vote(false)
                assertEquals(1, skips)
                // The service records the skip in response to FORCE_SKIP.
                core.playback.recordEvent(current, "skip", 0.0)
                assertEquals(listOf(4.0), ratings)
                assertEquals(4.0, core.playback.snapshot().nowPlaying.song!!.rating!!, 0.0)
            } finally { subscription.close() }
        }
    }

    @Test fun aSlowDownVoteDoesNotSkipAManualReplayOfTheSameSong() = runBlocking {
        val storage = Storage()
        val writing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                if (method == "PUT") { writing.complete(Unit); finish.await() }
                return metadata()
            }
        }
        val core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        core.playback.publish(song.copy(isManual = false), true, isAutoQueue = true)
        var skips = 0
        val subscription = core.observe({ if (it == CoreEvent.FORCE_SKIP) skips++ }, {})
        try {
            val vote = launch { core.guests.vote(false) }
            writing.await()
            core.playback.publish(song, true, isAutoQueue = false)
            finish.complete(Unit)
            vote.join()
            assertEquals(0, skips)
            assertEquals(4.0, core.playback.snapshot().nowPlaying.song!!.rating!!, 0.0)
        } finally { subscription.close() }
    }

    @Test fun manualDownVoteKeepsPlayingAndRefreshesEveryQueuedCopyWithoutChangingRowIds() = runBlocking {
        val storage = Storage()
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                if (method == "PUT") assertTrue(url.contains("rating=0.5"))
                return metadata(1.5)
            }
        }
        val current = song.copy(rating = 1.5)
        val core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        core.playback.publish(current, true, isAutoQueue = false)
        core.queue.replace(listOf(current.copy(isManual = false, isRadio = true), current))
        val before = core.queue.view()
        val prepared = checkNotNull(core.prepareNext())
        var skips = 0
        val subscription = core.observe({ if (it == CoreEvent.FORCE_SKIP) skips++ }, {})
        try {
            core.guests.vote(false)
            assertEquals(0, skips)
            val after = core.queue.view()
            assertEquals(listOf(0.5, 0.5), after.songs.map { it.rating })
            assertEquals(listOf(before.rowId(0), before.rowId(1)), listOf(after.rowId(0), after.rowId(1)))
            assertFalse(core.consumePrepared(prepared))
            assertEquals(current.copy(rating = 0.5), core.queue.dequeue().song)
            assertNull(core.queue.dequeue().song)
        } finally { subscription.close() }
    }

    @Test fun zeroAdjustmentDoesNotAssignAnUnratedSongAndHistorySurvives() = runBlocking {
        val storage = Storage()
        AutomaticPlexRatings(storage).enabled = true
        MusicTuningStore(storage).write(MusicTuning(completion = 0))
        val calls = mutableListOf<String>()
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String { calls += url; return metadata(null) }
        }
        val core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        core.playback.recordEvent(song, "complete", 1.0)
        core.playback.recordEvent(song, "skip", 0.0)
        assertTrue(calls.isEmpty())
        assertTrue(storage.read("local.playbackHistory")!!.contains("skip"))
    }

    @Test fun changesDuringMetadataFetchApplyWithoutRecreatingCore() = runBlocking {
        val storage = Storage()
        AutomaticPlexRatings(storage).enabled = true
        val calls = mutableListOf<String>()
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                calls += url
                if ("/library/metadata" in url) MusicTuningStore(storage).write(MusicTuning(completion = 0))
                return metadata()
            }
        }
        LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http)).playback.recordEvent(song, "complete", 1.0)
        assertEquals(1, calls.size)
        assertFalse(calls.any { "/:/rate" in it })
    }

    @Test fun failedAutomaticWriteStillRecordsHistoryAndKeepsDisplayedRating() = runBlocking {
        val storage = Storage()
        AutomaticPlexRatings(storage).enabled = true
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                if ("/:/rate" in url) error("Plex unavailable")
                return metadata()
            }
        }
        val core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        core.playback.publish(song, true, false)
        core.playback.recordEvent(song, "complete", 1.0)
        assertEquals(5.0, core.playback.snapshot().nowPlaying.song!!.rating!!, 0.0)
        assertTrue(storage.read("local.playbackHistory")!!.contains("complete"))
    }

    @Test fun explicitVoteWaitsForAutomaticUpdateAndUsesFreshRating() = runBlocking {
        val storage = Storage()
        AutomaticPlexRatings(storage).enabled = true
        val enteredWrite = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        var rating = 5.0
        var metadataReads = 0
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                if ("/:/rate" in url) {
                    val newRating = url.substringAfter("rating=").substringBefore('&').toDouble()
                    if (newRating == 5.1) { enteredWrite.complete(Unit); releaseWrite.await() }
                    rating = newRating
                } else metadataReads++
                return metadata(rating)
            }
        }
        val core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        core.playback.publish(song, true, false)
        val automatic = launch { core.playback.recordEvent(song, "complete", 1.0) }
        enteredWrite.await()
        val vote = launch { core.guests.vote(true) }
        yield()
        assertEquals(1, metadataReads)
        releaseWrite.complete(Unit)
        automatic.join(); vote.join()
        assertEquals(6.1, rating, .0001)
    }
}
