package io.github.sneedster.harmonicast

import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaylistPagesTest {
    private val source = PersonalPlexSource("secret", "https://music", "machine", "Server", "1", "Music")
    private val storage = object : ProfileStorage {
        val values = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun read(key: String) = values[key]
        override fun write(values: Map<String, String>) { this.values.putAll(values) }
    }
    private val home = HomeProfileStore(storage).apply { savePersonalSource(source) }
    private var playlists = mapOf(1 to (1..88).toList(), 2 to (101..184).toList(), 3 to (201..241).toList())
    private var deleted = emptySet<Int>()
    private var low = emptySet<Int>()
    private var foreign = emptySet<Int>()
    private var badTotal = 0
    private var badOffset = 0
    private var onRead: suspend (String) -> Unit = {}
    private fun playlist(id: Int) = "plex-playlist:machine:$id"
    private val request = Song("requested", "Guest pick", "Artist", streamUri = "https://music/part", addedByEmail = "guest")
    private val client = LocalPlexClient(storage, object : PlexHttp {
        override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
            assertEquals("GET", method)
            val uri = url.toHttpUrl()
            onRead(uri.encodedPath)
            val rows = JSONArray()
            val body = JSONObject().put("Metadata", rows)
            val listing = uri.pathSegments.first() == "playlists"
            val keys = if (listing) {
                val ids = playlists.getValue(uri.pathSegments[1].toInt())
                val start = uri.queryParameter("X-Plex-Container-Start")!!.toInt()
                val count = uri.queryParameter("X-Plex-Container-Size")!!.toInt()
                assertEquals(1000, count)
                assertNotNull(uri.queryParameter("excludeElements"))
                body.put("offset", start + badOffset).put("totalSize", ids.size + badTotal)
                ids.drop(start).take(count)
            } else {
                require(uri.encodedPath.startsWith("/library/metadata/"))
                val keys = uri.pathSegments.last().split(",").map(String::toInt)
                assertTrue(keys.size <= 40 && keys.distinct() == keys)
                keys.reversed().filterNot { it in deleted }
            }
            for (i in keys) {
                val row = JSONObject().put("ratingKey", i.toString()).put("playlistItemID", 10000L + rows.length() +
                    (uri.queryParameter("X-Plex-Container-Start")?.toLong() ?: 0L)).put("type", if (i == -1) "album" else "track")
                    .put("librarySectionID", if (i in foreign) "2" else "1")
                if (i in low) row.put("userRating", 0.1)
                if (!listing) row.put("title", "Song $i").put("grandparentTitle", "Artist")
                    .put("Media", JSONArray().put(JSONObject().put("Part", JSONArray().put(
                        JSONObject().put("key", "/library/parts/$i.mp3")))))
                rows.put(row)
            }
            return JSONObject().put("MediaContainer", body).toString()
        }
    })
    private fun player() = LocalHarmonicastCore(source, storage, client)
    private val core = player()
    private suspend fun take(count: Int, queue: MusicQueue = core.queue): List<Int> =
        List(count) { queue.dequeue().song!!.title.removePrefix("Song ").toInt() }

    @Test fun regularPlaylistKeepsItsOrderWhileAutomaticRunsExcludeLowRatingsAcrossRestarts() = runBlocking {
        low = setOf(1, 2, 44, 86)
        val queue = core.queue
        assertEquals(88, queue.loadPlaylist(playlist(1), PlaylistAction.PLAY))
        assertEquals((1..88).toList(), take(88))
        assertEquals(84, queue.loadPlaylist(playlist(1), PlaylistAction.SHUFFLE))
        assertTrue(queue.songs().all { it.origin == SongOrigin.PLAYLIST_SHUFFLE })
        assertEquals((1..88).filterNot { it in low }, take(84, player().queue).sorted())
        val start = PlaylistStart(0, "plex:machine:1", 10000)
        assertEquals(85, queue.loadPlaylist(playlist(1), PlaylistAction.PLAY, start, smart = true))
        assertEquals(listOf(1, 3), take(2))
        low += 80
        assertEquals((4..88).filterNot { it in low }, take(82, player().queue))
        assertNull(queue.dequeue().song)
    }

    @Test fun playNextCoversAllPagesBeforeTheRequestAlreadyInTheQueue() = runBlocking {
        val queue = core.queue
        queue.add(request)
        val original = queue.view().rowId(0)
        queue.loadPlaylist(playlist(1), PlaylistAction.NEXT)
        assertEquals((1..40).toList(), take(40))
        val restored = player()
        val prepared = restored.prepareNext(requirePlayable = true)!!
        assertEquals("Song 41", prepared.song.title)
        assertTrue(restored.consumePrepared(prepared))
        assertEquals((42..88).toList(), take(47, restored.queue))
        assertEquals(original, restored.queue.view().rowId(0))
        assertEquals(request, restored.queue.dequeue().song)
        assertNull(restored.queue.dequeue().song)
    }

    @Test fun stackedPlayNextSelectionsKeepTheirPlaceDuringEarlyPrefetchAndRemoval() = runBlocking {
        val queue = core.queue
        queue.loadPlaylist(playlist(1), PlaylistAction.PLAY)
        queue.add(request)
        queue.loadPlaylist(playlist(2), PlaylistAction.NEXT)
        queue.loadPlaylist(playlist(3), PlaylistAction.NEXT)
        val view = queue.view()
        assertTrue(queue.removeAt(10, view.songs[10], view.rowId(10)))
        queue.prefetchPlaylist(40)
        val expected = (201..241).filter { it != 211 } + (101..184)
        assertEquals(expected, take(expected.size, player().queue))
        assertEquals(request, queue.dequeue().song)
        assertEquals((1..88).toList(), take(88))
        assertNull(queue.dequeue().song)
    }

    @Test fun aNewRequestStillInterruptsEveryPageOfAPlayNextSelection() = runBlocking {
        for (kind in listOf("guest", "owner", "acquisition")) {
            val queue = core.queue
            queue.add(request)
            queue.loadPlaylist(playlist(1), PlaylistAction.NEXT)
            assertEquals((1..40).toList(), take(40))
            val another = request.copy(id = kind, title = "Later", addedByEmail = kind)
            when (kind) {
                "guest" -> queue.addGuest(another)
                "owner" -> queue.add(another)
                else -> repeat(2) { queue.addOnce("new-order", another) }
            }
            val restored = player().queue
            assertEquals(request, restored.dequeue().song)
            assertEquals(another, restored.dequeue().song)
            assertEquals((41..88).toList(), take(48, restored))
            assertNull(restored.dequeue().song)
        }
    }

    /** A plain list has no pages. Compare it with the stored queue after each
     * edit, including the gaps shown in Up next. Use repeated keys so that
     * removing the first matching title instead of the selected row fails. */
    @Test fun pagedEditsMatchTheFullOrderAcrossReopensAndRepeatedKeys() = runBlocking {
        val random = kotlin.random.Random(314159)
        playlists = listOf(39, 40, 41, 79, 80, 81, 123).mapIndexed { i, size ->
            i + 1 to List(size) { i * 20 + random.nextInt(1, 13) }
        }.toMap()
        val order = mutableListOf<Int>()
        fun number(song: Song) = song.title.removePrefix("Song ").toInt()
        fun checkVisible(view: QueueView, step: Int): List<Int> {
            val gaps = PlaylistPages.read(storage).breaks(view.songs)
            assertEquals("size at $step", order.size, view.songs.size + gaps.values.sum())
            var deferred = 0
            return view.songs.mapIndexed { index, song ->
                deferred += gaps[index] ?: 0
                val position = index + deferred
                assertEquals("row $index at $step", order[position], number(song))
                position
            }
        }
        repeat(180) { step ->
            val queue = if (step % 3 == 0) player().queue else core.queue
            val view = queue.view()
            val positions = checkVisible(view, step)
            when (if (order.size > 250) 0 else random.nextInt(10)) {
                0, 1, 2 -> {
                    val id = playlists.keys.random(random)
                    val tracks = playlists.getValue(id)
                    val action = when {
                        order.size > 250 -> PlaylistAction.PLAY
                        random.nextBoolean() -> PlaylistAction.NEXT
                        else -> PlaylistAction.QUEUE
                    }
                    queue.loadPlaylist(playlist(id), action)
                    when (action) {
                        PlaylistAction.PLAY -> {
                            order.removeAll { it > 0 }
                            order.add(0, tracks.first())
                            order.addAll(tracks.drop(1))
                        }
                        PlaylistAction.NEXT -> order.addAll(0, tracks)
                        else -> order.addAll(tracks)
                    }
                }
                3 -> {
                    // One participant. Outstanding requests keep their relative order.
                    val key = -step - 1
                    queue.add(request.copy(id = "request-$step", title = "Song $key"))
                    order.add(key)
                    order.sortBy { it > 0 }
                }
                4, 5 -> if (positions.isNotEmpty()) {
                    val index = positions.indices.random(random)
                    val row = view.rowId(index)
                    assertTrue(queue.removeAt(index, view.songs[index], row))
                    assertFalse(queue.removeAt(index, view.songs[index], row))
                    order.removeAt(positions[index])
                }
                6, 7 -> queue.prefetchPlaylist(random.nextInt(1, 90))
                else -> {
                    val count = minOf(order.size, random.nextInt(1, 15))
                    assertEquals("play at $step", order.take(count), take(count, queue))
                    order.subList(0, count).clear()
                }
            }
        }
        checkVisible(core.queue.view(), 180)
        assertEquals(order, take(order.size, player().queue))
        assertNull(core.queue.dequeue().song)
    }

    @Test fun connectingASonicPathKeepsTheDestinationAndEveryDeferredPlaylistPage() = runBlocking {
        val queue = core.queue
        queue.loadPlaylist(playlist(1), PlaylistAction.PLAY)
        val current = checkNotNull(queue.dequeue().song)
        core.playback.publish(current, true)
        val view = queue.view()
        val destination = view.songs.first()
        val extra = destination.copy(id = "plex:machine:900", title = "Song 900")
        assertTrue(queue.connectNext(view.rowId(0), listOf(current, extra, destination)))
        assertEquals(1, queue.view().indexOfRow(view.rowId(0)))
        assertEquals(listOf(900) + (2..88).toList(), take(88, player().queue))
    }

    @Test fun firstNextAndAppendPreserveExactBoundariesThroughRefillsAndRestart() = runBlocking {
        val queue = core.queue
        queue.add(request)
        assertEquals(88, queue.loadPlaylist(playlist(1), PlaylistAction.PLAY))
        assertEquals(listOf(1), take(1))
        assertEquals(request, queue.dequeue().song)
        queue.loadPlaylist(playlist(2), PlaylistAction.QUEUE)
        queue.loadPlaylist(playlist(3), PlaylistAction.NEXT)
        assertEquals(119, queue.songs().size)
        assertEquals(93, PlaylistPages.read(storage).pending)
        assertEquals(listOf(40, 79, 119), PlaylistPages.read(storage).segments.map { it.before })
        val again = player().queue
        val expected = playlists.getValue(3) + playlists.getValue(1).drop(1) + playlists.getValue(2)
        assertEquals(expected, take(expected.size, again))
        assertNull(again.dequeue().song)
        assertEquals("", storage.read(SmartOrderStore.ORDER))
    }

    @Test fun repeatedIdsAcrossPagesAndSelectiveRemovalPreservePlaylistOrder() = runBlocking {
        val entries = List(165) { it % 7 + 1 }
        playlists = mapOf(1 to entries)
        val queue = core.queue
        queue.loadPlaylist(playlist(1), PlaylistAction.PLAY)
        val target = queue.songs()[20]
        assertNull(target.origin)
        assertTrue(queue.removeAt(20, target))
        val other = request.copy(id = "later", title = "Song 90")
        queue.addPlaylist(listOf(other))
        queue.addPlaylist(listOf(other.copy(title = "Song 91")), next = true)
        val expected = listOf(91) + entries.filterIndexed { index, _ -> index != 20 } + 90
        assertEquals(expected, take(expected.size))
        assertNull(queue.dequeue().song)
    }

    @Test fun startingAtADuplicateVerifiesTheOccurrenceAndContinuesToTheEnd() = runBlocking {
        playlists = mapOf(1 to List(125) { it % 5 + 1 })
        val start = PlaylistStart(52, "plex:machine:3", 10052L)
        val queue = core.queue
        queue.add(request)
        val progress = mutableListOf<Pair<Int, Int>>()
        assertEquals(73, queue.loadPlaylist(playlist(1), PlaylistAction.PLAY, start) { n, total -> progress += n to total })
        assertEquals(listOf(73 to 73), progress)
        assertEquals(listOf(3), take(1))
        assertEquals(request, queue.dequeue().song)
        val waiting = queue.songs()
        assertTrue(runCatching { queue.loadPlaylist(playlist(1), PlaylistAction.PLAY, start.copy(itemId = 10047L)) }
            .exceptionOrNull() is PlaylistChanged)
        assertTrue(runCatching { queue.loadPlaylist(playlist(1), PlaylistAction.PLAY, start.copy(songId = "plex:machine:2")) }
            .exceptionOrNull() is PlaylistChanged)
        assertEquals(waiting, queue.songs())
        assertEquals(playlists.getValue(1).drop(53), take(72))
    }

    @Test fun fullOrderIncludesEveryPageAndDuplicateWhileFilteringForeignRows() = runBlocking {
        playlists = mapOf(1 to ((1..40325).toList() + listOf(1,1,-1)))
        foreign = setOf(345, 1001, 35001)
        val progress = mutableListOf<Int>()
        val actual = client.playlistOrder(source, playlist(1), shuffle = true) { loaded, total ->
            assertEquals(40328, total)
            progress += loaded
        }
        assertEquals((1000..40000 step 1000).toList() + 40328, progress)
        assertEquals(playlists.getValue(1).filter { it > 0 && it !in foreign }.sorted().map(Int::toLong), actual.sorted())
        assertNotEquals(actual.sorted(), actual)
    }

    @Test fun aTrackDeletedBetweenThePositionCheckAndMetadataLookupCannotStartANeighbor() = runBlocking {
        core.queue.add(request)
        deleted = setOf(43)
        val failure = runCatching {
            core.queue.loadPlaylist(playlist(1), PlaylistAction.PLAY, PlaylistStart(42, "plex:machine:43", 10042))
        }.exceptionOrNull()
        assertTrue(failure is PlaylistChanged)
        assertEquals(listOf(request), core.queue.songs())
    }

    @Test fun nextRequestTakesPriorityDuringConcurrentRefillsAndChangedHeadIsNotConsumed() = runBlocking {
        val queue = core.queue
        queue.loadPlaylist(playlist(1), PlaylistAction.PLAY)
        queue.loadPlaylist(playlist(2), PlaylistAction.QUEUE)
        assertEquals((1..40).toList(), take(40))
        val waiting = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        onRead = { waiting.complete(Unit); finish.await() }
        val candidate = async { core.prepareNext() }
        waiting.await()
        val also = async { player().queue.enableAutomaticPlayback() }
        yield()
        queue.addGuest(request)
        finish.complete(Unit)
        also.await()
        val guest = candidate.await()!!
        assertEquals(request, guest.song)
        assertEquals(listOf(40, 80), PlaylistPages.read(storage).segments.map { it.before })
        assertTrue(core.consumePrepared(guest))
        assertFalse(core.consumePrepared(guest))
        assertEquals((41..88).toList() + (101..184).toList(), take(132))
    }

    @Test fun deletedPagesAreSkippedButATemporaryFaultLeavesTheOrderRetryable() = runBlocking {
        val queue = core.queue
        queue.loadPlaylist(playlist(1), PlaylistAction.PLAY)
        queue.loadPlaylist(playlist(2), PlaylistAction.QUEUE)
        take(40)
        deleted = (41..88).toSet()
        onRead = { throw java.io.IOException() }
        assertTrue(runCatching { queue.dequeue() }.isFailure)
        assertEquals(92, PlaylistPages.read(storage).pending)
        onRead = {}
        assertEquals((101..184).toList(), take(84))
        assertNull(queue.dequeue().song)
    }

    @Test fun aWholeDeletedPlexBatchIsSkippedButForbiddenAndBusyAreRetryable() = runBlocking {
        val queue = core.queue
        queue.loadPlaylist(playlist(1), PlaylistAction.PLAY)
        take(40)
        val cursor = storage.read(SmartOrderStore.ORDER)
        for (code in listOf(401, 403, 429, 503)) {
            onRead = { throw PlexRequestFailure(code) }
            assertTrue(runCatching { queue.dequeue() }.exceptionOrNull() is PlexRequestFailure)
            assertEquals(cursor, storage.read(SmartOrderStore.ORDER))
        }
        onRead = { if (it.startsWith("/library/metadata/41,")) throw PlexRequestFailure(404) }
        assertEquals((81..88).toList(), take(8))
        assertEquals(0, PlaylistPages.read(storage).pending)
    }

    @Test fun prefetchExpandsOnlyTheFirstVisibleBoundaryAndKeepsRequestsInFront() = runBlocking {
        val queue = core.queue
        queue.loadPlaylist(playlist(1), PlaylistAction.PLAY)
        queue.loadPlaylist(playlist(2), PlaylistAction.QUEUE)
        queue.add(request)
        assertEquals(mapOf(41 to 48, 81 to 44), PlaylistPages.read(storage).breaks(queue.songs()))
        queue.prefetchPlaylist(12)
        assertEquals(81, queue.songs().size)
        assertEquals(request, queue.dequeue().song)
        assertEquals((1..28).toList(), take(28))
        val prepared = core.prepareNext()!!
        assertEquals(mapOf(12 to 48, 52 to 44), PlaylistPages.read(storage).breaks(queue.songs()))
        queue.prefetchPlaylist(12)
        assertTrue(core.stillNext(prepared))
        assertEquals(mapOf(52 to 8, 92 to 44), PlaylistPages.read(storage).breaks(queue.songs()))
        queue.prefetchPlaylist(Int.MAX_VALUE)
        // Sixty songs from the first list, then forty already loaded from the second.
        assertEquals(mapOf(100 to 44), PlaylistPages.read(storage).breaks(queue.songs()))
        assertEquals((29..88).toList() + (101..184).toList(), take(144))
        assertTrue(PlaylistPages.read(storage).breaks(queue.songs()).isEmpty())
    }

    @Test fun aLostOrderFileCannotBlockLaterPlaylistsOrTriggerAnUnrelatedAutomaticMix() = runBlocking {
        val queue = core.queue
        queue.loadPlaylist(playlist(1), PlaylistAction.PLAY)
        queue.loadPlaylist(playlist(2), PlaylistAction.QUEUE)
        take(40)
        val pages = PlaylistPages.read(storage)
        val lost = pages.segments.first().copy(order = "file-00000000-1111-2222-3333-444444444444")
        storage.write(mapOf(SmartOrderStore.ORDER to pages.copy(segments = listOf(lost, pages.segments.last())).encode()))
        queue.add(request)
        assertEquals(request, queue.dequeue().song)
        assertEquals((101..184).toList(), take(84))
        val remaining = PlaylistPages.read(storage)
        assertTrue(remaining.incomplete && remaining.finite)
        assertTrue(remaining.segments.isEmpty())
        assertNull(queue.dequeueWithAutomaticFallback().song)
        queue.clear()
        assertEquals(PlaylistPages(), PlaylistPages.read(storage))
    }

    @Test fun aDamagedContinuationLeavesLoadedSongsAndNewRequestsPlayable() = runBlocking {
        val queue = core.queue
        queue.loadPlaylist(playlist(1), PlaylistAction.PLAY)
        storage.write(mapOf(SmartOrderStore.ORDER to "{broken"))
        queue.add(request)
        assertTrue(PlaylistPages.read(storage).incomplete)
        assertEquals(request, queue.dequeue().song)
        assertEquals((1..40).toList(), take(40))
        assertNull(queue.dequeueWithAutomaticFallback().song)
        assertEquals(88, queue.loadPlaylist(playlist(1), PlaylistAction.PLAY))
        assertFalse(PlaylistPages.read(storage).incomplete)
    }

    @Test fun cancellationAccountChangeAndInvalidServerPagesDoNotReplaceTheQueue() = runBlocking {
        val queue = core.queue
        queue.add(request)
        badOffset = 1
        assertTrue(runCatching { queue.loadPlaylist(playlist(1), PlaylistAction.PLAY) }.isFailure)
        badOffset = 0
        badTotal = 2
        assertTrue(runCatching { queue.loadPlaylist(playlist(1), PlaylistAction.PLAY) }.isFailure)
        badTotal = 0
        val waiting = CompletableDeferred<Unit>()
        onRead = { if (it.startsWith("/library")) { waiting.complete(Unit); awaitCancellation() } }
        val job = launch { queue.loadPlaylist(playlist(1), PlaylistAction.SHUFFLE) }
        waiting.await()
        job.cancelAndJoin()
        assertEquals(listOf(request), queue.songs())
        onRead = { home.clearPersonalSource() }
        assertTrue(runCatching { queue.loadPlaylist(playlist(1), PlaylistAction.PLAY) }.isFailure)
        assertTrue(queue.songs().isEmpty())
        assertEquals("", storage.read(SmartOrderStore.ORDER))
    }
}
