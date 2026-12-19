package io.github.sneedster.harmonicast

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

internal object QueueTransactions { val mutex = Mutex() }

/** A prediction is never a reservation. New requests can still take its place. */
internal data class PreparedTrack(
    val expected: Song,
    val song: Song,
    val epoch: String?,
    val occurrence: String?,
    val replayDays: Int,
)

internal fun notifyLocalArtworkChanged() = LocalCoreEvents.publish(CoreEvent.CHANGED)
internal fun notifyAutomaticSelectionChanged() = LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)

private object LocalCoreEvents {
    val ratingMutex = Mutex()
    val listeners = CopyOnWriteArrayList<(CoreEvent) -> Unit>()
    fun publish(event: CoreEvent) = listeners.forEach { it(event) }
}

/** Personal-mode authority backed by Android app storage and the selected Plex server. */
class LocalHarmonicastCore(
    private val configuredSource: PersonalPlexSource?,
    private val storage: ProfileStorage,
    private val plex: LocalPlexClient = LocalPlexClient(storage),
    private val offline: OfflineStore? = null,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : HarmonicastCore {
    private val smartOrders = (storage as? SharedPreferencesProfileStorage)?.smartOrders ?: SmartOrderStore(null)
    private val replayWindow = ReplayWindow(storage)
    private val minimumRating get() = MinimumRating.read(storage)
    private val recentPlays = RecentTrackPlays(storage)
    private fun sourceStillSelected(): Boolean {
        if (storage.read("home.mode") == null) return true
        val selected = HomeProfileStore(storage).personalSource ?: return false
        return configuredSource?.let { it.machineIdentifier == selected.machineIdentifier && it.libraryKey == selected.libraryKey && it.accountToken == selected.accountToken } == true
    }
    private val source: PersonalPlexSource get() = checkNotNull(configuredSource) { "Sign in with Plex first" }
    override fun observe(onEvent: (CoreEvent) -> Unit, onDisconnected: () -> Unit): CoreSubscription {
        LocalCoreEvents.listeners += onEvent
        return CoreSubscription { LocalCoreEvents.listeners -= onEvent }
    }

    override val library: MusicLibrary = object : MusicLibrary {
        override suspend fun randomTracks(limit: Int) = plex.discoverySample(source, limit)
        override suspend fun recentTracks() = plex.discoveryRecentTracks(source)
        override suspend fun recentlyPlayedTracks(limit: Int): List<Song> {
            val local = recentPlays.snapshot(nowMillis())
            val cached = offline?.availableSongs(source).orEmpty().filter { (local[it.id] ?: 0) > 0 }
            val remote = try { plex.recentlyPlayedTracks(source, limit) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { if (cached.isEmpty()) throw e else emptyList() }
            return (remote + cached).distinctBy { it.id }
                .sortedByDescending { maxOf(it.lastPlayedAtMillis ?: 0, local[it.id] ?: 0) }.take(limit.coerceIn(1, 40))
        }
        override suspend fun mixPreview(mode: MixDiscovery): List<Song> {
            val now = nowMillis()
            val cutoff = replayWindow.cutoff(now)
            val local = recentPlays.snapshot(now)
            val minimum = minimumRating
            fun eligible(song: Song) = minimum.accepts(song.rating) && eligibleForAutomaticMix(song, cutoff, local)
            val candidates = if (mode == MixDiscovery.SHUFFLE) {
                plex.random(source, 12).filter(::eligible)
            } else if (mode == MixDiscovery.STANDARD) {
                val pools = plex.jukeboxPools(source, 12, minimum, ::eligible)
                chooseJukeboxTracks(pools, 12, storage.read("local.ratedTrackShare")?.toIntOrNull()?.coerceIn(0, 10) ?: 8,
                    0, MusicTuningStore(storage).read(), minimum = minimum).songs
            } else plex.rediscoveryTracks(source, mode) {
                eligible(it) && rediscoveryEligible(it, mode, now, local)
            }
            fun covers(tracks: List<Song>) = tracks.filter { it.artworkUri != null }.distinctBy {
                if (it.album.isNotBlank()) "${it.albumArtist}\u0000${it.album}\u0000${it.year}" else it.artworkUri
            }.take(4)
            val artwork = covers(candidates)
            return if (artwork.isEmpty() && mode == MixDiscovery.FORGOTTEN)
                covers(plex.favoriteArtworkTracks(source).filter { minimum.accepts(it.rating) }) else artwork
        }
        override suspend fun letterIndex(kind: BrowseKind) = plex.letterIndex(source, kind)
        override suspend fun browse(kind: BrowseKind, order: BrowseOrder, offset: Int, parent: String?, query: String) = plex.browse(source, kind, order, offset, parent, query)
        override suspend fun albumTracks(id: String) = plex.albumTracks(source, id)
        override suspend fun searchPage(query: String, offset: Int, limit: Int) = plex.searchPage(source, query, offset, limit)
        override suspend fun findTracks(query: String, offset: Int) = plex.findTracks(source, query, offset)
        override suspend fun search(query: String) = plex.search(source, query)
        override suspend fun searchForBrowsing(query: String) = plex.search(source, query, expandAlbums = false, expandArtists = false)
        override suspend fun track(id: String): Song? {
            val cached = if (sourceStillSelected()) offline?.song(source, id) else null
            if (storage.read("local.offlinePlayback") == "true" || offline?.connected() == false) cached?.let { return it }
            return try { plex.track(source, id) }
                catch (e: java.io.IOException) { cached ?: throw e }
        }
        override suspend fun artistMix(artists: List<LibraryEntry>, count: Int, includeRecent: Boolean, perArtist: Int?) =
            mixSelections(artists, BrowseKind.ARTISTS, count, includeRecent, perArtist)
        override suspend fun albumMix(albums: List<LibraryEntry>, count: Int, includeRecent: Boolean, perAlbum: Int?) =
            mixSelections(albums, BrowseKind.ALBUMS, count, includeRecent, perAlbum)

        private suspend fun mixSelections(entries: List<LibraryEntry>, kind: BrowseKind, count: Int, includeRecent: Boolean,
            limit: Int?): ArtistMix {
            val selected = entries.distinctBy { it.id }
            require(selected.size in 2..8 && count in 1..200 && selected.all { it.kind == kind }) { "Choose 2 to 8 ${kind.label.lowercase()}" }
            require(limit == null || limit in 1..200)
            check(sourceStillSelected()) { "Plex library changed" }
            val slots = Semaphore(3)
            return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val catalogues = selected.map { entry ->
                    async { slots.withPermit {
                        entry.title to if (kind == BrowseKind.ARTISTS) plex.artistTracks(source, entry)
                            else plex.albumTracks(source, entry.id)
                    } }
                }.awaitAll()
                check(sourceStillSelected()) { "Plex library changed" }
                val now = nowMillis()
                val minimum = minimumRating
                val cutoff = if (includeRecent) null else replayWindow.cutoff(now)
                val local = recentPlays.snapshot(now)
                val waiting = (queue.songs().filter { it.isIndividualRequest } +
                    listOfNotNull(playback.snapshot().nowPlaying.song)).mapTo(mutableSetOf()) { it.id }
                buildArtistMix(catalogues.map { (name, songs) ->
                    name to songs.filter { it.id !in waiting && minimum.accepts(it.rating) && eligibleForAutomaticMix(it, cutoff, local) }
                }, count, limitPerSelection = limit, origin = if (kind == BrowseKind.ARTISTS) SongOrigin.ARTIST_MIX else SongOrigin.ALBUM_MIX)
            }
        }
        override suspend fun sonicJourney(from: Song, to: Song): List<Song> {
            check(sourceStillSelected()) { "Plex library changed" }
            val path = plex.sonicJourney(source, from, to)
            check(sourceStillSelected()) { "Plex library changed" }
            val minimum = minimumRating
            return path.mapIndexedNotNull { index, song ->
                if (index == 0 || index == path.lastIndex) song.copy(origin = SongOrigin.JOURNEY_ENDPOINT)
                else song.takeIf { minimum.accepts(it.rating) }
            }
        }
        override suspend fun artist(query: String) = plex.artist(source, query)
        override suspend fun discovery(song: Song) = plex.discovery(source, song)
        override suspend fun scanShuffle(progress: (Int, Int) -> Unit): ShuffleReport {
            check(sourceStillSelected() && !NearbyGuestParticipation.active) { "Plex library changed" }
            val now = nowMillis()
            val tally = ShuffleTally(now, replayWindow.days, playback.snapshot().nowPlaying.song?.id,
                queue.songs(), recentPlays.snapshot(now), minimumRating)
            return plex.scanForShuffle(source, tally) { checked, total ->
                check(sourceStillSelected() && !NearbyGuestParticipation.active) { "Plex library changed" }
                progress(checked, total)
            }
        }
        override suspend fun smartPage(rules: SmartRules, offset: Int): TrackSearchPage {
            check(sourceStillSelected()) { "Plex library changed" }
            return plex.smartPage(source, rules, offset).also { check(sourceStillSelected()) { "Plex library changed" } }
        }
        override suspend fun smartTags(tag: SmartTag): List<LibraryTag> {
            check(sourceStillSelected()) { "Plex library changed" }
            return plex.smartTags(source, tag).also { check(sourceStillSelected()) { "Plex library changed" } }
        }
        override suspend fun playlists() = plex.playlists(source)
        override suspend fun playlistTracks(id: String) = plex.playlistTracks(source, id)
        override suspend fun playlistPage(id: String, offset: Int) = plex.playlistPage(source, id, offset)
        override suspend fun editPlaylist(action: PlaylistEdit): String? {
            check(sourceStillSelected()) { "Plex library changed" }
            return plex.editPlaylist(source, action)
        }
        override fun streamUrl(song: Song) = offline?.uri(source, song.id) ?: currentSourceUrl(song, song.streamUri)
            ?: throw IllegalStateException("Plex track needs fresh playback metadata")
        override fun artworkUrl(song: Song) = (if (configuredSource != null && sourceStillSelected()) offline?.artworkUri(source, song.id) else null)
            ?: currentSourceUrl(song, song.artworkUri)
    }

    // Per playback core, cleared on profile reload. Retain only the edges and gains.
    private val transitionCache = object : LinkedHashMap<Pair<String, Boolean>, TrackSound>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, Boolean>, TrackSound>) = size > 16
    }

    internal suspend fun soundFor(song: Song, includeEdges: Boolean): TrackSound? {
        if (!sourceStillSelected() || configuredSource == null) return null
        val key = song.id to includeEdges
        synchronized(transitionCache) { transitionCache[key]?.let { return it } }
        if (storage.read("local.offlinePlayback") == "true" || offline?.connected() == false) return null
        val sound = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            plex.trackSound(source, song.id, includeEdges)
        } ?: return null
        if (!sourceStillSelected()) return null
        synchronized(transitionCache) { transitionCache[key] = sound }
        return sound
    }

    // Persisted queue/playback metadata may still contain a previous local endpoint.
    private fun currentSourceUrl(song: Song, value: String?): String? {
        val source = configuredSource ?: return value
        if (value == null || !song.id.startsWith("plex:${java.net.URLEncoder.encode(source.machineIdentifier, "UTF-8")}:")) return value
        val base = source.baseUrl.toHttpUrlOrNull() ?: return value
        if (value.startsWith("/library/metadata/") && '?' !in value && '#' !in value)
            return base.resolve(value)?.newBuilder()?.setQueryParameter("X-Plex-Token", source.token)?.build()?.toString()
        val original = value.toHttpUrlOrNull() ?: return value
        return original.newBuilder().scheme(base.scheme).host(base.host).port(base.port)
            .setQueryParameter("X-Plex-Token", source.token).build().toString()
    }

    internal fun mixEpoch() = storage.read("local.mixEpoch")
    private fun headOccurrence() = storage.read("local.queueHead")
    private fun currentHead(expected: Song, epoch: String?, occurrence: String?) =
        sourceStillSelected() && epoch == mixEpoch() && occurrence == headOccurrence() &&
            readSongs("local.queue").firstOrNull() == expected &&
            PlaylistPages.read(storage).dueBefore(expected) == null

    private fun removeHead(tracks: List<Song>) {
        storage.write(mapOf(
            "local.queue" to readQueue().encode(tracks.drop(1)),
            SmartOrderStore.ORDER to PlaylistPages.read(storage).remove(tracks, 0).encode(),
            "local.queueHead" to java.util.UUID.randomUUID().toString(),
            ReplayWindow.STATUS_KEY to "",
        ))
    }

    internal fun stillNext(prepared: PreparedTrack): Boolean {
        if (!currentHead(prepared.expected, prepared.epoch, prepared.occurrence)) return false
        if (!minimumRating.allowsQueued(prepared.song)) return false
        if (prepared.expected.isManual || prepared.expected.isRadio) return true
        val now = nowMillis()
        return prepared.replayDays == replayWindow.days &&
            eligibleForAutomaticMix(prepared.song, replayWindow.cutoff(now), recentPlays.snapshot(now))
    }

    /** Called synchronously at the actual audio boundary. If another edit owns
     * the lock, fall back to normal transport instead of guessing or blocking. */
    internal fun consumePrepared(prepared: PreparedTrack): Boolean {
        if (!QueueTransactions.mutex.tryLock()) return false
        try {
            if (!stillNext(prepared)) return false
            removeHead(readSongs("local.queue"))
        } finally { QueueTransactions.mutex.unlock() }
        LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)
        return true
    }

    /**
     * A foreground Next can be waiting on a distant Plex server when a ready
     * request arrives. Signal only when this caller's queue actually changes.
     * An edit to the tail must not restart an in-flight metadata fetch.
     */
    private suspend fun <T> whileCurrent(
        current: () -> Boolean,
        fetch: suspend () -> T,
    ): Result<T>? = kotlinx.coroutines.supervisorScope {
        val change = kotlinx.coroutines.CompletableDeferred<Unit>()
        val subscription = observe({ event ->
            if (event == CoreEvent.QUEUE_CHANGED && !current()) change.complete(Unit)
        }, {})
        try {
            if (!current()) return@supervisorScope null
            val task = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { fetch() }
            kotlinx.coroutines.selects.select<Result<T>?> {
                change.onAwait {
                    task.cancel()
                    null
                }
                task.onAwait { Result.success(it) }
            }
        } finally { subscription.close() }
    }

    internal suspend fun refillForPlayback(epoch: String?) {
        val pending = PlaylistPages.read(storage).due
        whileCurrent({
            val head = readSongs("local.queue").firstOrNull()
            sourceStillSelected() && epoch == mixEpoch() && if (pending != null)
                PlaylistPages.read(storage).dueBefore(head) == pending else head == null
        }) { queue.enableAutomaticPlayback() }
    }

    private suspend fun resolveQueuedSong(candidate: Song, cutoff: Long?, automatic: Boolean,
        cached: Song?, requirePlayable: Boolean): Song? {
        if (automatic && cutoff != null && !eligibleForAutomaticMix(candidate, cutoff, recentPlays.snapshot(nowMillis()))) return null
        if (cached != null) return candidate.copy(artist = cached.artist, albumArtist = cached.albumArtist)
        val fresh = automatic && cutoff != null
        val missing = requirePlayable && candidate.streamUri.isNullOrBlank()
        if (!fresh && !missing) return library.refreshLegacyArtist(candidate)
        // A removed Plex item must not wedge the entire queue. Authentication
        // failures, timeouts and broken connections leave it intact for retry.
        val track = try { library.track(candidate.id) }
            catch (e: PlexRequestFailure) { if (e.status == 404 || e.status == 410) null else throw e }
        if (track == null || track.id != candidate.id || requirePlayable && track.streamUri.isNullOrBlank()) return null
        return track.copy(isManual = candidate.isManual, isRadio = candidate.isRadio, isPlaylistTrack = candidate.isPlaylistTrack,
            addedByEmail = candidate.addedByEmail, albumSequenceId = candidate.albumSequenceId, origin = candidate.origin)
    }

    /** Resolve playback eligibility outside the writer lock. Only stale automatic
     * candidates are pruned during preview. Valid songs stay visible and editable. */
    internal suspend fun prepareNext(consume: Boolean = false, requirePlayable: Boolean = false): PreparedTrack? {
        val epoch = mixEpoch()
        var removedAutomatic = false
        while (sourceStillSelected() && epoch == mixEpoch()) {
            currentCoroutineContext().ensureActive()
            val occurrence = headOccurrence()
            val head = readSongs("local.queue").firstOrNull()
            if (PlaylistPages.read(storage).dueBefore(head) != null) {
                refillForPlayback(epoch)
                continue
            }
            val candidate = head ?: run {
                if (removedAutomatic) {
                    storage.write(mapOf(ReplayWindow.STATUS_KEY to ReplayWindow.EMPTY_MESSAGE))
                    LocalCoreEvents.publish(CoreEvent.CHANGED)
                }
                return null
            }
            val days = replayWindow.days
            val cutoff = replayWindow.cutoff(nowMillis())
            val automatic = !candidate.isManual && !candidate.isRadio
            val minimum = minimumRating
            val blocked = !minimum.allowsQueued(candidate)
            val cached = if (blocked) null else offline?.song(source, candidate.id)
            val needsLookup = cached == null && (automatic && cutoff != null || candidate.albumArtist == null ||
                requirePlayable && candidate.streamUri.isNullOrBlank())
            var selected: Song? = if (blocked) null else if (needsLookup) {
                val result = whileCurrent({ currentHead(candidate, epoch, occurrence) }) {
                    resolveQueuedSong(candidate, cutoff, automatic, null, requirePlayable)
                } ?: continue
                result.getOrThrow()
            } else resolveQueuedSong(candidate, cutoff, automatic, cached, requirePlayable)
            currentCoroutineContext().ensureActive()
            val changed = QueueTransactions.mutex.withLock {
                if (!currentHead(candidate, epoch, occurrence)) return@withLock true
                if (candidate.isAutomaticPick && minimum != minimumRating) return@withLock true
                // Recheck fresh metadata, including when repeat protection is off.
                selected = selected?.takeIf(minimum::allowsQueued)
                if (automatic && days == 0 && replayWindow.days != 0) return@withLock true
                if (automatic) selected = selected?.takeIf {
                    eligibleForAutomaticMix(it, replayWindow.cutoff(nowMillis()), recentPlays.snapshot(nowMillis()))
                }
                if (selected == null || consume) removeHead(readSongs("local.queue"))
                false
            }
            if (changed) continue
            if (selected == null || consume) LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)
            selected?.let { return PreparedTrack(candidate, it, epoch, occurrence, replayWindow.days) }
            if (candidate.isAutomaticPick) removedAutomatic = true
        }
        return null
    }

    override val queue: MusicQueue = object : MusicQueue {
        override suspend fun songs() = readQueue().songs
        override suspend fun view() = readQueue()
        override suspend fun dequeue(): QueueSelection {
            val selected = prepareNext(consume = true) ?: return QueueSelection(null)
            return QueueSelection(selected.song, selected.expected.isManual)
        }
        /** All three request paths re-order the same lanes. Keep the visible
         * order, continuation priority and acquisition receipt in one write. */
        private fun insertRequest(current: List<Song>, song: Song, fulfilled: JSONArray? = null) {
            val updated = fairManualQueue(current + song.asRequest())
            val pages = PlaylistPages.read(storage)
            val prioritized = pages.requestsFirst()
            storage.write(buildMap {
                put("local.queue", readQueue().encode(updated))
                if (prioritized !== pages) put(SmartOrderStore.ORDER, prioritized.encode())
                if (fulfilled != null) put("acquisition.fulfilled", fulfilled.toString())
            })
            LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)
        }

        override suspend fun add(song: Song) = QueueTransactions.mutex.withLock {
            check(sourceStillSelected()) { "Plex library changed" }
            insertRequest(songs(), song)
        }
        override suspend fun addGuest(song: Song, pending: () -> Int) = QueueTransactions.mutex.withLock {
            check(sourceStillSelected()) { "Plex library changed" }
            val current = songs()
            if (current.count { it.isManual && it.addedByEmail == song.addedByEmail } + pending() >= 5)
                throw AcquisitionFailure(429, "You already have 5 songs queued or being acquired")
            insertRequest(current, song)
        }
        override suspend fun addOnce(requestId: String, song: Song) = QueueTransactions.mutex.withLock {
            check(sourceStillSelected()) { "Plex library changed" }
            val fulfilled = JSONArray(storage.read("acquisition.fulfilled") ?: "[]")
            if ((0 until fulfilled.length()).any { fulfilled.getString(it) == requestId }) return@withLock
            insertRequest(songs(), song, fulfilled.put(requestId))
        }
        override suspend fun addAll(songs: List<Song>, next: Boolean) = QueueTransactions.mutex.withLock {
            val current = songs()
            if (songs.isEmpty() || !sourceStillSelected()) return@withLock
            // Explicit additions belong ahead of prefetched music. Preserve Play next
            // and the original order (including duplicates) within each collection.
            insertCollection(current, songs, next)
        }
        override suspend fun remove(id: String) {
            val current = songs()
            val index = current.indexOfFirst { it.id == id }
            if (index >= 0) removeAt(index, current[index])
        }
        override suspend fun removeAt(index: Int, expected: Song, rowId: String?): Boolean = QueueTransactions.mutex.withLock {
            val current = readQueue()
            val target = if (rowId == null) index else current.indexOfRow(rowId) ?: return@withLock false
            if (!sourceStillSelected() || current.songs.getOrNull(target) != expected) return@withLock false
            writeSongs("local.queue", current.songs.toMutableList().apply { removeAt(target) }, newHead = target == 0,
                pages = PlaylistPages.read(storage).remove(current.songs, target))
            LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)
            true
        }
        override suspend fun startSelection(songs: List<Song>, continueFromId: String?) = QueueTransactions.mutex.withLock {
            require(songs.isNotEmpty() && songs.all { it.streamUri != null }) { "Choose a playable selection" }
            check(sourceStillSelected()) { "Plex library changed" }
            if (continueFromId != null) {
                check(playback.snapshot().nowPlaying.song?.id == continueFromId) { "The song changed. Start the journey again." }
            }
            val requests = songs().filter { it.isIndividualRequest }
            val minimum = minimumRating
            val tracks = songs.map { it.copy(isManual = true, isRadio = false, isPlaylistTrack = true) }
                .filter(minimum::allowsQueued)
            check(tracks.isNotEmpty()) { ReplayWindow.EMPTY_MESSAGE }
            resetQueue(if (continueFromId == null) tracks.take(1) + requests + tracks.drop(1) else requests + tracks)
        }
        override suspend fun connectNext(destinationRow: String, path: List<Song>): Boolean = QueueTransactions.mutex.withLock {
            if (!sourceStillSelected() || configuredSource == null || NearbyGuestParticipation.active ||
                storage.read("local.offlinePlayback") == "true" || PlaylistPages.read(storage).due != null) return@withLock false
            val view = readQueue()
            val target = view.journeyAfter(playback.snapshot().nowPlaying.song) ?: return@withLock false
            // Reject stale previews in full. A guest request, a new head, or
            // another edit could otherwise change the order after confirmation.
            if (target.rowId != destinationRow || path.size < 3 || target.preview(path, view.songs) != path)
                return@withLock false
            val prefix = "plex:${encode(source.machineIdentifier)}:"
            if (path.any { !it.id.startsWith(prefix) || it.id.removePrefix(prefix).toLongOrNull() == null }) return@withLock false
            val songs = path.subList(1, path.lastIndex).map {
                it.copy(isManual = true, isPlaylistTrack = true, isRadio = false, albumSequenceId = null, origin = SongOrigin.JOURNEY)
            }
            if (!songs.all(minimumRating::allowsQueued)) return@withLock false
            insertCollection(view.songs, songs, next = true)
            true
        }

        override suspend fun startSmart(rules: SmartRules, shuffle: Boolean, fromId: String?,
            progress: (Int, Int) -> Unit): Int {
            require(fromId == null || !shuffle)
            val epoch = mixEpoch()
            check(sourceStillSelected()) { "Plex library changed" }
            val minimum = minimumRating
            val ids = plex.smartKeys(source, rules, shuffle, minimum, fromId) { loaded, total ->
                check(sourceStillSelected() && epoch == mixEpoch()) { "Player changed" }
                progress(loaded, total)
            }
            // A live rule (for example Unplayed) can shrink between preview
            // and a tap. Locate the requested ID in the fresh result instead
            // of trusting the old row number or falling back to track one.
            val order = if (fromId == null) ids else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val key = fromId.substringAfterLast(':').toLongOrNull()
                val index = if (key != null && fromId == "plex:${encode(source.machineIdentifier)}:$key") ids.indexOf(key) else -1
                if (index < 0) throw PlaylistChanged()
                ids.subList(index, ids.size)
            }
            return installOrder(order, epoch, PlaylistAction.PLAY, smart = true, expectedFirstId = fromId,
                minimum = minimum, finite = true)
        }

        override suspend fun loadPlaylist(id: String, action: PlaylistAction, start: PlaylistStart?, smart: Boolean,
            progress: (Int, Int) -> Unit): Int {
            require(start == null || action == PlaylistAction.PLAY)
            val epoch = mixEpoch()
            check(sourceStillSelected()) { "Plex library changed" }
            val shuffle = action == PlaylistAction.SHUFFLE
            val minimum = if (smart || shuffle) minimumRating else MinimumRating.OFF
            val ids = plex.playlistOrder(source, id, shuffle, start, minimum) { loaded, total ->
                check(sourceStillSelected() && epoch == mixEpoch()) { "Player changed" }
                progress(loaded, total)
            }
            return installOrder(ids, epoch, action, smart, start?.songId, minimum)
        }

        private suspend fun installOrder(ids: List<Long>, epoch: String?, action: PlaylistAction, smart: Boolean,
            expectedFirstId: String?, minimum: MinimumRating, finite: Boolean = false): Int {
            val shuffled = action == PlaylistAction.SHUFFLE
            val origin = playlistOrigin(smart, shuffled)
            if (ids.isEmpty() && expectedFirstId != null) throw PlaylistChanged()
            if (ids.isEmpty()) return 0
            var created: String? = null
            try {
                val order = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    smartOrders.create(ids).also { created = it }
                }
                val first = plex.smartBatch(source, smartOrders, order, 0, ids.size, origin, minimum, expectedFirstId)
                if (expectedFirstId != null && first.songs.firstOrNull()?.id != expectedFirstId) throw PlaylistChanged()
                if (first.songs.isEmpty()) return 0
                val more = if (first.finished) null else PlaylistPageCursor(order, first.cursor, ids.size, 0, smart,
                    beforeRequests = action == PlaylistAction.NEXT, shuffled = shuffled)
                currentCoroutineContext().ensureActive()
                QueueTransactions.mutex.withLock {
                    check(sourceStillSelected() && epoch == mixEpoch()) { "Player changed" }
                    check(origin == null || minimum == minimumRating) { "Minimum rating changed. Start the playlist again." }
                    val current = songs()
                    if (action == PlaylistAction.PLAY || action == PlaylistAction.SHUFFLE) {
                        val requests = current.filter { it.isIndividualRequest }
                        val pages = PlaylistPages(finite = finite).insert(true, first.songs.size, 0, more)
                        resetQueue(first.songs.take(1) + requests + first.songs.drop(1), pages = pages)
                    } else {
                        insertCollection(current, first.songs, action == PlaylistAction.NEXT, more)
                    }
                }
                return first.songs.size + ids.size - first.cursor
            } finally {
                if (created !in PlaylistPages.files(storage.read(SmartOrderStore.ORDER))) smartOrders.discard(created)
            }
        }

        private fun insertCollection(current: List<Song>, tracks: List<Song>, next: Boolean, more: PlaylistPageCursor? = null) {
            val position = when {
                next -> 0
                tracks.all { it.isManual } -> current.indexOfFirst { !it.isManual }.takeIf { it >= 0 } ?: current.size
                else -> current.size
            }
            val pages = PlaylistPages.read(storage).insert(next, tracks.count { it.inCollection },
                current.count { it.inCollection }, more)
            writeSongs("local.queue", current.toMutableList().apply { addAll(position, tracks) },
                newHead = position == 0, pages = pages)
            LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)
        }

        private val smartRefill = Mutex()
        override suspend fun prefetchPlaylist(ahead: Int) {
            val epoch = mixEpoch()
            val pages = PlaylistPages.read(storage)
            val next = pages.segments.firstOrNull() ?: return
            if (pages.boundary(songs(), next) <= ahead) refillPage(epoch, pages, early = true)
        }

        private suspend fun refillPage(epoch: String?, pages: PlaylistPages, early: Boolean = false) = smartRefill.withLock {
            val next = pages.segments.firstOrNull() ?: return@withLock
            if (!sourceStillSelected() || epoch != mixEpoch() || pages != PlaylistPages.read(storage)) return@withLock
            if (!early && pages.dueBefore(songs().firstOrNull()) == null) return@withLock
            val minimum = minimumRating
            val batch = try {
                plex.smartBatch(source, smartOrders, next.order, next.cursor, next.count, next.origin, minimum)
            } catch (_: MissingPlaylistOrder) {
                // Only a permanently missing or damaged local snapshot is
                // retired. A server outage leaves all positions retryable.
                QueueTransactions.mutex.withLock {
                    if (sourceStillSelected() && epoch == mixEpoch() && pages == PlaylistPages.read(storage)) {
                        val kept = pages.copy(segments = pages.segments.drop(1), finite = true, incomplete = true)
                        storage.write(mapOf(SmartOrderStore.ORDER to kept.encode()))
                        LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)
                    }
                }
                return@withLock
            }
            currentCoroutineContext().ensureActive()
            QueueTransactions.mutex.withLock commit@{
                if (!sourceStillSelected() || epoch != mixEpoch() || pages != PlaylistPages.read(storage)) return@commit
                if (next.origin != null && minimum != minimumRating) return@commit
                // A guest can request a song during the fetch. Keep it ahead of this page.
                val waiting = songs()
                val pos = pages.boundary(waiting, next)
                writeSongs("local.queue", waiting.toMutableList().apply { addAll(pos, batch.songs) },
                    newHead = pos == 0 && batch.songs.isNotEmpty(), pages = pages.advance(batch))
                LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)
            }
        }

        override suspend fun resetAutomaticTail(mode: MixDiscovery?) = QueueTransactions.mutex.withLock {
            resetQueue(songs().filter { it.isIndividualRequest }, mode = mode)
        }
        override suspend fun clear() = replace(emptyList())
        override suspend fun replace(songs: List<Song>, offline: Boolean) = QueueTransactions.mutex.withLock {
            val tracks = songs.filter(minimumRating::allowsQueued)
            check(songs.isEmpty() || tracks.isNotEmpty()) { ReplayWindow.EMPTY_MESSAGE }
            resetQueue(tracks, offline)
        }
        private fun resetQueue(tracks: List<Song>, offline: Boolean = false, mode: MixDiscovery? = null,
            pages: PlaylistPages = PlaylistPages()) {
            if (!sourceStillSelected()) return
            // One commit so a refill or a guest request never sees an intermediate empty queue.
            storage.write(buildMap {
                put("local.mixEpoch", java.util.UUID.randomUUID().toString())
                put("local.queue", readQueue().encode(tracks))
                put(SmartOrderStore.ORDER, pages.encode())
                put("local.radioActive", "false")
                put("local.sonicRadio", "false")
                put("local.radioSeed", "")
                put("local.radioReturnSeed", "")
                put("local.radioRecent", "[]")
                put("local.offlinePlayback", offline.toString())
                put(ReplayWindow.STATUS_KEY, "")
                if (mode != null) put("local.mixDiscovery", mode.name)
            })
            LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)
        }
        override suspend fun somewhereDifferent() = startStation(detour = true, sonic = storage.read("local.sonicRadio") == "true")
        override suspend fun radio() = startStation(detour = false, sonic = false)
        override suspend fun sonicRadio() = startStation(detour = false, sonic = true)

        private suspend fun stationSongs(seed: Song, excluded: List<Song>, distance: Double, sonic: Boolean): List<Song> {
            val minimum = minimumRating
            if (!sonic) return plex.artistRadio(source, seed, excluded, distance, minimum)
            val now = nowMillis()
            val local = recentPlays.snapshot(now)
            val cutoff = replayWindow.cutoff(now)
            val matches = plex.related(source, seed.id, 500, distance)
                .filter { minimum.accepts(it.rating) && eligibleForAutomaticMix(it, cutoff, local) }
            return sonicRadioBatch(seed, excluded, matches)
        }

        private suspend fun startStation(detour: Boolean, sonic: Boolean): Int {
            if (!sourceStillSelected()) return 0
            val epoch = mixEpoch()
            val current = playback.snapshot().nowPlaying.song ?: return 0
            val queued = songs()
            val active = storage.read("local.radioActive") == "true"
            val station = storage.read("local.radioSeed")?.takeIf { it.isNotBlank() }?.let { decodeSong(JSONObject(it)) }
            if (!detour && active && station?.id == current.id && queued.any { it.isRadio } &&
                sonic == (storage.read("local.sonicRadio") == "true")) {
                storage.write(mapOf(ReplayWindow.STATUS_KEY to ""))
                return 0
            }
            // No request, clear, skip or audio transition waits on a Plex round trip.
            val distance = TrackRadioSettings(storage).distance
            val recent = readSongs("local.radioRecent")
            val candidates = if (detour) {
                val near = plex.related(source, current.id, 100, distance)
                val far = plex.related(source, current.id, 500, 0.50)
                val minimum = minimumRating
                distinctRadioTracks(current, queued + near + recent, far.filter { minimum.accepts(it.rating) })
                    .shuffled().map { it.copy(origin = SongOrigin.DETOUR) }
            } else stationSongs(current, queued.filter { it.isIndividualRequest } + recent, distance, sonic)
            currentCoroutineContext().ensureActive()
            return QueueTransactions.mutex.withLock {
                if (!sourceStillSelected() || epoch != mixEpoch() ||
                    playback.snapshot().nowPlaying.song?.id != current.id) return@withLock 0
                val requests = songs().filter { it.isIndividualRequest }
                val minimum = minimumRating
                val additions = distinctRadioTracks(current, requests + readSongs("local.radioRecent"), candidates)
                    .filter { minimum.accepts(it.rating) }
                    .take(if (detour) 3 else 20).map { it.copy(isManual = false, isRadio = true) }
                if (additions.isEmpty()) {
                    if (!detour) {
                        storage.write(mapOf(ReplayWindow.STATUS_KEY to if (sonic) SONIC_RADIO_EMPTY else ARTIST_RADIO_EMPTY_MESSAGE))
                        LocalCoreEvents.publish(CoreEvent.CHANGED)
                    }
                    return@withLock 0
                }
                val seed = encodeSong(if (detour && active && station != null) station else current).toString()
                storage.write(mapOf(
                    "local.mixEpoch" to java.util.UUID.randomUUID().toString(),
                    SmartOrderStore.ORDER to "",
                    "local.offlinePlayback" to "false", "local.radioActive" to "true",
                    "local.radioSeed" to seed, "local.radioReturnSeed" to if (detour) seed else "",
                    "local.sonicRadio" to sonic.toString(),
                    "local.queue" to readQueue().encode(requests + additions),
                    ReplayWindow.STATUS_KEY to "",
                ))
                rememberRadioSong(current)
                LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)
                additions.size
            }
        }

        private val radioRefill = Mutex()
        private suspend fun refillStation(epoch: String?) = radioRefill.withLock {
            if (epoch != mixEpoch() || !sourceStillSelected() || songs().isNotEmpty()) return@withLock
            val seed = storage.read("local.radioReturnSeed")?.takeIf { it.isNotBlank() }?.let { decodeSong(JSONObject(it)) }
                ?: storage.read("local.radioSeed")?.takeIf { it.isNotBlank() }?.let { decodeSong(JSONObject(it)) }
                ?: playback.snapshot().nowPlaying.song
            val sonic = storage.read("local.sonicRadio") == "true"
            val candidates = if (seed == null) emptyList() else
                stationSongs(seed, readSongs("local.radioRecent"), TrackRadioSettings(storage).distance, sonic)
            currentCoroutineContext().ensureActive()
            QueueTransactions.mutex.withLock commit@{
                if (!sourceStillSelected() || epoch != mixEpoch() || storage.read("local.radioActive") != "true") return@commit
                val waiting = songs()
                if (waiting.any { it.isRadio }) return@commit
                val minimum = minimumRating
                val additions = if (seed == null) emptyList() else
                    distinctRadioTracks(seed, waiting + readSongs("local.radioRecent"), candidates)
                        .filter { minimum.accepts(it.rating) }
                        .map { it.copy(isManual = false, isRadio = true) }
                storage.write(mapOf("local.queue" to readQueue().encode(waiting + additions),
                    "local.radioReturnSeed" to "", ReplayWindow.STATUS_KEY to
                        if (additions.isNotEmpty()) "" else if (sonic) SONIC_RADIO_EMPTY else ARTIST_RADIO_EMPTY_MESSAGE))
                LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)
            }
        }

        override suspend fun enableAutomaticPlayback() {
            if (!sourceStillSelected()) return
            val initialEpoch = mixEpoch()
            val pages = PlaylistPages.read(storage)
            if (pages.due != null) {
                refillPage(initialEpoch, pages)
                return
            }
            if (pages.finite || pages.segments.isNotEmpty() || storage.read("local.offlinePlayback") == "true") return
            if (storage.read("local.radioActive") == "true") {
                refillStation(initialEpoch)
                return
            }
            // A minimum change discards an in-flight batch. Retry from the
            // uncommitted position so a foreground Next doesn't stop playback.
            while (initialEpoch == mixEpoch() && sourceStillSelected()) {
                currentCoroutineContext().ensureActive()
                val minimum = minimumRating
                fillAutomaticMix(initialEpoch, minimum)
                if (minimum == minimumRating) return
            }
        }

        private suspend fun fillAutomaticMix(epoch: String?, minimum: MinimumRating) {
            val settings = offline?.cacheSettings
            val state = playback.snapshot()
            // The file cache includes the currently playing track. Even a
            // one-file download budget needs a next song in the logical queue.
            val target = if (settings?.enabled == true)
                (settings.count - (if (state.nowPlaying.song != null) 1 else 0)).coerceAtLeast(1) else 5
            val waiting = songs()
            val topUp = settings?.enabled == true && state.isAutoQueue && offline.connected()
            if (waiting.isEmpty() || (topUp && waiting.size < target)) {
                val excluded = (waiting.map { it.id } + listOfNotNull(state.nowPlaying.song?.id)).toSet()
                val needed = (target - waiting.size).coerceAtLeast(1)
                val now = nowMillis()
                val days = replayWindow.days
                val cutoff = replayWindow.cutoff(now)
                val local = recentPlays.snapshot(now)
                val mode = MixPresetStore(storage).discovery
                fun eligible(song: Song) = song.id !in excluded && minimum.accepts(song.rating) &&
                    eligibleForAutomaticMix(song, cutoff, local)
                val start = storage.read("local.jukeboxMixIndex")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val savedDeck = storage.read(ShuffleDeck.KEY)
                val tally = if (mode == MixDiscovery.SHUFFLE)
                    ShuffleTally(now, days, state.nowPlaying.song?.id, waiting, local, minimum) else null
                val shuffle = if (tally != null) {
                    // Start after at most one group of successful row lookups. The
                    // existing cache job fills the rest once the first song starts.
                    val batchSize = if (waiting.isEmpty() && settings?.enabled == true) minOf(needed, 4) else needed
                    try {
                        plex.shuffleLibrary(source, savedDeck, batchSize, tally)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (sourceStillSelected() && epoch == storage.read("local.mixEpoch") &&
                            mode == MixPresetStore(storage).discovery && songs().isEmpty()) {
                            storage.write(mapOf(ReplayWindow.STATUS_KEY to "Couldn’t load library shuffle from Plex. Try again."))
                            LocalCoreEvents.publish(CoreEvent.CHANGED)
                        }
                        throw e
                    }
                } else null
                val selected = shuffle?.songs ?: run {
                    val pools = if (mode == MixDiscovery.STANDARD) plex.jukeboxPools(source, minimum = minimum, eligible = ::eligible)
                    else plex.rediscoveryTracks(source, mode) {
                        eligible(it) && rediscoveryEligible(it, mode, nowMillis(), local)
                    }.let { PlexJukeboxPools(it.filter { song -> song.rating != null }, it.filter { song -> song.rating == null }, it) }
                    chooseJukeboxTracks(pools, needed, ratedTrackShare(), start, MusicTuningStore(storage).read(),
                        existingSongs = listOfNotNull(state.nowPlaying.song) + waiting, minimum = minimum).songs
                }
                currentCoroutineContext().ensureActive()
                // Another refill, request or explicit mode change may have won while Plex was loading.
                QueueTransactions.mutex.withLock {
                    if (storage.read("local.radioActive") == "true" || storage.read("local.offlinePlayback") == "true" ||
                        epoch != storage.read("local.mixEpoch") || !sourceStillSelected() ||
                        mode != MixPresetStore(storage).discovery || minimum != minimumRating) return@withLock
                    if (shuffle != null && (savedDeck != storage.read(ShuffleDeck.KEY) || days != replayWindow.days)) return@withLock
                    val latest = songs()
                    val playing = playback.snapshot().nowPlaying.song?.id
                    val available = (target - latest.size).coerceAtLeast(0)
                    val candidates = selected.filter { candidate -> candidate.id != playing && latest.none { it.id == candidate.id } }
                    // A request may have filled a slot while Plex was loading.
                    // Committing only a prefix would lose valid shuffle positions
                    // for the whole pass. Keep the cursor and try after the request.
                    if (shuffle != null && candidates.size > available) return@withLock
                    val additions = candidates.take(available).map { it.copy(isManual = false, origin = SongOrigin.valueOf(mode.name)) }
                    val status = when {
                        latest.isNotEmpty() || additions.isNotEmpty() -> ""
                        shuffle?.more == true -> "No eligible tracks in this batch. Shuffle again to keep looking."
                        else -> ReplayWindow.EMPTY_MESSAGE
                    }
                    val statusChanged = storage.read(ReplayWindow.STATUS_KEY) != status
                    storage.write(buildMap {
                        put("local.queue", readQueue().encode(latest + additions))
                        put(ReplayWindow.STATUS_KEY, status)
                        if (shuffle != null) {
                            put(ShuffleDeck.KEY, shuffle.deck.encode())
                            put(ShuffleReport.KEY, checkNotNull(tally).report(shuffle.examined, additions.size).encode())
                        } else put("local.jukeboxMixIndex", (start + additions.size).toString())
                    })
                    if (additions.isNotEmpty()) LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)
                    else if (statusChanged) LocalCoreEvents.publish(CoreEvent.CHANGED)
                }
            }
        }
        override suspend fun ratedTrackShare() = storage.read("local.ratedTrackShare")?.toIntOrNull()?.coerceIn(0, 10) ?: 8
        override suspend fun setRatedTrackShare(value: Int) {
            storage.write(mapOf("local.ratedTrackShare" to value.coerceIn(0, 10).toString()))
        }
    }

    override val playback: PlaybackState = object : PlaybackState {
        override suspend fun snapshot(): PlaybackSnapshot {
            val value = storage.read("local.playback")?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: return PlaybackSnapshot(NowPlaying())
            return PlaybackSnapshot(
                NowPlaying(value.optJSONObject("song")?.let(::decodeSong), value.optBoolean("isPlaying")),
                value.optDouble("position", 0.0).coerceAtLeast(0.0),
                value.optBoolean("isAutoQueue"),
            )
        }
        override suspend fun claim() = Unit
        override suspend fun skip() = LocalCoreEvents.publish(CoreEvent.FORCE_SKIP)
        override suspend fun isActivePlayer() = true
        override suspend fun publish(song: Song?, isPlaying: Boolean, isAutoQueue: Boolean) =
            publishState(song, isPlaying, isAutoQueue, null)
        override suspend fun publishAt(song: Song, isPlaying: Boolean, isAutoQueue: Boolean, seconds: Double) =
            publishState(song, isPlaying, isAutoQueue, seconds.takeIf { it.isFinite() }?.coerceAtLeast(0.0))
        private suspend fun publishState(song: Song?, isPlaying: Boolean, isAutoQueue: Boolean, seconds: Double?) {
            if (!sourceStillSelected()) return
            val previous = snapshot()
            if (song != null && isPlaying && (previous.nowPlaying.song?.id != song.id || !previous.nowPlaying.isPlaying)) {
                recentPlays.record(song.id, nowMillis())
                if (!storage.read(ReplayWindow.STATUS_KEY).isNullOrEmpty()) storage.updatePlayback(mapOf(ReplayWindow.STATUS_KEY to ""))
            }
            val persistedSong = song?.let { value ->
                val sameTrack = previous.nowPlaying.song?.takeIf { it.id == value.id }
                val resolved = if (value.streamUri != null) value
                    else sameTrack?.takeIf { it.streamUri != null }
                        ?: offline?.song(source, value.id) ?: library.track(value.id) ?: value
                // Cached audio metadata deliberately has no upstream URLs. Preserve artwork
                // independently of streamUri when a player callback supplies it or we know it.
                // Keep a server image path behind local cover handles so clearing cache
                // can still fall back to Plex instead of persisting a deleted file URI.
                val incomingArtwork = value.artworkUri?.takeUnless { it.startsWith("file:") }
                val known = if (incomingArtwork == null && sameTrack?.artworkUri == null && resolved.artworkUri == null)
                    queue.songs().firstOrNull { it.id == value.id } else null
                resolved.copy(artworkUri = incomingArtwork ?: sameTrack?.artworkUri ?: resolved.artworkUri ?: known?.artworkUri,
                    coverArt = value.coverArt.ifBlank { sameTrack?.coverArt.orEmpty() }
                        .ifBlank { resolved.coverArt }.ifBlank { known?.coverArt.orEmpty() })
            }
            // Playback callbacks can carry metadata captured before a vote finished.
            val displayedSong = persistedSong?.let { persisted ->
                val current = library.refreshLegacyArtist(persisted)
                previous.nowPlaying.song?.takeIf { it.id == current.id }
                    ?.let { current.copy(rating = it.rating) } ?: current
            }
            // Metadata resolution may have suspended across sign-out, a library
            // switch, or a newer player callback for the same source.
            currentCoroutineContext().ensureActive()
            if (!sourceStillSelected()) return
            val value = JSONObject()
                .put("song", displayedSong?.let(::encodeSong) ?: JSONObject.NULL)
                .put("isPlaying", isPlaying)
                .put("isAutoQueue", isAutoQueue)
                .put("position", seconds ?: if (previous.nowPlaying.song?.id == persistedSong?.id) previous.positionSeconds else 0.0)
            storage.updatePlayback(mapOf("local.playback" to value.toString()))
            if (displayedSong != null && isPlaying) QueueTransactions.mutex.withLock {
                if (storage.read("local.radioActive") == "true") {
                    if (storage.read("local.radioSeed").isNullOrBlank())
                        storage.write(mapOf("local.radioSeed" to encodeSong(displayedSong).toString()))
                    rememberRadioSong(displayedSong)
                }
            }
            LocalCoreEvents.publish(CoreEvent.CHANGED)
        }
        override suspend fun savePosition(seconds: Double) {
            if (!sourceStillSelected()) return
            val state = snapshot()
            val value = JSONObject()
                .put("song", state.nowPlaying.song?.let(::encodeSong) ?: JSONObject.NULL)
                .put("isPlaying", state.nowPlaying.isPlaying)
                .put("isAutoQueue", state.isAutoQueue)
                .put("position", seconds.coerceAtLeast(0.0))
            storage.updatePlayback(mapOf("local.playback" to value.toString()))
        }
        override fun canReportTimeline(): Boolean {
            val selected = if (storage.read("home.mode") == null) configuredSource
                else HomeProfileStore(storage).personalSource
            return sourceStillSelected() && storage.read("local.offlinePlayback") != "true" &&
                offline?.connected() != false && PlexAccessPolicy.forSource(configuredSource).canWriteToPlex &&
                PlexAccessPolicy.forSource(selected).canWriteToPlex
        }
        override suspend fun reportTimeline(timeline: PlexPlaybackTimeline) {
            if (canReportTimeline()) plex.reportTimeline(source, timeline)
        }
        override suspend fun scrobble(id: String, submission: Boolean) {
            if (sourceStillSelected() && storage.read("local.offlinePlayback") != "true" && source.canWriteToPlex && offline?.connected() != false && submission) plex.scrobble(source, id)
        }
        override suspend fun recordEvent(song: Song, event: String, progress: Double) {
            if (!sourceStillSelected()) return
            if (event == "complete" || event == "skip") recentPlays.record(song.id, nowMillis())
            ListeningHistory(storage).appendOnWorker(song, event, progress, nowMillis(), ::sourceStillSelected)
            // Next is navigation. A thumbs-down already applied its own rating before FORCE_SKIP.
            if (event != "complete") return
            try {
                if (!canBoostRating()) return
                LocalCoreEvents.ratingMutex.withLock {
                    val tuning = MusicTuningStore(storage)
                    if (!canBoostRating() || tuning.read().completion == 0) return@withLock
                    val current = plex.track(source, song.id) ?: return@withLock
                    val adjusted = tuning.read().ratingAfterCompletion(current.rating, current.viewCount)
                    if (adjusted <= (current.rating ?: 5.0) || !canBoostRating()) return@withLock
                    val saved = plex.rate(source, song.id, adjusted)
                    updateStoredRating(song.id, saved)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("HarmonicastCore", "Could not update automatic rating (${e.javaClass.simpleName})")
            }
        }

        private fun canBoostRating() = sourceStillSelected() && AutomaticPlexRatings(storage).enabled &&
            storage.read("local.offlinePlayback") != "true" && offline?.connected() != false &&
            PlexAccessPolicy.forSource(configuredSource, joinedGuest = false).canRateTracks
    }

    override val guests: GuestControl = object : GuestControl {
        override suspend fun policy() = GuestPolicy(
            isHost = true,
            isActivePlayer = true,
            configured = configuredSource != null,
            needsPlexSetup = false,
            isSetupOwner = true,
        )
        override suspend fun roomVote(up: Boolean) {
            if (source.canWriteToPlex) return vote(up)
            // Shared room reactions never change Plex ratings. Keep the existing
            // automatic-track down-vote skip; manual queue selections remain intact.
            val state = playback.snapshot()
            checkNotNull(state.nowPlaying.song) { "No song is currently playing" }
            if (shouldSkipAfterVote(up, state.isAutoQueue)) LocalCoreEvents.publish(CoreEvent.FORCE_SKIP)
        }
        override suspend fun vote(up: Boolean) = LocalCoreEvents.ratingMutex.withLock {
            check(sourceStillSelected()) { "Plex library changed" }
            check(PlexAccessPolicy.forSource(configuredSource, joinedGuest = false).canRateTracks) { "Connect a personal Plex library to rate tracks" }
            val state = playback.snapshot()
            val current = state.nowPlaying.song
                ?: throw IllegalStateException("No song is currently playing")
            val fresh = plex.track(source, current.id) ?: current
            check(sourceStillSelected()) { "Plex library changed" }
            val saved = plex.rate(source, current.id, ratingAfterVote(fresh.rating, up))
            if (!sourceStillSelected()) return@withLock
            updateStoredRating(current.id, saved, skip = shouldSkipAfterVote(up, state.isAutoQueue))
        }
    }

    private suspend fun updateStoredRating(id: String, rating: Double, skip: Boolean = false) {
        val queueChanged = QueueTransactions.mutex.withLock {
            if (!sourceStillSelected()) return
            val rows = readQueue().withRating(id, rating)
            if (rows != null) storage.write(mapOf("local.queue" to rows))
            rows != null
        }
        if (queueChanged) LocalCoreEvents.publish(CoreEvent.QUEUE_CHANGED)
        // A Plex request can finish after the listener has moved to the next track.
        val state = storage.read("local.playback")?.let(::JSONObject)
        val song = state?.optJSONObject("song")?.let(::decodeSong)
        if (song?.id == id && sourceStillSelected()) {
            state.put("song", encodeSong(song.copy(rating = rating)))
            storage.write(mapOf("local.playback" to state.toString()))
            LocalCoreEvents.publish(CoreEvent.CHANGED)
            if (skip) {
                val latest = playback.snapshot()
                if (latest.isAutoQueue && latest.nowPlaying.song?.id == id) LocalCoreEvents.publish(CoreEvent.FORCE_SKIP)
            }
        }
        if (offline != null && sourceStillSelected()) {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { offline.updateRating(source, id, rating) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                // A failed cache write must never invite another vote after Plex accepted the first.
                android.util.Log.w("HarmonicastCore", "Could not refresh offline rating (${e.javaClass.simpleName})")
            }
        }
    }

    // Bounded radio-session memory; source changes and queue clear reset it.
    // Caller holds QueueTransactions.mutex.
    private fun rememberRadioSong(song: Song) {
        val recent = readSongs("local.radioRecent").filterNot { it.id == song.id }
        writeSongs("local.radioRecent", (recent + song).takeLast(100))
    }

    private var cachedQueue: Pair<String, QueueView>? = null

    @Synchronized private fun readQueue(): QueueView {
        val raw = storage.read("local.queue") ?: "[]"
        cachedQueue?.let { if (it.first == raw) return it.second }
        val rows = runCatching { QueueView.decode(raw) }.getOrElse { QueueView(emptyList()) }
        cachedQueue = raw to rows
        return rows
    }

    private fun readSongs(key: String): List<Song> = if (key == "local.queue") readQueue().songs
        else runCatching { decodeSongs(JSONArray(storage.read(key) ?: "[]")) }.getOrDefault(emptyList())

    private fun writeSongs(key: String, songs: List<Song>, newHead: Boolean = false, pages: PlaylistPages? = null) {
        storage.write(buildMap {
            put(key, if (key == "local.queue") readQueue().encode(songs) else JSONArray(songs.map(::encodeSong)).toString())
            if (pages != null) put(SmartOrderStore.ORDER, pages.encode())
            if (newHead) put("local.queueHead", java.util.UUID.randomUUID().toString())
        })
    }
}

