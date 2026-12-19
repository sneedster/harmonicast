package io.github.sneedster.harmonicast

import java.net.URLDecoder

/**
 * Android Auto can send just a browsed ID. Include enough context to resume
 * an ordered selection without depending on metadata supplied by the car.
 * The library validates the source, membership and selected row again.
 */
internal enum class AutoCollection(val key: String, val label: String) {
    ALBUM("album", "album"), PLAYLIST("playlist", "playlist"), PLEX_SMART("plex-smart", "playlist"),
    SMART("smart", "matches");

    fun play(id: String, shuffle: Boolean = false) =
        "harmonicast:${if (shuffle) "shuffle" else "play"}-$key:${encode(id)}"

    fun from(id: String, start: PlaylistStart): String {
        require(this != SMART)
        return "${play(id)}:${start.position}:${encode(start.songId)}:${start.itemId ?: ""}"
    }

    companion object {
        private val prefixes = entries.flatMap { kind -> listOf(false, true).map { shuffle ->
            kind.play("", shuffle) to (kind to shuffle)
        } }.toMap()

        fun handles(id: String) = prefixes.keys.any(id::startsWith)

        fun parse(id: String): AutoSelection {
            val prefix = prefixes.keys.first { id.startsWith(it) }
            val (kind, shuffle) = prefixes.getValue(prefix)
            val data = id.removePrefix(prefix).split(':')
            val target = URLDecoder.decode(data.first(), "UTF-8")
            require(target.isNotEmpty())
            val start = if (data.size == 1) null else {
                require(data.size == 4 && kind != SMART && !shuffle)
                val position = data[1].toInt().also { require(it >= 0) }
                val songId = URLDecoder.decode(data[2], "UTF-8").also { require(it.isNotBlank()) }
                val itemId = data[3].takeIf(String::isNotEmpty)?.toLong()?.also { require(it > 0) }
                PlaylistStart(position, songId, itemId)
            }
            return AutoSelection(kind, target, shuffle, start)
        }
    }
}

internal data class AutoSelection(val kind: AutoCollection, val id: String, val shuffle: Boolean, val start: PlaylistStart?) {
    suspend fun enqueue(active: HarmonicastCore, saved: () -> List<SavedPlaylist>, current: () -> Boolean): Int {
        check(current()) { "Plex library changed" }
        return when (kind) {
            AutoCollection.ALBUM -> {
                val album = active.library.albumTracks(id).albumSelection(id, shuffle)
                check(current()) { "Plex library changed" }
                if (start != null) check(album.getOrNull(start.position)?.id == start.songId) { "Album changed" }
                val selected = album.drop(start?.position ?: 0)
                if (selected.isNotEmpty()) active.queue.startSelection(selected)
                selected.size
            }
            AutoCollection.PLAYLIST, AutoCollection.PLEX_SMART -> active.queue.loadPlaylist(id,
                if (shuffle) PlaylistAction.SHUFFLE else PlaylistAction.PLAY, start, smart = kind == AutoCollection.PLEX_SMART)
            AutoCollection.SMART -> {
                val list = requireNotNull(saved().firstOrNull { it.id == id }) { "Playlist no longer available" }
                active.queue.startSmart(list.rules, shuffle)
            }
        }
    }
}
