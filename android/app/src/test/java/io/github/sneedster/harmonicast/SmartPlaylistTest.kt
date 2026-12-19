package io.github.sneedster.harmonicast

import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SmartPlaylistTest {
    @get:Rule val folder = TemporaryFolder()
    private val source = PersonalPlexSource("secret", "https://music", "machine", "Server", "1", "Music")
    private val storage = object : ProfileStorage {
        val data = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun read(key: String) = data[key]
        override fun write(values: Map<String, String>) { data.putAll(values) }
    }
    private val home = HomeProfileStore(storage).apply { savePersonalSource(source) }
    private val rules = SmartRules(title = "Rock & Roll + ?=", artist = "Sigur Rós", album = "Live", fromYear = "1990",
        throughYear = "1999", genre = LibraryTag("4", "Rock"), mood = LibraryTag("1", "Happy"),
        minRating = 7, plays = SmartPlayCount.LIGHT, added = SmartDate.QUARTER,
        heard = SmartDate.WEEK, before = true, any = true, order = SmartSort.ARTIST)

    @Test fun nestedAnyConditionsEncodeAllUserTextAndTreatRangesAsSingleRules() {
        val path = rules.path("1")
        assertTrue(path, path.startsWith("/library/sections/1/all?type=10&push=1&track.title=Rock+%26+Roll+%2B+%3F%3D"))
        assertTrue(path.contains("&or=1&artist.title=Sigur+R%C3%B3s&or=1&album.title=Live"))
        assertTrue(path.contains("&or=1&push=1&album.year%3E%3E=1989&and=1&album.year%3C%3C=2000&pop=1&or=1&"))
        assertTrue(path.contains("&album.genre=4&or=1&track.mood=1&or=1&track.userRating%3E=7"))
        assertTrue(path.contains("&push=1&track.viewCount%3E%3E=0&and=1&track.viewCount%3C%3C=4&pop=1&"))
        assertTrue(path.contains("&track.addedAt%3E%3E=-90d&or=1&track.lastViewedAt%3C%3C=-7d&pop=1&sort="))
        assertTrue(SmartRules().path("2").startsWith("/library/sections/2/all?type=10&sort="))
        assertTrue(SmartRules(minRating = -1, plays = SmartPlayCount.NEVER).path("1").contains("track.userRating=-1&and=1&track.viewCount=0"))
        assertTrue(runCatching { rules.path("2?other") }.isFailure)
        assertNotNull(rules.copy(throughYear = "1980").problem())
        assertNotNull(rules.copy(genre = LibraryTag("1&foo", "Gentle")).problem())
        assertNotNull(rules.copy(minRating = 11).problem())
        assertNotNull(rules.copy(fromYear = "xyz").problem())
    }

    @Test fun savedRulesRoundTripWithoutCredentialsAndStayInTheirLibrary() {
        val store = SmartPlaylistStore(storage, source)
        val first = store.save(null, " The 90s ", rules)
        assertEquals("The 90s", first.name)
        assertEquals(first, store.read().single())
        assertFalse(storage.read(SmartPlaylistStore.KEY)!!.contains("secret"))
        assertTrue(runCatching { store.save(null, "THE 90S", rules) }.isFailure)
        val edited = store.save(first.id, "Renamed", rules.copy(any = false))
        assertEquals(edited, SmartPlaylistStore(storage, source).read().single())
        val second = source.copy(libraryKey = "2")
        home.clearPersonalPlaybackState()
        home.savePersonalSource(second)
        assertTrue(store.read().isEmpty())
        assertTrue(runCatching { store.delete(first.id) }.isFailure)
        val other = SmartPlaylistStore(storage, second)
        assertTrue(other.read().isEmpty())
        other.save(null, "Another", SmartRules())
        home.savePersonalSource(source)
        assertEquals(edited, store.read().single())
        store.delete(edited.id)
        assertTrue(store.read().isEmpty())
        home.savePersonalSource(source.copy(accountToken = "other-account"))
        assertEquals("{}", storage.read(SmartPlaylistStore.KEY))
        home.savePersonalSource(source)
        store.save(null, "Recently played", rules)
        home.clearPersonalSource()
        assertEquals("{}", storage.read(SmartPlaylistStore.KEY))
    }

    @Test fun orderSnapshotIsCompactRemovableAndRejectsPathsOutsideItsDirectory() {
        val directory = folder.newFolder("orders")
        val store = SmartOrderStore(directory)
        val ids = (1L..40_299L).toList().shuffled()
        val order = store.create(ids)
        assertTrue(order.startsWith("file-"))
        assertEquals(8L * ids.size, directory.listFiles()!!.single().length())
        val actual = (ids.indices step 40).flatMap { store.batch(order, it) }
        assertEquals(ids, actual)
        assertTrue(runCatching { store.batch("file-../../anything", 0) }.isFailure)
        assertTrue(runCatching { store.batch(order, ids.size + 100) }.isFailure)
        assertEquals(ids.take(30), store.batch(store.create(ids.take(30)), 0))
        store.discard(order)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun abandonedOrderCleanupOnlyRunsBeforeTheFirstWriterAndHonorsEveryLiveReference() {
        val directory = folder.newFolder("prior-lifetime")
        val store = SmartOrderStore(directory)
        val ids = (1L..90L).toList()
        val a = store.create(ids)
        val b = store.create(ids)
        val abandoned = store.create(ids)
        val unrelated = java.io.File(directory, "file-other").apply { writeText("untouched") }
        val references = PlaylistPages(listOf(
            PlaylistPageCursor(a, 40, 90, 40, true), PlaylistPageCursor(b, 40, 90, 80, false)
        )).encode()
        SmartOrderStore(directory).removeAbandoned(references)
        assertFalse(java.io.File(directory, abandoned).exists())
        assertEquals("untouched", unrelated.readText())
        assertEquals(ids.take(40), store.batch(a, 0))
        val inFlight = store.create(ids)
        SmartOrderStore(directory).removeAbandoned(references)
        assertTrue(java.io.File(directory, inFlight).exists())
        java.io.RandomAccessFile(java.io.File(directory, b), "rw").use { it.setLength(80 * 8L) }
        assertTrue(runCatching { store.batch(b, 40, 90) }.exceptionOrNull() is MissingPlaylistOrder)
    }

    private class Server(var size: Int) : PlexHttp {
        val calls = mutableListOf<String>()
        var onRequest: suspend (String) -> Unit = {}
        var foreign = setOf<Int>()
        var deleted = setOf<Int>()
        var badOffset = false
        var rating = 8
        var low = emptySet<Int>()
        private fun row(i: Int) = JSONObject().put("type", "track").put("title", "Song $i")
            .put("ratingKey", i.toString()).put("librarySectionID", if (i in foreign) "9" else "1")
            .put("userRating", if (i in low) 0.5 else rating).put("Media", JSONArray().put(JSONObject().put("Part", JSONArray()
                .put(JSONObject().put("key", "/library/parts/$i.mp3")))))
        override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
            assertEquals("GET", method)
            calls += url
            onRequest(url)
            val uri = url.toHttpUrl()
            val media = JSONObject()
            when {
                uri.encodedPath.endsWith("/all") -> {
                    val start = uri.queryParameter("X-Plex-Container-Start")!!.toInt()
                    val count = uri.queryParameter("X-Plex-Container-Size")!!.toInt()
                    media.put("offset", if (badOffset) start + 1 else start).put("totalSize", size)
                    media.put("Metadata", JSONArray((start + 1..minOf(size, start + count)).map(::row)))
                }
                uri.encodedPath.startsWith("/library/metadata/") -> {
                    val keys = uri.pathSegments.last().split(',').map { it.toInt() }
                    assertTrue(keys.size <= 40)
                    media.put("Metadata", JSONArray(keys.reversed().filterNot { it in deleted }.map(::row)))
                }
                uri.encodedPath.endsWith("/mood") -> {
                    assertEquals("10", uri.queryParameter("type"))
                    media.put("Directory", JSONArray().put(JSONObject().put("key","4").put("title", "Soft"))
                        .put(JSONObject().put("key","junk").put("title", "Invalid")))
                }
                else -> error("Unexpected read")
            }
            return JSONObject().put("MediaContainer", media).toString()
        }
    }

    private val server = Server(83)
    private val client = LocalPlexClient(storage, server)
    private val core = LocalHarmonicastCore(source, storage, client)
    private fun request() = Song("request", "By request", "Artist", streamUri = "https://music/part")

    @Test fun shuffleSpansAllRawPagesAndPreviewsRespectSourceAndPagination() = runBlocking {
        server.size = 2355
        server.foreign = setOf(1, 2, 1001, 2030)
        val progress = mutableListOf<Pair<Int,Int>>()
        val keys = client.smartKeys(source, rules, true) { a, b -> progress += a to b }
        assertEquals(listOf(1000 to 2355, 2000 to 2355, 2355 to 2355), progress)
        assertEquals((1..2355).filterNot { it in server.foreign }.map { it.toLong() }, keys.sorted())
        assertNotEquals(keys.sorted(), keys)
        assertTrue(server.calls.all { "excludeFields=" in it && "random" !in it })
        val page = core.library.smartPage(rules, 0)
        assertEquals(2355, page.total)
        assertEquals(60, page.nextOffset)
        assertEquals(58, page.songs.size)
        assertEquals(listOf(LibraryTag("4","Soft")), core.library.smartTags(SmartTag.MOOD))
        server.badOffset = true
        assertTrue(runCatching { core.library.smartPage(rules, 60) }.isFailure)
    }

    @Test fun ratingFloorFiltersAcrossSmartPagesPreservingOnlyTheExactRequestedMatch() = runBlocking {
        server.low = setOf(1, 2, 43)
        assertEquals(80, core.queue.startSmart(SmartRules(), false))
        assertFalse(server.calls.first().toHttpUrl().queryParameter("excludeFields").orEmpty().contains("userRating"))
        assertEquals("Song 3", core.queue.songs().first().title)
        assertEquals(81, core.queue.startSmart(SmartRules(), false, "plex:machine:1"))
        assertEquals("Song 1", core.queue.dequeue().song!!.title)
        server.low += 55 // Rated down between the initial scan and the next batch.
        val restored = LocalHarmonicastCore(source, storage, client)
        val actual = List(79) { restored.queue.dequeue().song?.title }
        assertEquals((3..83).filterNot { it in server.low }.map { "Song $it" }, actual)
        assertNull(restored.queue.dequeueWithAutomaticFallback().song)
        server.low = (1..83).toSet()
        assertEquals(0, restored.queue.startSmart(SmartRules(), true))
        MinimumRating.OFF.save(storage)
        assertEquals(83, restored.queue.startSmart(SmartRules(), true))
    }

    @Test fun startsAtTheSelectedMatchAcrossPagesAndRejectsDisappearingTracks() = runBlocking {
        server.size = 1084
        server.foreign = setOf(2, 5)
        assertEquals(84, core.queue.startSmart(rules, false, "plex:machine:1001"))
        assertEquals("Song 1001", core.queue.dequeue().song!!.title)
        val waiting = core.queue.songs()
        val order = storage.read(SmartOrderStore.ORDER)
        server.deleted = setOf(1031)
        for (target in listOf("plex:machine:1031", "plex:machine:2", "plex:machine:1085", "plex:other:1001")) {
            val failure = runCatching { core.queue.startSmart(rules, false, target) }.exceptionOrNull()
            assertTrue(failure is PlaylistChanged)
            assertEquals(waiting, core.queue.songs())
            assertEquals(order, storage.read(SmartOrderStore.ORDER))
        }
        assertEquals((1002..1084).map { "Song $it" }, List(83) { core.queue.dequeue().song!!.title })
        assertNull(core.queue.dequeueWithAutomaticFallback().song)
    }

    @Test fun frozenOrderSurvivesRestartsChangesAndEndsWithoutPlayingUnrelatedMusic() = runBlocking {
        core.queue.add(request())
        assertEquals(83, core.queue.startSmart(rules, false))
        assertEquals("Song 1", core.queue.dequeue().song!!.title)
        assertEquals(request(), core.queue.dequeue().song)
        assertEquals(39, core.queue.songs().size)
        server.size = 0
        server.deleted = setOf(45)
        server.foreign = setOf(52)
        val restored = LocalHarmonicastCore(source, storage, client)
        val seen = mutableListOf<String>()
        while (true) {
            val next = restored.queue.dequeueWithAutomaticFallback().song ?: break
            assertTrue(next.isManual && next.isPlaylistTrack)
            assertEquals(SongOrigin.SMART_PLAYLIST, next.origin)
            seen += next.title
        }
        assertEquals((2..83).filter { it != 45 && it != 52 }.map { "Song $it" }, seen)
        assertEquals(4, server.calls.size)
        assertEquals(SmartOrderStore.END, storage.read(SmartOrderStore.ORDER))
        restored.queue.resetAutomaticTail(MixDiscovery.SHUFFLE)
        assertEquals("", storage.read(SmartOrderStore.ORDER))
    }

    @Test fun retryKeepsCursorAndPriorityAcrossConcurrentRefills() = runBlocking {
        core.queue.startSmart(rules, false)
        repeat(40) { core.queue.dequeue() }
        server.onRequest = { throw java.io.IOException("Offline") }
        assertTrue(runCatching { core.queue.enableAutomaticPlayback() }.isFailure)
        assertEquals(40, PlaylistPages.read(storage).segments.single().cursor)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        server.onRequest = { started.complete(Unit); finish.await() }
        val reload = async { core.queue.enableAutomaticPlayback() }
        started.await()
        val another = async { LocalHarmonicastCore(source, storage, client).queue.enableAutomaticPlayback() }
        yield()
        core.queue.add(request())
        finish.complete(Unit)
        reload.await()
        another.await()
        assertEquals(41, core.queue.songs().size)
        assertEquals(request(), core.queue.songs().first())
        assertEquals(80, PlaylistPages.read(storage).segments.single().cursor)
        core.queue.resetAutomaticTail(MixDiscovery.SHUFFLE)
        assertEquals(listOf(request()), core.queue.songs())
    }

    @Test fun emptyOrSupersededSelectionsCannotClobberPlayback() = runBlocking {
        core.queue.add(request())
        server.size = 0
        assertEquals(0, core.queue.startSmart(rules, false))
        assertEquals(listOf(request()), core.queue.songs())
        server.size = 80
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        server.onRequest = { started.complete(Unit); finish.await() }
        val task = async { runCatching { core.queue.startSmart(rules, false) } }
        started.await()
        core.queue.replace(listOf(request().copy(title = "Different")))
        finish.complete(Unit)
        assertTrue(task.await().isFailure)
        assertEquals("Different", core.queue.songs().single().title)
        assertEquals("", storage.read(SmartOrderStore.ORDER))
    }

    @Test fun aNewMixDropsTheOldAlbumButKeepsTheGuestsSingleRequest() = runBlocking {
        core.queue.replace(listOf(request().copy(albumSequenceId = "album")))
        core.queue.add(request().copy(addedByEmail = "Guest", isRadio = true, origin = SongOrigin.SONIC_RADIO))
        core.queue.resetAutomaticTail(MixDiscovery.SHUFFLE)
        assertEquals(listOf(request().copy(addedByEmail = "Guest")), core.queue.songs())
    }
}
