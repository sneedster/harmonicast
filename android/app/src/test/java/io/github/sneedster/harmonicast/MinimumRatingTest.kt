package io.github.sneedster.harmonicast

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MinimumRatingTest {
    private class Storage : ProfileStorage {
        val values = mutableMapOf<String, String>()
        override fun read(key: String) = values[key]
        override fun write(values: Map<String, String>) { this.values.putAll(values) }
    }

    private val storage = Storage()
    private val source = PersonalPlexSource("token", "https://plex", "machine", "Server", "7", "Music")
    private fun song(id: Int, rating: Double?) = Song("plex:machine:$id", "Track $id", "Artist $id",
        streamUri = "https://plex/part/$id", rating = rating, isManual = false, origin = SongOrigin.SHUFFLE)
    private fun row(id: Int, rating: Double?) = JSONObject().put("type", "track").put("ratingKey", "$id")
        .put("title", "Track $id").put("grandparentTitle", "Artist $id").put("librarySectionID", "7")
        .put("userRating", rating).put("thumb", "/cover/$id")
        .put("Media", JSONArray().put(JSONObject().put("Part", JSONArray().put(JSONObject().put("key", "/part/$id")))))

    private fun player(reply: (String) -> List<JSONObject> = { error("Unexpected request") }): LocalHarmonicastCore {
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                assertEquals("GET", method)
                val rows = reply(url)
                return JSONObject().put("MediaContainer", JSONObject().put("Metadata", JSONArray(rows))
                    .put("totalSize", rows.size)).toString()
            }
        }
        return LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
    }

    @Test fun defaultInclusiveFloorAndAllStepsPersistIndependentlyOfBoostsAndRepeats() {
        assertEquals(1.0, MinimumRating.read(storage).value, 0.0)
        AutomaticPlexRatings(storage).enabled = true
        ReplayWindow(storage).days = 14
        storage.values["local.ratedTrackShare"] = "3"
        for (step in 0..20) {
            val minimum = MinimumRating(step)
            minimum.save(storage)
            val saved = MinimumRating.read(storage)
            assertEquals(minimum, saved)
            assertTrue(saved.accepts(null))
            assertTrue(saved.accepts(saved.value))
            assertTrue(saved.accepts(10.0))
            if (step > 0) assertFalse(saved.accepts(saved.value - 0.01))
            assertTrue(AutomaticPlexRatings(storage).enabled)
            assertEquals(14, ReplayWindow(storage).days)
            assertEquals("3", storage.read("local.ratedTrackShare"))
        }
        for (invalid in listOf("bad", "-1", "21", "3.5")) {
            storage.values[MinimumRating.KEY] = invalid
            assertEquals(MinimumRating(), MinimumRating.read(storage))
        }
    }

    @Test fun missingClearedAndMalformedRatingsDoNotBecomeRatedZero() {
        for (value in listOf(null, JSONObject.NULL, -1, "", "NaN", "invalid")) {
            val json = JSONObject().put("rating", value)
            assertNull(decodeSong(json).rating)
            assertNull(json.trackRating("rating"))
        }
        assertEquals(0.0, decodeSong(encodeSong(song(1, 0.0))).rating!!, 0.0)
        assertFalse(MinimumRating().accepts(0.0))
        assertTrue(MinimumRating.OFF.accepts(0.0))
    }

    @Test fun aSavedShuffleReportFromBeforeTheRatingFilterKeepsItsOriginalCounts() {
        val report = ShuffleReport(1L, 7, 23, 1, 2, 3, 4, 5, 0, added = 3)
        val old = JSONObject(report.encode()).apply { remove("minimumStep"); remove("belowMinimum") }
        storage.values[ShuffleReport.KEY] = old.toString()
        val saved = checkNotNull(ShuffleReport.read(storage))
        assertEquals(report.copy(minimumStep = 0), saved)
        assertEquals(8, saved.eligible)
        storage.values[ShuffleReport.KEY] = old.put("minimumStep", 21).toString()
        assertNull(ShuffleReport.read(storage))
    }

    @Test fun weightedPoolsAndFallbackHonorExactCutoffEvenWhenThePreferredPoolIsEmpty() {
        val tracks = listOf(song(1, 0.0), song(2, 0.9), song(3, 1.0), song(4, null), song(5, 9.0))
        for (pools in listOf(PlexJukeboxPools(tracks, tracks, tracks), PlexJukeboxPools(emptyList(), emptyList(), tracks))) {
            fun pick(share: Int, minimum: MinimumRating = MinimumRating()) =
                chooseJukeboxTracks(pools, 12, share, 0, minimum = minimum) { 0.0 }.songs.map { it.title }.toSet()
            assertEquals(setOf("Track 3", "Track 4", "Track 5"), pick(8))
            assertEquals(setOf("Track 3", "Track 5"), pick(10))
            assertEquals(setOf("Track 4"), pick(0))
            assertEquals(setOf("Track 4", "Track 5"), pick(8, MinimumRating(18)))
            assertEquals(emptySet<String>(), pick(10, MinimumRating(20)))
            assertEquals(tracks.map { it.title }.toSet(), pick(8, MinimumRating.OFF))
        }
    }

    @Test fun changingMinimumInvalidatesAPreloadWithoutConsumingTheHeadOrCountingASkip() = runBlocking {
        ReplayWindow(storage).days = 0
        val app = player()
        for (candidate in listOf(song(1, 2.0), song(2, 2.0).copy(isRadio = true, origin = null),
            song(3, 2.0).copy(isManual = true, isPlaylistTrack = true, origin = SongOrigin.SMART_PLAYLIST))) {
            MinimumRating().save(storage)
            app.queue.replace(listOf(candidate, song(4, null)))
            val prepared = checkNotNull(app.prepareNext())
            assertTrue(app.stillNext(prepared))
            MinimumRating(5).save(storage)
            assertFalse(app.stillNext(prepared))
            assertFalse(app.consumePrepared(prepared))
            assertEquals(candidate, app.queue.songs().first())
            assertEquals(song(4, null), app.queue.dequeue().song)
            assertTrue(app.queue.songs().isEmpty())
        }
        assertNull(storage.read("local.playbackHistory"))
    }

    @Test fun freshMetadataAndSettingsChangedDuringLookupAreBothChecked() = runBlocking {
        val app = player { url ->
            val id = url.toHttpUrl().pathSegments.last().toInt()
            if (id == 2) MinimumRating(10).save(storage)
            listOf(row(id, when (id) { 1 -> 0.9; 2 -> 4.9; else -> 5.0 }))
        }
        app.queue.replace((1..3).map { song(it, 6.0) })
        assertEquals("Track 3", app.queue.dequeue().song?.title)
        assertNull(app.queue.dequeue().song)
        assertNull(storage.read("local.playbackHistory"))
    }

    @Test fun newMinimumAppliesToPersistedAutomaticRowsButExplicitChoicesStillPlay() = runBlocking {
        ReplayWindow(storage).days = 0
        MinimumRating.OFF.save(storage)
        val app = player()
        val low = song(1, 0.2)
        val collection = low.copy(isManual = true, isPlaylistTrack = true)
        val generated = SongOrigin.entries.filter { it.generated }.map { collection.copy(origin = it) }
        val manual = listOf(collection.copy(origin = null), collection.copy(origin = null, albumSequenceId = "album"),
            collection.copy(origin = SongOrigin.DOWNLOADS), collection.copy(origin = SongOrigin.JOURNEY_ENDPOINT))
        app.queue.replace(generated + low.copy(isRadio = true, origin = null) + low + manual)
        MinimumRating().save(storage)
        val restored = player()
        restored.queue.add(low)
        assertTrue(restored.queue.dequeue().song!!.isIndividualRequest)
        assertEquals(manual, List(manual.size) { restored.queue.dequeue().song })
        assertNull(restored.queue.dequeue().song)
    }

    @Test fun everyMixAndItsPreviewRespectTheSameSettingEvenIfPlexIgnoresFilters() = runBlocking {
        ReplayWindow(storage).days = 0
        MinimumRating(18).save(storage)
        for (mode in MixDiscovery.entries) {
            val app = player {
                listOf(row(1, 8.9), row(2, 9.0), row(3, null), row(4, -1.0)).onEach { track ->
                    if (mode == MixDiscovery.UNDERPLAYED) track.put("viewCount", 1)
                    if (mode == MixDiscovery.FORGOTTEN) track.put("lastViewedAt", 1_500_000_000L)
                }
            }
            app.queue.resetAutomaticTail(mode)
            app.queue.enableAutomaticPlayback()
            val expected = if (mode == MixDiscovery.FORGOTTEN) setOf("Track 2") else setOf("Track 2", "Track 3", "Track 4")
            assertEquals(mode.name, expected, app.queue.songs().map { it.title }.toSet())
            assertEquals(mode.name, expected, app.library.mixPreview(mode).map { it.title }.toSet())
        }
    }

    @Test fun offIncludesRatedZeroWhileAllRatedStillExcludesUnrated() = runBlocking {
        val app = player { listOf(row(1, 0.0), row(2, null), row(3, -1.0)) }
        ReplayWindow(storage).days = 0
        app.queue.setRatedTrackShare(10)
        app.queue.resetAutomaticTail(MixDiscovery.STANDARD)
        app.queue.enableAutomaticPlayback()
        assertTrue(app.queue.songs().isEmpty())
        assertEquals(ReplayWindow.EMPTY_MESSAGE, storage.read(ReplayWindow.STATUS_KEY))
        MinimumRating.OFF.save(storage)
        app.queue.enableAutomaticPlayback()
        assertEquals(0.0, app.queue.dequeue().song!!.rating!!, 0.0)
        assertTrue(app.queue.songs().isEmpty())
    }

    @Test fun emptyGeneratedSelectionKeepsTheOldQueueAndOffPermitsZero() = runBlocking {
        val app = player()
        val requested = song(1, 0.0).copy(isManual = true, origin = null)
        app.queue.add(requested)
        val blocked = song(2, 0.0).copy(origin = SongOrigin.ALBUM_SHUFFLE)
        assertTrue(runCatching { app.queue.startSelection(listOf(blocked)) }.isFailure)
        assertEquals(listOf(requested), app.queue.songs())
        MinimumRating.OFF.save(storage)
        app.queue.startSelection(listOf(blocked))
        assertEquals("Track 2", app.queue.dequeue().song?.title)
        assertEquals(requested, app.queue.dequeue().song)
    }
}
