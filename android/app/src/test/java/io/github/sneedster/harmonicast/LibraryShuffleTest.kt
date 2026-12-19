package io.github.sneedster.harmonicast

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

class LibraryShuffleTest {
    private val source = PersonalPlexSource("token", "https://plex", "machine", "Server", "7", "Music")
    private class Memory : ProfileStorage {
        val values = ConcurrentHashMap<String, String>()
        override fun read(key: String) = values[key]
        override fun write(values: Map<String, String>) = this.values.putAll(values)
    }

    private class Library(val size: Int) : PlexHttp {
        val offsets = ConcurrentLinkedQueue<Int>()
        var beforeRead: suspend () -> Unit = {}
        var unavailable = emptySet<Int>()
        var recent = emptySet<Int>()
        var low = emptySet<Int>()
        override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
            assertEquals("GET", method)
            val request = url.toHttpUrl()
            assertEquals("/library/sections/7/all", request.encodedPath)
            assertEquals("10", request.queryParameter("type"))
            assertEquals("titleSort:asc", request.queryParameter("sort"))
            assertNull(request.queryParameter("userRating"))
            assertFalse("userRating" in request.queryParameter("excludeFields").orEmpty().split(","))
            val start = request.queryParameter("X-Plex-Container-Start")!!.toInt()
            val count = request.queryParameter("X-Plex-Container-Size")!!.toInt()
            assertTrue(count in 1..100 || (count == 1000 && request.queryParameter("excludeFields") != null))
            offsets.add(start)
            beforeRead()
            val rows = (start until minOf(size, start + count)).joinToString(",") { i ->
                val rating = if (i in low) ""","userRating":0.9""" else when (i % 3) {
                    0 -> ""","userRating":1"""
                    1 -> ""","userRating":10"""
                    else -> ""
                }
                val played = if (i in recent) ""","lastViewedAt":1700000000""" else ""
                val media = if (i in unavailable) "" else ""","Media":[{"Part":[{"key":"/part/$i"}]}]"""
                """{"type":"track","ratingKey":"$i","title":"Song $i","parentTitle":"Same"$rating$played$media}"""
            }
            return """{"MediaContainer":{"totalSize":$size,"offset":$start,"Metadata":[$rows]}}"""
        }
    }

    @Test fun everyPositionAppearsOncePerPassIncludingTheLastPartialPage() {
        for (size in listOf(0, 1, 2, 99, 101, 401, 39_055, 100_003)) {
            val deck = ShuffleDeck(size, 314159)
            val order = deck.positions()
            assertArrayEquals(IntArray(size) { it }, order.sortedArray())
            if (size > 1) {
                val saved = deck.copy(cursor = size / 2)
                val resumed = ShuffleDeck.resume(saved.encode(), size)
                assertEquals(saved, resumed)
                assertArrayEquals(order, resumed.positions())
            }
        }
    }

    @Test fun seededFirstPicksCoverTheLibraryAndDoNotFavorEarlyOrRatedRows() {
        val hits = IntArray(10)
        repeat(5000) { seed ->
            val first = ShuffleDeck(1000, seed.toLong()).positions().first()
            hits[first / 100]++
        }
        assertTrue(hits.contentToString(), hits.all { it in 400..600 })
    }

    @Test fun realQueueAcrossRestartsVisitsEveryPlayableTrackEvenOnStrictRatedSettings() = runBlocking {
        val memory = Memory()
        ReplayWindow(memory).days = 0
        val http = Library(417).apply { unavailable = setOf(14, 245) }
        memory.write(mapOf("local.ratedTrackShare" to "10", "local.jukeboxMixIndex" to "53",
            "local.mixDiscovery" to "UNPLAYED", ShuffleDeck.KEY to ShuffleDeck(http.size, 107).encode()))
        val actual = mutableListOf<Int>()
        while (actual.size < http.size - http.unavailable.size) {
            val queue = LocalHarmonicastCore(source, memory, LocalPlexClient(memory, http)).queue
            if (actual.isEmpty()) queue.resetAutomaticTail(MixDiscovery.SHUFFLE)
            queue.enableAutomaticPlayback()
            assertTrue(queue.songs().isNotEmpty())
            while (true) {
                val next = queue.dequeue().song ?: break
                assertFalse(next.isManual)
                actual += next.id.substringAfterLast(':').toInt()
            }
        }
        val expected = ShuffleDeck(http.size, 107).positions().filterNot { it in http.unavailable }
        assertEquals(expected, actual)
        assertEquals("53", memory.read("local.jukeboxMixIndex"))
        assertEquals(MixDiscovery.SHUFFLE, MixPresetStore(memory).discovery)
        HomeProfileStore(memory).clearPersonalSource()
        assertEquals("", memory.read(ShuffleDeck.KEY))
    }

    @Test fun shuffleRespectsBothReplaySourcesCurrentSongAndUnplayableRows() = runBlocking {
        val memory = Memory()
        val http = Library(8).apply { recent = setOf(1); unavailable = setOf(4) }
        val now = 1_700_000_001_000L
        RecentTrackPlays(memory).record("plex:machine:2", now)
        val core = LocalHarmonicastCore(source, memory, LocalPlexClient(memory, http), nowMillis = { now })
        core.playback.publish(Song("plex:machine:3", "Now", "Artist", streamUri = "https://plex/part/3"), false, false)
        core.queue.resetAutomaticTail(MixDiscovery.SHUFFLE)
        core.queue.enableAutomaticPlayback()
        assertEquals(setOf(0, 5, 6, 7), core.queue.songs().map { it.id.substringAfterLast(':').toInt() }.toSet())
    }

    @Test fun explicitMixSwitchPreservesRequestsAndRejectsLateShuffleResponses() = runBlocking {
        val memory = Memory()
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val http = Library(500).apply { beforeRead = { arrived.complete(Unit); release.await() } }
        val queue = LocalHarmonicastCore(source, memory, LocalPlexClient(memory, http)).queue
        queue.resetAutomaticTail(MixDiscovery.SHUFFLE)
        val pending = async { queue.enableAutomaticPlayback() }
        arrived.await()
        val request = Song("request", "Requested", "Guest")
        queue.add(request)
        queue.resetAutomaticTail(MixDiscovery.STANDARD)
        release.complete(Unit)
        pending.await()
        assertEquals(listOf(request.id), queue.songs().map { it.id })
        assertEquals(MixDiscovery.STANDARD, MixPresetStore(memory).discovery)
        assertNull(memory.read(ShuffleDeck.KEY))
    }

    @Test fun changingTheRatingCutoffDuringARefillRechecksTheSamePermutation() = runBlocking {
        val memory = Memory()
        ReplayWindow(memory).days = 0
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val http = Library(500).apply { beforeRead = { arrived.complete(Unit); release.await() } }
        val deck = ShuffleDeck(http.size, 12345)
        memory.write(mapOf(ShuffleDeck.KEY to deck.encode()))
        val queue = LocalHarmonicastCore(source, memory, LocalPlexClient(memory, http)).queue
        queue.resetAutomaticTail(MixDiscovery.SHUFFLE)
        val pending = async { queue.enableAutomaticPlayback() }
        arrived.await()
        MinimumRating(20).save(memory)
        release.complete(Unit)
        pending.await()
        val expected = deck.positions().filter { it % 3 != 0 }.take(5)
        assertEquals(expected.map { "plex:machine:$it" }, queue.songs().map { it.id })
        val report = checkNotNull(ShuffleReport.read(memory))
        assertEquals(20, report.minimumStep)
        assertEquals(5, report.added)
        assertEquals(deck.positions().indexOf(expected.last()) + 1, report.checked)
        assertEquals(report.checked - 5, report.belowMinimum)
    }

    @Test fun aLateRequestCannotMakeTheDeckAdvancePastSongsThatDidNotFit() = runBlocking {
        val memory = Memory()
        ReplayWindow(memory).days = 0
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val http = Library(500).apply { beforeRead = { arrived.complete(Unit); release.await() } }
        val deck = ShuffleDeck(http.size, 12345)
        memory.write(mapOf(ShuffleDeck.KEY to deck.encode()))
        val queue = LocalHarmonicastCore(source, memory, LocalPlexClient(memory, http)).queue
        queue.resetAutomaticTail(MixDiscovery.SHUFFLE)
        val pending = async { queue.enableAutomaticPlayback() }
        arrived.await()
        val request = Song("request", "Guest pick", "Guest", streamUri = "https://plex/part/request", albumArtist = "Guest")
        queue.add(request)
        release.complete(Unit)
        pending.await()
        assertEquals(request.id, queue.dequeue().song?.id)
        queue.enableAutomaticPlayback()
        val expected = deck.positions().take(5).map { "plex:machine:$it" }
        assertEquals(expected, List(5) { queue.dequeue().song?.id })
        assertEquals(5, ShuffleDeck.progress(memory.read(ShuffleDeck.KEY))?.cursor)
        assertEquals(5, ShuffleReport.read(memory)?.added)
    }

    @Test fun largeRollingRefillsUseOneRowPerPickAndResumeAfterTransportFailure() = runBlocking {
        val memory = Memory()
        val http = Library(39_055)
        val client = LocalPlexClient(memory, http)
        val deck = ShuffleDeck(http.size, 314159)
        val positions = deck.positions()
        var state = deck.encode()
        repeat(75) { cursor ->
            val batch = client.shuffleLibrary(source, state, 1, ShuffleTally(0, 0, null, emptyList(), emptyMap()))
            assertEquals("plex:machine:${positions[cursor]}", batch.songs.single().id)
            state = batch.deck.encode()
        }
        assertEquals(75, http.offsets.size)
        memory.write(mapOf(ShuffleDeck.KEY to state))
        val queue = LocalHarmonicastCore(source, memory, client).queue
        queue.resetAutomaticTail(MixDiscovery.SHUFFLE)
        http.beforeRead = { throw java.io.IOException("Offline") }
        try {
            queue.enableAutomaticPlayback()
            fail("Expected a transport error")
        } catch (_: java.io.IOException) { }
        assertEquals(state, memory.read(ShuffleDeck.KEY))
        assertTrue(memory.read(ReplayWindow.STATUS_KEY).orEmpty().contains("Plex"))
        http.beforeRead = {}
        queue.enableAutomaticPlayback()
        assertEquals("plex:machine:${positions[75]}", queue.songs().first().id)
        assertEquals("", memory.read(ReplayWindow.STATUS_KEY))
    }

    @Test fun smallLibraryFindsTheOnlyEligibleTrackEvenAtTheEndOfTheOrder() = runBlocking {
        val http = Library(99)
        val deck = ShuffleDeck(http.size, 123)
        val only = "plex:machine:${deck.positions().last()}"
        val waiting = (0 until http.size).map { Song("plex:machine:$it", "Queued", "Artist") }.filterNot { it.id == only }
        val batch = LocalPlexClient(Memory(), http).shuffleLibrary(source, deck.encode(), 12,
            ShuffleTally(0, 0, null, waiting, emptyMap()))
        assertEquals(only, batch.songs.single().id)
        assertEquals(1, http.offsets.size)
    }

    @Test fun sparseShuffleAndReadOnlyScanAgreeOnTheLastTwoEligibleTracks() = runBlocking {
        val http = Library(2503)
        val deck = ShuffleDeck(http.size, 359)
        val last = deck.positions().takeLast(2)
        http.low = (0 until http.size).toSet() - last.toSet()
        val storage = Memory()
        val client = LocalPlexClient(storage, http)
        val tally = ShuffleTally(1, 0, null, emptyList(), emptyMap())
        val batch = client.shuffleLibrary(source, deck.encode(), 2, tally)
        assertEquals(last.map { "plex:machine:$it" }, batch.songs.map { it.id })
        val report = tally.report(batch.examined, 2)
        assertEquals(http.size - 2, report.belowMinimum)
        assertEquals(2, report.eligible)
        assertEquals(37, http.offsets.size)
        storage.write(mapOf(ShuffleReport.KEY to report.encode()))
        assertEquals(report, ShuffleReport.read(storage))
        val scan = client.scanForShuffle(source, ShuffleTally(1, 0, null, emptyList(), emptyMap())) { _, _ -> }
        assertEquals(report.copy(added = null), scan)
        val all = client.scanForShuffle(source, ShuffleTally(1, 0, null, emptyList(), emptyMap(), MinimumRating.OFF)) { _, _ -> }
        assertEquals(http.size, all.eligible)
        assertEquals(0, all.belowMinimum)
    }

    @Test fun sparseLibraryFindsTheVeryLastEligibleTrackAndReturnsFullMetadata() = runBlocking {
        val http = Library(2503)
        val deck = ShuffleDeck(http.size, 359)
        val only = deck.positions().last()
        val now = 1_700_000_001_000L
        http.recent = (0 until http.size).filterNot { it == only }.toSet()
        val tally = ShuffleTally(now, 7, null, emptyList(), emptyMap())
        val batch = LocalPlexClient(Memory(), http).shuffleLibrary(source, deck.encode(), 4, tally)
        assertEquals("plex:machine:$only", batch.songs.single().id)
        assertEquals("Song $only", batch.songs.single().title)
        assertEquals(http.size, batch.deck.cursor)
        assertFalse(batch.more)
        val report = tally.report(batch.examined, batch.songs.size)
        assertEquals(http.size - 1, report.plex)
        assertEquals(1, report.eligible)
        // 32 quick positions, three projected pages and one detailed read.
        assertEquals(36, http.offsets.size)
    }

    @Test fun sparseLookaheadFollowsThePermutationAndDoesNotAdvancePastWinners() = runBlocking {
        val http = Library(301)
        val deck = ShuffleDeck(http.size, 78)
        val order = deck.positions()
        val now = 1_700_000_001_000L
        http.unavailable = order.take(48).toSet()
        http.recent = order.drop(48).take(8).toSet()
        val local = order.drop(56).take(3).associate { "plex:machine:$it" to now }
        val queued = Song("plex:machine:${order[59]}", "Waiting", "Artist")
        val tally = ShuffleTally(now, 7, "plex:machine:${order[60]}", listOf(queued), local)
        val client = LocalPlexClient(Memory(), http)
        val first = client.shuffleLibrary(source, deck.encode(), 2, tally)
        assertEquals(order.drop(61).take(2).map { "plex:machine:$it" }, first.songs.map { it.id })
        assertEquals(63, first.deck.cursor)
        assertEquals(ShuffleReport(now, 7, 63, 1, 1, 3, 8, 48, 0, 2), tally.report(first.examined, 2))
        val next = client.shuffleLibrary(source, first.deck.encode(), 1, ShuffleTally(now, 7, null, emptyList(), local))
        assertEquals("plex:machine:${order[63]}", next.songs.single().id)
    }

    @Test fun exhaustedSparsePassChecksAtMostOneFreshPass() = runBlocking {
        val http = Library(101)
        http.unavailable = (0 until http.size).toSet()
        val deck = ShuffleDeck(http.size, 222, 67)
        val tally = ShuffleTally(0, 0, null, emptyList(), emptyMap())
        val batch = LocalPlexClient(Memory(), http).shuffleLibrary(source, deck.encode(), 3, tally)
        assertTrue(batch.songs.isEmpty())
        assertFalse(batch.more)
        assertEquals(135, batch.examined)
        assertEquals(135, tally.report(batch.examined).unavailable)
        assertEquals(33, http.offsets.size)
    }

    @Test fun zeroTracksLeavesTheQueueEmptyWithoutRetrying() = runBlocking {
        val memory = Memory()
        val http = Library(0)
        val queue = LocalHarmonicastCore(source, memory, LocalPlexClient(memory, http)).queue
        assertNull(queue.startAutomaticMix(MixDiscovery.SHUFFLE).song)
        assertEquals(ReplayWindow.EMPTY_MESSAGE, memory.read(ReplayWindow.STATUS_KEY))
        assertEquals(1, http.offsets.size)
    }

    @Test fun corruptExhaustedAndResizedDecksStartAtZero() {
        for (state in listOf(null, "", "bad", "42:9:-1", "42:9:42", "41:9:4", "42:9:43"))
            assertEquals(0, ShuffleDeck.resume(state, 42).cursor)
    }
}
