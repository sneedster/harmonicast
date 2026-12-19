package io.github.sneedster.harmonicast

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class SmartPlayCount(val label: String) {
    ALL("Any play count"), NEVER("Unplayed"), LIGHT("1 to 3 plays"), OFTEN("4 or more plays")
}

enum class SmartDate(val label: String, internal val days: Int) {
    ALL("Any time", 0), WEEK("Last 7 days", 7), MONTH("Last 30 days", 30),
    QUARTER("Last 90 days", 90), YEAR("Last 365 days", 365),
}

enum class SmartSort(val label: String, internal val order: String) {
    TITLE("Song title", "titleSort:asc"),
    ARTIST("Artist and album", "artist.titleSort:asc,album.titleSort:asc,track.index:asc"),
    NEWEST("Recently added", "addedAt:desc,titleSort:asc"),
    RATING("Highest rated", "userRating:desc,titleSort:asc"),
    PLAYS("Most played", "viewCount:desc,titleSort:asc"),
    LAST("Recently played", "lastViewedAt:desc,titleSort:asc"),
}

enum class SmartTag(val label: String, internal val type: Int, internal val field: String) {
    GENRE("Album genre", 9, "album.genre"), MOOD("Track mood", 10, "track.mood")
}
data class LibraryTag(val id: String, val name: String)

data class SmartRules(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val fromYear: String = "",
    val throughYear: String = "",
    val genre: LibraryTag? = null,
    val mood: LibraryTag? = null,
    /** -1 means unrated, 0 means any rating. */
    val minRating: Int = 0,
    val plays: SmartPlayCount = SmartPlayCount.ALL,
    val added: SmartDate = SmartDate.ALL,
    val heard: SmartDate = SmartDate.ALL,
    val before: Boolean = false,
    val any: Boolean = false,
    val order: SmartSort = SmartSort.TITLE,
) {
    fun problem(): String? = when {
        listOf(fromYear, throughYear).any { it.isNotEmpty() && (it.length != 4 || it.toIntOrNull() !in 1000..9999) } ->
            "Enter a four-digit release year or leave it blank."
        fromYear.isNotEmpty() && throughYear.isNotEmpty() && fromYear > throughYear -> "The first year must come before the last year."
        minRating !in -1..10 -> "Choose a valid rating."
        listOfNotNull(genre, mood).any { !it.id.matches(Regex("[0-9]+")) || it.name.isBlank() } -> "Choose a tag from the library."
        else -> null
    }

    /** Plex groups are explicit so a year or play-count range is one condition even in Any mode. */
    internal fun path(section: String): String {
        require(section.matches(Regex("[0-9]+")))
        problem()?.let { throw IllegalArgumentException(it) }
        val clauses = buildList {
            fun field(key: String, value: String) {
                if (value.isNotBlank()) add("$key=${encode(value.trim())}")
            }
            field("track.title", title)
            field("artist.title", artist)
            field("album.title", album)
            val years = listOfNotNull(fromYear.toIntOrNull()?.let { "album.year%3E%3E=${it - 1}" },
                throughYear.toIntOrNull()?.let { "album.year%3C%3C=${it + 1}" })
            if (years.isNotEmpty()) add(group(years))
            genre?.let { field(SmartTag.GENRE.field, it.id) }
            mood?.let { field(SmartTag.MOOD.field, it.id) }
            if (minRating == -1) add("track.userRating=-1")
            else if (minRating > 0) add("track.userRating%3E=$minRating")
            when (plays) {
                SmartPlayCount.ALL -> Unit
                SmartPlayCount.NEVER -> add("track.viewCount=0")
                SmartPlayCount.LIGHT -> add(group(listOf("track.viewCount%3E%3E=0", "track.viewCount%3C%3C=4")))
                SmartPlayCount.OFTEN -> add("track.viewCount%3E%3E=3")
            }
            if (added != SmartDate.ALL) add("track.addedAt%3E%3E=-${added.days}d")
            if (heard != SmartDate.ALL) add("track.lastViewedAt${if (before) "%3C%3C" else "%3E%3E"}=-${heard.days}d")
        }
        val criteria = if (clauses.isEmpty()) "" else "&" + group(clauses, any)
        return "/library/sections/$section/all?type=10$criteria&sort=${encode(order.order)}"
    }

    private fun group(clauses: List<String>, any: Boolean = false): String =
        if (clauses.size == 1) clauses.single() else clauses.joinToString(
            separator = if (any) "&or=1&" else "&and=1&", prefix = "push=1&", postfix = "&pop=1")

    internal fun json(): JSONObject {
        fun tag(value: LibraryTag?) = value?.let { JSONObject().put("id", it.id).put("name", it.name) }
        return JSONObject().put("title", title).put("artist", artist).put("album", album)
            .put("from", fromYear).put("through", throughYear)
            .put("genre", tag(genre)).put("mood", tag(mood)).put("rating", minRating)
            .put("plays", plays.name).put("added", added.name).put("heard", heard.name)
            .put("before", before).put("any", any).put("sort", order.name)
    }

    companion object {
        internal fun read(json: JSONObject, validate: Boolean = true): SmartRules {
            fun tag(key: String) = json.optJSONObject(key)?.let { LibraryTag(it.getString("id"), it.getString("name")) }
            return SmartRules(json.getString("title"), json.getString("artist"), json.getString("album"),
                json.getString("from"), json.getString("through"), tag("genre"), tag("mood"),
                json.getInt("rating"), SmartPlayCount.valueOf(json.getString("plays")),
                SmartDate.valueOf(json.getString("added")), SmartDate.valueOf(json.getString("heard")),
                json.getBoolean("before"), json.getBoolean("any"), SmartSort.valueOf(json.getString("sort")))
                .also { if (validate) require(it.problem() == null) }
        }
    }
}