internal fun ratingAfterVote(rating: Double?, up: Boolean): Double {
    val points = ((rating ?: 5.0) * 10).toInt()
    return (points + if (up) 10 else -10).coerceIn(0, 100) / 10.0
}

internal fun shouldSkipAfterVote(up: Boolean, isAutoQueue: Boolean) = !up && isAutoQueue

/** A collection is replaceable when changing modes. Preserve explicit song requests. */
internal val Song.isIndividualRequest: Boolean get() = isManual && !isPlaylistTrack && albumSequenceId == null
private fun Song.asRequest() = copy(isManual = true, isRadio = false, isPlaylistTrack = false,
    albumSequenceId = null, origin = null)

/** Round-robin each participant's requests before the ordered playlist or automatic tail. */
internal fun fairManualQueue(songs: List<Song>): List<Song> {
    val (requests, tail) = songs.partition { it.isIndividualRequest }
    val participantOrder = requests.map { it.addedByEmail.ifBlank { "Owner" } }.distinct()
    val lanes = participantOrder.associateWith { participant ->
        requests.filter { it.addedByEmail.ifBlank { "Owner" } == participant }
    }
    val fair = buildList {
        val longest = lanes.values.maxOfOrNull { it.size } ?: 0
        for (index in 0 until longest) {
            participantOrder.forEach { participant -> lanes.getValue(participant).getOrNull(index)?.let(::add) }
        }
    }
    return fair + tail
}

