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
class ListeningStatsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: ListeningHistory
    private lateinit var storage: ProfileStorage
    private var checks = 0
    private val track = Song("plex:machine:7", "Late night market", "The Daydreams", "Suitcases",
        origin = SongOrigin.SHUFFLE, isManual = false)
    private fun model(): HarmonicastViewModel {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val vm = HarmonicastViewModel().apply { initialize(context); isActivePlayer = true }
        storage = SharedPreferencesProfileStorage(prefs)
        HomeProfileStore(storage).savePersonalSource(PersonalPlexSource("token", "https://music", "machine", "Server", "1", "Music"))
        history = ListeningHistory(storage)
        val now = System.currentTimeMillis()
        val artists = listOf("The Daydreams", "Night Watch", "River Town", "East of Here")
        repeat(26) { i ->
            val item = if (i % 3 == 0) track else track.copy(id = "plex:machine:${100+i}", title = "Longshore $i",
                artist = artists[i % 4], origin = SongOrigin.JOURNEY)
            history.append(item, "complete", 1.0, now - 10_000 - (i % 9) * ReplayWindow.DAY_MILLIS)
        }
        history.append(track.copy(title = "Skipped track"), "skip", 0.2, now - 5_000)
        storage.write(mapOf(ShuffleDeck.KEY to ShuffleDeck(40299, 31415, 19668).encode(),
            ShuffleReport.KEY to ShuffleReport(now, 7, 8, 1, 0, 1, 1, 0, 0, 5).encode()))
        return vm
    }

    private fun show(shuffle: Boolean = false) {
        val vm = model()
        val library = object : MusicLibrary by vm.browseLibrary {
            override suspend fun scanShuffle(progress: (Int, Int) -> Unit): ShuffleReport {
                checks++
                progress(1234, 40299)
                return ShuffleReport(System.currentTimeMillis(), 7, 40299, 1, 4, 12, 102, 0, 0)
            }
        }
        compose.setContent { MaterialTheme(colorScheme = playerColors("Nocturne")) { Surface(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().padding(vertical = 80.dp)) {
                ListeningScreen(vm, library, shuffle, {}, {})
            }
        } } }
        val marker = if (shuffle) "Check library" else "Most played"
        compose.waitUntil(12_000) { compose.onAllNodesWithText(marker).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun aWeekAndLocalHistoryAreSeparateAndClearingRequiresConsent() {
        show()
        screenshot("listening-week")
        compose.onNodeWithText("Sources").performScrollTo().performClick()
        compose.onNodeWithText("Shuffle library").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("History").performClick()
        compose.onNodeWithText("Skipped track").assertIsDisplayed()
        compose.onNodeWithText("Include skips").performClick()
        compose.onNodeWithText("Skipped track").assertDoesNotExist()
        compose.onNodeWithText("Clear device history").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(27, history.read(System.currentTimeMillis()).events.size) }
        compose.onNodeWithText("Clear device history").performClick()
        compose.onNodeWithText("Clear history").performClick()
        compose.runOnIdle { assertTrue(history.read(System.currentTimeMillis()).events.isEmpty()) }
    }

    @Test fun reportsOnlyScanWhenAskedAndDoNotReplaceDeckProgress() {
        show(true)
        compose.onNodeWithText("${formatCount(19668)} of ${formatCount(40299)} positions checked").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, checks) }
        compose.onNodeWithText("Check library").performClick()
        compose.onNodeWithText("${formatCount(40180)} eligible of ${formatCount(40299)}").performScrollTo().assertIsDisplayed()
        screenshot("shuffle-check")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("5 added to the queue"))
        compose.onNodeWithText("5 added to the queue").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, checks)
            assertEquals(19668, ShuffleDeck.decode(storage.read(ShuffleDeck.KEY))?.cursor)
        }
    }

    @Test fun joinIsShownOnlyForItsOwnSong() {
        val join = androidx.compose.runtime.mutableStateOf(TrackJoin(track.id, JoinReason.BLEND, 5300))
        compose.setContent { MaterialTheme { SelectionDialog(track, join.value) {} } }
        compose.onNodeWithText("How it started").assertIsDisplayed()
        compose.onNodeWithText(join.value.summary).assertIsDisplayed()
        compose.runOnIdle { join.value = TrackJoin("other", JoinReason.GAPLESS) }
        compose.onNodeWithText("How it started").assertDoesNotExist()
        compose.onNodeWithText("Shuffle library").assertIsDisplayed()
    }

    @Test fun playerExplainsTheRecordedSelectionEvenIfTheSettingChanged() {
        val vm = model()
        vm.nowPlaying = NowPlaying(track, false)
        compose.setContent { MaterialTheme(colorScheme = playerColors("Nocturne")) { Surface(Modifier.fillMaxSize()) { NocturnePlayer(vm) {} } } }
        compose.onNodeWithContentDescription("More listening actions").performClick()
        compose.onNodeWithText("Why this song?").performClick()
        compose.onNodeWithText("Shuffle library").assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithContentDescription("Play").assertIsDisplayed()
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
