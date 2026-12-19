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
import kotlinx.coroutines.runBlocking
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
class DiscoveryBuilderUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun track(index: Int) = Song("plex:machine:$index", "River $index", "The Daydreams", "After Hours",
        duration = 180, streamUri = "https://music/$index")
    private var cap: Int? = null
    private var chosen = listOf<String>()
    private lateinit var entered: HarmonicastViewModel
    private lateinit var active: HarmonicastCore
    private fun show(journey: Boolean, albums: Boolean = false, withQueue: Boolean = false) {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val vm = HarmonicastViewModel().apply {
            initialize(context)
            isActivePlayer = true
            if (journey) nowPlaying = NowPlaying(track(1), true)
        }
        HomeProfileStore(SharedPreferencesProfileStorage(prefs)).savePersonalSource(
            PersonalPlexSource("token", "https://music", "machine", "Server", "1", "Music"))
        if (withQueue) {
            entered = vm
            active = harmonicastCore(AppStorage(prefs))
            HarmonicastViewModel::class.java.getDeclaredField("core").apply { isAccessible = true; set(vm, active) }
            runBlocking {
                active.playback.publish(track(1), true)
                active.queue.addPlaylist(listOf(track(9), track(10)))
            }
            vm.refresh()
        }
        val library = object : MusicLibrary by vm.browseLibrary {
            override suspend fun browse(kind: BrowseKind, order: BrowseOrder, offset: Int, parent: String?, query: String): LibraryPage {
                val name = if (kind == BrowseKind.ALBUMS) "Album" else "Artist"
                val row = LibraryEntry("$name-$offset", "$name $offset", "Blue Skies", null, kind, year = 2020)
                return LibraryPage(listOf(row), if (offset == 0) 1 else null, 2)
            }
            override suspend fun albumMix(albums: List<LibraryEntry>, count: Int, includeRecent: Boolean, perAlbum: Int?): ArtistMix {
                chosen = albums.map { it.id }
                cap = perAlbum
                return ArtistMix(listOf(track(1), track(2)))
            }
            override suspend fun artistMix(artists: List<LibraryEntry>, count: Int, includeRecent: Boolean, perArtist: Int?) =
                albumMix(artists, count, includeRecent, perArtist)
            override suspend fun findTracks(query: String, offset: Int) =
                TrackSearchPage(listOf(track(1), track(9)), 2)
            override suspend fun sonicJourney(from: Song, to: Song): List<Song> {
                chosen = listOf(from.id, to.id)
                return listOf(from, track(8), to)
            }
        }
        compose.setContent { MaterialTheme(colorScheme = playerColors("Nocturne")) {
            Surface(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().padding(vertical = 68.dp)) {
                    DiscoveryBuilder(vm, journey, {}, {}, albums, library)
                }
            }
        } }
    }
    private fun select(kind: String, index: Int) {
        compose.onNodeWithText("Add " + kind.lowercase()).performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Blue")
        compose.mainClock.advanceTimeBy(500)
        if (index > 0) compose.onNodeWithText("More results").performClick()
        compose.onNodeWithText("$kind $index").performClick()
    }
    private fun scroll(label: String) {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
    }

    @Test fun albumPickerPagesAndLimitsAreAppliedToThePreview() {
        show(journey = false, albums = true)
        select("Album", 0)
        select("Album", 1)
        screenshot("album-mix")
        scroll("Songs per album")
        compose.onNodeWithContentDescription("Increase Songs per album").performScrollTo().performClick()
        scroll("Preview mix")
        compose.onNodeWithText("Preview mix").performClick()
        compose.onNodeWithText("2 songs · 6 min").assertIsDisplayed()
        compose.onNodeWithText("Mix again").assertIsEnabled()
        assertEquals(1, cap)
        assertEquals(listOf("Album-0","Album-1"), chosen)
    }

    @Test @Config(qualifiers = "w962dp-h540dp-land-television-mdpi")
    fun artistPickerAndPreviewFitTheTelevisionLayout() {
        show(journey = false)
        select("Artist", 0)
        select("Artist", 1)
        scroll("Preview mix")
        compose.onNodeWithText("Preview mix").performClick()
        compose.onNodeWithText("Play now").assertIsDisplayed()
        assertEquals(listOf("Artist-0","Artist-1"), chosen)
        assertNull(cap)
        screenshot("artist-preview-tv")
    }

    @Test fun previewConnectsCurrentAndNextWithoutReplacingTheQueueOrStartingPlayback() {
        show(journey = true, withQueue = true)
        compose.onNodeWithText("Connect to next song").performScrollTo().performClick()
        compose.onNodeWithText("1 song to add · 3 min").assertIsDisplayed()
        compose.onNodeWithText("Current song · The Daydreams").assertIsDisplayed()
        compose.onNodeWithText("To insert · The Daydreams").assertIsDisplayed()
        compose.onNodeWithText("Already queued · The Daydreams").assertIsDisplayed()
        assertEquals(listOf(track(1).id, track(9).id), chosen)
        assertEquals(2, runBlocking { active.queue.songs().size })
        screenshot("connect-next")
        compose.onNodeWithText("Insert 1 song").performClick()
        compose.waitForIdle()
        assertEquals(track(1).id, runBlocking { active.playback.snapshot().nowPlaying.song?.id })
        assertEquals(listOf(8, 9, 10).map { track(it).id }, runBlocking { active.queue.songs().map { it.id } })
    }

    @Test fun aNewRequestDisablesTheOpenConnectionPreview() {
        show(journey = true, withQueue = true)
        compose.onNodeWithText("Connect to next song").performScrollTo().performClick()
        compose.onNodeWithText("Insert 1 song").assertIsEnabled()
        compose.runOnIdle {
            runBlocking { active.queue.add(track(12)) }
            entered.refresh()
        }
        compose.onNodeWithText("Insert 1 song").assertIsNotEnabled()
        compose.onNodeWithText("The queue changed. Go back and preview the journey again.").assertExists()
        assertEquals(listOf(12, 9, 10).map { track(it).id }, runBlocking { active.queue.songs().map { it.id } })
    }

    @Test fun journeyCanContinueFromThePlayingTrackAndRejectTheSameEndpoint() {
        show(journey = true)
        compose.onNodeWithText("Choose finish song").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("River")
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("River 1").assertIsNotEnabled()
        compose.onNodeWithText("River 9").performClick()
        compose.onNodeWithText("Preview journey").performClick()
        compose.onNodeWithText("Continue").assertIsDisplayed()
        compose.onNodeWithText("River 8").assertIsDisplayed()
        assertEquals(listOf(track(1).id, track(9).id), chosen)
        screenshot("journey-preview")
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
