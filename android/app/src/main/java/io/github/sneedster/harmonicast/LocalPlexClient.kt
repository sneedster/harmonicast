package io.github.sneedster.harmonicast

import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID

internal data class BadPlexFile(val songId: String, val path: String, val partId: String, val size: String)

data class PlexAccount(val username: String, val email: String)

data class PlexPin(val id: Long, val code: String, val authToken: String?, val expiresAt: String?)
data class PlexJukeboxPools(val rated: List<Song>, val unrated: List<Song>, val fallback: List<Song>)

interface PlexHttp {
    suspend fun request(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        form: Map<String, String> = emptyMap(),
    ): String
}

class PlexRequestFailure(val status: Int) : IllegalStateException("Plex request failed ($status)")

class OkHttpPlexHttp(
    private val client: OkHttpClient = OkHttpClient(),
    private val maxResponseBytes: Long? = null,
) : PlexHttp {
    override suspend fun request(
        url: String,
        method: String,
        headers: Map<String, String>,
        form: Map<String, String>,
    ): String = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) -> builder.header(name, value) }
        val mutation = method == "DELETE" || (method != "GET" && builder.build().url.pathSegments.contains("playlists"))
        if (method != "GET") {
            val body = FormBody.Builder().apply { form.forEach { (name, value) -> add(name, value) } }.build()
            // Even a 503 with Retry-After: 0 must not replay an append or create request.
            builder.method(method, if (!mutation) body else object : okhttp3.RequestBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun isOneShot() = true
                override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
            })
        }
        val transport = if (mutation) client.newBuilder().retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false).callTimeout(25, java.util.concurrent.TimeUnit.SECONDS).build() else client
        val request = builder.build()
        val call = transport.newCall(request)
        val limit = if (request.url.encodedPath.endsWith("/loudness")) minOf(maxResponseBytes ?: Long.MAX_VALUE, 1_200_000L)
            else maxResponseBytes
        if (method != "GET") return@withContext body(call.execute(), limit)
        // Cancelling a stale search, queue lookup or analysis deadline must
        // release its connection too. Never let optional analysis stall a join.
        kotlinx.coroutines.suspendCancellableCoroutine { result ->
            result.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    result.resumeWith(Result.failure(e))
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    result.resumeWith(runCatching { body(response, limit) })
                }
            })
        }
    }

    private fun body(value: okhttp3.Response, limit: Long?): String =
        value.use { response ->
            if (!response.isSuccessful) throw PlexRequestFailure(response.code)
            if (limit == null) response.body?.string().orEmpty()
            else {
                val source = response.body?.source()
                source?.request(limit + 1)
                val bytes = source?.buffer?.readByteArray() ?: byteArrayOf()
                check(bytes.size <= limit) { "Plex response is too large" }
                bytes.toString(Charsets.UTF_8)
            }
        }
}

