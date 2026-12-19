package io.github.sneedster.harmonicast

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class QueuePreparationTest {
    private val storage = object : ProfileStorage {
        private val values = mutableMapOf<String, String>()
        override fun read(key: String) = values[key]
        override fun write(values: Map<String, String>) { this.values.putAll(values) }
    }
    private val source = PersonalPlexSource("token", "https://plex", "machine", "Server", "7", "Music")
    private fun song(number: Int) = Song("plex:machine:$number", "Song $number", "Artist", streamUri = "https://plex/item/$number")
    private val core = LocalHarmonicastCore(source, storage)
    private val queue = core.queue

    @Test fun previewsAreNonDestructiveAndLateRequestsWin() = runBlocking {
        val queued = song(1).copy(isPlaylistTrack = true)
        queue.replace(listOf(queued, song(2).copy(isPlaylistTrack = true)))
        val guess = core.prepareNext()!!
        assertEquals(queued, queue.songs().first())
        assertTrue(core.stillNext(guess))
        val other = LocalHarmonicastCore(source, storage)
        other.queue.add(song(3))
        assertFalse(core.consumePrepared(guess))
        assertEquals(listOf("Song 3", "Song 1", "Song 2"), queue.songs().map { it.title })
        assertTrue(core.consumePrepared(core.prepareNext()!!))
        assertEquals(queued, queue.songs().first())
    }

    @Test fun duplicateOccurrencesCannotConsumeEachOtherOrSurviveExplicitRestart() = runBlocking {
        queue.replace(listOf(song(1), song(1)))
        val first = core.prepareNext()!!
        assertTrue(core.consumePrepared(first))
        assertFalse(core.consumePrepared(first))
        val second = core.prepareNext()!!
        queue.addAll(listOf(song(1)), next = true)
        assertFalse(core.consumePrepared(second))
        val third = core.prepareNext()!!
        assertTrue(queue.removeAt(0, song(1)))
        assertFalse(core.consumePrepared(third))
        val fourth = core.prepareNext()!!
        queue.replace(listOf(song(1)))
        assertFalse(core.consumePrepared(fourth))
        assertEquals(listOf(song(1)), queue.songs())
    }

    @Test fun unrelatedTailEditsDoNotCancelAudioAndContentionDoesNotBlock() = runBlocking {
        queue.replace(listOf(song(1)))
        val guess = core.prepareNext()!!
        queue.add(song(2))
        assertTrue(core.stillNext(guess))
        QueueTransactions.mutex.lock()
        try { assertFalse(core.consumePrepared(guess)) } finally { QueueTransactions.mutex.unlock() }
        assertTrue(core.consumePrepared(guess))
        assertEquals(listOf(song(2)), queue.songs())
    }

    @Test fun aFreshPlayOrChangingSourceInvalidatesAnAutomaticPrediction() = runBlocking {
        HomeProfileStore(storage).savePersonalSource(source)
        ReplayWindow(storage).days = 0
        queue.replace(listOf(song(1).copy(isManual = false)))
        val guess = core.prepareNext()!!
        ReplayWindow(storage).days = 7
        RecentTrackPlays(storage).record(song(1).id, System.currentTimeMillis())
        assertFalse(core.consumePrepared(guess))
        assertNull(core.prepareNext())
        queue.add(song(1))
        val manual = core.prepareNext()!!
        val newSource = source.copy(libraryKey = "9")
        HomeProfileStore(storage).savePersonalSource(newSource)
        val replacement = LocalHarmonicastCore(newSource, storage).queue
        assertTrue(replacement.songs().isEmpty())
        replacement.add(song(1))
        assertFalse(core.consumePrepared(manual))
        assertEquals(listOf(song(1)), replacement.songs())
    }

    @Test fun aLateMetadataResultCannotTakeTheHeadFromANewCollection() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val client = LocalPlexClient(storage, object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                started.complete(Unit)
                finish.await()
                return """{"MediaContainer":{"Metadata":[{"type":"track","title":"Song 1","ratingKey":"1","librarySectionID":"7"}]}}"""
            }
        })
        val old = LocalHarmonicastCore(source, storage, client)
        queue.replace(listOf(song(1).copy(isManual = false)))
        val result = async { old.queue.dequeue() }
        started.await()
        queue.replace(listOf(song(2), song(3)))
        finish.complete(Unit)
        assertNull(result.await().song)
        assertEquals(listOf(song(2), song(3)), queue.songs())
    }

    @Test fun manualRequestInterruptsOnlyAStaleHeadLookupBeforeTheServerReplies() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val plex = LocalPlexClient(storage, object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                started.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() }
                finally { stopped.complete(Unit) }
            }
        })
        val active = LocalHarmonicastCore(source, storage, plex)
        queue.replace(listOf(song(1).copy(isManual = false)))
        val task = async { active.prepareNext(requirePlayable = true) }
        started.await()
        queue.addAll(listOf(song(3).copy(isManual = false)))
        yield()
        assertFalse(stopped.isCompleted)
        queue.add(song(5))
        val next = kotlinx.coroutines.withTimeout(2_000) { task.await()!! }
        assertTrue(stopped.isCompleted)
        assertEquals(song(5), next.song)
        assertTrue(active.consumePrepared(next))
        assertEquals(listOf(song(1).id, song(3).id), queue.songs().map { it.id })
    }

    @Test fun foregroundRefillCanBeInterruptedByAReadyRequestWithoutAdvancingTheDeck() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val plex = LocalPlexClient(storage, object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                started.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() }
                finally { stopped.complete(Unit) }
            }
        })
        val active = LocalHarmonicastCore(source, storage, plex)
        queue.resetAutomaticTail(MixDiscovery.SHUFFLE)
        val task = async { active.refillForPlayback(active.mixEpoch()) }
        started.await()
        queue.add(song(2))
        kotlinx.coroutines.withTimeout(2_000) { task.await() }
        assertTrue(stopped.isCompleted)
        assertEquals(song(2), queue.songs().single())
        assertNull(storage.read(ShuffleDeck.KEY))
    }

    @Test fun missingMetadataCanBeRecoveredAndDeletedRowsCannotBlockLaterRequests() = runBlocking {
        var status = 503
        val plex = LocalPlexClient(storage, object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                if (url.endsWith("/1")) throw PlexRequestFailure(status)
                return """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"2","title":"Repaired","librarySectionID":"7",
                    "Media":[{"Part":[{"key":"/library/parts/2.mp3"}]}]}]}}"""
            }
        })
        val active = LocalHarmonicastCore(source, storage, plex)
        val old = song(2).copy(streamUri = null, addedByEmail = "Guest")
        queue.replace(listOf(song(1).copy(isManual = false), old, song(3)))
        assertTrue(runCatching { active.prepareNext(requirePlayable = true) }.exceptionOrNull() is PlexRequestFailure)
        assertEquals(3, queue.songs().size)
        status = 404
        val ready = active.prepareNext(requirePlayable = true)!!
        assertEquals(old, ready.expected)
        assertEquals("Guest", ready.song.addedByEmail)
        assertNotNull(ready.song.streamUri)
        assertEquals("Repaired", ready.song.title)
        assertTrue(active.consumePrepared(ready))
        assertEquals(listOf(song(3)), queue.songs())
    }

    @Test fun replacedRowsCannotBeRemovedAndUnrelatedEditsPreserveOpaqueHandles() = runBlocking {
        val duplicates = listOf(song(1), song(2), song(2))
        queue.replace(duplicates)
        val first = queue.view()
        assertEquals(2, first.indexOfRow(first.rowId(2)))
        assertNull(first.indexOfRow(first.rowId(2) + "0"))
        queue.replace(duplicates)
        assertNull(queue.view().indexOfRow(first.rowId(2)))
        assertFalse(queue.removeAt(2, song(2), first.rowId(2)))
        val second = queue.view()
        assertNotEquals(second.rowId(1), second.rowId(2))
        assertTrue(queue.removeAt(2, song(2), second.rowId(2)))
        assertFalse(queue.removeAt(1, song(2), second.rowId(2)))
        assertEquals(duplicates.take(2), queue.songs())
        queue.addPlaylist(listOf(song(4)), next = true)
        val restored = LocalHarmonicastCore(source, storage).queue
        assertEquals(2, restored.view().indexOfRow(second.rowId(1)))
        assertTrue(restored.removeAt(1, song(2), second.rowId(1)))
        assertEquals(listOf(song(4).id, song(1).id), restored.songs().map { it.id })
    }

    @Test fun rapidTransportTapsStayInOrderAcrossSuspensionAndFailure() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val actions = mutableListOf<String>()
        val commands = TransportCommands(this, { actions += "error" }, { actions += "idle" })
        commands.submit { started.complete(Unit); finish.await(); actions += "next" }
        started.await()
        commands.submit { actions += "next" }
        commands.submit { throw IllegalArgumentException("Failed track") }
        commands.submit { actions += "previous" }
        assertTrue(commands.busy)
        assertTrue(actions.isEmpty())
        finish.complete(Unit)
        yield()
        assertEquals(listOf("next", "next", "error", "previous", "idle"), actions)
        assertFalse(commands.busy)
    }

    @Test fun aNewSelectionSupersedesBothInFlightAndPendingRelativeActions() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val actions = mutableListOf<String>()
        val commands = TransportCommands(this, { fail("Cancelled work must not surface an error") })
        commands.submit { started.complete(Unit); finish.await(); actions += "next" }
        started.await()
        commands.submit { actions += "previous" }
        commands.reset()
        commands.submit { actions += "album" }
        finish.complete(Unit)
        yield()
        assertEquals(listOf("album"), actions)
    }
}
