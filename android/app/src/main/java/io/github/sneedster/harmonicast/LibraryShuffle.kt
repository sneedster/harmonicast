package io.github.sneedster.harmonicast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Random

/** A permutation of Plex row positions, independent of rating, album and play count. */
internal data class ShuffleDeck(val size: Int, val seed: Long, val cursor: Int = 0) {
    fun encode() = "$size:$seed:$cursor"

    // java.util.Random has a specified sequence, including across process restarts.
    fun positions(): IntArray {
        val random = Random(seed)
        val rows = IntArray(size) { it }
        for (i in rows.lastIndex downTo 1) {
            val j = random.nextInt(i + 1)
            val temp = rows[i]
            rows[i] = rows[j]
            rows[j] = temp
        }
        return rows
    }

    companion object {
        const val KEY = "local.libraryShuffle"
        const val MAX_SIZE = 2_000_000
        fun decode(saved: String?): ShuffleDeck? = progress(saved)?.takeIf { it.cursor < it.size }
        fun progress(saved: String?): ShuffleDeck? {
            val parts = saved?.split(':', limit = 4) ?: return null
            if (parts.size != 3) return null
            val size = parts[0].toIntOrNull()?.takeIf { it in 1..MAX_SIZE } ?: return null
            val seed = parts[1].toLongOrNull() ?: return null
            val cursor = parts[2].toIntOrNull()?.takeIf { it in 0..size } ?: return null
            return ShuffleDeck(size, seed, cursor)
        }
        fun resume(saved: String?, size: Int): ShuffleDeck =
            decode(saved)?.takeIf { it.size == size } ?: ShuffleDeck(size, kotlin.random.Random.nextLong())
    }
}

internal data class ShuffleBatch(val songs: List<Song>, val deck: ShuffleDeck, val more: Boolean, val examined: Int)

// Cap the exceptional fall-back to about 100 projected pages on a typical
// server. Very large catalogues can still continue in bounded random batches.
private const val SPARSE_LIMIT = 100_000

/** Read just the pages the permutation touches, never metadata in arrival
 * order. Retain IDs, ratings and play dates for this refill only. Album art, URLs
 * and titles are discarded as soon as each projected page is checked. */
private class SparseShuffle(private val client: LocalPlexClient, private val source: PersonalPlexSource, val size: Int) {
    private class Row(val id: String, val playedAt: Long?, val rating: Double?)
    private val read = BooleanArray(size)
    private val rows = arrayOfNulls<Row>(size)

    suspend fun eligibleId(position: Int, tally: ShuffleTally): String? {
        if (!read[position]) {
            var offset = position / SHUFFLE_PAGE_SIZE * SHUFFLE_PAGE_SIZE
            while (!read[position]) {
                while (read[offset]) offset++
                val (count, _) = client.readShufflePage(source, offset, size) { index, song ->
                    rows[index] = song?.takeIf { it.streamUri != null }?.let { Row(it.id, it.lastPlayedAtMillis, it.rating) }
                    read[index] = true
                }
                offset += count
            }
        }
        val row = rows[position]
        return if (tally.exclude(row?.id, row?.playedAt, row?.rating)) null else row?.id
    }
}

/**
 * Never page sort=random. Read a deterministic order at randomly permuted offsets.
 * Small libraries fit in one response. Larger ones need no catalogue download.
 * Advance the persisted cursor only when the caller commits the queue.
 */
internal suspend fun LocalPlexClient.shuffleLibrary(
    source: PersonalPlexSource,
    saved: String?,
    count: Int,
    tally: ShuffleTally,
): ShuffleBatch = withContext(Dispatchers.Default) {
    val base = "/library/sections/${source.libraryKey}/all?type=10&sort=titleSort:asc"
    suspend fun page(offset: Int, size: Int) = serverContainer(source.baseUrl, source.token,
        "$base&X-Plex-Container-Start=$offset&X-Plex-Container-Size=$size").also {
        check(it.optInt("offset", offset) == offset) { "Plex returned a different shuffle page" }
    }
    // For rolling one-track refills the next position also tells us if the
    // library size changed. Avoid a separate count request on every skip.
    val previous = ShuffleDeck.decode(saved)
    val priorOrder = previous?.positions()
    val probe = if (previous != null && previous.size > 100) priorOrder!![previous.cursor] else 0
    val first = page(probe, if (previous != null && previous.size <= 100) previous.size else 1)
    val total = first.optInt("totalSize", if (first.optInt("size", -1) == 0) 0 else -1)
    check(total in 0..ShuffleDeck.MAX_SIZE) { "Plex did not return a valid library size" }
    val local = if (total in 2..100 && (probe != 0 || first.optJSONArray("Metadata")?.length() != total))
        page(0, total) else first
    val start = if (local === first) probe else 0
    val rows = local.optJSONArray("Metadata")
    suspend fun track(position: Int): Song? {
        val index = position - start
        val item = if (index in 0 until (rows?.length() ?: 0)) rows?.optJSONObject(index)
            else page(position, 1).also {
                check(it.optInt("totalSize", total) == total) { "The library changed during shuffle" }
            }.optJSONArray("Metadata")?.optJSONObject(0)
        return item?.takeIf { it.optString("librarySectionID", source.libraryKey) == source.libraryKey }
            ?.let { mapSong(source, it) }?.takeIf { it.streamUri != null }
    }

    val chosen = linkedMapOf<String, Song>()
    var deck = ShuffleDeck.resume(saved, total)
    var examined = 0
    var sparse: SparseShuffle? = null
    // A fully fetched small library can be checked exhaustively at no extra I/O.
    var remaining = if (rows?.length() == total) total * 2 else maxOf(32, count * 2)
    // If the end of a previous pass is entirely excluded, try a fresh pass once.
    do {
        val order = if (deck == previous && priorOrder != null) priorOrder else deck.positions()
        var cursor = deck.cursor
        while (cursor < total && chosen.size < count) {
            currentCoroutineContext().ensureActive()
            if (remaining == 0) {
                if (sparse == null) {
                    if (chosen.isNotEmpty() || total > SPARSE_LIMIT) break
                    sparse = SparseShuffle(this@shuffleLibrary, source, total)
                }
                val position = order[cursor++]
                examined++
                val id = sparse.eligibleId(position, tally) ?: continue
                val song = track(position)
                check(song == null || song.id == id) { "The library changed during shuffle" }
                if (song != null && tally.accept(song)) chosen[id] = song
                continue
            }
            val n = minOf(4, count - chosen.size, total - cursor, remaining)
            val batch = coroutineScope {
                List(n) { i -> async { track(order[cursor + i]) } }.awaitAll()
            }
            for (song in batch) if (song != null && tally.accept(song)) chosen[song.id] = song
            examined += n
            cursor += n
            remaining -= n
        }
        val restart = cursor == total && deck.cursor > 0 && chosen.isEmpty() && (remaining > 0 || total <= SPARSE_LIMIT)
        deck = if (restart) ShuffleDeck.resume(null, total) else deck.copy(cursor = cursor)
    } while (restart)
    ShuffleBatch(chosen.values.toList(), deck, deck.cursor < total, examined)
}