internal data class SavedPlaylist(val id: String, val name: String, val rules: SmartRules)

/** The phone, TV and Android Auto share these rules. Stable IDs let car
 * clients start a selection after a restart without serializing the filters. */
internal val smartPlaylistStarters = listOf(
    SavedPlaylist("starter-new", "New and unplayed",
        SmartRules(plays = SmartPlayCount.NEVER, added = SmartDate.QUARTER, order = SmartSort.NEWEST)),
    SavedPlaylist("starter-favorites", "Favorites I’ve missed",
        SmartRules(minRating = 8, heard = SmartDate.QUARTER, before = true, order = SmartSort.RATING)),
    SavedPlaylist("starter-90s", "The ’90s",
        SmartRules(fromYear = "1990", throughYear = "1999", order = SmartSort.ARTIST)),
)

/** Local saved filters. No server tokens, artwork, song cache or snapshot of the results. */
internal class SmartPlaylistStore(private val storage: ProfileStorage, private val source: PersonalPlexSource) {
    private val scope = "${encode(source.machineIdentifier)}:${source.libraryKey}"
    private fun selected(): Boolean {
        val active = HomeProfileStore(storage).personalSource ?: return false
        return source.machineIdentifier == active.machineIdentifier && source.libraryKey == active.libraryKey &&
            source.accountToken == active.accountToken
    }

    private fun document() = storage.read(KEY)?.let { JSONObject(it) } ?: JSONObject()
    fun read(): List<SavedPlaylist> {
        if (!selected()) return emptyList()
        val rows = runCatching { document().optJSONArray(scope) }.getOrNull() ?: return emptyList()
        return (0 until rows.length()).mapNotNull { i ->
            runCatching {
                val row = rows.getJSONObject(i)
                SavedPlaylist(row.getString("id"), row.getString("name"), SmartRules.read(row.getJSONObject("rules")))
            }.getOrNull()
        }.sortedBy { it.name.lowercase() }
    }

    fun save(id: String?, name: String, rules: SmartRules): SavedPlaylist = synchronized(lock) {
        val clean = name.trim()
        require(clean.isNotBlank() && clean.length <= 80) { "Give the playlist a name of up to 80 characters." }
        rules.problem()?.let { throw IllegalArgumentException(it) }
        val lists = read()
        require(id == null || lists.any { it.id == id }) { "This playlist has been removed." }
        require(lists.none { it.id != id && it.name.equals(clean, ignoreCase = true) }) { "That playlist name is already in use." }
        val entry = SavedPlaylist(id ?: UUID.randomUUID().toString(), clean, rules)
        write(lists.filterNot { it.id == id } + entry)
        entry
    }

    fun delete(id: String) = synchronized(lock) { write(read().filterNot { it.id == id }) }

    private fun write(lists: List<SavedPlaylist>) {
        check(selected()) { "Plex library changed" }
        val rows = JSONArray(lists.map { JSONObject().put("id", it.id).put("name", it.name).put("rules", it.rules.json()) })
        storage.write(mapOf(KEY to document().put(scope, rows).toString()))
    }

    companion object {
        const val KEY = "local.smartPlaylists"
        private val lock = Any()
    }
}
