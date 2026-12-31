package io.github.sneedster.harmonicast

import android.content.Context
import android.media.AudioTrack
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAudioTrack

/** Real Media3 session, controllers, decoders and generated audio.
 * No server or account. The Android audio device itself is simulated. */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [35], shadows = [SessionHandoffTest.PacedTrack::class])
class SessionHandoffTest {
    // Robolectric normally reports all written frames as instantly played.
    // Hold the output clock until Media3 has prepared the next item.
    @Implements(AudioTrack::class)
    class PacedTrack : ShadowAudioTrack() {
        companion object { @Volatile var limit = 0 }
        @Volatile var maxFrames: Int? = null
        @Implementation
        override fun getPlaybackHeadPosition(): Int {
            val clock = maxFrames ?: limit
            // The API 28 notification fixture needs a stationary clock only.
            // Its Robolectric shadow calls a newer AudioFormat API.
            return if (clock == 0) 0 else minOf(super.getPlaybackHeadPosition(), clock)
        }
    }

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
    private val type = HarmonicastMediaService::class.java
    private fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    private lateinit var lifecycle: ServiceController<HarmonicastMediaService>
    private val service get() = lifecycle.get()
    private val player get() = field("player").get(service) as ExoPlayer
    private val session get() = field("mediaLibrarySession").get(service) as MediaLibrarySession
    private lateinit var core: LocalHarmonicastCore
    private lateinit var storage: ProfileStorage
    private var controller: MediaBrowser? = null