/** Direct Plex authentication and accessible source discovery for personal mode. */
class LocalPlexClient(
    private val storage: ProfileStorage,
    private val http: PlexHttp = OkHttpPlexHttp(),
) {
    val clientIdentifier: String
        get() = storage.read("home.plex.clientId")?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().also {
            storage.write(mapOf("home.plex.clientId" to it))
        }

    private fun headers(token: String? = null) = buildMap {
        put("Accept", "application/json")
        put("X-Plex-Client-Identifier", clientIdentifier)
        put("X-Plex-Product", "Harmonicast")
        put("X-Plex-Version", "1.0")
        put("X-Plex-Platform", "Android")
        token?.takeIf { it.isNotBlank() }?.let { put("X-Plex-Token", it) }
    }

    suspend fun createPin(): PlexPin = parsePin(JSONObject(http.request(
        "https://plex.tv/api/v2/pins",
        method = "POST",
        headers = headers(),
        form = mapOf("strong" to "true"),
    )))

    suspend fun readPin(pin: PlexPin): PlexPin = parsePin(JSONObject(http.request(
        "https://plex.tv/api/v2/pins/${pin.id}?code=${encodePlex(pin.code)}",
        headers = headers(),
    )))

    fun authorizationUrl(pin: PlexPin): String {
        val query = listOf(
            "clientID" to clientIdentifier,
            "code" to pin.code,
            "context[device][product]" to "Harmonicast",
        ).joinToString("&") { (name, value) -> "${encodePlex(name)}=${encodePlex(value)}" }
        return "https://app.plex.tv/auth#?$query"
    }

    suspend fun account(token: String): PlexAccount {
        val user = JSONObject(http.request("https://plex.tv/api/v2/user", headers = headers(token)))
        fun field(name: String) = user.opt(name)?.takeIf { it != JSONObject.NULL }?.toString()?.trim().orEmpty()
        val email = field("email")
        val username = field("username").ifBlank { field("title") }.ifBlank { email }
        check(username.isNotBlank()) { "Plex account details are unavailable" }
        return PlexAccount(username, email)
    }

    suspend fun accessibleServers(token: String): List<PlexServer> {
        val resources = JSONArray(http.request(
            "https://plex.tv/api/v2/resources?includeHttps=1&includeRelay=1",
            headers = headers(token),
        ))
        return List(resources.length()) { resources.getJSONObject(it) }.mapNotNull { item ->
            val provides = item.optString("provides").split(',')
            val machineId = item.optString("clientIdentifier")
            val name = item.optString("name")
            if ("server" !in provides || machineId.isBlank() || name.isBlank()) return@mapNotNull null
            val rawConnections = item.optJSONArray("connections") ?: JSONArray()
            val connections = List(rawConnections.length()) { rawConnections.getJSONObject(it) }.mapNotNull { connection ->
                normalizeServerUrl(connection.optString("uri"))?.let {
                    PlexConnection(it, connection.optBoolean("local"), connection.optBoolean("relay"))
                }
            }
            PlexServer(
                machineIdentifier = machineId,
                name = name,
                connections = connections,
                owned = item.optBoolean("owned"),
                accessToken = item.optString("accessToken").takeIf { it.isNotBlank() },
            ).takeIf { connections.isNotEmpty() }
        }
    }

    suspend fun connect(token: String, server: PlexServer): String {
        val candidates = server.connections.filterNot { it.local }.sortedBy { it.relay }
        for (candidate in candidates) {
            val identity = runCatching { serverContainer(candidate.uri, token, "/") }.getOrNull() ?: continue
            if (identity.optString("machineIdentifier") == server.machineIdentifier) return candidate.uri
        }
        throw IllegalStateException("Could not reach a remote endpoint for that Plex server. Check Plex Remote Access.")
    }

    /** Upgrade saved local connections without requiring another Plex login. */
    suspend fun refreshRemoteSource(source: PersonalPlexSource): PersonalPlexSource {
        val server = accessibleServers(source.accountToken).singleOrNull {
            it.machineIdentifier == source.machineIdentifier
        } ?: throw IllegalStateException("The saved Plex server is no longer accessible")
        val token = server.accessToken ?: source.token
        return source.copy(baseUrl = connect(token, server), token = token)
    }

    /** Confirm the selected server and section with this source's token, never an owner fallback. */
    suspend fun canAccessMusicLibrary(source: PersonalPlexSource): Boolean {
        val identity = serverContainer(source.baseUrl, source.token, "/")
        val machine = identity.optString("machineIdentifier")
        check(machine.isNotBlank()) { "Plex identity response is incomplete" }
        if (machine != source.machineIdentifier) return false
        val sections = serverContainer(source.baseUrl, source.token, "/library/sections")
        val directories = sections.optJSONArray("Directory")
            ?: if (sections.has("size") && sections.optInt("size", -1) == 0) JSONArray()
            else throw IllegalStateException("Plex library response is incomplete")
        for (index in 0 until directories.length()) {
            val section = directories.getJSONObject(index)
            check(section.optString("key").isNotBlank() && section.has("type")) { "Plex library response is incomplete" }
        }
        return (0 until directories.length()).any { index ->
            val section = directories.getJSONObject(index)
            section.optString("key") == source.libraryKey && section.opt("type") in listOf("artist", 8)
        }
    }

    suspend fun musicLibraries(baseUrl: String, token: String): List<PlexLibrary> {
        val directories = serverContainer(baseUrl, token, "/library/sections").optJSONArray("Directory") ?: JSONArray()
        return List(directories.length()) { directories.getJSONObject(it) }.mapNotNull { item ->
            val type = item.opt("type")
            val key = item.optString("key")
            val title = item.optString("title")
            if (type != "artist" && type != 8 || key.isBlank() || title.isBlank()) null
            else PlexLibrary(key, title, item.optString("uuid").takeIf { it.isNotBlank() })
        }
    }

    suspend fun serverContainer(baseUrl: String, token: String, path: String): JSONObject {
        require(path.startsWith('/')) { "Plex API path must be root-relative" }
        val body = JSONObject(http.request("${baseUrl.trimEnd('/')}$path", headers = headers(token)))
        return body.optJSONObject("MediaContainer")
            ?: throw IllegalStateException("Plex server returned an invalid response")
    }

    suspend fun letterIndex(source: PersonalPlexSource, kind: BrowseKind): List<LibraryLetter> {
        val query = "?type=${kind.plexType}&sort=titleSort:asc"
        val base = "/library/sections/${source.libraryKey}"
        val data = try { serverContainer(source.baseUrl, source.token, "$base/firstCharacter$query") }
            catch (e: PlexRequestFailure) { if (e.status != 404) throw e; serverContainer(source.baseUrl, source.token, "$base/firstCharacters$query") }
        val rows = data.optJSONArray("Directory") ?: if (data.optInt("size", -1) == 0) JSONArray() else error("Plex did not return a letter index")
        require(rows.length() <= 512) { "Plex returned an oversized letter index" }
        var offset = 0
        return List(rows.length()) { rows.getJSONObject(it) }.mapNotNull { row ->
            val count = row.getInt("size"); val title = row.getString("title")
            require(count >= 0 && title.isNotBlank() && title.length <= 32)
            if (count == 0) null else LibraryLetter(title, offset, count).also { offset = Math.addExact(offset, count) }
        }
    }

    suspend fun browse(source: PersonalPlexSource, kind: BrowseKind, order: BrowseOrder, offset: Int = 0, parent: String? = null, query: String = ""): LibraryPage {
        require(offset >= 0)
        var artistFilter = ""
        val path = if (parent == null) "/library/sections/${source.libraryKey}/${if (query.isBlank()) "all" else "search"}"
            else {
                val key = collectionKey(source, parent)
                val item = metadataArray(serverContainer(source.baseUrl, source.token, "/library/metadata/$key")).firstOrNull()
                require(item?.optString("librarySectionID") == source.libraryKey) { "Artist belongs to another library" }
                // Artist children can be restricted to the main album release group.
                // Query the section instead to include singles, EPs and other releases.
                artistFilter = "&artist.id=$key"
                "/library/sections/${source.libraryKey}/all"
            }
        val container = serverContainer(source.baseUrl, source.token,
            "$path?type=${kind.plexType}&sort=${encodePlex(order.plexSort)}&X-Plex-Container-Start=$offset&X-Plex-Container-Size=40$artistFilter" +
                if (query.isNotBlank() && parent == null) "&query=${encodePlex(query.trim())}" else "")
        val raw = metadataArray(container)
        val entries = raw.mapNotNull { item ->
            if (order == BrowseOrder.PLAYED && item.optLong("lastViewedAt") <= 0L) return@mapNotNull null
            val key = item.optString("ratingKey")
            val expected = if (kind == BrowseKind.ALBUMS) "album" else "artist"
            if (!key.matches(Regex("\\d+")) || item.optString("title").isBlank() ||
                (item.optString("type") != expected && item.optInt("type") != kind.plexType)) null
            else LibraryEntry("plex-collection:${encodePlex(source.machineIdentifier)}:${source.libraryKey}:$key",
                item.getString("title"), item.optString("parentTitle"),
                item.optString("thumb").takeIf { it.startsWith('/') }?.let { authenticatedUrl(source, it) },
                kind, item.optInt("year").takeIf { it > 0 }, item.optString("summary"))
        }
        check(container.optInt("offset", offset) == offset) { "Plex returned a different collection page" }
        val consumed = container.optInt("size", raw.size).coerceAtLeast(raw.size)
        val next = Math.addExact(offset, consumed)
        val more = if (container.has("totalSize")) next < container.optInt("totalSize") else raw.size >= 40
        return LibraryPage(entries, next.takeIf { consumed > 0 && more }, container.optInt("totalSize", -1).takeIf { it >= 0 })
    }

    suspend fun albumTracks(source: PersonalPlexSource, id: String): List<Song> {
        val key = collectionKey(source, id)
        val album = metadataArray(serverContainer(source.baseUrl, source.token, "/library/metadata/$key")).firstOrNull()
        require(album?.optString("librarySectionID") == source.libraryKey && album.optString("ratingKey") == key &&
            (album.optString("type") == "album" || album.optInt("type") == 9)) { "Album belongs to another library" }
        val result = mutableListOf<Song>()
        var offset = 0
        do {
            val container = serverContainer(source.baseUrl, source.token,
                "/library/metadata/$key/children?X-Plex-Container-Start=$offset&X-Plex-Container-Size=100")
            require(container.optInt("offset", offset) == offset) { "Plex returned a different album page" }
            val raw = metadataArray(container)
            result += raw.filter { row ->
                row.optString("parentRatingKey", key) == key && row.optString("librarySectionID", source.libraryKey) == source.libraryKey
            }.mapNotNull { mapSong(source, it) }
            offset = Math.addExact(offset, raw.size)
            check(raw.isNotEmpty() || container.optInt("totalSize", offset) == offset) { "Incomplete album" }
        } while (raw.isNotEmpty() && offset < container.optInt("totalSize", offset))
        return result
    }

    private fun collectionKey(source: PersonalPlexSource, id: String): String {
        val prefix = "plex-collection:${encodePlex(source.machineIdentifier)}:${source.libraryKey}:"
        require(id.startsWith(prefix)) { "Collection belongs to another Plex source" }
        return id.removePrefix(prefix).also { require(it.matches(Regex("\\d+"))) { "Invalid collection" } }
    }

    suspend fun recentTracks(source: PersonalPlexSource): List<Song> {
        // Use the album added-date index: sorting every track stalls large libraries.
        val albums = metadataArray(serverContainer(source.baseUrl, source.token,
            "/library/sections/${source.libraryKey}/all?type=9&sort=addedAt:desc&X-Plex-Container-Start=0&X-Plex-Container-Size=12"))
            .mapNotNull { it.optString("ratingKey").takeIf { key -> key.matches(Regex("\\d+")) } }.take(12)
        val tracks = mutableListOf<Song>()
        for (key in albums) {
            tracks += songs(source, serverContainer(source.baseUrl, source.token,
                "/library/metadata/$key/children?X-Plex-Container-Start=0&X-Plex-Container-Size=100"))
            if (tracks.size >= 100) break
        }
        return tracks.take(100)
    }

    internal suspend fun findTracks(source: PersonalPlexSource, query: String, offset: Int): TrackSearchPage {
        require(offset >= 0)
        val term = query.trim()
        if (term.isEmpty()) return TrackSearchPage(emptyList(), 0)
        val container = serverContainer(source.baseUrl, source.token,
            "/library/sections/${source.libraryKey}/search?type=10&query=${encodePlex(term)}&X-Plex-Container-Start=$offset&X-Plex-Container-Size=40")
        check(container.optInt("offset", offset) == offset) { "Plex returned a different song page" }
        val rows = metadataArray(container)
        val next = Math.addExact(offset, rows.size)
        val total = container.optInt("totalSize", next)
        val more = if (container.has("totalSize")) next < total else rows.size >= 40
        val playable = rows.filter {
            it.isNull("librarySectionID") || it.optString("librarySectionID") == source.libraryKey
        }.mapNotNull { mapSong(source, it) }.filter { it.streamUri != null }.distinctBy { it.id }
        return TrackSearchPage(playable, total, next.takeIf { more && rows.isNotEmpty() })
    }

    suspend fun searchPage(source: PersonalPlexSource, query: String, offset: Int, limit: Int, tolerant: Boolean = true): TrackSearchPage {
        require(offset >= 0 && limit > 0)
        val term = query.trim()
        if (term.isBlank()) return TrackSearchPage(emptyList(), 0)
        val encoded = encodePlex(term)
        // Plex evaluates the OR across track, artist and album titles over the whole section.
        val base = "/library/sections/${source.libraryKey}/all?type=10&push=1&title=$encoded&or=1&artist.title=$encoded&or=1&album.title=$encoded&pop=1&sort=titleSort:asc"
        val result = mutableListOf<Song>()
        var cursor = offset
        var total = Int.MAX_VALUE
        while (result.size < limit && cursor < total) {
            val amount = minOf(200, limit - result.size)
            val body = serverContainer(source.baseUrl, source.token,
                "$base&X-Plex-Container-Start=$cursor&X-Plex-Container-Size=$amount")
            check(body.optInt("offset", cursor) == cursor) { "Plex returned a different result page" }
            val rows = metadataArray(body)
            total = body.optInt("totalSize", Math.addExact(cursor, rows.size))
            result += songs(source, body).take(limit - result.size)
            if (rows.isEmpty()) break
            cursor = Math.addExact(cursor, rows.size)
        }
        if (total == 0 && tolerant) {
            val words = term.split(Regex("[^\\p{L}\\p{N}]+" )).filter { it.isNotBlank() }
            val anchor = words.firstOrNull { it.length >= 3 }
            if (words.size > 1 && anchor != null) {
                // Keep only the matches and advance by raw Plex offsets. Common
                // words can have thousands of hits before a punctuation variant.
                val matches = mutableListOf<Song>()
                var start = 0
                do {
                    val candidates = searchPage(source, anchor, start, 200, tolerant = false)
                    matches += candidates.songs.filter { punctuationSearchMatches(it, term) }
                    start = candidates.nextOffset?.takeIf { it > start } ?: break
                } while (true)
                return TrackSearchPage(matches.drop(offset).take(limit), matches.size, (offset + limit).takeIf { it < matches.size })
            }
        }
        return TrackSearchPage(result, if (total == Int.MAX_VALUE) 0 else total, cursor.takeIf { it > offset && it < total })
    }

    suspend fun search(source: PersonalPlexSource, query: String, expandAlbums: Boolean = true, expandArtists: Boolean = true): List<Song> {
        val term = query.trim()
        if (term.isBlank()) return emptyList()
        val base = "/library/sections/${source.libraryKey}/search?query=${encodePlex(term)}"
        val direct = songs(source, serverContainer(source.baseUrl, source.token, "$base&type=10&limit=40"))
        val artists = if (expandArtists) metadataArray(serverContainer(source.baseUrl, source.token, "$base&type=8&limit=8")) else emptyList()
        val albums = if (expandAlbums) metadataArray(serverContainer(source.baseUrl, source.token, "$base&type=9&limit=8")) else emptyList()
        val expanded = mutableListOf<Song>()
        for (artist in artists) {
            val key = artist.optString("ratingKey")
            if (key.matches(Regex("\\d+"))) {
                expanded += songs(source, serverContainer(source.baseUrl, source.token, "/library/metadata/$key/allLeaves?type=10&limit=40"))
            }
        }
        for (album in albums) {
            val key = album.optString("ratingKey")
            if (key.matches(Regex("\\d+"))) {
                expanded += songs(source, serverContainer(source.baseUrl, source.token, "/library/metadata/$key/children?type=10&limit=40"))
            }
        }
        return (direct + expanded).distinctBy(Song::id).take(40)
    }

    internal suspend fun badFile(source: PersonalPlexSource, id: String): BadPlexFile {
        require(source.canWriteToPlex) { "Only your own library can be repaired" }
        val item = metadata(source, id) ?: error("Plex track was not found")
        require(item.optString("type") == "track") { "Only a music track can be replaced" }
        val media = item.optJSONArray("Media") ?: error("Plex did not return a file")
        require(media.length() == 1) { "This track has multiple files; choose the bad file in Plex" }
        val parts = media.getJSONObject(0).optJSONArray("Part") ?: error("Plex did not return a file")
        require(parts.length() == 1) { "This track has multiple files; choose the bad file in Plex" }
        val part = parts.getJSONObject(0)
        val path = part.optString("file").takeIf { it.isNotBlank() } ?: error("Plex did not return a file path")
        return BadPlexFile(id, path, part.optString("id"), part.optString("size"))
    }

    internal suspend fun deleteBadFile(source: PersonalPlexSource, file: BadPlexFile, stillValid: () -> Boolean = { true }) {
        require(badFile(source, file.songId) == file) { "The file changed; reopen the replacement action" }
        require(stillValid()) { "Connection changed; deletion cancelled" }
        http.request("${source.baseUrl.trimEnd('/')}/library/metadata/${ratingKey(source, file.songId)}",
            method = "DELETE", headers = headers(source.token))
    }

    internal suspend fun badFileDeleted(source: PersonalPlexSource, file: BadPlexFile): Boolean {
        require(source.canWriteToPlex)
        return try {
            val result = serverContainer(source.baseUrl, source.token, "/library/metadata/${ratingKey(source, file.songId)}")
            val items = result.optJSONArray("Metadata")
            items != null && items.length() == 0 || items == null && result.optInt("size", -1) == 0
        } catch (e: PlexRequestFailure) {
            if (e.status == 404) true else throw e
        }
    }

    suspend fun track(source: PersonalPlexSource, id: String): Song? =
        metadata(source, id)?.let { mapSong(source, it) }

    /** Album addedAt is indexed; sorting every track by its album's date can time out. */
    suspend fun discoveryRecentTracks(source: PersonalPlexSource): List<Song> {
        val albums = metadataArray(serverContainer(source.baseUrl, source.token,
            "/library/sections/${source.libraryKey}/all?type=9&sort=addedAt:desc&X-Plex-Container-Start=0&X-Plex-Container-Size=48"))
            .mapNotNull { it.optString("ratingKey").takeIf { key -> key.matches(Regex("\\d+")) } }.take(48)
        val concurrency = Semaphore(4)
        return kotlinx.coroutines.coroutineScope {
            albums.map { key -> async { concurrency.withPermit {
                songs(source, serverContainer(source.baseUrl, source.token,
                    "/library/metadata/$key/children?X-Plex-Container-Start=0&X-Plex-Container-Size=1")).firstOrNull()
            } } }.mapNotNull { it.await() }
        }
    }

    /** Avoid Plex's full-library random sort for interactive room discovery. */
    suspend fun discoverySample(source: PersonalPlexSource, limit: Int = 100): List<Song> {
        val bounded = limit.coerceIn(1, 100)
        val base = "/library/sections/${source.libraryKey}/all?type=10&sort=titleSort:asc"
        val first = serverContainer(source.baseUrl, source.token, "$base&X-Plex-Container-Start=0&X-Plex-Container-Size=1")
        val total = first.optInt("totalSize", first.optInt("size", 0))
        if (total <= 0) return songs(source, first)
        val pageSize = minOf(25, bounded, total)
        val starts = if (total <= bounded) (0 until total step pageSize).toList() else {
            (0 until (bounded + pageSize - 1) / pageSize).map { kotlin.random.Random.nextInt(0, total - pageSize + 1) }.distinct()
        }
        return kotlinx.coroutines.coroutineScope {
            starts.map { offset -> async {
                songs(source, serverContainer(source.baseUrl, source.token,
                    "$base&X-Plex-Container-Start=$offset&X-Plex-Container-Size=$pageSize"))
            } }.map { it.await() }.flatten().distinctBy(Song::id).take(bounded)
        }
    }

    suspend fun random(source: PersonalPlexSource, limit: Int = 20): List<Song> = songs(
        source,
        serverContainer(
            source.baseUrl,
            source.token,
            "/library/sections/${source.libraryKey}/all?type=10&sort=random&X-Plex-Container-Start=0&X-Plex-Container-Size=${limit.coerceIn(1, 100)}",
        ),
    )

    internal suspend fun jukeboxPools(
        source: PersonalPlexSource,
        limit: Int = 100,
        minimum: MinimumRating = MinimumRating(),
        eligible: (Song) -> Boolean = { true },
    ): PlexJukeboxPools {
        val bounded = limit.coerceIn(1, 100)
        suspend fun pool(filter: String, category: (Song) -> Boolean): List<Song> {
            val base = "/library/sections/${source.libraryKey}/all?type=10"
            // Random ordering is regenerated per request; take one bounded sample.
            val random = songs(source, serverContainer(source.baseUrl, source.token,
                "$base&sort=random&limit=$bounded&X-Plex-Container-Size=$bounded$filter"))
            val candidates = random.filter { category(it) && eligible(it) }.associateByTo(linkedMapOf(), Song::id)
            if (candidates.size >= minOf(5, bounded) || random.size < bounded) return candidates.values.toList()
            // A random sample can be dominated by recent plays. Top up with oldest
            // candidates from bounded, stable pages; never relax the replay cutoff.
            for (page in 0 until 4) {
                val offset = page * bounded
                val container = serverContainer(source.baseUrl, source.token,
                    "$base&sort=${encodePlex("lastViewedAt:asc,titleSort:asc")}&X-Plex-Container-Start=$offset&X-Plex-Container-Size=$bounded$filter")
                val raw = metadataArray(container)
                songs(source, container).filter { category(it) && eligible(it) }.forEach { candidates[it.id] = it }
                if (candidates.size >= minOf(5, bounded) || raw.size < bounded ||
                    (container.has("totalSize") && offset + raw.size >= container.optInt("totalSize"))) break
            }
            return candidates.values.toList()
        }
        // Narrow large pools on Plex, leaving a margin for servers with
        // whole-number filters. Check the exact inclusive boundary locally.
        val lowerBound = (kotlin.math.ceil(minimum.value).toInt() - 1).coerceAtLeast(0)
        val rated = pool("&userRating%3E=$lowerBound") { it.rating != null && minimum.accepts(it.rating) }
        val unrated = pool("&userRating=-1") { it.rating == null }
        val fallback = pool("") { minimum.accepts(it.rating) }
        return PlexJukeboxPools(rated, unrated, fallback)
    }

    internal suspend fun rediscoveryTracks(
        source: PersonalPlexSource,
        mode: MixDiscovery,
        pages: Int = 4,
        pageSize: Int = 100,
        eligible: (Song) -> Boolean = { true },
    ): List<Song> {
        val size = pageSize.coerceIn(1, 100)
        val sort = if (mode == MixDiscovery.UNDERPLAYED || mode == MixDiscovery.UNPLAYED) "viewCount:asc,titleSort:asc" else "lastViewedAt:asc,titleSort:asc"
        val filter = when (mode) {
            MixDiscovery.FORGOTTEN -> "&userRating%3E=7&lastViewedAt%3E%3E=0"
            MixDiscovery.UNPLAYED -> "&viewCount=0"
            MixDiscovery.UNDERPLAYED -> "&viewCount%3E%3E=0&viewCount%3C%3C=4"
            else -> ""
        }
        val base = "/library/sections/${source.libraryKey}/all?type=10&X-Plex-Container-Size=$size$filter"
        // A fixed prefix of the oldest 400 tracks starves large Never played and
        // Underplayed pools. Ask for a fresh sample of the entire filtered set.
        val sample = serverContainer(source.baseUrl, source.token, "$base&sort=random&X-Plex-Container-Start=0")
        val found = songs(source, sample).filter(eligible).associateByTo(linkedMapOf(), Song::id)
        val raw = metadataArray(sample).size
        val total = sample.optInt("totalSize", if (raw < size) raw else Int.MAX_VALUE)
        if (raw >= total || found.size >= minOf(50, size)) return found.values.toList()
        // The server cannot see local skips or the precise rediscovery cutoff.
        // Recover eligible older rows if the sample was mostly filtered out.
        var offset = 0
        for (page in 1 until pages.coerceIn(1, 4)) {
            val container = serverContainer(source.baseUrl, source.token,
                "$base&sort=${encodePlex(sort)}&X-Plex-Container-Start=$offset")
            val count = metadataArray(container).size
            songs(source, container).filter(eligible).forEach { found[it.id] = it }
            offset += count
            if (found.size >= minOf(50, size) || count == 0 || offset >= container.optInt("totalSize", total)) break
        }
        return found.values.toList()
    }

    /** Artwork-only fallback when a new collection has no 90-day rediscovery history yet. */
    internal suspend fun favoriteArtworkTracks(source: PersonalPlexSource): List<Song> {
        val ranked = songs(source, serverContainer(source.baseUrl, source.token,
            "/library/sections/${source.libraryKey}/all?type=10&sort=${encodePlex("userRating:desc")}&X-Plex-Container-Start=0&X-Plex-Container-Size=40"))
        return ranked.filter { (it.rating ?: 0.0) >= 7.0 }.ifEmpty { ranked.filter { it.rating != null } }
    }

    suspend fun recentlyPlayedTracks(source: PersonalPlexSource, limit: Int = 20): List<Song> = songs(source,
        serverContainer(source.baseUrl, source.token,
            "/library/sections/${source.libraryKey}/all?type=10&sort=${encodePlex("lastViewedAt:desc")}&lastViewedAt%3E%3E=0&X-Plex-Container-Start=0&X-Plex-Container-Size=${limit.coerceIn(1, 40)}"))
        .filter { (it.lastPlayedAtMillis ?: 0) > 0 }.sortedByDescending { it.lastPlayedAtMillis }

    suspend fun related(source: PersonalPlexSource, id: String, limit: Int = 20, maxDistance: Double = 0.25): List<Song> {
        // Plex documents metadata/nearest as sonic track similarity, not similar-artist metadata.
        // https://developer.plex.tv/pms/ — Get nearest tracks to metadata item.
        val ratingKey = ratingKey(source, id)
        require(maxDistance.isFinite() && maxDistance in 0.01..1.0)
        val response = serverContainer(source.baseUrl, source.token,
            "/library/metadata/$ratingKey/nearest?limit=${limit.coerceIn(1, 500)}&maxDistance=$maxDistance")
        return metadataArray(response).filter { row ->
            row.optString("librarySectionID", response.optString("librarySectionID")) == source.libraryKey &&
                row.optDouble("distance", 0.0) in 0.0..maxDistance
        }.mapNotNull { mapSong(source, it) }.filter { it.id != id && it.streamUri != null }
    }

    /** Direct artist relationships intersected with a fixed seed's sonic neighborhood. */
    internal suspend fun artistRadio(source: PersonalPlexSource, seed: Song, excluded: List<Song>, maxDistance: Double,
        minimum: MinimumRating = MinimumRating()): List<Song> {
        require(maxDistance.isFinite() && maxDistance in 0.05..0.30)
        val track = metadata(source, seed.id) ?: return emptyList()
        val freshSeed = mapSong(source, track) ?: return emptyList()
        val performer = normalizeRadioTag(freshSeed.artist)
        if (performer.isBlank() || performer == normalizeRadioTag("Unknown artist")) return emptyList()
        // Compilations belong to an album artist such as Various Artists. Resolve
        // the actual performer instead of building a compilation-artist station.
        val artistKey = if (performer == normalizeRadioTag(track.optString("grandparentTitle"))) {
            track.optString("grandparentRatingKey")
        } else {
            metadataArray(serverContainer(source.baseUrl, source.token,
                "/library/sections/${source.libraryKey}/search?query=${encodePlex(freshSeed.artist)}&type=8&limit=8"))
                .firstOrNull { it.optString("type") == "artist" && normalizeRadioTag(it.optString("title")) == performer }
                ?.optString("ratingKey").orEmpty()
        }
        val artists = mutableSetOf(freshSeed.artist)
        if (artistKey.matches(Regex("\\d+"))) {
            val artist = metadataArray(serverContainer(source.baseUrl, source.token, "/library/metadata/$artistKey"))
                .firstOrNull { it.optString("type") == "artist" && it.optString("librarySectionID") == source.libraryKey &&
                    normalizeRadioTag(it.optString("title")) == performer }
            artists += tags(artist?.optJSONArray("Similar"))
        }
        val key = ratingKey(source, seed.id)
        return expandingArtistRadioBatch(freshSeed, excluded, artists, maxDistance) { distance ->
            metadataArray(serverContainer(source.baseUrl, source.token,
                "/library/metadata/$key/nearest?limit=500&maxDistance=$distance"))
                .filter { it.optString("librarySectionID") == source.libraryKey }
                .mapNotNull { item -> mapSong(source, item)?.takeIf { minimum.accepts(it.rating) }
                    ?.let { ArtistRadioCandidate(it, item.optDouble("distance")) } }
        }
    }

    suspend fun playlists(source: PersonalPlexSource): List<PlexPlaylist> {
        val container = serverContainer(source.baseUrl, source.token, "/playlists?playlistType=audio")
        return metadataArray(container).mapNotNull { it.playlist(source) }.sortedBy { it.title.lowercase() }
    }

    internal suspend fun editPlaylist(source: PersonalPlexSource, action: PlaylistEdit): String? =
        withContext(Dispatchers.IO) {
            PlaylistEditor(source, storage, this@LocalPlexClient) { method, path ->
                http.request(source.baseUrl.trimEnd('/') + path, method, headers(source.token))
            }.edit(action)
        }

    suspend fun playlistTracks(source: PersonalPlexSource, id: String): List<Song> = withContext(Dispatchers.IO) {
        val key = playlistKey(source, id)
        val first = serverContainer(source.baseUrl, source.token, "/playlists/$key/items")
        val tracks = songs(source, first).filter { it.streamUri != null }.toMutableList()
        var offset = first.optJSONArray("Metadata")?.length() ?: 0
        val total = first.optInt("totalSize", offset)
        check(first.optInt("offset", 0) == 0 && total >= offset) { "Plex returned a different playlist" }
        // Some servers apply their own limit to an unbounded request. Advance
        // by raw items so unavailable rows and duplicate songs keep their places.
        while (offset < total) {
            val page = playlistRows(source, key, offset)
            check(page.optInt("totalSize", total) == total) { "Playlist changed while loading" }
            val count = page.optJSONArray("Metadata")?.length() ?: 0
            check(count > 0 && count <= total - offset) { "Plex did not return the complete playlist" }
            tracks += songs(source, page).filter { it.streamUri != null }
            offset += count
        }
        tracks
    }

    private suspend fun playlistRows(source: PersonalPlexSource, key: String, offset: Int) =
        serverContainer(source.baseUrl, source.token,
            "/playlists/$key/items?X-Plex-Container-Start=$offset&X-Plex-Container-Size=100")
            .also { require(it.optInt("offset", offset) == offset) { "Plex returned a different playlist page" } }

    suspend fun playlistPage(source: PersonalPlexSource, id: String, offset: Int = 0): PlaylistTrackPage {
        require(offset >= 0) { "Invalid playlist offset" }
        val container = playlistRows(source, playlistKey(source, id), offset)
        val rows = container.optJSONArray("Metadata")
        val count = rows?.length() ?: 0
        val next = Math.addExact(offset, count)
        val total = container.optInt("totalSize", -1)
        require(total < 0 || (next <= total && (count > 0 || next == total))) { "Plex returned an incomplete page" }
        val tracks = mutableListOf<Song>()
        val occurrences = mutableListOf<PlaylistOccurrence?>()
        val positions = mutableListOf<Int>()
        for (index in 0 until count) {
            val row = rows?.optJSONObject(index) ?: continue
            if (row.optString("librarySectionID", source.libraryKey) != source.libraryKey ||
                (row.optString("type", "track") != "track" && row.optInt("type") != 10)) continue
            val song = mapSong(source, row)?.takeIf { it.streamUri != null } ?: continue
            tracks += song
            occurrences += row.occurrence(source, offset + index)
            positions += offset + index
        }
        return PlaylistTrackPage(tracks, if (count == 0 || (total >= 0 && next >= total) ||
            (total < 0 && count < 100)) null else next, occurrences, total.takeIf { it >= 0 }, positions)
    }

    /** Load every release for the exact selected artist, with raw row pagination. */
    internal suspend fun artistTracks(source: PersonalPlexSource, artist: LibraryEntry): List<Song> {
        require(artist.kind == BrowseKind.ARTISTS)
        val key = collectionKey(source, artist.id)
        val details = metadataArray(serverContainer(source.baseUrl, source.token, "/library/metadata/$key"))
            .firstOrNull { it.optString("ratingKey") == key }
        require(details?.optString("librarySectionID") == source.libraryKey && details.optString("type") == "artist") {
            "Choose an artist from the current library"
        }
        val result = mutableListOf<Song>()
        var offset = 0
        do {
            val page = serverContainer(source.baseUrl, source.token,
                "/library/metadata/$key/allLeaves?type=10&X-Plex-Container-Start=$offset&X-Plex-Container-Size=200")
            val rows = metadataArray(page)
            require(page.optInt("offset", offset) == offset) { "Artist page changed while loading" }
            result += rows.filter {
                it.optString("grandparentRatingKey") == key &&
                    (it.isNull("librarySectionID") || it.optString("librarySectionID") == source.libraryKey)
            }.mapNotNull { mapSong(source, it) }.filter { it.streamUri != null }
            offset = Math.addExact(offset, rows.size)
        } while (rows.isNotEmpty() && offset < page.optInt("totalSize", offset))
        return result
    }

    /** Server analysis supplies the ordering. Never invent a route with random filler. */
    internal suspend fun sonicJourney(source: PersonalPlexSource, from: Song, to: Song): List<Song> {
        val start = ratingKey(source, from.id)
        val end = ratingKey(source, to.id)
        require(start != end) { "Choose two different songs" }
        val response = serverContainer(source.baseUrl, source.token,
            "/library/sections/${source.libraryKey}/computePath?startID=$start&endID=$end&count=16&maxDistance=0.25")
        val rows = metadataArray(response)
        if (rows.isEmpty()) return emptyList()
        if (rows.any { it.optString("librarySectionID", response.optString("librarySectionID")) != source.libraryKey }) return emptyList()
        val path = rows.mapNotNull { mapSong(source, it) }
        if (path.size != rows.size || path.first().id != from.id || path.last().id != to.id ||
            path.any { it.streamUri == null }) return emptyList()
        return path.filterIndexed { index, song -> song.id != to.id || index == path.lastIndex }
            .distinctBy { it.id }.map { it.copy(isManual = true, isPlaylistTrack = true, origin = SongOrigin.JOURNEY) }
    }

    suspend fun artist(source: PersonalPlexSource, query: String): LibraryArtistBrowse? {
        val path = "/library/sections/${source.libraryKey}/search?query=${encodePlex(query.trim())}&type=8&limit=8"
        val candidates = metadataArray(serverContainer(source.baseUrl, source.token, path))
        val normalized = normalizeName(query)
        val artist = candidates.firstOrNull {
            normalizeName(it.optString("title")) == normalized && (it.opt("type") == "artist" || it.opt("type") == 8)
        } ?: return null
        val key = artist.optString("ratingKey").takeIf { it.matches(Regex("\\d+")) } ?: return null
        val tracks = serverContainer(source.baseUrl, source.token, "/library/metadata/$key/allLeaves?type=10&limit=300")
        return LibraryArtistBrowse(artist.optString("title"), songs(source, tracks))
    }

    suspend fun discovery(source: PersonalPlexSource, song: Song): ArtistDiscovery {
        val track = metadata(source, song.id) ?: throw IllegalStateException("Plex track was not found")
        val artistKey = track.optString("grandparentRatingKey")
        val albumKey = track.optString("parentRatingKey")
        val artist = if (artistKey.matches(Regex("\\d+"))) {
            metadataArray(serverContainer(source.baseUrl, source.token, "/library/metadata/$artistKey")).firstOrNull()
        } else null
        val album = if (albumKey.matches(Regex("\\d+"))) {
            metadataArray(serverContainer(source.baseUrl, source.token, "/library/metadata/$albumKey")).firstOrNull()
        } else null
        return ArtistDiscovery(
            artist?.optString("title").orEmpty().ifBlank { song.artist },
            artist?.optString("summary").orEmpty(),
            tags(artist?.optJSONArray("Genre")),
            emptyList(),
            album?.optString("title").orEmpty().ifBlank { song.album },
            album?.optInt("year")?.takeIf { it > 0 },
            album?.optString("summary").orEmpty(),
            listOf(artist?.optString("art"), artist?.optString("thumb"))
                .firstOrNull { it?.startsWith('/') == true }?.let { authenticatedUrl(source, it) },
        )
    }

    suspend fun streamUrl(source: PersonalPlexSource, id: String): String {
        val item = metadata(source, id) ?: throw IllegalStateException("Plex track was not found")
        val media = item.optJSONArray("Media") ?: JSONArray()
        for (index in 0 until media.length()) {
            val parts = media.optJSONObject(index)?.optJSONArray("Part") ?: continue
            for (partIndex in 0 until parts.length()) {
                val key = parts.optJSONObject(partIndex)?.optString("key").orEmpty()
                if (key.startsWith('/')) return authenticatedUrl(source, key)
            }
        }
        throw IllegalStateException("Plex track has no playable media")
    }

    suspend fun artworkUrl(source: PersonalPlexSource, id: String): String? {
        val thumb = metadata(source, id)?.optString("thumb").orEmpty()
        return thumb.takeIf { it.startsWith('/') }?.let { authenticatedUrl(source, it) }
    }

    suspend fun reportTimeline(source: PersonalPlexSource, timeline: PlexPlaybackTimeline) {
        val key = ratingKey(source, timeline.id)
        val query = listOf(
            "ratingKey" to key,
            "key" to "/library/metadata/$key",
            "state" to timeline.state.name.lowercase(java.util.Locale.ROOT),
            "time" to timeline.positionMillis.toString(),
            "duration" to timeline.durationMillis.toString(),
            "playbackTime" to timeline.playbackTimeMillis.toString(),
        ).joinToString("&") { (name, value) -> "$name=${encodePlex(value)}" }
        http.request(authenticatedUrl(source, "/:/timeline?$query"), method = "GET",
            headers = headers(source.token) + ("X-Plex-Session-Identifier" to timeline.sessionIdentifier))
    }

    suspend fun scrobble(source: PersonalPlexSource, id: String) {
        val key = ratingKey(source, id)
        http.request(
            authenticatedUrl(source, "/:/scrobble?identifier=com.plexapp.plugins.library&key=$key"),
            method = "PUT",
            headers = headers(source.token),
        )
    }

    suspend fun rate(source: PersonalPlexSource, id: String, rating: Double): Double {
        val key = ratingKey(source, id)
        val quantized = (rating.coerceIn(0.0, 10.0) * 10).toInt().coerceIn(0, 100) / 10.0
        val path = "/:/rate?identifier=com.plexapp.plugins.library&key=$key&rating=$quantized"
        http.request(authenticatedUrl(source, path), method = "PUT", headers = headers(source.token))
        return quantized
    }

    /** Follow only the selected file's audio stream. Some servers have no analysis. */
    internal suspend fun trackSound(source: PersonalPlexSource, id: String, includeEdges: Boolean): TrackSound? {
        val item = metadata(source, id) ?: return null
        if (item.optString("ratingKey") != ratingKey(source, id)) return null
        val media = item.optJSONArray("Media") ?: return null
        val part = (0 until media.length()).asSequence().mapNotNull { media.optJSONObject(it)?.optJSONArray("Part") }
            .flatMap { parts -> (0 until parts.length()).asSequence().mapNotNull(parts::optJSONObject) }
            .firstOrNull { it.optString("key").startsWith('/') } ?: return null
        val streams = part.optJSONArray("Stream") ?: return null
        val audio = (0 until streams.length()).mapNotNull(streams::optJSONObject).filter { it.optInt("streamType") == 2 }
        val stream = audio.firstOrNull { it.optBoolean("selected") } ?: audio.firstOrNull() ?: return null
        val duration = item.optLong("duration")
        val streamId = stream.optString("id")
        val edges = if (includeEdges && streamId.matches(Regex("[0-9]+")) && duration in 20_000..7_200_000) {
            try {
                val curve = http.request("${source.baseUrl.trimEnd('/')}/library/streams/$streamId/loudness",
                    headers = headers(source.token) + ("Accept" to "text/plain"))
                SmartTransitions.analyze(curve, duration)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
        } else null
        fun number(key: String) = stream.optDouble(key).takeIf { it.isFinite() }
        return TrackSound(duration, item.optString("parentRatingKey").takeIf { it.matches(Regex("[0-9]+")) },
            item.optInt("parentIndex").takeIf { it > 0 }, item.optInt("index").takeIf { it > 0 },
            number("gain"), number("peak"), number("albumGain"), number("albumPeak"), edges)
    }

    private suspend fun metadata(source: PersonalPlexSource, id: String): JSONObject? {
        val key = ratingKey(source, id)
        val item = metadataArray(serverContainer(source.baseUrl, source.token, "/library/metadata/$key")).firstOrNull()
        return item?.takeIf { it.optString("librarySectionID") == source.libraryKey }
    }

    private fun ratingKey(source: PersonalPlexSource, id: String): String {
        val prefix = "plex:${encodePlex(source.machineIdentifier)}:"
        require(id.startsWith(prefix)) { "Plex track belongs to another server" }
        return id.removePrefix(prefix).takeIf { it.matches(Regex("\\d+")) }
            ?: throw IllegalArgumentException("Invalid Plex track id")
    }

    private fun songs(source: PersonalPlexSource, container: JSONObject) =
        metadataArray(container).mapNotNull { mapSong(source, it) }

    internal fun mapSong(source: PersonalPlexSource, item: JSONObject): Song? {
        if (item.opt("type") != "track" && item.opt("type") != 10) return null
        val key = item.optString("ratingKey")
        val title = item.optString("title")
        if (!key.matches(Regex("\\d+")) || title.isBlank()) return null
        val year = item.optInt("parentYear").takeIf { it > 0 } ?: item.optInt("year").takeIf { it > 0 }
        val albumArtist = item.optString("grandparentTitle").trim()
        val trackArtist = item.optString("originalTitle").trim().ifBlank { albumArtist }.ifBlank { "Unknown artist" }
        return Song(
            id = "plex:${encodePlex(source.machineIdentifier)}:$key",
            title = title,
            artist = trackArtist,
            albumArtist = albumArtist,
            album = item.optString("parentTitle"),
            duration = (item.optLong("duration").coerceAtLeast(0) / 1000).toInt(),
            coverArt = "plex:${encodePlex(source.machineIdentifier)}:$key",
            rating = item.trackRating(),
            year = year,
            streamUri = firstPart(item)?.let { authenticatedUrl(source, it) },
            artworkUri = listOf("thumb", "parentThumb", "grandparentThumb").asSequence().map { item.optString(it) }
                .firstOrNull { it.startsWith('/') }?.let { authenticatedUrl(source, it) },
            viewCount = item.optInt("viewCount").coerceAtLeast(0),
            lastPlayedAtMillis = item.optLong("lastViewedAt").takeIf { it in 1..(Long.MAX_VALUE / 1000) }?.times(1000),
        )
    }

    private fun firstPart(item: JSONObject): String? {
        val media = item.optJSONArray("Media") ?: return null
        for (index in 0 until media.length()) {
            val parts = media.optJSONObject(index)?.optJSONArray("Part") ?: continue
            for (partIndex in 0 until parts.length()) {
                val key = parts.optJSONObject(partIndex)?.optString("key").orEmpty()
                if (key.startsWith('/')) return key
            }
        }
        return null
    }

    private fun metadataArray(container: JSONObject): List<JSONObject> {
        val metadata = container.optJSONArray("Metadata") ?: return emptyList()
        return List(metadata.length()) { metadata.optJSONObject(it) }.filterNotNull()
    }

    private fun authenticatedUrl(source: PersonalPlexSource, path: String): String {
        val separator = if ('?' in path) '&' else '?'
        return "${source.baseUrl.trimEnd('/')}$path${separator}X-Plex-Token=${encodePlex(source.token)}"
    }

    private fun tags(values: JSONArray?) = values?.let { array ->
        List(array.length()) { array.optJSONObject(it)?.optString("tag").orEmpty() }.filter { it.isNotBlank() }
    } ?: emptyList()

    private fun parsePin(value: JSONObject): PlexPin {
        val id = value.optLong("id")
        val code = value.optString("code")
        require(id > 0 && code.isNotBlank()) { "Plex returned an invalid PIN" }
        return PlexPin(
            id,
            code,
            value.opt("authToken")
                ?.takeUnless { it == JSONObject.NULL }
                ?.toString()
                ?.takeIf { it.isNotBlank() },
            value.opt("expiresAt")
                ?.takeUnless { it == JSONObject.NULL }
                ?.toString()
                ?.takeIf { it.isNotBlank() },
        )
    }
}

internal fun normalizeServerUrl(raw: String): String? = runCatching {
    val uri = java.net.URI(raw.trim())
    if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank()) return null
    val path = (uri.path ?: "").replace(Regex("/web/?$"), "")
    java.net.URI(uri.scheme, uri.userInfo, uri.host, uri.port, path.ifBlank { null }, null, null).toString().trimEnd('/')
}.getOrNull()

private fun encodePlex(value: String) = URLEncoder.encode(value, "UTF-8")
private fun normalizeName(value: String) = value.lowercase().filter { it.isLetterOrDigit() }


internal fun punctuationSearchMatches(song: Song, query: String): Boolean {
    fun compact(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKD)
        .lowercase(java.util.Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")
    val needle = compact(query)
    return needle.isNotBlank() && listOf(song.title, song.artist, song.album, "${song.artist} ${song.title}")
        .any { compact(it).contains(needle) }
}
