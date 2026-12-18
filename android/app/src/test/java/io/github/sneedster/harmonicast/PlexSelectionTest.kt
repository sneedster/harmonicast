package io.github.sneedster.harmonicast

import android.content.Context
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PlexSelectionTest {
    private fun model(respond: suspend (String, String?) -> String): HarmonicastViewModel {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("selections", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val api = AppStorage(prefs)
        val plex = LocalPlexClient(api.storage, object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>) =
                respond(url, headers["X-Plex-Token"])
        })
        val source = PersonalPlexSource("token", "https://server", "server", "Server", "7", "Music")
        val core = LocalHarmonicastCore(source, api.storage, plex)
        val vm = HarmonicastViewModel()
        for ((name, value) in listOf("api" to api, "core" to core, "plex" to plex)) {
            HarmonicastViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
        }
        return vm
    }

    private fun server(id: String) =
        PlexServer(id, id, listOf(PlexConnection("https://$id", local = false, relay = false)), accessToken = id)

    @Test fun lateServerCannotReplaceTheNewSelectionOrBorrowItsToken() {
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<Pair<String, String?>>()
        val vm = model { url, token ->
            calls += url to token
            when (url) {
                "https://old/" -> {
                    release.await()
                    """{"MediaContainer":{"machineIdentifier":"old"}}"""
                }
                "https://new/" -> """{"MediaContainer":{"machineIdentifier":"new"}}"""
                "https://new/library/sections" -> """{"MediaContainer":{"Directory":[{"type":"artist","key":"7","title":"New"}]}}"""
                else -> error("Unexpected request $url")
            }
        }
        vm.choosePlexServer(server("old"))
        shadowOf(Looper.getMainLooper()).idle()
        vm.choosePlexServer(server("new"))
        shadowOf(Looper.getMainLooper()).idle()
        release.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("https://old/" to "old", "https://new/" to "new", "https://new/library/sections" to "new"), calls)
        assertEquals(server("new"), vm.selectedPlexServer)
        assertEquals(listOf(PlexLibrary("7", "New")), vm.plexLibraries)
        assertEquals("", vm.error)
        assertFalse(vm.loading)
    }

    @Test fun serverWithoutMusicReturnsToTheServerPicker() {
        val vm = model { url, _ ->
            if (url.endsWith("/")) """{"MediaContainer":{"machineIdentifier":"empty"}}"""
            else """{"MediaContainer":{"Directory":[]}}"""
        }
        vm.choosePlexServer(server("empty"))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(vm.selectedPlexServer)
        assertTrue(vm.error.contains("no Music libraries"))
        assertFalse(vm.loading)
    }

    @Test fun slowArtistDetailsCannotOverwriteANewerArtist() {
        val release = CompletableDeferred<Unit>()
        val vm = model { url, _ ->
            if (url.endsWith("/1")) release.await()
            """{"MediaContainer":{"Metadata":[{"librarySectionID":"7"}]}}"""
        }
        vm.loadArtistDiscovery(Song("plex:server:1", "First", "Old"))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(vm.artistDiscoveryLoading)
        vm.loadArtistDiscovery(Song("plex:server:2", "Second", "New"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("New", vm.artistDiscovery?.name)
        release.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("New", vm.artistDiscovery?.name)
        assertFalse(vm.artistDiscoveryLoading)
    }
}
