package io.github.sneedster.harmonicast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Counts refer to one snapshot. Each inspected position has exactly one outcome. */
data class ShuffleReport(
    val at: Long, val days: Int, val checked: Int, val current: Int, val queued: Int,
    val local: Int, val plex: Int, val unavailable: Int, val duplicate: Int, val added: Int? = null,
    val belowMinimum: Int = 0, val minimumStep: Int = MinimumRating().step,
) {
    val eligible = checked - current - queued - local - plex - unavailable - duplicate - belowMinimum

    init {
        require(at >= 0 && days in ReplayWindow.DAY_OPTIONS)
        require(minimumStep in MinimumRating.LABELS.indices)
        require(listOf(current, queued, local, plex, unavailable, duplicate, belowMinimum).all { it in 0..checked })
        require(checked in 0..(ShuffleDeck.MAX_SIZE * 2) && eligible in 0..checked && (added == null || added in 0..eligible))
    }

    internal fun encode(): String = JSONObject().put("at", at).put("days", days).put("checked", checked)
        .put("current", current).put("queued", queued).put("local", local).put("plex", plex)
        .put("unavailable", unavailable).put("duplicate", duplicate).put("added", added)
        .put("belowMinimum", belowMinimum).put("minimumStep", minimumStep).toString()

    companion object {
        internal const val KEY = "local.lastShuffleBatch"
        internal fun read(storage: ProfileStorage): ShuffleReport? = runCatching {
            val row = JSONObject(storage.read(KEY) ?: return null)
            ShuffleReport(row.getLong("at"), row.getInt("days"), row.getInt("checked"), row.getInt("current"),
                row.getInt("queued"), row.getInt("local"), row.getInt("plex"), row.getInt("unavailable"),
                row.getInt("duplicate"), if (row.isNull("added")) null else row.getInt("added"),
                row.optInt("belowMinimum"), row.optInt("minimumStep"))
        }.getOrNull()
    }
}

internal class ShuffleTally(
    private val at: Long,
    private val days: Int,
    private val playingId: String?,
    waiting: List<Song>,
    private val localPlays: Map<String, Long>,
    private val minimum: MinimumRating = MinimumRating(),
) {
    private val queuedIds = waiting.mapTo(mutableSetOf()) { it.id }
    private val seen = HashSet<String>()
    private val cutoff = if (days > 0) at - days * ReplayWindow.DAY_MILLIS else null
    private var checked = 0
    private var current = 0
    private var queued = 0
    private var local = 0
    private var plex = 0
    private var duplicate = 0
    private var unavailable = 0
    private var belowMinimum = 0

    /** Sparse lookups can reject an ID from the projected row. A possible
     * winner is checked once more with full metadata before it is counted. */
    fun exclude(id: String?, lastPlayedAtMillis: Long?, rating: Double?): Boolean {
        when {
            id == null -> unavailable++
            id in seen -> duplicate++
            id == playingId -> current++
            id in queuedIds -> queued++
            !minimum.accepts(rating) -> belowMinimum++
            cutoff != null && (localPlays[id] ?: 0L) > cutoff -> local++
            cutoff != null && (lastPlayedAtMillis ?: 0L) > cutoff -> plex++
            else -> return false
        }
        checked++
        id?.let(seen::add)
        return true
    }

    fun accept(song: Song?): Boolean {
        val id = song?.takeIf { it.streamUri != null }?.id
        if (exclude(id, song?.lastPlayedAtMillis, song?.rating)) return false
        checked++
        seen.add(checkNotNull(id))
        return true
    }

    fun report(examined: Int = checked, added: Int? = null): ShuffleReport {
        // During ordinary picks the Plex client drops malformed rows before
        // invoking the eligibility callback. They are still positions visited.
        require(examined >= checked)
        return ShuffleReport(at, days, examined, current, queued, local, plex, unavailable + examined - checked, duplicate, added,
            belowMinimum, minimum.step)
    }
}

// Keep title, ratingKey, userRating, lastViewedAt and Media/Part.key. These are the same
// fields the real selector needs for a playable song and repeat protection.
private const val SHUFFLE_FIELDS = "&excludeElements=Image,Stream,Location,Loudness,Genre,Mood,Collection,Guid,Role,Label,Style" +
    "&excludeFields=addedAt,art,duration,grandparentArt,grandparentGuid,grandparentKey,grandparentRatingKey," +
    "grandparentThumb,grandparentTitle,guid,index,musicAnalysisVersion,parentGuid,parentIndex,parentKey," +
    "parentRatingKey,parentStudio,parentThumb,parentTitle,parentYear,ratingCount,summary,thumb,updatedAt," +
    "viewCount,lastRatedAt,skipCount,lastSkippedAt,originalTitle,year,mediaCount,mediaCountOptimized," +
    "audioChannels,audioCodec,audioProfile,bitrate,container,has64bitOffsets,hasThumbnail,file,optimizedForStreaming," +
    "protocol,hasVoiceActivity,id"

/** Use the identical metadata projection for an explicit report and for
 * the rare pass in which every quick random look-up was excluded. */
internal const val SHUFFLE_PAGE_SIZE = 1_000
internal suspend fun LocalPlexClient.readShufflePage(source: PersonalPlexSource, offset: Int, total: Int?,
    visit: (Int, Song?) -> Unit): Pair<Int, Int> = withContext(Dispatchers.IO) {
    val data = serverContainer(source.baseUrl, source.token,
        "/library/sections/${source.libraryKey}/all?type=10&sort=titleSort:asc" +
            "&X-Plex-Container-Start=$offset&X-Plex-Container-Size=$SHUFFLE_PAGE_SIZE$SHUFFLE_FIELDS")
    val size = data.getInt("totalSize")
    require(size in 0..ShuffleDeck.MAX_SIZE && (total == null || size == total))
    require(data.optInt("offset", offset) == offset && data.optString("librarySectionID", source.libraryKey) == source.libraryKey)
    val rows = data.optJSONArray("Metadata")
    val count = rows?.length() ?: 0
    require(count <= minOf(SHUFFLE_PAGE_SIZE, size - offset) && (count > 0 || size == 0))
    for (index in 0 until count) {
        val row = rows?.optJSONObject(index)
        val song = row?.takeIf { it.optString("librarySectionID", source.libraryKey) == source.libraryKey }
            ?.let { mapSong(source, it) }
        visit(offset + index, song)
    }
    count to size
}

/** An explicit, read-only metadata scan. It never advances or reseeds the live deck. */
internal suspend fun LocalPlexClient.scanForShuffle(source: PersonalPlexSource, tally: ShuffleTally,
    progress: (Int, Int) -> Unit): ShuffleReport {
    var offset = 0
    var total: Int? = null
    do {
        currentCoroutineContext().ensureActive()
        val (count, size) = readShufflePage(source, offset, total) { _, song -> tally.accept(song) }
        total = size
        offset += count
        progress(offset, size)
    } while (offset < size)
    return tally.report()
}
