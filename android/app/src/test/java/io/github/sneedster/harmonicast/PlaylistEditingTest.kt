package io.github.sneedster.harmonicast

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class PlaylistEditingTest {
    private val source = PersonalPlexSource("private", "https://music", "machine", "Server", "1", "Music")
    private val storage = object : ProfileStorage {
        val data = mutableMapOf<String, String>()
        override fun read(key: String) = data[key]
        override fun write(values: Map<String, String>) { data.putAll(values) }
    }
    private val profile = HomeProfileStore(storage).apply { savePersonalSource(source) }
    private val list = PlexPlaylist("plex-playlist:machine:9", "Test", 5, guid = "playlist-guid", durationMs = 123_000L, addedAt = 12L)
    private val song = "plex:machine:3"
    private val writes = mutableListOf<Pair<String, HttpUrl>>()
    private val rows = mutableListOf(1 to 101, 3 to 102, 1 to 103, 3 to 104, 5 to 105)
    private var serverSmart = false
    private var version = 34L
    private var section = "1"
    private var change: (String) -> Unit = {}
    private var badOffset = false
    private var cap = 100
    private var unavailable: Int? = null
    private fun row(key: Int, itemId: Int? = null) = JSONObject().put("type", "track").put("title", "Song $key")
        .put("librarySectionID", section).put("playlistItemID", itemId).put("ratingKey", key.toString()).apply {
            if (unavailable != itemId || itemId == null) put("Media", JSONArray().put(JSONObject().put("Part",
                JSONArray().put(JSONObject().put("key", "/library/parts/$key.mp3")))))
        }
    private fun metadata() = JSONObject().put("type", "playlist").put("playlistType", "audio")
        .put("smart", serverSmart).put("title", list.title).put("ratingKey", "9").put("leafCount", 5).put("updatedAt", version)
        .put("guid", list.guid).put("duration", list.durationMs).put("addedAt", list.addedAt)

    private val http = object : PlexHttp {
        override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
            assertFalse(url.contains(source.token))
            assertEquals(source.token, headers["X-Plex-Token"])
            val uri = url.toHttpUrl()
            if (method != "GET") writes += method to uri
            val container = JSONObject()
            if (method != "GET" && method != "POST") return ""
            change(uri.encodedPath)
            when (uri.encodedPath) {
                "/playlists", "/playlists/9" -> container.put("Metadata", JSONArray().put(metadata()))
                "/library/metadata/3" -> container.put("Metadata", JSONArray().put(row(3)))
                "/playlists/9/items" -> {
                    val start = uri.queryParameter("X-Plex-Container-Start")?.toInt() ?: 0
                    val count = minOf(cap, uri.queryParameter("X-Plex-Container-Size")?.toInt() ?: Int.MAX_VALUE)
                    container.put("offset", if (badOffset) start + 1 else start).put("totalSize", rows.size)
                        .put("Metadata", JSONArray(rows.drop(start).take(count).map { (id, itemId) -> row(id, itemId) }))
                }
                else -> error("Unexpected URL")
            }
            return JSONObject().put("MediaContainer", container).toString()
        }
    }
    private val client = LocalPlexClient(storage, http)
    private val library = LocalHarmonicastCore(source, storage, client).library

    @Test fun createRenameAndAppendEncodeEachFieldAndResolveTheTrack() = runBlocking {
        val title = "Vinyl & Tape + 80s #1"
        assertEquals(list.id, library.editPlaylist(PlaylistEdit.Create(title, song)))
        library.editPlaylist(PlaylistEdit.Rename(list, title))
        library.editPlaylist(PlaylistEdit.Append(list, song))
        assertEquals(listOf("POST", "PUT", "PUT"), writes.map { it.first })
        assertEquals(listOf("/playlists", "/playlists/9", "/playlists/9/items"), writes.map { it.second.encodedPath })
        val created = writes.first().second
        assertEquals(title, created.queryParameter("title"))
        assertEquals("audio", created.queryParameter("type"))
        assertEquals("0", created.queryParameter("smart"))
        assertEquals("server://machine/com.plexapp.plugins.library/library/metadata/3", created.queryParameter("uri"))
        assertEquals(title, writes[1].second.queryParameter("title"))
        assertEquals(created.queryParameter("uri"), writes.last().second.queryParameter("uri"))
    }

    @Test fun onlyTheTappedCopyCanMoveOrBeRemoved() = runBlocking {
        val page = library.playlistPage(list.id)
        val positions = page.occurrences.filterNotNull()
        assertEquals(listOf(101L, 102L, 103L, 104L, 105L), positions.map { it.itemId })
        assertEquals(positions[1].songId, positions[3].songId)
        library.editPlaylist(PlaylistEdit.Move(list, positions[1], positions[0]))
        library.editPlaylist(PlaylistEdit.Move(list, positions[3], positions[2]))
        library.editPlaylist(PlaylistEdit.Move(list, positions[2], positions[3]))
        library.editPlaylist(PlaylistEdit.Remove(list, positions[3]))
        assertEquals(listOf("/playlists/9/items/102/move", "/playlists/9/items/104/move?after=102",
            "/playlists/9/items/103/move?after=104", "/playlists/9/items/104"), writes.map { it.second.toString().removePrefix("https://music") })
        assertEquals(listOf("PUT","PUT","PUT","DELETE"), writes.map { it.first })
    }

    @Test fun pagingAdvancesThroughSkippedRowsAndHonorsAnUnannouncedServerCap() = runBlocking {
        cap = 2
        unavailable = 102
        val page = library.playlistPage(list.id)
        assertEquals(2, page.nextOffset)
        assertEquals(1, page.tracks.size)
        assertEquals(listOf("Song 1", "Song 1", "Song 3", "Song 5"), library.playlistTracks(list.id).map { it.title })
        val next = library.playlistPage(list.id, page.nextOffset!!)
        assertEquals(listOf(2, 3), next.occurrences.map { it!!.position })
        badOffset = true
        assertTrue(runCatching { library.playlistTracks(list.id) }.isFailure)
    }

    @Test fun aDifferentServerTimestampAloneDoesNotVetoAVerifiedEdit() = runBlocking {
        val selected = library.playlists().single()
        assertEquals(list, selected)
        version++
        library.editPlaylist(PlaylistEdit.Append(selected, song))
        assertEquals(listOf("PUT"), writes.map { it.first })
    }

    @Test fun staleIdentityContentOrderOrTitleMustBeRefreshedBeforeWriting() = runBlocking {
        val positions = library.playlistPage(list.id).occurrences.filterNotNull()
        rows[1] = 3 to 222
        assertTrue(runCatching { library.editPlaylist(PlaylistEdit.Remove(list, positions[1])) }.exceptionOrNull() is PlaylistChanged)
        assertTrue(runCatching { library.editPlaylist(PlaylistEdit.Move(list, positions[0], positions[1])) }.exceptionOrNull() is PlaylistChanged)
        assertTrue(runCatching { library.editPlaylist(PlaylistEdit.Move(list, positions[0], positions[4])) }.isFailure)
        assertTrue(runCatching { library.editPlaylist(PlaylistEdit.Rename(list.copy(title = "Stale"), "New")) }.isFailure)
        for (changed in listOf(list.copy(guid = "different"), list.copy(addedAt = 99L),
            list.copy(durationMs = 600L), list.copy(trackCount = 6))) {
            val error = runCatching { library.editPlaylist(PlaylistEdit.Append(changed, song)) }.exceptionOrNull()
            assertTrue(error is PlaylistChanged)
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun failClosedOnGuestMemberSmartListOtherServerAndForeignLibrary() = runBlocking {
        val edit = PlaylistEdit.Append(list, song)
        NearbyGuestParticipation.update(this, true)
        try { assertTrue(runCatching { library.editPlaylist(edit) }.isFailure) }
        finally { NearbyGuestParticipation.update(this, false) }
        val member = source.copy(canWriteToPlex = false)
        profile.savePersonalSource(member)
        assertTrue(runCatching { client.editPlaylist(member, edit) }.isFailure)
        assertTrue(runCatching { library.editPlaylist(edit) }.isFailure)
        profile.savePersonalSource(source)
        serverSmart = true
        assertTrue(library.playlists().single().smart)
        assertTrue(runCatching { library.editPlaylist(edit) }.isFailure)
        serverSmart = false
        assertTrue(runCatching { library.editPlaylist(edit.copy(list = list.copy(smart = true))) }.isFailure)
        assertTrue(runCatching { library.editPlaylist(edit.copy(list = list.copy(id = "plex-playlist:foreign:9"))) }.isFailure)
        assertTrue(runCatching { library.editPlaylist(edit.copy(list = list.copy(id = "plex-playlist:machine:9/../1"))) }.isFailure)
        assertTrue(runCatching { library.editPlaylist(PlaylistEdit.Create("  ", song)) }.isFailure)
        assertTrue(runCatching { library.editPlaylist(edit.copy(songId = "plex:another:3")) }.isFailure)
        section = "8"
        assertTrue(library.playlistPage(list.id).occurrences.all { it == null })
        assertTrue(runCatching { library.editPlaylist(edit) }.isFailure)
        assertTrue(writes.isEmpty())
    }

    @Test fun profileSwitchDuringMetadataLookupCannotWriteIntoEitherAccount() = runBlocking {
        change = { if (it.startsWith("/library/metadata/")) profile.savePersonalSource(source.copy(accountToken = "other")) }
        assertTrue(runCatching { library.editPlaylist(PlaylistEdit.Append(list, song)) }.isFailure)
        assertTrue(writes.isEmpty())
    }

    @Test fun realHttpTransportDoesNotFollowAnEditRedirectOrRetryA503() = runBlocking {
        for (code in listOf(302, 503)) {
            val calls = AtomicInteger()
            ServerSocket(0).use { server ->
                val worker = thread(isDaemon = true) {
                    try {
                        while (!server.isClosed) server.accept().use { connection ->
                            calls.incrementAndGet()
                            val reader = connection.getInputStream().bufferedReader()
                            while (!reader.readLine().isNullOrBlank()) { /* consume headers */ }
                            val status = if (calls.get() == 1) code else 204
                            connection.getOutputStream().write(("HTTP/1.1 $status Test\r\n" +
                                "Location: /playlists/2/items\r\nRetry-After: 0\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                        }
                    } catch (_: java.net.SocketException) { /* fixture shut down */ }
                }
                val result = runCatching { OkHttpPlexHttp().request("http://127.0.0.1:${server.localPort}/playlists/1/items", "PUT") }
                server.close()
                worker.join(2000)
                assertEquals(1, calls.get())
                assertEquals(code, (result.exceptionOrNull() as PlexRequestFailure).status)
            }
        }
    }
}
