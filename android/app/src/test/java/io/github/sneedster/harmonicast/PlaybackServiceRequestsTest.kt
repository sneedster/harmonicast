package io.github.sneedster.harmonicast

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.Parcel
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [35])
class PlaybackServiceRequestsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun onlyInternalCommandsSurviveTheStartIntentCheck() {
        for (action in listOf(PlaybackServiceRequests.ACTIVATE,
                HarmonicastMediaService.ENABLE_GUEST_CONTROL_ACTION, HarmonicastMediaService.DISABLE_GUEST_CONTROL_ACTION,
                HarmonicastMediaService.START_COLLECTION_ACTION, HarmonicastMediaService.START_RANDOM_PLAYBACK_ACTION,
                HarmonicastMediaService.SKIP_PLAYBACK_ACTION, HarmonicastMediaService.RETRY_QUEUE_ACTION,
                HarmonicastMediaService.RELOAD_PROFILE_ACTION,
                HarmonicastMediaService.TRANSFER_PLAYBACK_ACTION, HarmonicastMediaService.TAKE_BACK_PLAYBACK_ACTION,
                HarmonicastMediaService.CACHE_SETTINGS_ACTION, HarmonicastMediaService.TRANSITION_SETTINGS_ACTION)) {
            val plain = Intent(context, HarmonicastMediaService::class.java).setAction(action)
            assertFalse(PlaybackServiceRequests.accepts(plain))
            val intent = PlaybackServiceRequests.create(context, action)
            val parcel = Parcel.obtain()
            try {
                intent.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                val restored = Intent.CREATOR.createFromParcel(parcel)
                assertEquals(action, restored.action)
                assertTrue(PlaybackServiceRequests.accepts(restored))
            } finally { parcel.recycle() }
        }
        assertFalse(PlaybackServiceRequests.accepts(Intent(Intent.ACTION_MEDIA_BUTTON)))
    }

    @Test fun transientQueueReadKeepsTheSongAndOnlyOneExplicitRetryCanConsumeIt() {
        val prefs = context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val lifecycle = Robolectric.buildService(HarmonicastMediaService::class.java).create()
        val service = lifecycle.get()
        val storage = SharedPreferencesProfileStorage(prefs)
        val source = PersonalPlexSource("test", "http://127.0.0.1:1", "machine", "Server", "7", "Music")
        var reads = 0
        val client = LocalPlexClient(storage, object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                check(method == "GET")
                // A real adoption also publishes playback state. Count only
                // attempts to resolve the queue head, not the timeline report.
                val path = android.net.Uri.parse(url).path
                if (path == "/:/timeline") return ""
                assertEquals("/library/metadata/1", path)
                if (++reads == 1) throw PlexRequestFailure(503)
                return """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"1","title":"First","librarySectionID":"7",
                    "grandparentTitle":"Artist","Media":[{"Part":[{"key":"/audio/1"}]}]}]}}"""
            }
        })
        val active = LocalHarmonicastCore(source, storage, client)
        val tracks = listOf(Song("plex:machine:1", "First", "Artist"),
            Song("plex:machine:2", "Next", "Artist", streamUri = "file:///missing-2.flac"))
        runBlocking { active.queue.replace(tracks) }
        try {
            HarmonicastMediaService::class.java.getDeclaredField("core").apply { isAccessible = true; set(service, active) }
            val looper = shadowOf(Looper.getMainLooper())
            fun issue(action: String) {
                service.onStartCommand(PlaybackServiceRequests.create(context, action), 0, 1)
                looper.idle()
            }
            issue(HarmonicastMediaService.SKIP_PLAYBACK_ACTION)
            assertTrue(HarmonicastMediaService.queueNotice.value.contains("next song"))
            looper.idleFor(java.time.Duration.ofSeconds(15))
            assertEquals(1, reads)
            assertEquals(tracks, runBlocking { active.queue.songs() })
            issue(HarmonicastMediaService.RETRY_QUEUE_ACTION)
            issue(HarmonicastMediaService.RETRY_QUEUE_ACTION)
            assertEquals("", HarmonicastMediaService.queueNotice.value)
            assertEquals(2, reads)
            assertEquals(tracks.drop(1), runBlocking { active.queue.songs() })
        } finally {
            (HarmonicastMediaService::class.java.getDeclaredField("scope").apply { isAccessible = true }
                .get(service) as CoroutineScope).cancel()
            lifecycle.destroy()
            prefs.edit().clear().commit()
        }
    }

    @Test fun plainServiceStartDoesNotConsumeARequestAndAppActivationOnlyRunsOnce() {
        val prefs = context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val api = AppStorage(prefs, context)
        api.profile.savePersonalSource(PersonalPlexSource("test", "http://127.0.0.1", "machine", "Server", "7", "Music", canWriteToPlex = false))
        val queue = harmonicastCore(api).queue
        val tracks = (1..2).map { Song("plex:machine:$it", "Track $it", "Artist", streamUri = "file:///missing-$it.flac") }
        runBlocking { queue.replace(tracks, offline = true) }
        val lifecycle = Robolectric.buildService(HarmonicastMediaService::class.java).create()
        val service = lifecycle.get()
        try {
            val player = HarmonicastMediaService::class.java.getDeclaredField("player").run {
                isAccessible = true
                get(service) as ExoPlayer
            }
            val looper = shadowOf(Looper.getMainLooper())
            service.onStartCommand(Intent(context, HarmonicastMediaService::class.java)
                .setAction(HarmonicastMediaService.SKIP_PLAYBACK_ACTION), 0, 1)
            looper.idle()
            assertNull(player.currentMediaItem)
            assertEquals(tracks, runBlocking { queue.songs() })
            repeat(2) { i ->
                service.onStartCommand(PlaybackServiceRequests.create(context, PlaybackServiceRequests.ACTIVATE), 0, i + 2)
                looper.idle()
                assertEquals(tracks.first().id, player.currentMediaItem?.mediaId)
                assertEquals(tracks.drop(1), runBlocking { queue.songs() })
            }
        } finally {
            (HarmonicastMediaService::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(service) as CoroutineScope).cancel()
            lifecycle.destroy()
            prefs.edit().clear().commit()
        }
    }
}
