package io.github.sneedster.harmonicast

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w390dp-h760dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsScreenTest {
    @Test fun equalizerCategoryPersistsDeviceLocalBands() {
        setup()
        val store = EqualizerStore.get(RuntimeEnvironment.getApplication())
        compose.runOnIdle { store.update(EqSettings()) }
        open("Equalizer")
        compose.onNodeWithContentDescription("Enable equalizer").performClick()
        compose.onNodeWithContentDescription("31.5 Hz").performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(0.5f) }
        compose.runOnIdle {
            assertTrue(store.state.value.enabled)
            assertEquals(0.5, EqualizerStore(RuntimeEnvironment.getApplication()).state.value.points[0].gain, 0.0)
        }
        compose.onNodeWithText("Back").performScrollTo().performClick()
        open("Equalizer")
        compose.onNodeWithText("10-band equalizer").assertExists()
        screenshot("equalizer-phone")
    }

    @Test @Config(qualifiers = "w1280dp-h720dp-mdpi")
    fun equalizerCategoryIsReachableOnTv() {
        setup(tv = true)
        compose.runOnIdle { EqualizerStore.get(RuntimeEnvironment.getApplication()).update(EqSettings()) }
        open("Equalizer")
        compose.onNodeWithContentDescription("31.5 Hz").performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(0.5f) }
        compose.onNodeWithContentDescription("16k Hz").performScrollTo().assertExists()
        compose.runOnIdle { assertEquals(10, EqualizerStore.get(RuntimeEnvironment.getApplication()).state.value.points.size) }
        compose.onAllNodesWithText("Back").onLast().performScrollTo()
        screenshot("equalizer-tv")
    }

    @Test fun transitionsCanBeChangedDirectlyWithoutLosingTheOverlapOrEnablingRatings() {
        setup()
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
        val storage = AppStorage(prefs).storage
        open("Playback")
        compose.onNodeWithText("Smart").assertIsSelected()
        compose.onNodeWithContentDescription("Maximum overlap: 8 seconds").assertIsDisplayed()
        compose.onNodeWithContentDescription("Level volume").assertIsOff()
        screenshot("smart-transitions")
        compose.onNodeWithContentDescription("Increase Maximum overlap").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Level volume").performScrollTo().performClick()
        for (mode in listOf(TransitionMode.GAPLESS, TransitionMode.OFF, TransitionMode.SMART)) {
            compose.onNodeWithText(mode.label).performScrollTo().performClick()
            compose.onNodeWithText(mode.label).assertIsSelected()
            if (mode == TransitionMode.SMART) compose.onNodeWithText("9 seconds").assertExists()
            else compose.onNodeWithText("Maximum overlap").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(TransitionSettings(mode, 9, true), TransitionSettings.read(storage))
                assertFalse(vm.automaticPlexRatings)
            }
        }
        compose.onNodeWithText("Back").performScrollTo().performClick()
        open("Playback")
        compose.onNodeWithText("Smart").assertIsSelected()
        compose.onNodeWithText("9 seconds").assertExists()
        compose.onNodeWithContentDescription("Level volume").assertIsOn()
    }

    @Test fun trackRadioDistanceSliderSavesAndRestoresDefault() {
        setup()
        open("Artist Radio")
        compose.onNodeWithContentDescription("Sound match range")
            .performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(0.15f) }
        compose.runOnIdle {
            assertEquals(0.15, vm.trackRadioDistance, 0.0001)
            val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
            assertEquals(0.15, TrackRadioSettings(AppStorage(prefs).storage).distance, 0.0001)
        }
        screenshot("track-radio-phone")
        compose.onNodeWithText("Restore default range").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0.25, vm.trackRadioDistance, 0.0001) }
    }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val restoration by lazy { StateRestorationTester(compose) }
    private lateinit var vm: HarmonicastViewModel

    private fun setup(tv: Boolean = false, fullShell: Boolean = false, readOnly: Boolean = false) {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, tv)
        val prefs = context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        // Initialize without a source to avoid launching real playback or network requests.
        vm = HarmonicastViewModel().apply { initialize(context); isHost = true }
        AppStorage(prefs).profile.savePersonalSource(PersonalPlexSource("test", "https://invalid", "test", "Server", "1", "Library", canWriteToPlex = !readOnly))
        restoration.setContent {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(tv) { if (tv) inputMode.requestInputMode(InputMode.Keyboard) }
            MaterialTheme(colorScheme = playerColors(vm.colorSchemeName)) {
                Surface(Modifier.fillMaxSize()) {
                    TvFocusRoot { if (fullShell) NocturneHome(vm) else SettingsScreen(vm) }
                }
            }
        }
    }

    private fun open(title: String) { compose.onNodeWithText(title).performScrollTo().performClick() }
    private fun screenshot(name: String) {
        compose.waitForIdle()
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val output = File("build/reports/settings-layout/$name.png").apply { parentFile?.mkdirs() }
            output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun acquisitionServiceChoiceShowsSoulSyncKeyAndClearsItWhenSwitching() {
        setup(); open("Music acquisition")
        compose.onNodeWithText("SoulSync", useUnmergedTree = false).performScrollTo().performClick()
        compose.onNodeWithText("SoulSync URL").assertExists().performTextInput("https://soul.example")
        compose.onNodeWithText("Username").assertDoesNotExist()
        compose.onNodeWithText("Password").assertDoesNotExist()
        compose.onNodeWithText("API key").performScrollTo().performTextInput("temporary-test-key")
        screenshot("acquisition-soulsync-phone")
        compose.onNodeWithText("MusicGrabber").performScrollTo().performClick()
        compose.onNodeWithText("Username").assertExists()
        compose.onNodeWithText("API key").assertDoesNotExist()
        compose.onNodeWithText("SoulSync").performScrollTo().performClick()
        val editable = compose.onNodeWithText("API key").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText]
        assertEquals("", editable.text)
        compose.onNodeWithText("SoulSync URL").assertTextContains("https://soul.example")
    }

    @Test fun acquisitionUsesAccountLoginAndKeepsApiKeyInAdvancedSettings() {
        setup()
        open("Music acquisition")
        compose.onNodeWithText("Set up from another device").assertExists()
        compose.onNodeWithText("Set up shared access").assertExists()
        compose.onNodeWithText("Username").assertExists()
        compose.onNodeWithText("Password").assertExists()
        compose.onNodeWithText("Use API key instead").assertDoesNotExist()
        screenshot("phone-acquisition")
        compose.onNodeWithText("Advanced settings").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Use API key instead").performScrollTo().performClick()
        compose.onNodeWithText("API key", substring = false).assertExists()
        compose.onNodeWithText("Password", substring = false).assertDoesNotExist()
        compose.onNodeWithText("Paste API key").assertExists()
    }

    @Test fun computerSetupSurvivesActivityRecreation() {
        setup()
        open("Music acquisition")
        compose.onNodeWithText("Set up from another device").performScrollTo().performClick()
        val model = androidx.lifecycle.ViewModelProvider(compose.activity).get("acquisition-settings", AcquisitionSettingsModel::class.java)
        compose.waitUntil(5000) { model.gateway != null }
        val gateway = model.gateway!!
        val address = gateway.state.value.url
        compose.activityRule.scenario.recreate()
        val recreated = androidx.lifecycle.ViewModelProvider(compose.activity).get("acquisition-settings", AcquisitionSettingsModel::class.java)
        assertSame(model, recreated)
        assertSame(gateway, recreated.gateway)
        assertEquals(address, gateway.state.value.url)
        kotlinx.coroutines.runBlocking { gateway.close() }
    }

    @Test fun sharedPlexLibraryCannotConfigureAcquisition() {
        setup(readOnly = true)
        open("Music acquisition")
        compose.onNodeWithText("Shared music acquisition").assertExists()
        compose.onNodeWithText("Refresh shared access").assertExists()
        compose.onNodeWithText("Connect", substring = false).assertDoesNotExist()
        compose.onNodeWithText("Set up from another device").assertDoesNotExist()
        compose.onNodeWithText("Connect dedicated account").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "w1280dp-h720dp-mdpi")
    fun acquisitionComputerSetupIsReachableOnTv() {
        setup(tv = true)
        open("Music acquisition")
        compose.onNodeWithText("Set up from another device").performScrollTo().assertIsDisplayed()
        screenshot("tv-acquisition")
        compose.onNodeWithText("Connect", substring = false).performScrollTo().assertExists()
    }

    @Test fun connectedAccountHidesLoginUntilEditAndCancelRestoresSummary() {
        setup()
        open("Music acquisition")
        val account = AcquisitionRuntime.get(RuntimeEnvironment.getApplication()).ownerAccount
        try {
            compose.runOnIdle { account.state.value = AcquisitionConnectionState(true, true, message = "Connected", url = "https://music.example.com", username = "owner") }
            compose.onNodeWithText("Password", substring = false).assertDoesNotExist()
            compose.onNodeWithText("MusicGrabber URL", substring = false).assertDoesNotExist()
            compose.onNodeWithText("Set up from another device").assertDoesNotExist()
            screenshot("phone-acquisition-connected")
            compose.onNodeWithText("Edit connection").performScrollTo().performClick()
            compose.onNodeWithText("Password", substring = false).assertExists()
            compose.onNodeWithText("Cancel personal setup").performScrollTo().performClick()
            compose.onNodeWithText("Password", substring = false).assertDoesNotExist()
        } finally { compose.runOnIdle { account.state.value = AcquisitionConnectionState() } }
    }

    @Test fun phoneHubAndConsentGatedTuning() {
        setup()
        SettingsCategory.entries.forEach { compose.onNodeWithText(it.title).assertExists() }
        screenshot("phone-hub")
        open("Automatic ratings")
        compose.onNodeWithContentDescription("Increase Completion boost").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Enable automatic rating changes").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Increase Completion boost").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(3, vm.musicTuning.completion) }
        screenshot("phone-ratings")
        compose.onNodeWithText("Restore rating defaults").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(MusicTuning(), vm.musicTuning) }
        compose.onNodeWithText("Back").performScrollTo().performClick()
        compose.onNodeWithText("Appearance").assertExists()
    }

    @Test fun mixWorksWhileRatingsOffAndRestoresIndependently() {
        setup()
        open("Automatic mix")
        compose.onNodeWithContentDescription("Increase Prefer higher ratings").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(3, vm.musicTuning.selection); assertFalse(vm.automaticPlexRatings) }
        compose.onNodeWithText("Restore selection preference").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(2, vm.musicTuning.selection); assertEquals(8, vm.ratedTrackShare) }
        screenshot("phone-mix")
    }

    @Test fun roomAccessCheckShowsPendingStateAndPreventsDuplicateOpen() {
        setup(readOnly = true)
        open("Rooms")
        try {
            compose.runOnIdle { HarmonicastMediaService.roomShareState.value = RoomShareState(checkingAccess = true) }
            compose.onNodeWithText("Checking Plex access…").assertExists()
            compose.onNodeWithText("Open room").assertIsNotEnabled()
            screenshot("phone-room-access-check")
        } finally {
            compose.runOnIdle { HarmonicastMediaService.roomShareState.value = RoomShareState() }
        }
        compose.onNodeWithText("Open room").assertIsEnabled()
    }

    @Test fun sharedLibraryCanOpenRoomControls() {
        setup(readOnly = true)
        open("Rooms")
        compose.onNodeWithText("Open room").performScrollTo().assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Only the Plex server owner can host a room.", substring = true).assertDoesNotExist()
        screenshot("phone-shared-rooms")
    }

    @Test fun settingsLinkOpensRoomsAndBackRestoresHub() {
        setup()
        open("Rooms")
        compose.onNodeWithText("Join nearby room").assertExists()
        compose.onNodeWithText("Open room").assertExists()
        screenshot("phone-rooms")
        compose.onNodeWithText("Back").performScrollTo().performClick()
        compose.onNodeWithText("Plex account").assertExists()
    }

    @Test @Config(qualifiers = "w1024dp-h768dp-mdpi")
    fun tabletCategoriesRemainVisibleAndPaletteApplies() {
        setup()
        compose.onNodeWithText("Ember").performClick()
        compose.runOnIdle { assertEquals("Ember", vm.colorSchemeName) }
        open("Automatic mix")
        compose.onNodeWithText("Plex account").assertIsDisplayed()
        compose.onNodeWithContentDescription("Increase Minimum rating").assertIsDisplayed()
        compose.onNodeWithContentDescription("Increase Prefer higher ratings").performScrollTo().assertIsDisplayed()
        screenshot("tablet-mix-ember")
    }

    @Test @Config(qualifiers = "w1280dp-h720dp-mdpi")
    fun tvUsesTwoPanesAndBackReturnsFocusToCategory() {
        setup(tv = true)
        open("Playback")
        compose.onNodeWithText("This TV manages its own screen and background playback policies. Charging controls apply only to phones and tablets.").assertIsDisplayed()
        compose.onNodeWithText("Background playback settings").assertDoesNotExist()
        screenshot("tv-playback")
        compose.onNodeWithText("Back").performClick()
        compose.onAllNodesWithText("Playback").filter(hasClickAction()).onFirst().assertIsFocused()
    }

    @Test @Config(qualifiers = "w640dp-h300dp-mdpi")
    fun shortLandscapeDetailScrollsWithoutClippedControls() {
        setup()
        open("Automatic ratings")
        compose.onNodeWithText("Examples").performScrollTo().performClick()
        compose.onNodeWithText("Skip penalty").assertDoesNotExist()
        compose.onNodeWithText("Next → 5.0 / 10").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Thumbs down → 4.0 / 10").performScrollTo().assertIsDisplayed()
        screenshot("short-landscape-examples")
    }

    @Test fun queueRendersRepeatedTracksAsSeparateEntries() {
        setup(fullShell = true)
        val repeated = Song("plex:machine:5", "Same track", "Artist", isPlaylistTrack = true)
        compose.runOnIdle { vm.queue = listOf(repeated, repeated) }
        compose.onNodeWithText("Queue").performClick()
        compose.onAllNodesWithText("Same track").assertCountEquals(2)
        compose.onAllNodesWithContentDescription("Remove from queue").assertCountEquals(2)
    }

    @Test fun roomsShortcutIsSeparateAndSettingsReturnsToOrigin() {
        setup(fullShell = true)
        compose.onNodeWithText("Rooms").performClick()
        compose.onNodeWithText("Join nearby room").assertExists()
        compose.onNodeWithText("Back").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Automatic mix").assertExists()
        open("Plex account")
        compose.onNodeWithText("Back").performScrollTo().performClick()
        compose.onNodeWithText("Back").performScrollTo().performClick()
        compose.onNodeWithText("Your automatic mix").assertExists()
        compose.onNodeWithText("Shuffle library").assertExists()
    }
    @Test fun categoryAndExamplesSurviveStateRestoration() {
        setup()
        open("Automatic ratings")
        compose.onNodeWithText("Examples").performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Hide examples").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Back").performScrollTo().performClick()
        compose.onNodeWithText("Plex account").assertExists()
    }

    @Test fun sharedAccountCanOptIntoRatingsAndTuneSelection() {
        setup(readOnly = true)
        open("Automatic ratings")
        compose.onNodeWithContentDescription("Enable automatic rating changes").assertIsEnabled()
        compose.onNodeWithContentDescription("Increase Completion boost").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Enable automatic rating changes").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Increase Completion boost").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(3, vm.musicTuning.completion); assertTrue(vm.automaticPlexRatings) }
        screenshot("phone-shared-ratings")
        compose.onNodeWithContentDescription("Enable automatic rating changes").performScrollTo().performClick()
        compose.onNodeWithText("Back").performScrollTo().performClick()
        open("Automatic mix")
        compose.onNodeWithContentDescription("Increase Prefer higher ratings").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(3, vm.musicTuning.selection); assertFalse(vm.automaticPlexRatings) }
    }

    @Test fun minimumDefaultsToOneCanBeDisabledAndDoesNotChangeOtherSettings() {
        setup()
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
        val storage = AppStorage(prefs).storage
        open("Automatic mix")
        compose.onNodeWithContentDescription("Minimum rating: 1.0 / 10").assertIsDisplayed()
        screenshot("phone-minimum-rating")
        repeat(2) { compose.onNodeWithContentDescription("Decrease Minimum rating").performClick() }
        compose.onNodeWithContentDescription("Minimum rating: Off").assertIsDisplayed()
        compose.onNodeWithContentDescription("Decrease Minimum rating").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(MinimumRating.OFF, MinimumRating.read(storage))
            assertEquals(7, vm.replayWindowDays)
            assertEquals(8, vm.ratedTrackShare)
            assertFalse(vm.automaticPlexRatings)
        }
        repeat(3) { compose.onNodeWithContentDescription("Increase Minimum rating").performClick() }
        compose.onNodeWithText("Back").performScrollTo().performClick()
        open("Automatic mix")
        compose.onNodeWithContentDescription("Minimum rating: 1.5 / 10").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1.5, MinimumRating.read(storage).value, 0.0) }
    }

    @Test fun replayWindowDefaultsToWeekAndIsIndependentOfRatingConsent() {
        setup()
        open("Automatic mix")
        compose.onNodeWithContentDescription("Avoid recent repeats: 1 week").assertExists()
        compose.onNodeWithContentDescription("Increase Avoid recent repeats").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(14, vm.replayWindowDays); assertFalse(vm.automaticPlexRatings) }
        compose.onNodeWithText("Back").performScrollTo().performClick()
        open("Automatic mix")
        compose.onNodeWithContentDescription("Avoid recent repeats: 2 weeks").assertExists()
        screenshot("phone-replay-window")
    }

}
