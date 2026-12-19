package io.github.sneedster.harmonicast

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w390dp-h760dp-mdpi")
class CollectionPlaybackUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val album = LibraryEntry("plex-collection:machine:1:22","Late nights","June", null, BrowseKind.ALBUMS)
    private val list = PlexPlaylist("plex-playlist:machine:9", "River Walk", 10)
    private fun song(i: Int) = Song("plex:machine:$i", "Track $i", "June", album.title, streamUri = "https://music/$i")
    private val tracks = (1..4).map(::song)
    private lateinit var queue: MusicQueue
    private lateinit var vm: HarmonicastViewModel
    private var albumReads = 0
    private var selection: PlaylistStart? = null
    private val cancelled = CompletableDeferred<Unit>()

    private fun show(playlist: Boolean = false, block: Boolean = false) {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        vm = HarmonicastViewModel().apply { initialize(context); isActivePlayer = true }
        val api = AppStorage(prefs)
        api.profile.savePersonalSource(PersonalPlexSource("token", "https://music", "machine", "Server", "1", "Music"))
        val local = harmonicastCore(api)
        val collection = object : MusicLibrary by local.library {
            override suspend fun albumTracks(id: String): List<Song> { albumReads++; return tracks }
            override suspend fun playlists() = listOf(list)
            override suspend fun playlistPage(id: String, offset: Int) = PlaylistTrackPage(tracks, null,
                tracks.mapIndexed { i, song -> PlaylistOccurrence(i + 200L, song.id, i + 5) }, 10, (5..8).toList())
        }
        queue = object : MusicQueue by local.queue {
            override suspend fun loadPlaylist(id: String, action: PlaylistAction, start: PlaylistStart?, smart: Boolean, progress: (Int, Int) -> Unit): Int {
                selection = start
                progress(5,10)
                if (block) {
                    try { awaitCancellation() } finally { cancelled.complete(Unit) }
                }
                val chosen = tracks.drop((start?.position ?: 5) - 5)
                startSelection(chosen)
                return chosen.size
            }
        }
        val active = object : HarmonicastCore by local {
            override val library = collection
            override val queue = this@CollectionPlaybackUiTest.queue
        }
        HarmonicastViewModel::class.java.getDeclaredField("core").apply { isAccessible = true; set(vm, active) }
        compose.setContent { MaterialTheme(colorScheme = playerColors("Nocturne")) {
            Surface(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().padding(vertical = 44.dp)) {
                    if (playlist) NocturnePlaylists(vm, collection)
                    else AlbumPage(vm, collection, album) {}
                }
            }
        } }
        if (playlist) compose.onNodeWithText(list.title).performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Track 3"))
    }

    private fun assertStartedCollection() {
        val app = shadowOf(RuntimeEnvironment.getApplication())
        val intent = generateSequence { app.nextStartedService }.first { it.action == HarmonicastMediaService.START_COLLECTION_ACTION }
        assertTrue(PlaybackServiceRequests.accepts(intent))
        assertTrue(vm.collectionProgress.isEmpty())
    }

    @Test fun tappingAnAlbumTrackPlaysTheRestInOrderWithoutRefetching() {
        show()
        compose.onNodeWithText("Track 3").performClick()
        compose.runOnIdle {
            val waiting = runBlocking { queue.songs() }
            assertEquals(listOf("Track 3", "Track 4"), waiting.map { it.title })
            assertTrue(waiting.all { it.albumSequenceId == album.id })
            assertEquals(1, albumReads)
            assertStartedCollection()
        }
    }

    @Test fun thePlusButtonOnlyAddsOneSong() {
        show()
        compose.onNode(hasContentDescription("Add to queue") and hasAnyAncestor(hasText("Track 3"))).performClick()
        compose.runOnIdle {
            val only = runBlocking { queue.songs().single() }
            assertEquals(song(3).id, only.id)
            assertTrue(only.isIndividualRequest)
        }
    }

    @Test fun aPlaylistTapSendsTheRealPositionAndOccurrenceAfterFilteredRows() {
        show(playlist = true)
        compose.onNodeWithText("Track 3").performClick()
        compose.runOnIdle {
            assertEquals(PlaylistStart(7, song(3).id, 202L), selection)
            assertEquals(listOf("Track 3", "Track 4"), runBlocking { queue.songs() }.map { it.title })
            assertStartedCollection()
        }
    }

    @Test fun cancellingPlaylistLoadingLeavesTheExistingRequestAlone() {
        show(playlist = true, block = true)
        compose.runOnIdle { runBlocking { queue.add(song(1)) } }
        compose.onNodeWithText("Track 3").performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Cancel"))
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            assertTrue(cancelled.isCompleted)
            assertEquals(listOf(song(1).id), runBlocking { queue.songs() }.map { it.id })
            assertEquals("", vm.collectionProgress)
            assertTrue(vm.error.isEmpty())
        }
    }
}