    @Before fun setUp() {
        PacedTrack.limit = 0
        prefs.edit().clear().commit()
        if (android.os.Build.VERSION.SDK_INT < 33) {
            // The merged AndroidX manifest grants this signature permission.
            // The older Robolectric runtime doesn't grant it automatically.
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
                "${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
        lifecycle = Robolectric.buildService(type).create()
        val source = PersonalPlexSource("fixture", "https://plex.invalid", "machine", "Server", "7", "Music", canWriteToPlex = false)
        storage = SharedPreferencesProfileStorage(prefs)
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                check(method == "GET")
                if (url.endsWith("/loudness")) {
                    val quiet = "-40\n".repeat(10)
                    val soft = "-26\n".repeat(20)
                    val body = "-12\n".repeat(210)
                    return if (url.contains("/1/")) body + soft + quiet else quiet + soft + body
                }
                val key = url.substringAfterLast('/')
                return """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"$key","librarySectionID":"7","duration":24000,
                    "parentRatingKey":"$key","index":1,"parentIndex":1,
                    "Media":[{"Part":[{"key":"/local","Stream":[{"streamType":2,"id":"$key"}]}]}]}]}}"""
            }
        }
        core = LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http))
        field("core").set(service, core)
    }

    @After fun tearDown() {
        if (!::lifecycle.isInitialized) return
        controller?.release()
        PacedTrack.limit = 0
        (field("scope").get(service) as CoroutineScope).cancel()
        lifecycle.destroy()
        prefs.edit().clear().commit()
    }

    private fun connect(): MediaBrowser {
        val future = MediaBrowser.Builder(context, session.token).buildAsync()
        waitFor { future.isDone }
        return future.get(1, TimeUnit.SECONDS).also { controller = it }
    }

    private fun waitFor(allowError: Boolean = false, condition: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < deadline) {
            if (!allowError) player.playerError?.let { throw it }
            main.idleFor(Duration.ofMillis(10))
            Thread.sleep(3)
        }
        assertTrue("Media3 timed out at ${player.currentMediaItem?.mediaId} / ${player.currentPosition} ms", condition())
    }

    private fun wave(id: Int, pcm: ByteArray): Song {
        val file = File(context.cacheDir, "audio-$id.wav")
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(pcm.size + 36).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(2).putInt(44100).putInt(44100 * 4)
            .putShort(4).putShort(16).put("data".toByteArray()).putInt(pcm.size)
        file.outputStream().use { it.write(header.array()); it.write(pcm) }
        return Song("plex:machine:$id", "Part $id", "Artist", "Concert", duration = pcm.size / (44100 * 4),
            streamUri = file.toURI().toString(), isPlaylistTrack = true, albumSequenceId = "concert")
    }

    private fun failBeforeOpeningFirstTrack(): Pair<Song, Song> {
        val missing = wave(11, ByteArray(44100 * 4 * 8))
        val queued = wave(12, ByteArray(44100 * 4 * 8))
        check(File(context.cacheDir, "audio-11.wav").delete())
        runBlocking { core.queue.replace(listOf(queued), offline = true) }
        player.setMediaItem(SessionMediaItems.track(context, missing, missing.streamUri!!, null))
        player.prepare()
        player.play()
        waitFor(allowError = true) { player.playerError != null }
        assertEquals(missing.id, player.currentMediaItem?.mediaId)
        assertEquals(listOf(queued), runBlocking { core.queue.songs() })
        return missing to queued
    }

    @Test fun missingFileCanBeRetriedWithoutConsumingTheFollowingTrack() {
        val (missing, queued) = failBeforeOpeningFirstTrack()
        assertTrue(HarmonicastMediaService.queueNotice.value.contains("this song"))
        assertFalse(HarmonicastMediaService.queueNotice.value.contains("audio-11"))
        wave(11, ByteArray(44100 * 4 * 8))
        repeat(2) {
            service.onStartCommand(PlaybackServiceRequests.create(context, HarmonicastMediaService.RETRY_QUEUE_ACTION), 0, it + 1)
        }
        waitFor(allowError = true) { player.isPlaying && player.mediaItemCount == 2 }
        assertEquals("", HarmonicastMediaService.queueNotice.value)
        assertEquals(missing.id, player.currentMediaItem?.mediaId)
        assertEquals(listOf(queued), runBlocking { core.queue.songs() })
        assertTrue(ListeningHistory(storage).read(System.currentTimeMillis()).events.isEmpty())
    }

    @Test fun nextAfterFailedPlaybackDoesNotPenalizeTheUnplayableSong() {
        val (_, queued) = failBeforeOpeningFirstTrack()
        service.onStartCommand(PlaybackServiceRequests.create(context, HarmonicastMediaService.SKIP_PLAYBACK_ACTION), 0, 1)
        waitFor(allowError = true) { player.currentMediaItem?.mediaId == queued.id && player.isPlaying }
        assertEquals("", HarmonicastMediaService.queueNotice.value)
        service.onStartCommand(PlaybackServiceRequests.create(context, HarmonicastMediaService.RETRY_QUEUE_ACTION), 0, 2)
        assertTrue(runBlocking { core.queue.songs() }.isEmpty())
        PacedTrack.limit = Int.MAX_VALUE
        val history = ListeningHistory(storage)
        waitFor { player.currentMediaItem == null && history.read(System.currentTimeMillis()).events.any { it.song.id == queued.id } }
        assertEquals(listOf(queued.id), history.read(System.currentTimeMillis()).events.map { it.song.id })
    }

    /** Use Media3's own notification action. A stale or unrouted button
     * must not reuse the legacy browser's anonymous binder lookup. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test @Config(sdk = [28, 35])
    fun notificationNextUsesOnlyTheCurrentSessionAndLegacyBrowserStillBinds() {
        val first = wave(21, ByteArray(44100 * 4 * 8))
        val second = wave(22, ByteArray(44100 * 4 * 8))
        val third = wave(23, ByteArray(44100 * 4 * 8))
        val main = shadowOf(Looper.getMainLooper())
        val legacy = android.content.Intent(android.service.media.MediaBrowserService.SERVICE_INTERFACE)
        assertNotNull(service.onBind(legacy))
        val browser = connect()
        runBlocking { core.queue.replace(listOf(second, third), offline = true) }
        player.setMediaItem(SessionMediaItems.track(context, first, first.streamUri!!, null))
        player.prepare()
        player.play()
        waitFor { player.isPlaying && player.mediaItemCount == 2 && browser.currentMediaItem?.mediaId == first.id }

        val method = androidx.media3.session.MediaSessionService::class.java.getDeclaredMethod("getActionFactory")
        method.isAccessible = true
        val actions = method.invoke(service) as androidx.media3.session.MediaNotification.ActionFactory
        val button = actions.createMediaActionPendingIntent(session, Player.COMMAND_SEEK_TO_NEXT.toLong())
        val valid = shadowOf(button).savedIntent
        assertEquals(android.content.Intent.ACTION_MEDIA_BUTTON, valid.action)
        assertNotNull(valid.data)
        val stale = checkNotNull(valid.data).buildUpon().appendPath("earlier").build()
        for (uri in listOf(null, stale)) {
            service.onStartCommand(android.content.Intent(valid).setData(uri), 0, 1)
            main.idleFor(Duration.ofMillis(400))
            assertEquals(first.id, player.currentMediaItem?.mediaId)
            assertEquals(listOf(second, third), runBlocking { core.queue.songs() })
        }
        service.onStartCommand(valid, 0, 2)
        waitFor { player.isPlaying && browser.currentMediaItem?.mediaId == second.id }
        assertEquals(listOf(third), runBlocking { core.queue.songs() })
    }

    @Test fun orderedAlbumKeepsEverySampleInOneOutputAndCreditsBothTracksOnce() {
        // DefaultAudioSink applies a 20 ms ramp at initial startup. Start
        // with silence only there. Keep nonzero samples around the join.
        val browser = connect()
        val one = ByteArray(44100 * 4 * 8) { if (it < 882 * 4) 0 else (it * 31 + 3).toByte() }
        val two = ByteArray(one.size) { (it * 47 - 9).toByte() }
        val first = wave(1, one)
        val second = wave(2, two)
        val output = ByteArrayOutputStream()
        val sinks = java.util.concurrent.CopyOnWriteArraySet<ShadowAudioTrack>()
        val listener = ShadowAudioTrack.OnAudioDataWrittenListener { sink, bytes, _ ->
            sinks.add(sink)
            output.write(bytes)
        }
        val automatic = mutableListOf<TrackJoin?>()
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) automatic.add(HarmonicastMediaService.currentJoin.value)
            }
        })
        ShadowAudioTrack.addAudioDataListener(listener)
        try {
            runBlocking { core.queue.replace(listOf(second), offline = true) }
            player.setMediaItem(SessionMediaItems.track(context, first, first.streamUri!!, null))
            player.prepare()
            player.play()
            // Adding an item updates the timeline before the playback
            // thread has buffered its source. An instant synthetic clock
            // must not drain the entire album during that interval.
            waitFor {
                player.mediaItemCount == 2 && browser.currentMediaItem?.mediaId == first.id &&
                    player.currentMediaItemIndex == 0 && player.currentPosition + player.totalBufferedDuration > 8_000
            }
            // The private staged item must never change controller navigation.
            assertEquals(1, browser.mediaItemCount)
            assertFalse(browser.isCommandAvailable(Player.COMMAND_GET_TIMELINE))
            assertEquals(first, player.currentMediaItem?.localConfiguration?.tag)
            assertNull(session.player.currentMediaItem?.localConfiguration)
            assertNull(browser.currentMediaItem?.localConfiguration)
            assertEquals(listOf(second), runBlocking { core.queue.songs() })
            PacedTrack.limit = Int.MAX_VALUE
            val history = ListeningHistory(storage)
            waitFor { player.currentMediaItem == null && history.read(System.currentTimeMillis()).events.size >= 2 }
            assertEquals(listOf(TrackJoin(second.id, JoinReason.ALBUM)), automatic)
            assertEquals(1, sinks.size)
            assertArrayEquals(one + two, output.toByteArray())
            assertTrue(runBlocking { core.queue.songs().isEmpty() })
            val events = history.read(System.currentTimeMillis()).events
            assertTrue(events.all { it.completed })
            assertEquals(2, events.size)
            assertEquals(setOf(first.id, second.id), events.map { it.song.id }.toSet())
        } finally {
            ShadowAudioTrack.removeAudioDataListener(listener)
        }
    }

    @Test fun requestAtTheActualDecoderBoundaryWinsOnceAndKeepsThePreloadedTrack() =
        checkLateRequest(secondFrames = 44100 * 8)

    @Test fun lateRequestAlsoWinsWhenAutoAndEndedArriveTogether() =
        checkLateRequest(secondFrames = 441) // Ten milliseconds of buffered audio.

    private fun checkLateRequest(secondFrames: Int) {
        val silence = ByteArray(44100 * 4 * 4)
        val first = wave(1, silence)
        val second = wave(2, ByteArray(secondFrames * 4))
        val request = wave(3, silence).copy(isPlaylistTrack = false, albumSequenceId = null)
        val automatic = mutableListOf<String?>()
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    automatic.add(mediaItem?.mediaId)
                    if (automatic.size == 1) PacedTrack.limit = 0
                }
            }
        })
        runBlocking { core.queue.replace(listOf(second), offline = true) }
        player.setMediaItem(SessionMediaItems.track(context, first, first.streamUri!!, null))
        player.prepare()
        player.play()
        // Let the second recording reach the decoder, then advance the
        // first recording's clock. A short successor can end in that tick.
        waitFor {
            player.mediaItemCount == 2 && player.currentMediaItemIndex == 0 &&
                player.currentPosition + player.totalBufferedDuration > 4_000
        }
        // No service observer is attached to this injected core. Simulate
        // a writer committing before the main thread gets QUEUE_CHANGED.
        runBlocking { core.queue.add(request) }
        assertEquals(2, player.mediaItemCount)
        assertEquals(listOf(request.id, second.id), runBlocking { core.queue.songs().map { it.id } })
        PacedTrack.limit = Int.MAX_VALUE
        waitFor { player.currentMediaItem?.mediaId == request.id && player.isPlaying }
        assertEquals(listOf(second), runBlocking { core.queue.songs() })
        val history = ListeningHistory(storage)
        waitFor { history.read(System.currentTimeMillis()).events.isNotEmpty() }
        assertEquals(listOf(first.id), history.read(System.currentTimeMillis()).events.map { it.song.id })
        assertEquals(listOf(second.id), automatic)
    }

    private fun assertQueueControls(browser: MediaBrowser) {
        assertTrue(browser.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM))
        assertTrue(browser.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS))
        assertTrue(browser.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
        assertTrue(browser.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))
        assertFalse(browser.isCommandAvailable(Player.COMMAND_GET_TIMELINE))
        assertFalse(browser.isCommandAvailable(Player.COMMAND_SEEK_TO_MEDIA_ITEM))
        assertFalse(browser.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS))
    }

    @Test fun queueListenerReportsRealChangesAndDetachesWithoutRevealingPreloadCommands() {
        val first = wave(35, ByteArray(44100 * 4 * 8))
        val second = wave(36, ByteArray(44100 * 4 * 8))
        val facade = session.player
        val items = mutableListOf<String?>()
        val playing = mutableListOf<Boolean>()
        val reported = mutableListOf<Player.Commands>()
        val eventPlayers = mutableSetOf<Player>()
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                eventPlayers.add(player)
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                items.add(mediaItem?.mediaId)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing.add(isPlaying)
            }
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                reported.add(availableCommands)
            }
        }
        facade.addListener(listener)
        runBlocking { core.queue.replace(listOf(second), offline = true) }
        player.setMediaItem(SessionMediaItems.track(context, first, first.streamUri!!, null))
        player.prepare()
        player.play()
        waitFor { player.isPlaying && player.mediaItemCount == 2 && eventPlayers.isNotEmpty() }
        assertEquals(setOf(facade), eventPlayers)
        assertEquals(listOf(first.id), items)
        assertEquals(listOf(true), playing)
        assertTrue(reported.isNotEmpty())
        assertEquals(facade.availableCommands, reported.last())
        assertTrue(reported.zipWithNext().none { (a, b) -> a == b })
        for (commands in reported) {
            assertEquals(commands.withQueueControls(), commands)
        }
        facade.removeListener(listener)
        player.pause()
        player.clearMediaItems()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(first.id), items)
        assertEquals(listOf(true), playing)
    }

    @Test fun pausedNavigationStaysSilentUntilAnExplicitPlayOrCollectionStart() {
        val browser = connect()
        val pcm = ByteArray(44100 * 4 * 8)
        val (first, next, last) = (41..43).map { wave(it, pcm) }
        runBlocking { core.queue.replace(listOf(next, last), offline = true) }
        player.setMediaItem(SessionMediaItems.track(context, first, first.streamUri!!, null))
        player.prepare()
        player.play()
        waitFor { player.isPlaying && player.mediaItemCount == 2 && browser.currentMediaItem?.mediaId == first.id }
        browser.pause()
        waitFor { !player.playWhenReady && !browser.playWhenReady }
        val starts = mutableListOf<String?>()
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) starts.add(player.currentMediaItem?.mediaId)
            }
        })
        fun verifyPaused(song: Song) {
            waitFor { player.playbackState == Player.STATE_READY && browser.currentMediaItem?.mediaId == song.id }
            assertFalse(player.playWhenReady)
            assertFalse(browser.playWhenReady)
            assertTrue(starts.isEmpty())
            assertEquals(listOf(last), runBlocking { core.queue.songs() })
        }
        browser.seekToNext()
        verifyPaused(next)
        browser.seekToPreviousMediaItem()
        verifyPaused(first)
        service.onStartCommand(PlaybackServiceRequests.create(context, HarmonicastMediaService.SKIP_PLAYBACK_ACTION), 0, 1)
        verifyPaused(next)
        service.onStartCommand(PlaybackServiceRequests.create(context, HarmonicastMediaService.START_COLLECTION_ACTION), 0, 2)
        waitFor { player.isPlaying && browser.currentMediaItem?.mediaId == last.id }
        assertEquals(listOf(last.id), starts)
    }

    @Test fun repeatedControllerCommandsVisitBothDuplicateEntriesAndPreserveForwardHistory() {
        val browser = connect()
        val samples = ByteArray(44100 * 4 * 8)
        val (first, repeated, fourth, last) = (31..34).map { wave(it, samples) }
        runBlocking { core.queue.replace(listOf(repeated, repeated, fourth, last), offline = true) }
        player.setMediaItem(SessionMediaItems.track(context, first, first.streamUri!!, null))
        player.prepare()
        player.play()
        waitFor { player.isPlaying && player.mediaItemCount == 2 && browser.currentMediaItem?.mediaId == first.id }
        assertQueueControls(browser)
        repeat(3) { browser.seekToNext() }
        waitFor { player.isPlaying && browser.currentMediaItem?.mediaId == fourth.id }
        assertEquals(listOf(last), runBlocking { core.queue.songs() })
        val history = ListeningHistory(storage)
        waitFor { history.read(System.currentTimeMillis()).events.size >= 3 }
        val events = history.read(System.currentTimeMillis()).events
        assertEquals(listOf(repeated.id, repeated.id, first.id), events.map { it.song.id })
        assertTrue(events.none { it.completed })
        assertQueueControls(browser)
        browser.seekToPreviousMediaItem()
        waitFor { player.isPlaying && browser.currentMediaItem?.mediaId == repeated.id }
        assertQueueControls(browser)
        browser.seekToNext()
        waitFor { player.isPlaying && browser.currentMediaItem?.mediaId == fourth.id }
        assertEquals(listOf(last), runBlocking { core.queue.songs() })
    }

    @Test fun naturalBlendPromotesThePlayingDecoderAndTheControllerKeepsWorking() = exerciseBlend(skip = false)

    @Test fun pauseResumeAndNextDuringBlendKeepTheAlreadyAudibleIntro() = exerciseBlend(skip = true)

    private fun exerciseBlend(skip: Boolean) {
        val old = player
        val browser = connect()
        val samples = ByteArray(44100 * 4 * 24) { (it * 31 + 3).toByte() }
        val (one, two, three) = (1..3).map {
            wave(it, samples).copy(albumSequenceId = null, artist = "Artist $it", albumArtist = "Artist $it", album = "Album $it",
                coverArt = "cover-$it", artworkUri = "/library/metadata/$it/thumb/1")
        }
        val sinks = java.util.concurrent.CopyOnWriteArrayList<PacedTrack>()
        val listener = ShadowAudioTrack.OnAudioDataWrittenListener { sink, _, _ -> sinks.addIfAbsent(sink as PacedTrack) }
        val transitions = type.getDeclaredMethod("getTransitions").apply { isAccessible = true }.invoke(service)
        val secondary = TransitionPlayback::class.java.getDeclaredField("secondary").apply { isAccessible = true }
        ShadowAudioTrack.addAudioDataListener(listener)
        try {
            runBlocking { core.queue.replace(listOf(two, three)) }
            old.setMediaItem(SessionMediaItems.track(context, one, one.streamUri!!, null), 12_000L)
            old.prepare()
            old.play()
            waitFor {
                browser.currentMediaItem?.mediaId == one.id && sinks.size == 2 &&
                    (secondary.get(transitions) as? ExoPlayer)?.playbackState == Player.STATE_READY
            }
            val incoming = secondary.get(transitions) as ExoPlayer
            assertEquals(0f, incoming.volume, .0001f)
            assertFalse(incoming.playWhenReady)
            assertEquals(one.id, runBlocking { core.playback.snapshot().nowPlaying.song?.id })
            assertNull(browser.currentMediaItem?.localConfiguration)
            // The first track started at 12 seconds. Move into the planned
            // 4.4-second blend, then advance the two output clocks separately.
            sinks.first().maxFrames = 77 * 4410
            waitFor { incoming.isPlaying }
            assertEquals(one.id, browser.currentMediaItem?.mediaId)
            assertEquals(listOf(two, three), runBlocking { core.queue.songs() })
            // Hold the outro open. The new artwork must follow the start of
            // the audible intro, without waiting for either the midpoint or end.
            sinks.first().maxFrames = 86 * 4410
            sinks.last().maxFrames = 9 * 4410
            waitFor {
                browser.currentMediaItem?.mediaId == two.id &&
                    runBlocking { core.playback.snapshot().nowPlaying.song?.id == two.id }
            }
            val now = runBlocking { core.playback.snapshot() }
            assertEquals(two.title, browser.mediaMetadata.title)
            assertEquals(two.artist, browser.mediaMetadata.artist)
            assertEquals(two.album, browser.mediaMetadata.albumTitle)
            assertEquals(MediaArtworkProvider.uri(context, core.library.artworkUrl(two)), browser.mediaMetadata.artworkUri)
            assertNull(browser.currentMediaItem?.localConfiguration)
            assertEquals(two.coverArt, now.nowPlaying.song?.coverArt)
            assertEquals(two.artworkUri, now.nowPlaying.song?.artworkUri)
            assertTrue(now.positionSeconds in 0.0..1.5)
            assertTrue(old.isPlaying && old.volume > 0.9f)
            assertTrue(incoming.isPlaying && incoming.volume > 0f)
            sinks.first().maxFrames = 98 * 4410
            sinks.last().maxFrames = 21 * 4410
            waitFor { old.volume in 0.1f..0.95f && incoming.volume in 0.1f..0.95f }
            assertEquals(listOf(three), runBlocking { core.queue.songs() })
            assertTrue(ListeningHistory(storage).read(System.currentTimeMillis()).events.isEmpty())
            if (skip) {
                browser.pause()
                waitFor { !old.playWhenReady && !incoming.playWhenReady }
                val intro = incoming.currentPosition
                assertTrue(intro >= 1_000)
                browser.play()
                waitFor { old.isPlaying && incoming.isPlaying }
                browser.seekToNext()
                waitFor { player === incoming }
                assertTrue(incoming.currentPosition >= intro)
            } else {
                sinks.last().maxFrames = 43 * 4410
                sinks.first().maxFrames = Int.MAX_VALUE
            }
            waitFor { player === incoming && browser.currentMediaItem?.mediaId == two.id &&
                HarmonicastMediaService.currentJoin.value?.songId == two.id }
            val join = checkNotNull(HarmonicastMediaService.currentJoin.value)
            assertEquals(JoinReason.BLEND, join.reason)
            assertTrue(join.playedMs >= 1_000)
            assertTrue(incoming.isPlaying)
            assertEquals(1f, incoming.volume, .001f)
            assertNull(browser.currentMediaItem?.localConfiguration)
            assertEquals(two.id, session.player.currentMediaItem?.mediaId)
            assertNull(session.player.currentMediaItem?.localConfiguration)
            assertTrue(browser.isConnected)
            assertQueueControls(browser)
            waitFor { runBlocking { core.playback.snapshot().positionSeconds } >= 1.0 }
            val history = ListeningHistory(storage)
            waitFor { history.read(System.currentTimeMillis()).events.isNotEmpty() }
            val event = history.read(System.currentTimeMillis()).events.single()
            assertEquals(one.id, event.song.id)
            assertEquals(!skip, event.completed)
            assertEquals(listOf(three), runBlocking { core.queue.songs() })
            browser.pause()
            waitFor { !incoming.playWhenReady }
            browser.seekTo(15_000L)
            waitFor { incoming.currentPosition == 15_000L }
            assertEquals(listOf(three), runBlocking { core.queue.songs() })
        } finally {
            ShadowAudioTrack.removeAudioDataListener(listener)
        }
    }
}
