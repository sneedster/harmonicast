package io.github.sneedster.harmonicast

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w390dp-h760dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlaylistEditingUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val recorded = mutableListOf<PlaylistEdit>()
    private val first = Song("plex:machine:1","Rye Harbor","June")
    private val next = Song("plex:machine:2","Night Drive","June", streamUri = "https://music/2")
    private val entries = mutableListOf(11L to first, 12L to first, 13L to next)
    private var playlist = PlexPlaylist("plex-playlist:machine:9", "Road trip", 3)
    private fun show(owner: Boolean = true) {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val vm = HarmonicastViewModel().apply { initialize(context); isActivePlayer = true }
        HomeProfileStore(SharedPreferencesProfileStorage(prefs)).savePersonalSource(
            PersonalPlexSource("token", "https://music", "machine", "Server", "1", "Music", canWriteToPlex = owner))
        val library = object : MusicLibrary by vm.browseLibrary {
            override suspend fun playlists() = listOf(playlist, playlist.copy(id = "plex-playlist:machine:10",
                title = "Plex Smart", smart = true))
            override suspend fun findTracks(query: String, offset: Int) = TrackSearchPage(listOf(next), 1)
            override suspend fun playlistPage(id: String, offset: Int) =
                PlaylistTrackPage(entries.map { it.second }, null, entries.mapIndexed { i, (item, song) ->
                    PlaylistOccurrence(item, song.id, i)
                })
            override suspend fun editPlaylist(action: PlaylistEdit): String {
                recorded += action
                when (action) {
                    is PlaylistEdit.Rename -> playlist = playlist.copy(title = action.title)
                    is PlaylistEdit.Remove -> entries.removeAt(action.entry.position)
                    is PlaylistEdit.Move -> entries.add(action.neighbor.position, entries.removeAt(action.entry.position))
                    is PlaylistEdit.Append -> entries.add(88L to next)
                    is PlaylistEdit.Create -> playlist = playlist.copy(title = action.title)
                }
                playlist = playlist.copy(trackCount = entries.size)
                return playlist.id
            }
        }
        compose.setContent { MaterialTheme(colorScheme = playerColors("Nocturne")) { Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 90.dp)) { NocturnePlaylists(vm, library) }
        } } }
    }

    @Test fun duplicateSelectionAndExplicitEditsKeepTheCorrectItem() {
        show()
        compose.onNodeWithText("Road trip").performClick()
        compose.onNodeWithText("Edit playlist").performClick()
        compose.onNodeWithContentDescription("Move entry 1 up").assertIsNotEnabled()
        screenshot("playlist-editor")
        compose.onNodeWithContentDescription("Move entry 2 down").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(11L, 13L, 12L), entries.map { it.first }) }
        compose.onNodeWithContentDescription("Remove entry 3").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(1, recorded.size) }
        compose.onNodeWithContentDescription("Remove entry 3").performScrollTo().performClick()
        compose.onNodeWithText("Remove").performClick()
        compose.runOnIdle { assertEquals(12L, (recorded.last() as PlaylistEdit.Remove).entry.itemId) }
        compose.onNodeWithText("Rename").performScrollTo().performClick()
        compose.onNodeWithText("Playlist name").performTextReplacement("Weekend")
        compose.onNodeWithText("Rename").performClick()
        compose.onNodeWithText("Weekend").assertExists()
        compose.onNodeWithText("Add song").performScrollTo().performClick()
        compose.onNodeWithText("Find a song").performTextInput("Drive")
        compose.mainClock.advanceTimeBy(450)
        compose.onNodeWithText("Night Drive").performClick()
        compose.runOnIdle { assertEquals(3, recorded.size) }
        compose.onNodeWithText("Add").performClick()
        compose.runOnIdle { assertEquals(next.id, (recorded.last() as PlaylistEdit.Append).songId) }
    }

    @Test fun newPlaylistRequiresNameSongAndConfirmation() {
        show()
        compose.onNodeWithContentDescription("Create Plex playlist").performClick()
        compose.onNodeWithText("Choose a song").assertIsNotEnabled()
        compose.onNodeWithText("Playlist name").performTextInput("Sunday")
        compose.onNodeWithText("Choose a song").performClick()
        compose.onNodeWithText("Find a song").performTextInput("Drive")
        compose.mainClock.advanceTimeBy(450)
        compose.onNodeWithText("Night Drive").performClick()
        compose.runOnIdle { assertTrue(recorded.isEmpty()) }
        compose.onNodeWithText("Create").performClick()
        compose.runOnIdle { assertEquals(PlaylistEdit.Create("Sunday", next.id), recorded.single()) }
    }

    @Test fun sharedSourceHidesEdits() {
        show(owner = false)
        compose.onNodeWithContentDescription("Create Plex playlist").assertDoesNotExist()
        compose.onNodeWithText("Road trip").performClick()
        compose.onNodeWithText("Edit playlist").assertDoesNotExist()
        compose.onNodeWithText("Play").assertExists()
    }

    @Test fun smartPlexListsCanBePlayedButNotEdited() {
        show()
        compose.onNodeWithText("Plex Smart").performClick()
        compose.onNodeWithText("Edit playlist").assertDoesNotExist()
        compose.onNodeWithText("Play").assertExists()
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File("build/listening-features-screenshots").mkdirs()
            File("build/listening-features-screenshots/$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
