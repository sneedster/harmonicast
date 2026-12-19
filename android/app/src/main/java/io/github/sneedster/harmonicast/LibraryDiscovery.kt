package io.github.sneedster.harmonicast

import kotlin.random.Random

/** Captured at selection time so a later change of mix cannot rewrite the explanation. */
enum class SongOrigin(internal val generated: Boolean = true) {
    SHUFFLE, STANDARD, FORGOTTEN, UNDERPLAYED, UNPLAYED,
    ARTIST_MIX, JOURNEY, SONIC_RADIO, DETOUR, SMART_PLAYLIST,
    ALBUM_MIX, ALBUM_SHUFFLE, DOWNLOADS(false), DOWNLOAD_SHUFFLE, PLAYLIST_SHUFFLE, JOURNEY_ENDPOINT(false),
}

data class ArtistMix(val tracks: List<Song>, val unavailable: List<String> = emptyList())

/** Draw from each whole catalogue, then distribute scarce artists across the
 * run instead of playing all their songs up front. A compilation copy cannot
 * claim a second slot for the same recording. */
internal fun buildArtistMix(
    catalogues: List<Pair<String, List<Song>>>,
    count: Int,
    random: Random = Random.Default,
    limitPerSelection: Int? = null,
    origin: SongOrigin = SongOrigin.ARTIST_MIX,
): ArtistMix {
    require(count in 1..200)
    val ids = mutableSetOf<String>()
    val recordings = mutableSetOf<Pair<String, String>>()
    require(limitPerSelection == null || limitPerSelection in 1..200)
    val choices = MutableList(catalogues.size) { emptyList<Song>() }
    // When a recording appears on a compilation and a tiny single, give
    // the scarce pool first choice. Do not reserve tracks beyond the cap.
    for (lane in catalogues.indices.sortedBy { catalogues[it].second.size }) {
        choices[lane] = catalogues[lane].second.filter { it.streamUri != null }.shuffled(random).asSequence()
            .filter { song -> ids.add(song.id) && radioIdentity(song)?.let(recordings::add) != false }
            .take(minOf(count, limitPerSelection ?: count)).toList()
    }
    val missing = catalogues.indices.filter { choices[it].isEmpty() }.map { catalogues[it].first }
    val counts = IntArray(choices.size)
    var left = count
    while (left > 0) {
        val available = choices.indices.filter { counts[it] < choices[it].size }.shuffled(random)
        if (available.isEmpty()) break
        for (lane in available.take(left)) { counts[lane]++; left-- }
    }
    val slots = counts.indices.shuffled(random).flatMap { lane ->
        val amount = counts[lane]
        choices[lane].take(amount).mapIndexed { index, song ->
            ((index + 0.5) / amount) to song.copy(isManual = true, isRadio = false,
                isPlaylistTrack = true, origin = origin)
        }
    }
    return ArtistMix(slots.sortedBy { it.first }.map { it.second }, missing)
}

internal const val SONIC_RADIO_EMPTY = "No fresh sonic matches. Try another song or check Plex sonic analysis."

internal fun sonicRadioBatch(seed: Song, excluded: List<Song>, candidates: List<Song>): List<Song> {
    val remaining = distinctRadioTracks(seed, excluded, candidates.filter { it.streamUri != null }).toMutableList()
    val albums = (excluded + seed).mapTo(mutableSetOf(), ::albumKey)
    val selected = mutableListOf<Song>()
    var lastArtist = normalizeRadioTag(seed.artist)
    // Keep each choice close to the seed, with space between repeats of an
    // album or performer when another close match is available.
    while (remaining.isNotEmpty() && selected.size < 20) {
        val window = remaining.take(16)
        val varied = window.filter { normalizeRadioTag(it.artist) != lastArtist }.ifEmpty { window }
        val next = varied.firstOrNull { albumKey(it) !in albums } ?: varied.first()
        remaining.remove(next)
        selected += next.copy(isManual = false, isRadio = true, origin = SongOrigin.SONIC_RADIO)
        albums += albumKey(next)
        lastArtist = normalizeRadioTag(next.artist)
    }
    return selected
}
