package io.github.sneedster.harmonicast

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class TransitionPlaybackTest {
    private fun song(id: Int) = Song("plex:machine:$id", "Song $id", "Artist", duration = 180, streamUri = "https://plex/$id")
    private fun item(song: Song) = MediaItem.Builder().setMediaId(song.id).setUri(song.streamUri).setTag(song).build()

    /** A controllable media clock. The queue, analysis, callbacks and coroutines are real. */
    private class Deck {
        val items = mutableListOf<MediaItem>()
        val listeners = mutableListOf<Player.Listener>()
        var gain = 1f
        var ready = true
        var suppressed = false
        var ended = false
        var duration = 180_000L
        var play = false
        var position = 0L
        var released = false
        val player: ExoPlayer = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader,
            arrayOf(ExoPlayer::class.java)) { proxy, method, args ->
            when (method.name) {
                "getCurrentMediaItem" -> items.firstOrNull()
                "getCurrentMediaItemIndex" -> 0
                "getMediaItemCount" -> items.size
                "setMediaItem" -> { items.clear(); items.add(args!![0] as MediaItem); Unit }
                "addMediaItem" -> { items.add(args!![0] as MediaItem); Unit }
                "removeMediaItems" -> items.subList(args!![0] as Int, args[1] as Int).clear()
                "getDuration" -> duration
                "getCurrentPosition" -> position
                "getPlaybackState" -> if (ended) Player.STATE_ENDED else if (ready) Player.STATE_READY else Player.STATE_BUFFERING
                "getPlaybackParameters" -> PlaybackParameters.DEFAULT
                "getPlaybackSuppressionReason" -> if (suppressed)
                    Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS else Player.PLAYBACK_SUPPRESSION_REASON_NONE
                "getPlayWhenReady" -> play
                "setPlayWhenReady" -> { play = args!![0] as Boolean; Unit }
                "play" -> { play = true; Unit }
                "pause" -> { play = false; Unit }
                "isPlaying" -> ready && play && !ended
                "setVolume" -> { gain = args!![0] as Float; Unit }
                "getVolume" -> gain
                "addListener" -> { listeners.add(args!![0] as Player.Listener); Unit }
                "removeListener" -> { listeners.remove(args!![0] as Player.Listener); Unit }
                "release" -> { released = true; play = false; Unit }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args!![0]
                "toString" -> "Test deck"
                else -> null
            }
        } as ExoPlayer
    }

    private val main = shadowOf(Looper.getMainLooper())
    private fun tick(delta: Long = 25) = main.idleFor(Duration.ofMillis(delta))
    private fun until(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!done() && System.nanoTime() < deadline) {
            tick()
            Thread.sleep(3)
        }
        assertTrue("Audio preparation timed out", done())
    }

    private inner class Fixture(var settings: TransitionSettings, val analysis: Boolean) {
        var current = Deck().apply { play = true; position = 171_000L; items.add(item(song(1))) }
        val others = mutableListOf<Deck>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val storage = object : ProfileStorage {
            private val data = mutableMapOf<String, String>()
            override fun read(key: String) = synchronized(data) { data[key] }
            override fun write(values: Map<String, String>) = synchronized(data) { data.putAll(values) }
        }
        private val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                if (!analysis) throw PlexRequestFailure(404)
                if (url.endsWith("/loudness")) {
                    val soft = "-26\n".repeat(20)
                    val quiet = "-40\n".repeat(10)
                    val body = "-12\n".repeat(1770)
                    return if (url.contains("/1/")) body + soft + quiet else quiet + soft + body
                }
                val key = url.substringAfterLast('/')
                return """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"$key","librarySectionID":"7","duration":180000,
                    "parentRatingKey":"$key","index":1,"parentIndex":1,
                    "Media":[{"Part":[{"key":"/file","Stream":[{"streamType":2,"id":"$key","gain":-6}]}]}]}]}}"""
            }
        }
        private val source = PersonalPlexSource("token", "https://plex", "machine", "Server", "7", "Music")
        val core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        var allowed = true
        val errors = mutableListOf<Exception>()
        var onAudibleIntro: () -> Unit = {}
        val engine = TransitionPlayback(scope, { current.player }, { core }, { allowed }, { settings },
            ::item, { Deck().also(others::add).player }, { errors += it }, { onAudibleIntro() })

        fun start() {
            runBlocking { core.queue.addPlaylist(listOf(song(2), song(3))) }
            engine.trackChanged()
            tick()
        }
        fun beginBlend(): Deck {
            start()
            until { others.isNotEmpty() }
            current.position = 175_600L
            tick(550)
            others.single().position = 2200
            current.position = 177_800L
            tick(80)
            return others.single()
        }
    }

    private fun withFixture(mode: TransitionMode = TransitionMode.SMART, analysis: Boolean = true,
        level: Boolean = false, block: Fixture.() -> Unit) {
        val fixture = Fixture(TransitionSettings(mode, 8, level), analysis)
        try {
            fixture.block()
            assertEquals(emptyList<Exception>(), fixture.errors)
        } finally {
            fixture.engine.reset()
            fixture.scope.cancel()
        }
    }

    @Test fun missingAnalysisFallsBackToOneGaplessItemWithoutConsumingTheQueueEarly() = withFixture(analysis = false) {
        start()
        until { current.items.size == 2 }
        assertTrue(others.isEmpty())
        assertEquals(song(2).id, current.items.last().mediaId)
        assertEquals(2, runBlocking { core.queue.songs().size })
        assertNull(engine.finish(item(song(99))))
        val accepted = engine.finish(current.items.last())!!
        assertEquals(song(2).id, accepted.selection.song.id)
        assertEquals(JoinReason.ANALYSIS, accepted.join.reason)
        assertTrue(accepted.join.summary.startsWith("Gapless"))
        assertEquals(listOf(song(3).id), runBlocking { core.queue.songs().map { it.id } })
        assertNull(engine.finish(current.items.last()))
    }

    @Test fun explicitOffAndAnOrderedAlbumNeverCreateAMixer() {
        withFixture(TransitionMode.OFF) {
            start()
            tick(500)
            assertEquals(1, current.items.size)
            assertTrue(others.isEmpty())
        }
        withFixture {
            current.items[0] = item(song(1).copy(albumSequenceId = "ordered"))
            runBlocking { core.queue.replace(listOf(song(2).copy(albumSequenceId = "ordered"))) }
            engine.trackChanged()
            until { current.items.size == 2 }
            assertTrue(others.isEmpty())
            assertEquals(JoinReason.ALBUM, engine.finish(current.items.last())!!.join.reason)
        }
    }

    @Test fun raisingTheMinimumReplacesAPreloadedPickInGaplessAndSmartModes() {
        for (mode in listOf(TransitionMode.GAPLESS, TransitionMode.SMART)) withFixture(mode) {
            val next = song(2).copy(rating = 1.5, origin = SongOrigin.SMART_PLAYLIST)
            val allowed = song(3).copy(rating = null, origin = SongOrigin.SMART_PLAYLIST)
            runBlocking { core.queue.startSelection(listOf(next, allowed)) }
            engine.trackChanged()
            until { if (mode == TransitionMode.GAPLESS) current.items.size == 2 else others.isNotEmpty() }
            val subscription = core.observe({ event ->
                if (event == CoreEvent.QUEUE_CHANGED) scope.launch { engine.queueChanged() }
            }, {})
            try {
                MinimumRating(4).save(storage)
                notifyAutomaticSelectionChanged()
                until { runBlocking { core.queue.songs().firstOrNull()?.id == allowed.id } }
                if (mode == TransitionMode.GAPLESS) {
                    until { current.items.size == 2 && current.items.last().mediaId == allowed.id }
                } else {
                    until { others.size >= 2 && others.last().items.firstOrNull()?.mediaId == allowed.id }
                    assertTrue(others.first().released)
                }
                assertEquals(song(1).id, current.items.first().mediaId)
                assertNull(storage.read("local.playbackHistory"))
            } finally { subscription.close() }
        }
    }

    @Test fun gaplessPredictionIsRemovedAndReplacedWhenARequestArrives() = withFixture(TransitionMode.GAPLESS) {
        start()
        until { current.items.size == 2 }
        runBlocking { core.queue.add(song(4)) }
        engine.queueChanged()
        until { current.items.size == 2 && current.items.last().mediaId == song(4).id }
        assertEquals(listOf("Song 4", "Song 2", "Song 3"), runBlocking { core.queue.songs().map { it.title } })
        engine.cancelNext()
        assertEquals(1, current.items.size)
    }

    @Test fun midFadePauseResumeAndAdoptionKeepTheIncomingPositionAndReleaseItsTemporaryListener() = withFixture {
        val incoming = beginBlend()
        assertTrue(incoming.play)
        assertEquals(.707f, current.gain, .01f)
        assertEquals(.707f, incoming.gain, .01f)
        current.play = false
        engine.playingChanged(false)
        tick(500)
        assertFalse(incoming.play)
        current.play = true
        engine.playingChanged(true)
        assertTrue(incoming.play)
        incoming.position = 4400L
        current.position = 180_000L
        val result = engine.finish()!!
        assertSame(incoming.player, result.player)
        assertEquals(4400L, result.player!!.currentPosition)
        assertEquals(TrackJoin(song(2).id, JoinReason.BLEND, 4400L), result.join)
        assertTrue(incoming.listeners.isEmpty())
        engine.reset()
        assertFalse(incoming.released)
        assertEquals(song(3).id, runBlocking { core.queue.songs().single().id })
    }

    @Test fun seekAfterTheIntroStartsReleasesOnlyTheOutroAndKeepsTheNewLevel() = withFixture(level = true) {
        val old = current
        val results = mutableListOf<Pair<TrackJoin, Boolean>>()
        onAudibleIntro = {
            val handoff = checkNotNull(engine.finish { join, completed -> results += join to completed })
            current = others.single()
            assertSame(current.player, handoff.player)
        }
        val incoming = beginBlend()
        assertSame(incoming, current)
        assertFalse(old.released)
        assertTrue(results.isEmpty())
        assertEquals(.354f, incoming.gain, .01f)
        incoming.position = 60_000L
        engine.seeked()
        assertTrue(old.released)
        assertFalse(incoming.released)
        assertEquals(.501f, incoming.gain, .01f)
        assertFalse(engine.endOutro())
        assertEquals(listOf(TrackJoin(song(2).id, JoinReason.BLEND, 2200) to false), results)
        assertEquals(song(3).id, runBlocking { core.queue.songs().single().id })
    }

    @Test fun pauseAndFocusLossStillSilenceTheOutroIfTheNewSongIsBuffering() = withFixture {
        val old = current
        onAudibleIntro = {
            checkNotNull(engine.finish { _, _ -> })
            current = others.single()
        }
        val incoming = beginBlend()
        incoming.ready = false
        engine.playingChanged(false)
        tick(100)
        assertTrue(old.play)
        assertEquals(1f, old.gain, .001f)
        incoming.play = false
        engine.syncOutro()
        assertFalse(old.play)
        incoming.play = true
        incoming.suppressed = true
        engine.syncOutro()
        assertFalse(old.play)
        incoming.suppressed = false
        engine.syncOutro()
        assertTrue(old.play)
        old.ended = true
        tick(100)
        assertTrue(old.released)
        assertFalse(incoming.released)
        assertEquals(1f, incoming.gain, .001f)
    }

    @Test fun changingSettingsDuringAnAudibleBlendKeepsTheIntroAndAppliesThemAtHandoff() = withFixture(level = true) {
        val incoming = beginBlend()
        val introGain = incoming.gain
        settings = TransitionSettings(mode = TransitionMode.OFF, levelVolume = false)
        engine.settingsChanged()
        tick(50)
        assertFalse(incoming.released)
        assertEquals(2200L, incoming.position)
        assertEquals(introGain, incoming.gain, .001f)
        assertEquals(2, runBlocking { core.queue.songs().size })

        val handoff = checkNotNull(engine.finish())
        assertSame(incoming.player, handoff.player)
        current = incoming
        engine.trackChanged(handoff.level)
        assertEquals(.501f, current.gain, .01f)
        tick(500)
        assertEquals(1f, current.gain, .001f)
        current.position = 171_000L
        engine.schedule()
        tick(500)
        assertEquals(1, others.size)
        assertEquals(listOf(song(3).id), runBlocking { core.queue.songs().map { it.id } })
    }

    @Test fun switchingOffBeforeTheIntroImmediatelyReleasesTheStandbyAndPreservesTheRequest() = withFixture {
        start()
        until { others.isNotEmpty() }
        settings = settings.copy(mode = TransitionMode.OFF)
        engine.settingsChanged()
        tick()
        assertTrue(others.single().released)
        assertNull(engine.finish())
        assertEquals(song(2).id, runBlocking { core.queue.songs().first().id })
    }

    @Test fun nextDuringABlendAdoptsTheAudibleClockOnce() = withFixture {
        val incoming = beginBlend()
        val result = engine.skipIntoBlend()!!
        assertSame(incoming.player, result.player)
        assertEquals(2200L, result.join.playedMs)
        assertEquals(JoinReason.BLEND, result.join.reason)
        assertNull(engine.skipIntoBlend())
        assertFalse(incoming.released)
        assertEquals(listOf(song(3).id), runBlocking { core.queue.songs().map { it.id } })
    }

    @Test fun nextNeverAdoptsAStandbyStaleOrPausedSelection() {
        withFixture {
            start()
            until { others.isNotEmpty() }
            assertNull(engine.skipIntoBlend())
            assertEquals(2, runBlocking { core.queue.songs().size })
        }
        withFixture {
            beginBlend()
            current.play = false
            engine.playingChanged(false)
            assertNull(engine.skipIntoBlend())
            current.play = true
            engine.playingChanged(true)
            runBlocking { core.queue.add(song(4)) }
            assertNull(engine.skipIntoBlend())
            assertEquals(3, runBlocking { core.queue.songs().size })
        }
    }

    @Test fun seekAndLateRequestsStopBothFormsOfSpeculation() {
        withFixture {
            val incoming = beginBlend()
            allowed = false
            engine.seeked()
            assertTrue(incoming.released)
            assertEquals(1f, current.gain, 0f)
            assertNull(engine.finish())
            assertEquals(2, runBlocking { core.queue.songs().size })
        }
        withFixture {
            val incoming = beginBlend()
            runBlocking { core.queue.add(song(4)) }
            assertNull(engine.finish())
            engine.queueChanged()
            assertTrue(incoming.released)
            assertEquals(1f, current.gain, 0f)
            assertEquals(song(4).id, runBlocking { core.queue.songs().first().id })
        }
    }

    @Test fun naturalEndCallbackCannotAccidentallyPauseTheIncomingSong() = withFixture {
        val incoming = beginBlend()
        current.ended = true
        current.position = current.duration
        engine.playingChanged(false)
        assertTrue(incoming.play)
        val handoff = engine.finish()!!
        assertSame(incoming.player, handoff.player)
        assertEquals(song(3).id, runBlocking { core.queue.songs().single().id })
    }

    @Test fun bufferingAfterAudibleIntroDoesNotRepeatThatIntroOrLoseTheQueue() = withFixture {
        val incoming = beginBlend()
        incoming.ready = false
        tick(120)
        assertFalse(incoming.released)
        assertEquals(1f, current.gain, .001f)
        current.ended = true
        engine.playingChanged(false)
        val result = engine.finish()!!
        assertSame(incoming.player, result.player)
        assertEquals(2200L, result.player!!.currentPosition)
        assertNull(engine.finish())
        assertEquals(song(3).id, runBlocking { core.queue.songs().single().id })
    }

    @Test fun aLongPauseReleasesOnlyAnUnusedStandbyAndRebuildsOnResume() = withFixture {
        start()
        until { others.isNotEmpty() }
        current.play = false
        engine.playingChanged(false)
        tick(16_000)
        assertTrue(others.first().released)
        assertEquals(2, runBlocking { core.queue.songs().size })
        current.play = true
        engine.playingChanged(true)
        until { others.size == 2 }
        assertFalse(others.last().released)
    }

    @Test fun mismatchedAnalysisDurationsKeepBothTracksIntact() {
        withFixture {
            current.duration = 182_000L
            start()
            until { current.items.size == 2 }
            assertTrue(others.isEmpty())
        }
        withFixture {
            start()
            until { others.isNotEmpty() }
            others.first().duration = 160_000L
            current.position = 176_000L
            until { current.items.size == 2 }
            assertTrue(others.first().released)
            assertEquals(JoinReason.ANALYSIS, engine.finish(current.items.last())!!.join.reason)
        }
    }

    @Test fun stalledSecondDecoderReturnsToGaplessAndKeepsBaseGain() = withFixture(level = true) {
        val incoming = beginBlend()
        incoming.position = 0L
        incoming.ready = false
        tick(100)
        assertTrue(incoming.released)
        assertEquals(.5012f, current.gain, .01f)
        assertEquals(song(2).id, current.items.last().mediaId)
        val accepted = engine.finish(current.items.last())!!
        assertEquals(.5012f, accepted.level, .01f)
        assertEquals(JoinReason.BUFFERING, accepted.join.reason)
    }
}
