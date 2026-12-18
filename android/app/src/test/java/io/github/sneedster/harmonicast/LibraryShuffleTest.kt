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
        override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
            assertEquals("GET", method)
            val request = url.toHttpUrl()
            assertEquals("/library/sections/7/all", request.encodedPath)
            assertEquals("10", request.queryParameter("type"))
            assertEquals("titleSort:asc", request.queryParameter("sort"))
            assertFalse(url.contains("userRating"))
            val start = request.queryParameter("X-Plex-Container-Start")!!.toInt()
            val count = request.queryParameter("X-Plex-Container-Size")!!.toInt()
            assertTrue(count in 1..100)
            offsets.add(start)
            beforeRead()
            val rows = (start until minOf(size, start + count)).joinToString(",") { i ->
                val rating = when (i % 3) {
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

    @Test fun largeRollingRefillsUseOneRowPerPickAndResumeAfterTransportFailure() = runBlocking {
        val memory = Memory()
        val http = Library(39_055)
        val client = LocalPlexClient(memory, http)
        val deck = ShuffleDeck(http.size, 314159)
        val positions = deck.positions()
        var state = deck.encode()
        repeat(75) { cursor ->
            val batch = client.shuffleLibrary(source, state, 1) { true }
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
        val batch = LocalPlexClient(Memory(), http).shuffleLibrary(source, deck.encode(), 12) { it.id == only }
        assertEquals(only, batch.songs.single().id)
        assertEquals(1, http.offsets.size)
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
