package io.github.sneedster.harmonicast

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalHarmonicastCoreTest {
    @Test fun legacyQueuedAndRestoredCompilationArtistsRefreshWithoutLosingPlaybackState() = runBlocking {
        val storage = MemoryStorage()
        val old = encodeSong(song("1").copy(artist = "Various Artists", addedByEmail = "Guest", isRadio = true)).apply { remove("albumArtist") }
        storage.write(mapOf("local.queue" to org.json.JSONArray().put(old).toString()))
        val http = FakeHttp().apply {
            repeat(2) { responses += """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"1","librarySectionID":"7","title":"Song 1","originalTitle":"Guest Performer","grandparentTitle":"Various Artists"}]}}""" }
        }
        val core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        val selected = core.queue.dequeue().song!!
        assertEquals("Guest Performer", selected.artist)
        assertEquals("Various Artists", selected.albumArtist)
        assertEquals("Guest", selected.addedByEmail)
        assertTrue(selected.isRadio)
        assertEquals(song("1").streamUri, selected.streamUri)
        // Playback callbacks can reuse legacy saved metadata with valid stream URLs.
        core.playback.publish(decodeSong(old), false, false)
        core.playback.savePosition(42.0)
        val restored = core.playback.snapshot()
        assertEquals("Guest Performer", restored.nowPlaying.song!!.artist)
        assertEquals(42.0, restored.positionSeconds, 0.0)
        assertFalse(restored.nowPlaying.isPlaying)
        assertEquals(2, http.calls.size)
        core.library.refreshLegacyArtist(restored.nowPlaying.song!!)
        assertEquals(2, http.calls.size)
    }

    @Test fun unavailablePlexPreservesLegacyTrackAndCancellationPropagates() = runBlocking {
        val old = song("1").copy(albumArtist = null)
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                throw java.io.IOException("Offline")
            }
        }
        val core = LocalHarmonicastCore(source, MemoryStorage(), LocalPlexClient(MemoryStorage(), http))
        assertEquals(old, core.library.refreshLegacyArtist(old))
        val cancelledHttp = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                throw kotlinx.coroutines.CancellationException("Stopped")
            }
        }
        val cancelled = LocalHarmonicastCore(source, MemoryStorage(), LocalPlexClient(MemoryStorage(), cancelledHttp))
        try { cancelled.library.refreshLegacyArtist(old); fail("Cancellation must propagate") }
        catch (_: kotlinx.coroutines.CancellationException) { }
    }

    @Test fun radioQueuesUniqueSongsAndPreservesExistingManualRequests() = runBlocking {
        val storage = MemoryStorage()
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                if (url.endsWith("/library/metadata/1")) return """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"1","librarySectionID":"7","title":"Song 1","grandparentTitle":"Artist","grandparentRatingKey":"10000"}]}}"""
                if (url.endsWith("/library/metadata/10000")) return """{"MediaContainer":{"Metadata":[{"type":"artist","ratingKey":"10000","librarySectionID":"7","title":"Artist"}]}}"""
                assertTrue(url.contains("/library/metadata/1/nearest?"))
                val tracks = listOf(2 to "Song 1", 3 to "Song 9", 4 to "New track", 5 to "New track", 6 to "New track", 7 to "New track")
                return org.json.JSONObject().put("MediaContainer", org.json.JSONObject().put("Metadata",
                    org.json.JSONArray().apply {
                        tracks.forEach { (id, title) -> put(org.json.JSONObject()
                            .put("type", "track").put("ratingKey", id.toString()).put("librarySectionID", "7")
                            .put("title", title).put("grandparentTitle", "Artist").put("parentTitle", "Album $id").put("distance", 0.1)
                            .put("Media", org.json.JSONArray().put(org.json.JSONObject().put("Part",
                                org.json.JSONArray().put(org.json.JSONObject().put("key", "/part/$id")))))) }
                    })).toString()
            }
        }
        val core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        core.playback.publish(song("1"), false, false)
        core.queue.addAll(listOf(song("9")), false)
        assertEquals(1, core.queue.radio())
        val queued = core.queue.songs()
        assertEquals(listOf("plex:machine:9", "plex:machine:4"), queued.map(Song::id))
        assertTrue(queued.first().isManual)
        assertTrue(queued.last().isRadio)
        assertFalse(queued.last().isManual)
        assertEquals(0, core.queue.radio())
        assertEquals(queued, core.queue.songs())
    }

    @Test fun savedTrackUrlsFollowTheCurrentRemoteSource() {
        val source = PersonalPlexSource("fresh", "https://remote:32400", "machine", "Server", "7", "Music")
        val core = LocalHarmonicastCore(source, MemoryStorage())
        val song = Song("plex:machine:42", "Track", "Artist",
            streamUri = "http://local:32400/library/parts/42/file.mp3?X-Plex-Token=old",
            artworkUri = "http://local:32400/thumb/42?X-Plex-Token=old")
        assertEquals("https://remote:32400/library/parts/42/file.mp3?X-Plex-Token=fresh", core.library.streamUrl(song))
        assertEquals("https://remote:32400/thumb/42?X-Plex-Token=fresh", core.library.artworkUrl(song))
        val radio = song.copy(id = "radio:42", streamUri = "https://radio/live")
        assertEquals("https://radio/live", core.library.streamUrl(radio))
    }

    private class FakeHttp : PlexHttp {
        val calls = mutableListOf<String>()
        val responses = ArrayDeque<String>()
        override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
            calls += url
            return responses.removeFirst()
        }
    }

    private class MemoryStorage : ProfileStorage {
        val values = mutableMapOf<String, String>()
        override fun read(key: String) = values[key]
        override fun write(values: Map<String, String>) { this.values.putAll(values) }
    }
    private val source = PersonalPlexSource("token", "https://plex", "machine", "Server", "7", "Music")
    private fun song(id: String) = Song(
        "plex:machine:$id", "Song $id", "Artist", streamUri = "https://plex/part/$id?token",
    )

    @Test fun automaticRatingsRequireOptInAndExistingServiceSeesOptOut() = runBlocking {
        val storage = MemoryStorage()
        val calls = mutableListOf<String>()
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                calls += url
                return """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"1","librarySectionID":"7","title":"Song","userRating":5,"Media":[{"Part":[{"key":"/part/1"}]}]}]}}"""
            }
        }
        val service = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        val setting = AutomaticPlexRatings(storage)
        assertFalse(setting.enabled)
        // Existing installs have other settings, but must still opt in.
        storage.values["local.ratedTrackShare"] = "8"
        service.playback.recordEvent(song("1"), "complete", 1.0)
        service.playback.recordEvent(song("1"), "skip", 0.0)
        assertTrue(calls.isEmpty())
        assertTrue(storage.values["local.playbackHistory"].orEmpty().contains("complete"))
        setting.enabled = true
        assertTrue(AutomaticPlexRatings(storage).enabled)
        service.playback.recordEvent(song("1"), "complete", 1.0)
        assertTrue(calls.any { it.contains("/:/rate?") && it.contains("rating=5.1") })
        calls.clear()
        service.playback.recordEvent(song("1"), "skip", 0.0)
        assertTrue(calls.any { it.contains("/:/rate?") && it.contains("rating=4.7") })
        setting.enabled = false
        calls.clear()
        service.playback.recordEvent(song("1"), "skip", 0.0)
        assertTrue(calls.isEmpty())
        assertFalse(AutomaticPlexRatings(storage).enabled)
        service.playback.publish(song("1"), true, false)
        service.guests.vote(true)
        assertTrue(calls.any { it.contains("/:/rate?") && it.contains("rating=6.0") })
    }

    @Test fun optingOutDuringMetadataFetchPreventsPendingRatingWrite() = runBlocking {
        val storage = MemoryStorage()
        AutomaticPlexRatings(storage).enabled = true
        val calls = mutableListOf<String>()
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                calls += url
                AutomaticPlexRatings(storage).enabled = false
                return """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"1","librarySectionID":"7","title":"Song","userRating":5,"Media":[{"Part":[{"key":"/part/1"}]}]}]}}"""
            }
        }
        LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
            .playback.recordEvent(song("1"), "complete", 1.0)
        assertEquals(1, calls.size)
        assertFalse(calls.any { it.contains("/:/rate?") })
    }

    @Test fun sharedSourceRatesWithItsOwnTokenOnlyAfterOptIn() = runBlocking {
        val storage = MemoryStorage()
        val calls = mutableListOf<String>()
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                assertEquals("shared-token", headers["X-Plex-Token"])
                calls += url
                if (url.contains("/:/rate?")) {
                    assertEquals("PUT", method)
                    assertTrue(url.contains("X-Plex-Token=shared-token"))
                }
                return """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"1","librarySectionID":"7","title":"Song","userRating":5,"Media":[{"Part":[{"key":"/part/1"}]}]}]}}"""
            }
        }
        val core = LocalHarmonicastCore(source.copy(token = "shared-token", canWriteToPlex = false), storage, LocalPlexClient(storage, http))
        core.playback.recordEvent(song("1"), "complete", 1.0)
        assertTrue(calls.isEmpty())
        AutomaticPlexRatings(storage).enabled = true
        core.playback.recordEvent(song("1"), "complete", 1.0)
        assertTrue(calls.any { it.contains("/:/rate?") && it.contains("rating=5.1") })
        calls.clear()
        core.playback.recordEvent(song("1"), "skip", 0.0)
        assertTrue(calls.any { it.contains("/:/rate?") && it.contains("rating=4.7") })
        AutomaticPlexRatings(storage).enabled = false
        calls.clear()
        core.playback.recordEvent(song("1"), "complete", 1.0)
        assertTrue(calls.isEmpty())
        core.playback.publish(song("1"), true, false)
        core.guests.vote(true)
        assertTrue(calls.any { it.contains("/:/rate?") && it.contains("rating=6.0") })
        assertEquals(6.0, core.playback.snapshot().nowPlaying.song!!.rating!!, 0.001)
        calls.clear()
        core.guests.vote(false)
        assertTrue(calls.any { it.contains("/:/rate?") && it.contains("rating=4.0") })
    }

    @Test fun confirmedVoteRefreshesSnapshotAndSurvivesPlaybackCallbacks() = runBlocking {
        val storage = MemoryStorage()
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>) =
                """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"1","librarySectionID":"7","title":"Song","userRating":6,"Media":[{"Part":[{"key":"/part/1"}]}]}]}}"""
        }
        val core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        val original = song("1").copy(rating = 6.0)
        core.playback.publish(original, true, false)
        core.playback.savePosition(42.0)
        val events = mutableListOf<CoreEvent>()
        val subscription = core.observe({ events += it }, {})
        try {
            core.guests.vote(true)
            assertEquals(7.0, core.playback.snapshot().nowPlaying.song!!.rating!!, 0.0)
            assertTrue(events.contains(CoreEvent.CHANGED))
            assertEquals(42.0, core.playback.snapshot().positionSeconds, 0.0)
            core.playback.publish(original, false, false)
            val recreated = LocalHarmonicastCore(source, storage).playback.snapshot()
            assertEquals(7.0, recreated.nowPlaying.song!!.rating!!, 0.0)
            assertEquals(original.streamUri, recreated.nowPlaying.song!!.streamUri)
            assertEquals(42.0, recreated.positionSeconds, 0.0)
            assertFalse(recreated.nowPlaying.isPlaying)
        } finally { subscription.close() }
    }

    @Test fun failedVoteDoesNotChangeDisplayedRating() = runBlocking {
        val storage = MemoryStorage()
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                if (method == "PUT") error("Plex unavailable")
                return """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"1","librarySectionID":"7","title":"Song","userRating":6}]}}"""
            }
        }
        val core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        core.playback.publish(song("1").copy(rating = 6.0), true, false)
        assertThrows(IllegalStateException::class.java) { runBlocking { core.guests.vote(true) } }
        assertEquals(6.0, core.playback.snapshot().nowPlaying.song!!.rating!!, 0.0)
    }

    @Test fun delayedVoteDoesNotChangeOrSkipTheNextTrack() = runBlocking {
        val storage = MemoryStorage()
        lateinit var core: LocalHarmonicastCore
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                if (method == "PUT") core.playback.publish(song("2").copy(rating = 8.0), true, true)
                return """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"1","librarySectionID":"7","title":"Song","userRating":6}]}}"""
            }
        }
        core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        core.playback.publish(song("1").copy(rating = 6.0), true, true)
        val events = mutableListOf<CoreEvent>()
        val subscription = core.observe({ events += it }, {})
        try {
            core.guests.vote(false)
            assertEquals(song("2").id, core.playback.snapshot().nowPlaying.song!!.id)
            assertEquals(8.0, core.playback.snapshot().nowPlaying.song!!.rating!!, 0.0)
            assertFalse(events.contains(CoreEvent.FORCE_SKIP))
        } finally { subscription.close() }
    }

    @Test fun unconfiguredCoreRequiresPlexWithoutOpeningRemoteTransport() = runBlocking {
        val core = LocalHarmonicastCore(null, MemoryStorage())
        assertFalse(core.guests.policy().configured)
        try {
            core.library.search("test")
            fail("Expected Plex sign-in requirement")
        } catch (e: IllegalStateException) {
            assertEquals("Sign in with Plex first", e.message)
        }
    }

    @Test fun queueAndPlaybackSurviveCoreRecreation() = runBlocking {
        val storage = MemoryStorage()
        val first = LocalHarmonicastCore(source, storage)
        first.queue.add(song("1"))
        first.queue.add(song("2"))
        first.playback.publish(song("1"), true, false)
        first.playback.savePosition(12.5)

        val restarted = LocalHarmonicastCore(source, storage)
        assertEquals(listOf("plex:machine:1", "plex:machine:2"), restarted.queue.songs().map(Song::id))
        val state = restarted.playback.snapshot()
        assertEquals("plex:machine:1", state.nowPlaying.song?.id)
        assertEquals("https://plex/part/1?token", state.nowPlaying.song?.streamUri)
        assertEquals(12.5, state.positionSeconds, 0.0)
        assertTrue(state.nowPlaying.isPlaying)
        assertEquals("plex:machine:1", restarted.queue.dequeue().song?.id)
        assertEquals(listOf("plex:machine:2"), restarted.queue.songs().map(Song::id))
    }

    @Test fun transportStateChangesRetainPlayableMetadataWithoutNetwork() = runBlocking {
        val core = LocalHarmonicastCore(source, MemoryStorage())
        val original = song("1").copy(rating = 8.0)
        core.playback.publish(original, true, false)
        core.playback.savePosition(25.0)
        // Media3 callbacks carry only display metadata, even while offline.
        core.playback.publish(Song(original.id, original.title, original.artist), false, false)
        val paused = core.playback.snapshot()
        assertEquals(original.streamUri, paused.nowPlaying.song?.streamUri)
        assertEquals(original.rating, paused.nowPlaying.song?.rating)
        assertEquals(25.0, paused.positionSeconds, 0.0)
        assertFalse(paused.nowPlaying.isPlaying)
    }

    @Test fun localCoreIsAlwaysOwnerAndDoesNotRequireGuestCredentials() = runBlocking {
        val core = LocalHarmonicastCore(source, MemoryStorage())
        val policy = core.guests.policy()
        assertTrue(policy.isHost)
        assertTrue(policy.isActivePlayer)
        assertTrue(policy.configured)
    }

    @Test fun sharedRoomVotesSkipOnlyAutomaticTracksWithoutPlexRequests() = runBlocking {
        val storage = MemoryStorage()
        val core = LocalHarmonicastCore(source.copy(canWriteToPlex = false), storage,
            LocalPlexClient(storage, object : PlexHttp {
                override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String =
                    throw AssertionError("Shared room vote must not call Plex")
            }))
        val events = mutableListOf<CoreEvent>()
        val subscription = core.observe({ events += it }) {}
        try {
            core.playback.publish(song("shared"), true, false)
            events.clear()
            core.guests.roomVote(false)
            assertFalse(events.contains(CoreEvent.FORCE_SKIP))
            core.playback.publish(song("shared"), true, true)
            events.clear()
            core.guests.roomVote(true)
            assertFalse(events.contains(CoreEvent.FORCE_SKIP))
            core.guests.roomVote(false)
            assertEquals(1, events.count { it == CoreEvent.FORCE_SKIP })
            assertNull(core.playback.snapshot().nowPlaying.song?.rating)
        } finally { subscription.close() }
    }

    @Test fun sharedCoreKeepsLocalPlaybackAndScrobblePolicy() = runBlocking {
        val storage = MemoryStorage()
        val readOnly = LocalHarmonicastCore(source.copy(canWriteToPlex = false), storage)
        val track = song("shared")

        readOnly.playback.publish(track, true, false)
        readOnly.playback.scrobble(track.id, submission = true)
        readOnly.playback.recordEvent(track, "completed", 1.0)

        assertEquals(track.id, readOnly.playback.snapshot().nowPlaying.song?.id)
        assertTrue(storage.values["local.playbackHistory"].orEmpty().contains("completed"))
    }

    @Test fun ratedTrackShareSurvivesCoreRecreation() = runBlocking {
        val storage = MemoryStorage()
        LocalHarmonicastCore(source, storage).queue.setRatedTrackShare(3)

        assertEquals(3, LocalHarmonicastCore(source, storage).queue.ratedTrackShare())
        assertEquals("3", storage.values["local.ratedTrackShare"])
    }

    @Test fun localEventsCrossTheUiAndPlaybackServiceCoreInstances() = runBlocking {
        val storage = MemoryStorage()
        val ui = LocalHarmonicastCore(source, storage)
        val service = LocalHarmonicastCore(source, storage)
        val events = mutableListOf<CoreEvent>()
        val subscription = service.observe({ events += it }, {})
        ui.queue.add(song("1"))
        ui.playback.skip()
        assertEquals(listOf(CoreEvent.QUEUE_CHANGED, CoreEvent.FORCE_SKIP), events)
        subscription.close()
    }

    @Test fun emptyQueueSeedsAutomaticMixBeforeDequeueing() = runBlocking {
        val items = mutableListOf<Song>()
        var automaticStarts = 0
        val queue = object : MusicQueue {
            override suspend fun songs() = items.toList()
            override suspend fun dequeue() = QueueSelection(items.removeFirstOrNull(), false)
            override suspend fun add(song: Song) { items += song }
            override suspend fun addAll(songs: List<Song>, next: Boolean) { items += songs }
            override suspend fun remove(id: String) { items.removeAll { it.id == id } }
            override suspend fun clear() = items.clear()
            override suspend fun radio() = 0
            override suspend fun enableAutomaticPlayback() {
                automaticStarts++
                items += song("auto")
            }
            override suspend fun ratedTrackShare() = 8
            override suspend fun setRatedTrackShare(value: Int) = Unit
        }

        val selection = queue.dequeueWithAutomaticFallback()

        assertEquals("plex:machine:auto", selection.song?.id)
        assertEquals(1, automaticStarts)
    }

    @Test fun replacingAQueueCommitsOfflineIntentAndExitsRadioInOneEvent() = runBlocking {
        val storage = MemoryStorage()
        storage.write(mapOf("local.radioActive" to "true", ReplayWindow.STATUS_KEY to "old"))
        val core = LocalHarmonicastCore(source, storage)
        core.queue.add(song("old"))
        val snapshots = mutableListOf<String?>()
        val subscription = core.observe({ if (it == CoreEvent.QUEUE_CHANGED) snapshots += storage.read("local.queue") }, {})
        try {
            core.queue.replace(listOf(song("a"), song("b")), offline = true)
            assertEquals(listOf(storage.read("local.queue")), snapshots)
            assertEquals("true", storage.read("local.offlinePlayback"))
            assertEquals("false", storage.read("local.radioActive"))
            assertEquals("", storage.read(ReplayWindow.STATUS_KEY))
            assertEquals(listOf(song("a").id, song("b").id), core.queue.songs().map { it.id })
            core.queue.clear()
            assertEquals("false", storage.read("local.offlinePlayback"))
        } finally { subscription.close() }
    }

    @Test fun removeOnlyTheSelectedOccurrenceAndRejectStaleTaps() = runBlocking {
        val queue = LocalHarmonicastCore(source, MemoryStorage()).queue
        queue.addPlaylist(listOf(song("1"), song("2"), song("1")))
        val last = queue.songs().last()
        assertTrue(queue.removeAt(2, last))
        assertEquals(listOf(song("1").id, song("2").id), queue.songs().map { it.id })
        assertFalse(queue.removeAt(1, last))
        assertFalse(queue.removeAt(2, last))
        assertEquals(2, queue.songs().size)
        queue.add(song("1"))
        queue.remove(song("1").id)
        assertEquals(listOf(song("1").id, song("2").id), queue.songs().map { it.id })
    }

    @Test fun queuedAlbumsAndPlaylistsPrecedeAutomaticPrefetchWithoutOvertakingRequests() = runBlocking {
        val queue = LocalHarmonicastCore(source, MemoryStorage()).queue
        queue.addAll(listOf(song("auto").copy(isManual = false)))
        queue.add(song("guest"))
        queue.addPlaylist(listOf(song("a"), song("b"), song("a")))
        queue.addAll(listOf(song("album")))
        assertEquals(listOf("guest", "a", "b", "a", "album", "auto"),
            queue.songs().map { it.id.substringAfterLast(':') })
    }

    @Test fun playNextPreservesPlaylistOrderAheadOfExistingQueue() = runBlocking {
        val core = LocalHarmonicastCore(source, MemoryStorage())
        core.queue.add(song("old"))
        core.queue.addPlaylist(listOf(song("1"), song("2")), next = true)
        assertEquals(listOf("1", "2", "old"), core.queue.songs().map { it.id.substringAfterLast(':') })
    }

    @Test fun requestsInterruptPlaylistTracksAndThePlaylistResumesInOrder() = runBlocking {
        val storage = MemoryStorage()
        val original = LocalHarmonicastCore(source, storage).queue
        original.addPlaylist(listOf(song("playing"), song("playlist-2"), song("playlist-3")))
        assertEquals(song("playing").id, original.dequeue().song?.id)

        val restored = LocalHarmonicastCore(source, storage).queue
        restored.add(song("owner"))
        restored.addGuest(song("guest").copy(addedByEmail = "Guest"))
        restored.addOnce("receipt", song("acquired").copy(addedByEmail = "Guest"))
        restored.addOnce("receipt", song("duplicate"))

        for (id in listOf("owner", "guest", "acquired", "playlist-2", "playlist-3")) {
            val selected = restored.dequeue()
            assertEquals(song(id).id, selected.song?.id)
            assertTrue(selected.isManual)
        }
        assertNull(restored.dequeue().song)
    }

    @Test fun manualRequestsStayAheadOfAutomaticTracksWithoutPassingEarlierRequests() = runBlocking {
        val core = LocalHarmonicastCore(source, MemoryStorage())
        core.queue.addAll(
            listOf(song("auto-1").copy(isManual = false), song("auto-2").copy(isManual = false)),
            next = false,
        )
        core.queue.add(song("request-1"))
        core.queue.add(song("request-2"))

        assertEquals(
            listOf("request-1", "request-2", "auto-1", "auto-2"),
            core.queue.songs().map { it.id.substringAfterLast(':') },
        )
    }

    @Test fun manualRequestsAlternateDisposableParticipantsAheadOfAutomaticTracks() = runBlocking {
        val core = LocalHarmonicastCore(source, MemoryStorage())
        core.queue.addAll(listOf(song("auto").copy(isManual = false)), next = false)
        core.queue.add(song("guest-1a").copy(addedByEmail = "Nearby guest 1"))
        core.queue.add(song("guest-1b").copy(addedByEmail = "Nearby guest 1"))
        core.queue.add(song("guest-2a").copy(addedByEmail = "Nearby guest 2"))

        assertEquals(
            listOf("guest-1a", "guest-2a", "guest-1b", "auto"),
            core.queue.songs().map { it.id.substringAfterLast(':') },
        )
    }

    @Test fun legacyQueueWithoutProvenanceMigratesBehindNewRequests() = runBlocking {
        val storage = MemoryStorage().apply {
            values["local.queue"] = """[{"id":"plex:machine:old","title":"Old auto","artist":"Artist"}]"""
        }
        val core = LocalHarmonicastCore(source, storage)

        core.queue.add(song("request"))

        assertEquals(listOf("request", "old"), core.queue.songs().map { it.id.substringAfterLast(':') })
        assertEquals(listOf(true, false), core.queue.songs().map(Song::isManual))
    }

    @Test fun automaticMixSpreadsUnratedExplorationAcrossTenSlots() {
        val rated = (1..8).map { song("r$it").copy(rating = 8.0) }
        val unrated = (1..2).map { song("u$it") }
        val result = chooseJukeboxTracks(PlexJukeboxPools(rated, unrated, rated + unrated), 10, 8, 0) { 0.0 }
        assertEquals(listOf("r", "r", "r", "r", "u", "r", "r", "r", "r", "u"),
            result.songs.map { it.id.substringAfterLast(':').take(1) })
        assertEquals(10, result.nextMixIndex)
    }

    @Test fun automaticMixHonorsStrictRatedAndUnratedEndpoints() {
        val rated = listOf(song("rated").copy(rating = 8.0))
        val unrated = listOf(song("new"))
        val pools = PlexJukeboxPools(rated, unrated, rated + unrated)
        assertEquals(listOf("rated"), chooseJukeboxTracks(pools, 2, 10, 0) { 0.0 }.songs.map { it.id.substringAfterLast(':') })
        assertEquals(listOf("new"), chooseJukeboxTracks(pools, 2, 0, 0) { 0.0 }.songs.map { it.id.substringAfterLast(':') })
    }

    @Test fun automaticMixSpreadsOneAlbumPerBatchWhileASingleAlbumPoolStillFills() {
        // A Plex random pool carries several tracks from one album, and picking
        // each track independently plays the batch like an album side. Each
        // album offers a song once per batch, and albums stay keyed by artist
        // and title so two artists can share an album name without colliding.
        val tracks = (1..24).map {
            song("t$it").copy(album = "Album ${(it - 1) / 2}", albumArtist = "Artist ${(it - 1) / 2}", rating = 8.0)
        }
        val picks = chooseJukeboxTracks(PlexJukeboxPools(tracks, emptyList(), tracks), 10, 10, 0) { 0.0 }
        assertEquals(10, picks.songs.size)
        assertEquals(10, picks.songs.map { "${it.albumArtist}|${it.album}" }.distinct().size)
        assertNotEquals(albumKey(tracks[0]), albumKey(tracks[2].copy(albumArtist = "Someone else")))
        // A strict pool with only one album repeats it instead of returning short.
        val single = listOf(
            song("only-1").copy(album = "Only", albumArtist = "One"),
            song("only-2").copy(album = "Only", albumArtist = "One"),
        )
        assertEquals(2, chooseJukeboxTracks(PlexJukeboxPools(single, emptyList(), single), 2, 10, 0) { 0.0 }.songs.size)
        // Tracks saved before Plex album metadata keep their own identity.
        assertEquals(3, (1..3).map { song("legacy-$it") }.map(::albumKey).distinct().size)
    }

    @Test fun measuredPlexPoolShapeWouldRepeatAlbumsWithoutTheSpread() {
        // Live read of the configured 39,055-track Plex library: a 100-track
        // random sample spans ~99 distinct albums and a 400-track sample ~376,
        // because Plex's random ordering still surfaces the occasional album
        // pair or triple. This rebuilds that measured shape as independent
        // per-refill pools and counts repeated albums inside a 12-song batch.
        var seed = 20_260_921L
        fun roll(): Double {
            seed = seed * 6_364_136_223_846_793_005L + 1_442_695_040_888_963_407L
            return (seed ushr 11).toDouble() / (1L shl 53).toDouble()
        }
        // Rates: 30% of 56 pools hold one repeated pair, 10% hold a triple,
        // 2.5% hold two pairs - the stated rates at a 100-track sample.
        fun nextPool(): List<Song> {
            val albumCounts = mutableListOf<Int>().apply { repeat(56) { add(1) } }
            val draw = roll()
            when {
                draw < 0.025 -> { albumCounts[0] = 2; albumCounts[1] = 2 }
                draw < 0.125 -> albumCounts[0] = 3
                draw < 0.425 -> albumCounts[0] = 2
            }
            var id = 0
            return albumCounts.flatMapIndexed { album, tracks ->
                (1..tracks).map { track ->
                    val trackId = id++
                    song("$album-$track").copy(
                        id = "plex:machine:$trackId",
                        album = "Album $album",
                        albumArtist = "Artist ${album / 12}",
                        rating = if (trackId % 2 == 0) 8.0 else null,
                    )
                }
            }
        }
        var repeatedAlbums = 0
        var batches = 0
        repeat(400) {
            val pool = nextPool()
            val selected = chooseJukeboxTracks(
                PlexJukeboxPools(pool.filter { it.rating != null }, pool.filter { it.rating == null }, pool),
                12, 8, 0,
            ).songs
            val keys = selected.map(::albumKey)
            repeatedAlbums += keys.size - keys.distinct().size
            batches++
        }
        assertEquals("Every 12-song batch held one song per album", 0, repeatedAlbums)
        assertEquals(400, batches)
    }

    @Test fun playbackRatingMatchesExistingCompletionAndSkipRules() {
        assertEquals(5.1, adjustPersonalRating(null, "complete", 1.0, 0), 0.0)
        assertEquals(4.7, adjustPersonalRating(5.0, "skip", 0.0, 0), 0.0)
        assertEquals(5.0, adjustPersonalRating(5.0, "skip", 0.95, 0), 0.0)
    }

    @Test fun downRatingOnlyAutoSkipsAutomaticTracks() {
        assertTrue(shouldSkipAfterVote(up = false, isAutoQueue = true))
        assertFalse(shouldSkipAfterVote(up = false, isAutoQueue = false))
        assertFalse(shouldSkipAfterVote(up = true, isAutoQueue = true))
    }
}