fun harmonicastCore(api: AppStorage): HarmonicastCore = LocalHarmonicastCore(api.profile.personalSource, api.storage, offline = api.offline)

data class JukeboxSelection(val songs: List<Song>, val nextMixIndex: Int)

internal fun chooseJukeboxTracks(
    pools: PlexJukeboxPools,
    count: Int,
    ratedShare: Int,
    mixIndex: Int,
    tuning: MusicTuning = MusicTuning(),
    existingSongs: List<Song> = emptyList(),
    minimum: MinimumRating = MinimumRating(),
    random: () -> Double = Math::random,
): JukeboxSelection {
    val chosen = mutableListOf<Song>()
    val used = mutableSetOf<String>()
    // Rolling cache refills often select just one song. Keep diversity across
    // the current listening window and new batch whenever the pools allow it.
    val albums = existingSongs.mapTo(mutableSetOf(), ::albumKey)
    var cursor = mixIndex.coerceAtLeast(0)
    val ratedSlots = ratedShare.coerceIn(0, 10)
    val rated = pools.rated.filter { it.rating != null && minimum.accepts(it.rating) }
    val unrated = pools.unrated.filter { it.rating == null }
    val fallback = pools.fallback.filter {
        when (it.rating) {
            null -> ratedSlots < 10
            else -> ratedSlots > 0 && minimum.accepts(it.rating)
        }
    }
    fun pick(pool: List<Song>, preferUnusedAlbums: Boolean): Song? {
        val eligible = pool.filterNot { it.id in used }
        if (eligible.isEmpty()) return null
        val candidates = if (preferUnusedAlbums) eligible.filterNot { albumKey(it) in albums } else eligible
        if (candidates.isEmpty()) return null
        val weighted = candidates.map { it to selectionWeight(it.rating, tuning) }
        var target = random().coerceIn(0.0, 0.999999) * weighted.sumOf { it.second }
        val song = weighted.firstOrNull { (_, weight) -> target.also { target -= weight } <= weight }?.first
            ?: weighted.last().first
        albums += albumKey(song)
        return song
    }
    while (chosen.size < count) {
        val slot = cursor % 10
        val unratedSlots = 10 - ratedSlots
        val exploration = ((slot + 1) * unratedSlots) / 10 > (slot * unratedSlots) / 10
        val primary = if (exploration) unrated else rated
        val secondary = if (exploration) rated else unrated
        // Look for a fresh album in every allowed pool before relaxing album
        // avoidance. Try same-category fallback tracks first to preserve the mix.
        val primaryFallback = fallback.filter { exploration == (it.rating == null) }
        val allowedPools = listOf(primary, primaryFallback) +
            (if (ratedSlots in 1..9) listOf(secondary) else emptyList()) + listOf(fallback)
        val song = allowedPools.firstNotNullOfOrNull { pick(it, preferUnusedAlbums = true) }
            ?: allowedPools.firstNotNullOfOrNull { pick(it, preferUnusedAlbums = false) }
            ?: break
        chosen += song
        used += song.id
        cursor++
    }
    return JukeboxSelection(chosen, cursor)
}

/**
 * Album identity for batch spreading. Legacy queue metadata saved before Plex
 * track/album artist separation has no album, so those tracks keep their own
 * identity instead of collapsing into one "empty album" group.
 */
internal fun albumKey(song: Song): String =
    if (song.album.isBlank()) song.id
    else "${song.albumArtist ?: ""}\u0000${song.album}".lowercase()

internal const val ARTIST_RADIO_EMPTY_MESSAGE = "No fresh songs from this artist or related artists match the starting song's sound. Try Artist Radio from another song or start your automatic mix."
