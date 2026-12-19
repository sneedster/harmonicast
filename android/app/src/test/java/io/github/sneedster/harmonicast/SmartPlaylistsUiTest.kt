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
class SmartPlaylistsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val source = PersonalPlexSource("token", "https://music", "machine", "Server", "1", "Music")
    private val context get() = RuntimeEnvironment.getApplication()
    private fun storage() = SharedPreferencesProfileStorage(context.getSharedPreferences("rules-test", Context.MODE_PRIVATE), context)
    private val store get() = SmartPlaylistStore(storage(), source)

    private fun show() {
        context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE).edit().clear().commit()
        val player = HarmonicastViewModel().apply { initialize(context); isActivePlayer = true }
        val storage = storage()
        HomeProfileStore(storage).apply { clearPersonalSource(); savePersonalSource(source) }
        val library = object : MusicLibrary by player.browseLibrary {
            override suspend fun smartPage(rules: SmartRules, offset: Int): TrackSearchPage {
                val song = Song("demo", "Midnight on the Coast", "Neon Skyline")
                return TrackSearchPage(listOf(song), 1)
            }
            override suspend fun smartTags(tag: SmartTag) = listOf(LibraryTag("8", "Soul"), LibraryTag("3", "Rock"))
        }
        val saved = store
        compose.setContent { MaterialTheme(colorScheme = playerColors("Nocturne")) { Surface(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 100.dp)) {
                SmartPlaylistScreen(player, library, saved)
            }
        } } }
    }

    @Test fun aPhoneCanFilterPreviewUpdateAndRemoveALocalList() {
        show()
        screenshot("smart-library")
        compose.onNodeWithText("Filter library").performClick()
        compose.onNodeWithText("Match any").performClick()
        compose.onNodeWithText("Artist contains").performTextInput("Sky")
        screenshot("smart-filters")
        compose.onNodeWithText("From year").performScrollTo().performTextInput("199")
        compose.onNodeWithText("Show songs").assertIsNotEnabled()
        compose.onNodeWithText("From year").performTextInput("0")
        compose.onNodeWithText("Album genre").performScrollTo().performClick()
        compose.onNodeWithText("Filter choices").performTextInput("Sou")
        compose.onNodeWithText("Rock").assertDoesNotExist()
        compose.onNodeWithText("Soul").performClick()
        compose.onNodeWithText("Show songs").performClick()
        compose.onNodeWithText("Shuffle all").assertIsEnabled()
        compose.onNodeWithText("Midnight on the Coast").assertExists()
        screenshot("smart-matches")
        compose.onNodeWithText("Save playlist").performClick()
        compose.onNodeWithText("Playlist name").performTextInput("Sunday")
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle {
            val list = store.read().single()
            assertEquals("Sunday", list.name)
            assertEquals("1990", list.rules.fromYear)
            assertEquals(LibraryTag("8", "Soul"), list.rules.genre)
            assertTrue(list.rules.any)
        }
        compose.onNodeWithText("Update or rename").performClick()
        compose.onNodeWithText("Playlist name").performTextReplacement("Morning")
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle { assertEquals("Morning", store.read().single().name) }
        compose.onNodeWithContentDescription("Remove smart playlist").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(1, store.read().size) }
        compose.onNodeWithContentDescription("Remove smart playlist").performClick()
        compose.onNodeWithText("Remove").performClick()
        compose.runOnIdle { assertTrue(store.read().isEmpty()) }
        compose.onNodeWithText("Filter library").assertIsDisplayed()
    }

    @Test fun orderPersistsAcrossPlayerInstancesAndClearsOnlyAfterReplacementOrSignOut() {
        val original = storage()
        val profile = HomeProfileStore(original)
        profile.savePersonalSource(source)
        val order = original.smartOrders.create((1L..2000L).toList())
        val initial = PlaylistPageCursor(order, 40, 2000, 40, true)
        original.write(mapOf(SmartOrderStore.ORDER to PlaylistPages(listOf(initial), true).encode()))
        val player = storage()
        val saved = PlaylistPages.read(player).segments.single()
        assertEquals((41L..80L).toList(), player.smartOrders.batch(saved.order, saved.cursor))
        player.write(mapOf(SmartOrderStore.ORDER to PlaylistPages(listOf(saved.copy(cursor = 80)), true).encode()))
        assertEquals(81L, original.smartOrders.batch(order, 80).first())
        profile.clearPersonalSource()
        assertTrue(runCatching { player.smartOrders.batch(order, 0) }.isFailure)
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
