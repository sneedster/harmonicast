package io.github.sneedster.harmonicast

import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class AndroidAutoSearchTest {
    @Test fun forYouOffersSeparateLibraryShuffleAndWeightedMix() = withBrowser { browser, _ ->
        val actions = await(browser.getChildren("harmonicast:home", 0, 20, null)).value!!
        assertEquals(listOf("Shuffle library", "Play automatic mix", "Forgotten favorites", "Underplayed tracks",
            "Never played", "New and unplayed", "Favorites I’ve missed", "The ’90s"),
            actions.map { it.mediaMetadata.title.toString() })
        assertEquals(listOf("harmonicast:shuffle-library", "harmonicast:play-random"), actions.take(2).map { it.mediaId })
        assertTrue(actions.take(5).all { it.mediaMetadata.isPlayable == true })
        assertTrue(actions.drop(5).all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.isPlayable == false })
        assertEquals(actions.size, actions.map { it.mediaId }.distinct().size)
        for (action in actions) assertEquals(action.mediaId, await(browser.getItem(action.mediaId)).value?.mediaId)
        browser.setMediaItem(MediaItem.Builder().setMediaId(actions.first().mediaId).build())
        drainUntil { browser.currentMediaItem?.mediaId?.startsWith("plex:machine:") == true }
        assertTrue(browser.currentMediaItem!!.mediaMetadata.title.toString() in listOf("Alone With You", "Electric", "Fantasy"))
    }

    @Test fun forYouPlaysTheSelectedRediscoveryModeAndSmartRulesUsingOnlyCarIds() = withBrowser(mixCatalog = true) { browser, _ ->
        val items = await(browser.getChildren("harmonicast:home", 0, 20, null)).value!!
        fun play(item: MediaItem, expected: Int) {
            browser.setMediaItem(MediaItem.Builder().setMediaId(item.mediaId).build())
            drainUntil { browser.currentMediaItem?.mediaId == "plex:machine:$expected" }
        }
        listOf(31, 32, 33).forEachIndexed { index, key -> play(items[index + 2], key) }
        listOf(41, 42, 43).forEachIndexed { index, key ->
            val folder = items[index + 5]
            val actions = await(browser.getChildren(folder.mediaId, 0, 20, null)).value!!
            assertEquals(listOf("Play matches", "Shuffle matches"), actions.map { it.mediaMetadata.title.toString() })
            assertTrue(actions.none { "userRating" in it.mediaId || "track." in it.mediaId })
            play(actions[index % 2], key)
        }
    }

    @Test fun carPresetsApplyTheCurrentSavedValuesAndAreHiddenFromGuests() = withBrowser(mixCatalog = true) { browser, _ ->
        val context: Context = RuntimeEnvironment.getApplication()
        val local = AppStorage(context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE))
        local.profile.savePersonalSource(PersonalPlexSource("fixture", "https://plex.invalid", "machine", "Server", "7", "Music"))
        val presets = MixPresetStore(local.storage)
        presets.discovery = MixDiscovery.UNDERPLAYED
        ReplayWindow(local.storage).days = 14
        MinimumRating(3).save(local.storage)
        AutomaticPlexRatings(local.storage).enabled = true
        val preset = presets.save("Night drive").single()
        val home = await(browser.getChildren("harmonicast:home", 0, 20, null)).value!!
        val folder = home.single { it.mediaMetadata.title == "Mix presets" }.mediaId
        val choices = await(browser.getChildren(folder, 0, 20, null)).value!!
        assertEquals(listOf("Familiar favorites", "Mostly undiscovered", "Deep cuts", "Night drive"),
            choices.map { it.mediaMetadata.title.toString() })
        val handle = choices.last().mediaId
        assertFalse(handle.contains("Night drive"))
        presets.discovery = MixDiscovery.FORGOTTEN
        presets.save("Night drive")
        presets.discovery = MixDiscovery.STANDARD
        ReplayWindow(local.storage).days = 1
        browser.setMediaItem(MediaItem.Builder().setMediaId(handle).build())
        drainUntil { browser.currentMediaItem?.mediaId == "plex:machine:31" }
        assertEquals(MixDiscovery.FORGOTTEN, presets.discovery)
        assertEquals(14, ReplayWindow(local.storage).days)
        assertEquals(MinimumRating(3), MinimumRating.read(local.storage))
        assertTrue(AutomaticPlexRatings(local.storage).enabled)
        try {
            NearbyGuestParticipation.update(this, true)
            assertNull(await(browser.getItem(handle)).value)
            assertTrue(await(browser.getChildren(folder, 0, 20, null)).value!!.isEmpty())
            assertTrue(await(browser.getChildren("harmonicast:home", 0, 20, null)).value!!.none { it.mediaId == folder })
        } finally { NearbyGuestParticipation.update(this, false) }
        assertEquals(handle, await(browser.getItem(handle)).value?.mediaId)
        presets.remove(preset.id)
        assertNull(await(browser.getItem(handle)).value)
    }

    /** One eligible row for each distinct server query and a low-rated decoy.
     * Smart playlists read the selected IDs again via the normal metadata fixture. */
    private fun mixRows(url: String): String {
        val key = when {
            "track.addedAt%3E%3E=" in url && "track.viewCount=0" in url -> 41
            "track.userRating%3E=8" in url && "track.lastViewedAt%3C%3C=" in url -> 42
            "album.year%3E%3E=1989" in url && "album.year%3C%3C=2000" in url -> 43
            "userRating%3E=7" in url -> 31
            "viewCount%3E%3E=0" in url -> 32
            "viewCount=0" in url -> 33
            else -> error("Unknown discovery query")
        }
        val plays = if (key == 32) 2 else 0
        val last = if (key == 31) 1_500_000_000 else 0
        val rows = listOf(1000, key).joinToString(",") {
            val rating = if (it == 1000) 0.5 else 9.0
            """{"type":"track","ratingKey":"$it","title":"Pick $it","userRating":$rating,"viewCount":$plays,"lastViewedAt":$last,"librarySectionID":"7","Media":[{"Part":[{"key":"/library/parts/$it/audio.flac"}]}]}"""
        }
        return """{"MediaContainer":{"totalSize":2,"Metadata":[$rows]}}"""
    }

    @Test fun controllersCanSeeAndControlPlaybackButCannotAlterThePrivateDecoderTimeline() = withBrowser { browser, _ ->
        assertFalse(browser.isCommandAvailable(androidx.media3.common.Player.COMMAND_GET_TIMELINE))
        assertFalse(browser.isCommandAvailable(androidx.media3.common.Player.COMMAND_CHANGE_MEDIA_ITEMS))
        assertTrue(browser.isCommandAvailable(androidx.media3.common.Player.COMMAND_GET_CURRENT_MEDIA_ITEM))
        assertTrue(browser.isCommandAvailable(androidx.media3.common.Player.COMMAND_SET_MEDIA_ITEM))
        assertTrue(browser.isCommandAvailable(androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT))
        assertTrue(browser.isCommandAvailable(androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS))
    }

    @Test fun selectingOneOccurrenceThroughMedia3ConsumesOnlyThatQueueRow() {
        val repeated = Song("plex:machine:1", "Repeated", "Artist", streamUri = "https://plex.invalid/part/1")
        val other = Song("plex:machine:2", "Other", "Artist", streamUri = "https://plex.invalid/part/2")
        withBrowser(listOf(repeated, other, repeated)) { browser, _ ->
            val request = MediaItem.RequestMetadata.Builder().setExtras(Bundle().apply {
                putInt(HarmonicastMediaService.EXTRA_QUEUE_INDEX, 2)
            }).build()
            browser.setMediaItem(MediaItem.Builder().setMediaId(repeated.id).setRequestMetadata(request).build())
            drainUntil { browser.currentMediaItem?.mediaMetadata?.title == "Repeated" }
            val remaining = await(browser.getChildren("harmonicast:queue", 0, 20, null)).value!!
            assertEquals(listOf(repeated.title, other.title), remaining.map { it.mediaMetadata.title.toString() })
        }
    }

    @Test fun aCarSendingOnlyTheBrowsedIdConsumesTheRightDuplicateAndRejectsStaleHandles() {
        val a = Song("plex:machine:1", "First", "Artist", streamUri = "https://plex.invalid/part/1")
        val b = a.copy(id = "plex:machine:2", title = "Second")
        withBrowser(listOf(a, b, a)) { browser, _ ->
            val rows = await(browser.getChildren("harmonicast:queue", 0, Int.MAX_VALUE, null)).value!!
            assertEquals(3, rows.map { it.mediaId }.distinct().size)
            assertTrue(rows.all { it.mediaId.startsWith(QueueView.PREFIX) && "machine" !in it.mediaId })
            val handle = rows.last().mediaId
            assertEquals(handle, await(browser.getItem(handle)).value!!.mediaId)
            browser.setMediaItem(MediaItem.Builder().setMediaId(handle).build())
            drainUntil { browser.currentMediaItem?.mediaId == a.id }
            val remaining = await(browser.getChildren("harmonicast:queue", 0, Int.MAX_VALUE, null)).value!!
            assertEquals(listOf("First", "Second"), remaining.map { it.mediaMetadata.title.toString() })
            assertNull(await(browser.getItem(handle)).value)
            assertEquals(rows.first().mediaId, await(browser.getItem(rows.first().mediaId)).value!!.mediaId)
        }
    }

    @Test fun aLargeQueueIsBoundedAndItsSecondPageKeepsTheAbsoluteRowNumber() {
        val songs = (1..113).map { Song("plex:machine:$it", "Song $it", "Artist", streamUri = "https://plex.invalid/part/$it") }
        withBrowser(songs) { browser, _ ->
            val first = await(browser.getChildren("harmonicast:queue", 0, Int.MAX_VALUE, null)).value!!
            assertEquals(101, first.size)
            assertEquals("More queued tracks", first.last().mediaMetadata.title.toString())
            val last = await(browser.getChildren(first.last().mediaId, 0, Int.MAX_VALUE, null)).value!!
            assertEquals(13, last.size)
            browser.setMediaItem(last[1])
            drainUntil { browser.currentMediaItem?.mediaId == "plex:machine:102" }
            val updated = await(browser.getChildren(first.last().mediaId, 0, Int.MAX_VALUE, null)).value!!
            assertEquals("Song 101", updated[0].mediaMetadata.title.toString())
            assertEquals("Song 103", updated[1].mediaMetadata.title.toString())
        }
    }

    @Test fun playableBrowseItemWithDisplayMetadataResolvesItsRealPlaybackUrl() = withBrowser { browser, _ ->
        val list = await(browser.getChildren("harmonicast:playlists", 0, Int.MAX_VALUE, null)).value!!.single()
        val first = await(browser.getChildren(list.mediaId, 0, Int.MAX_VALUE, null)).value!![2]
        assertEquals("Track 1", first.mediaMetadata.title.toString())
        browser.setMediaItem(first)
        // MediaController publishes the supplied browse metadata immediately.
        // Wait for the service to resolve the collection and install a real track.
        drainUntil { browser.currentMediaItem?.mediaId == "plex:machine:1" }
        assertEquals("Track 1", browser.currentMediaItem?.mediaMetadata?.title)
        val following = await(browser.getChildren("harmonicast:queue", 0, 20, null)).value!!
        assertEquals(20, following.size)
        assertEquals("Track 2", following.first().mediaMetadata.title)
        assertEquals("Track 21", following.last().mediaMetadata.title)
        val more = await(browser.getChildren("harmonicast:queue", 1, 20, null)).value!!
        assertEquals(19, more.size)
        assertEquals("Track 22", more.first().mediaMetadata.title)
        assertEquals("Track 40", more.last().mediaMetadata.title)
    }

    @Test fun controllerPageNumbersAreRelativeToTheSelectedFolderAndDoNotOverflow() = withBrowser { browser, _ ->
        fun page(folder: String, index: Int, size: Int) =
            await(browser.getChildren(folder, index, size, null)).value!!.map { it.mediaMetadata.title.toString() }
        assertEquals(listOf("Request queue"), page("harmonicast:root", 1, 1))
        assertEquals(listOf("Play automatic mix"), page("harmonicast:home", 1, 1))
        assertEquals(listOf("Forgotten favorites"), page("harmonicast:home", 2, 1))
        assertEquals(listOf("Favorites I’ve missed", "The ’90s"), page("harmonicast:home", 3, 2))
        assertTrue(page("harmonicast:home", 8, 1).isEmpty())
        assertTrue(page("harmonicast:playlists", 1, 1).isEmpty())
        val playlist = await(browser.getChildren("harmonicast:playlists", 0, 1, null)).value!!.single()
        assertEquals(listOf("Track 1", "Track 2"), page(playlist.mediaId, 1, 2))
        assertEquals(listOf("Track 99", "Track 100", "More tracks"), page(playlist.mediaId, 5, 20))
        val end = await(browser.getChildren(playlist.mediaId, 5, 20, null)).value!!.last()
        assertEquals(listOf("Track 102"), page(end.mediaId, 1, 1))
        val album = "harmonicast:library/album/" + encode("plex-collection:machine:7:9000")
        assertEquals(listOf("Cut 3"), page(album, 2, 2))
        assertTrue(page(album, Int.MAX_VALUE, Int.MAX_VALUE).isEmpty())
    }

    @Test fun longPlaylistOffersNextPageAndPlaysFromACompactOrderedQueue() = withBrowser { browser, _ ->
        val collection = await(browser.getChildren("harmonicast:playlists", 0, Int.MAX_VALUE, null)).value!!.single()
        val first = await(browser.getChildren(collection.mediaId, 0, Int.MAX_VALUE, null)).value!!
        assertEquals(103, first.size)
        assertEquals(listOf("Play playlist", "Shuffle playlist", "Track 1", "Track 2"),
            first.take(4).map { it.mediaMetadata.title.toString() })
        val last = first.last()
        assertEquals("More tracks", last.mediaMetadata.title.toString())
        assertTrue(last.mediaMetadata.isBrowsable == true && last.mediaMetadata.isPlayable == false)
        val second = await(browser.getChildren(last.mediaId, 0, Int.MAX_VALUE, null)).value!!
        assertEquals(listOf("Track 101", "Track 102"), second.map { it.mediaMetadata.title.toString() })
        browser.setMediaItem(MediaItem.Builder().setMediaId(first.first().mediaId).build())
        drainUntil { browser.currentMediaItem?.mediaMetadata?.title == "Track 1" }
        val waiting = await(browser.getChildren("harmonicast:queue", 0, Int.MAX_VALUE, null)).value!!
        assertEquals(39, waiting.size)
        assertEquals("Track 2", waiting.first().mediaMetadata.title.toString())
        assertEquals("Track 40", waiting.last().mediaMetadata.title.toString())
    }

    @Test fun albumActionsAndTrackStartsContinueInOrderAcrossAnAndroidAutoSelection() = withBrowser { browser, _ ->
        val album = "plex-collection:machine:7:9000"
        val folder = "harmonicast:library/album/" + encode(album)
        val items = await(browser.getChildren(folder, 0, Int.MAX_VALUE, null)).value!!
        assertEquals(listOf("Play album", "Shuffle album", "Cut 1", "Cut 2", "Cut 3"),
            items.map { it.mediaMetadata.title.toString() })
        assertTrue(items.none { it.mediaId.contains("fixture") })
        browser.setMediaItem(MediaItem.Builder().setMediaId(items[3].mediaId).build())
        drainUntil { browser.currentMediaItem?.mediaMetadata?.title == "Cut 2" }
        val tail = await(browser.getChildren("harmonicast:queue", 0, Int.MAX_VALUE, null)).value!!
        assertEquals("Cut 3", tail.single().mediaMetadata.title.toString())
        browser.setMediaItem(MediaItem.Builder().setMediaId(items.first().mediaId).build())
        drainUntil { browser.currentMediaItem?.mediaMetadata?.title == "Cut 1" }
        val full = await(browser.getChildren("harmonicast:queue", 0, Int.MAX_VALUE, null)).value!!
        assertEquals(listOf("Cut 2", "Cut 3"), full.map { it.mediaMetadata.title.toString() })
    }

    @Test fun carKeepsTheSmartPlaylistFilterAndAnExplicitChoiceAcrossPages() = withBrowser(smart = true) { browser, _ ->
        val list = await(browser.getChildren("harmonicast:playlists", 0, Int.MAX_VALUE, null)).value!!.single()
        val page = await(browser.getChildren(list.mediaId, 0, Int.MAX_VALUE, null)).value!!
        browser.setMediaItem(MediaItem.Builder().setMediaId(page.first().mediaId).build())
        drainUntil { browser.currentMediaItem?.mediaMetadata?.title == "Track 2" }
        val lastPage = await(browser.getChildren(page.last().mediaId, 0, Int.MAX_VALUE, null)).value!!
        browser.setMediaItem(MediaItem.Builder().setMediaId(lastPage.first().mediaId).build())
        drainUntil { browser.currentMediaItem?.mediaMetadata?.title == "Track 101" }
        val left = await(browser.getChildren("harmonicast:queue", 0, Int.MAX_VALUE, null)).value!!
        assertTrue(left.isEmpty())
    }

    @Test fun selectingASongFromALaterPlexPageStartsExactlyThere() = withBrowser { browser, _ ->
        val list = await(browser.getChildren("harmonicast:playlists", 0, Int.MAX_VALUE, null)).value!!.single()
        val next = await(browser.getChildren(list.mediaId, 0, Int.MAX_VALUE, null)).value!!.last()
        val tracks = await(browser.getChildren(next.mediaId, 0, Int.MAX_VALUE, null)).value!!
        browser.setMediaItem(MediaItem.Builder().setMediaId(tracks.first().mediaId).build())
        drainUntil { browser.currentMediaItem?.mediaMetadata?.title == "Track 101" }
        val left = await(browser.getChildren("harmonicast:queue", 0, Int.MAX_VALUE, null)).value!!
        assertEquals("Track 102", left.single().mediaMetadata.title.toString())
    }

    @Test fun savedSmartPlaylistsResolveByIdAndStayPrivateInGuestMode() = withBrowser { browser, _ ->
        val context: Context = RuntimeEnvironment.getApplication()
        val local = AppStorage(context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE))
        val source = PersonalPlexSource("fixture", "https://plex.invalid", "machine", "Server", "7", "Music")
        local.profile.savePersonalSource(source)
        val lists = SmartPlaylistStore(local.storage, source)
        val entry = lists.save(null, "My picks", SmartRules(plays = SmartPlayCount.NEVER))
        try {
            val all = await(browser.getChildren("harmonicast:playlists", 0, 20, null)).value!!
            assertEquals(listOf("My picks", "Library"), all.map { it.mediaMetadata.title.toString() })
            val id = all.first().mediaId
            val home = await(browser.getChildren("harmonicast:home", 0, 20, null)).value!!
            assertEquals(id, home.single { it.mediaMetadata.title == "My picks" }.mediaId)
            val actions = await(browser.getChildren(id, 0, 20, null)).value!!
            assertEquals(listOf("Play matches", "Shuffle matches"), actions.map { it.mediaMetadata.title.toString() })
            assertEquals(actions.last().mediaId, await(browser.getChildren(id, 1, 1, null)).value!!.single().mediaId)
            assertTrue(actions.none { "viewCount" in it.mediaId || "fixture" in it.mediaId })
            browser.setMediaItem(MediaItem.Builder().setMediaId(actions.first().mediaId).build())
            drainUntil { browser.currentMediaItem?.mediaMetadata?.title == "Track 1" }
            val queue = await(browser.getChildren("harmonicast:queue", 0, 20, null)).value!!
            assertEquals(listOf("Track 2", "Track 3"), queue.map { it.mediaMetadata.title.toString() })
            NearbyGuestParticipation.update(this, true)
            assertNull(await(browser.getChildren(id, 0, 20, null)).value)
            assertFalse(await(browser.getChildren("harmonicast:home", 0, 20, null)).value!!.any { it.mediaId == id })
            assertNull(await(browser.getItem(id)).value)
            assertEquals(1, await(browser.getChildren("harmonicast:playlists", 0, 20, null)).value!!.size)
            NearbyGuestParticipation.update(this, false)
            lists.delete(entry.id)
            assertNull(await(browser.getChildren(id, 0, 20, null)).value)
        } finally {
            NearbyGuestParticipation.update(this, false)
            local.profile.clearPersonalSource()
        }
    }

    @Test fun connectedBrowserCanSearchAndFetchMatchingTracks() = withBrowser { browser, changes ->
        assertTrue(browser.availableSessionCommands.contains(SessionCommand.COMMAND_CODE_LIBRARY_SEARCH))
        assertTrue("Search needs permission to fetch the results as well as start the query",
            browser.availableSessionCommands.contains(SessionCommand.COMMAND_CODE_LIBRARY_GET_SEARCH_RESULT))
        assertEquals(SessionResult.RESULT_SUCCESS, await(browser.search("alina baraz", null)).resultCode)
        drainUntil { changes.isNotEmpty() }
        assertEquals(listOf("alina baraz" to 3), changes)
        val first = await(browser.getSearchResult("alina baraz", 0, 2, null))
        assertEquals(SessionResult.RESULT_SUCCESS, first.resultCode)
        assertEquals(listOf("Alone With You", "Electric"), first.value!!.map { it.mediaMetadata.title.toString() })
        val last = await(browser.getSearchResult("alina baraz", 1, 2, null))
        assertEquals(listOf("Fantasy"), last.value!!.map { it.mediaMetadata.title.toString() })
    }

    @Test fun queryWithoutMatchesReportsEmptyResultsSuccessfully() = withBrowser { browser, changes ->
        assertEquals(SessionResult.RESULT_SUCCESS, await(browser.search("missing", null)).resultCode)
        drainUntil { changes.isNotEmpty() }
        assertEquals(listOf("missing" to 0), changes)
        val result = await(browser.getSearchResult("missing", 0, 20, null))
        assertEquals(SessionResult.RESULT_SUCCESS, result.resultCode)
        assertTrue(result.value!!.isEmpty())
    }

    @Test fun unpagedSearchFetchesTracksWithTheCompatibilityBridgePageSize() = withBrowser { browser, _ ->
        // Media3's legacy browser bridge requests all matches with this page size.
        val result = await(browser.getSearchResult("alina baraz", 0, Int.MAX_VALUE, null))
        assertEquals(SessionResult.RESULT_SUCCESS, result.resultCode)
        assertEquals(3, result.value!!.size)
    }

    @Test fun voicePlayRequestResolvesArtistNameToAPlayableTrack() = withBrowser { browser, _ ->
        browser.setMediaItem(MediaItem.Builder().setRequestMetadata(
            MediaItem.RequestMetadata.Builder().setSearchQuery("alina baraz").build()
        ).build())
        drainUntil { browser.currentMediaItem?.mediaMetadata?.title == "Alone With You" }
        assertEquals("Alina Baraz", browser.currentMediaItem!!.mediaMetadata.artist.toString())
        assertEquals("plex:machine:1", browser.currentMediaItem!!.mediaId)
    }

    private fun withBrowser(initial: List<Song> = emptyList(), smart: Boolean = false, mixCatalog: Boolean = false,
        block: (MediaBrowser, MutableList<Pair<String, Int>>) -> Unit) {
        val context: Context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE).edit().clear().commit()
        val lifecycle = Robolectric.buildService(HarmonicastMediaService::class.java).create()
        val service = lifecycle.get()
        val storage = object : ProfileStorage {
            private val data = mutableMapOf(ReplayWindow.SETTING_KEY to "0",
                "local.queue" to org.json.JSONArray(initial.map(::encodeSong)).toString())
            override fun read(key: String) = data[key]
            override fun write(values: Map<String, String>) { data.putAll(values) }
        }
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                val uri = android.net.Uri.parse(url)
                if (mixCatalog && uri.path == "/library/sections/7/all") return mixRows(url)
                if (uri.path == "/playlists") return """{"MediaContainer":{"Metadata":[
                    {"playlistType":"audio","ratingKey":"9","title":"Library","leafCount":98,"smart":$smart}]}}"""
                if (uri.path == "/library/metadata/9000")
                    return """{"MediaContainer":{"Metadata":[{"type":"album","librarySectionID":"7","ratingKey":"9000"}]}}"""
                if (uri.path == "/library/metadata/9000/children") {
                    val tracks = (1..3).joinToString(",") {
                        """{"type":"track","ratingKey":"$it","parentRatingKey":"9000","title":"Cut $it","index":$it,"librarySectionID":"7","grandparentTitle":"Artist","Media":[{"Part":[{"key":"/library/parts/$it/audio.flac"}]}]}"""
                    }
                    return """{"MediaContainer":{"totalSize":3,"Metadata":[$tracks]}}"""
                }
                if (uri.path == "/playlists/9/items" ||
                    (uri.path!!.startsWith("/library/metadata/") && uri.pathSegments.size == 3)) {
                    val listing = uri.path == "/playlists/9/items"
                    val offset = uri.getQueryParameter("X-Plex-Container-Start")?.toInt() ?: 0
                    val ids = if (listing) {
                        val limit = requireNotNull(uri.getQueryParameter("X-Plex-Container-Size")).toInt()
                        (offset + 1..minOf(102, offset + limit)).toList()
                    } else uri.lastPathSegment!!.split(",").map { it.toInt() }.reversed()
                    val tracks = ids.joinToString(",") {
                        val rating = if (smart && it in setOf(1, 101, 102)) 0.2 else 1.0
                        """{"type":"track","ratingKey":"$it","title":"Track $it","userRating":$rating,"librarySectionID":"7","grandparentTitle":"Artist","Media":[{"Part":[{"key":"/library/parts/$it/audio.flac"}]}]}"""
                    }
                    return """{"MediaContainer":{"totalSize":102,"offset":$offset,"Metadata":[$tracks]}}"""
                }
                if (uri.path!!.endsWith("/search")) {
                    val artists = if (uri.getQueryParameter("type") == "8")
                        if (uri.getQueryParameter("query") == "alina baraz")
                            """{"type":"artist","ratingKey":"42","title":"Alina Baraz"}""" else "" else ""
                    return """{"MediaContainer":{"Metadata":[$artists]}}"""
                }
                val all = if (uri.getQueryParameter("title") == "alina baraz" || uri.path!!.endsWith("/allLeaves") ||
                    (uri.path!!.endsWith("/all") && uri.getQueryParameter("title") == null && uri.getQueryParameter("sort") == "titleSort:asc"))
                    listOf("Alone With You", "Electric", "Fantasy") else emptyList()
                val start = uri.getQueryParameter("X-Plex-Container-Start")?.toInt() ?: 0
                val size = uri.getQueryParameter("X-Plex-Container-Size")?.toInt() ?: 40
                val tracks = all.withIndex().drop(start).take(size).joinToString(",") { (index, title) ->
                    """{"type":"track","ratingKey":"${index + 1}","title":"$title","grandparentTitle":"Alina Baraz","Media":[{"Part":[{"key":"/library/parts/${index + 1}/audio.flac"}]}]}"""
                }
                return """{"MediaContainer":{"totalSize":${all.size},"Metadata":[$tracks]}}"""
            }
        }
        val source = PersonalPlexSource("fixture", "https://plex.invalid", "machine", "Server", "7", "Music")
        HarmonicastMediaService::class.java.getDeclaredField("core").apply {
            isAccessible = true
            set(service, LocalHarmonicastCore(source, storage, LocalPlexClient(storage, http)))
        }
        val session = HarmonicastMediaService::class.java.getDeclaredField("mediaLibrarySession").run {
            isAccessible = true
            get(service) as androidx.media3.session.MediaLibraryService.MediaLibrarySession
        }
        val changes = mutableListOf<Pair<String, Int>>()
        var browser: MediaBrowser? = null
        try {
            browser = await(MediaBrowser.Builder(context, session.token).setListener(object : MediaBrowser.Listener {
                override fun onSearchResultChanged(browser: MediaBrowser, query: String, itemCount: Int, params: LibraryParams?) {
                    changes += query to itemCount
                }
            }).buildAsync())
            block(browser, changes)
        } finally {
            browser?.release()
            (HarmonicastMediaService::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(service) as CoroutineScope).cancel()
            lifecycle.destroy()
        }
    }

    private fun drainUntil(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(25))
            Thread.sleep(5)
        }
        assertTrue("Media browser callback timed out", done())
    }

    private fun <T> await(future: Future<T>): T {
        drainUntil { future.isDone }
        return future.get(1, TimeUnit.SECONDS)
    }
}
