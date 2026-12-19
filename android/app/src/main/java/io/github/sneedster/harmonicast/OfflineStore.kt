package io.github.sneedster.harmonicast

import android.content.Context
import android.net.Uri
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import okio.ByteString.Companion.encodeUtf8
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Private complete files only; queued work contains hashes/track IDs, never access tokens. */
class OfflineStore(private val context: Context) {
    private val base = File(context.noBackupFilesDir, "offline_music").apply { mkdirs() }
    private fun directory(source: PersonalPlexSource) = File(base, scope(source)).apply { mkdirs() }
    private fun index(source: PersonalPlexSource) = File(directory(source), "tracks.json")
    private fun audio(source: PersonalPlexSource, id: String) = File(directory(source), "${digest(id)}.audio")
    private fun artwork(source: PersonalPlexSource, id: String) = File(directory(source), "${digest(id)}.cover.jpg")
    private fun artworkAttempt(source: PersonalPlexSource, id: String) = File(directory(source), "${digest(id)}.artwork-attempt")
    internal val cacheSettings get() = QueueCacheSettings(context)
    internal fun connected(): Boolean = context.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork != null
    private fun cacheIndex(source: PersonalPlexSource) = File(directory(source), "cache.json")
    private fun targetsFile(source: PersonalPlexSource) = File(directory(source), "cache_targets.json")
    /** All writers rename an index under the shared store lock. Reuse that
     * decoded snapshot across UI, playback and worker instances until it changes. */
    private class Index(val length: Long, val modified: Long, val entries: List<Song>) {
        val byId = entries.associateBy { it.id }
    }
    private fun readIndex(file: File): Index {
        val length = file.length()
        val modified = file.lastModified()
        indexes[file]?.let { if (it.length == length && it.modified == modified) return it }
        val entries = if (length == 0L) emptyList() else runCatching {
            decodeSongs(JSONArray(file.readText()))
        }.getOrDefault(emptyList())
        return Index(length, modified, entries).also { indexes[file] = it }
    }
    private fun cacheMetadata(source: PersonalPlexSource) = readIndex(cacheIndex(source)).entries
    fun cachedSongs(source: PersonalPlexSource): List<Song> = synchronized(lock) { cacheMetadata(source).filter { audio(source, it.id).let { file -> file.isFile && file.length() > 0 } } }
    fun availableSongs(source: PersonalPlexSource): List<Song> = synchronized(lock) { (songs(source) + cachedSongs(source)).distinctBy { it.id } }
    fun cachedBytes(source: PersonalPlexSource) = cachedSongs(source).sumOf { audio(source, it.id).length() + artwork(source, it.id).length() }
    private fun targets(source: PersonalPlexSource): List<String> = runCatching { val data = JSONArray(targetsFile(source).readText()); (0 until data.length()).map { data.getString(it) } }.getOrDefault(emptyList())
    fun songs(source: PersonalPlexSource): List<Song> = synchronized(lock) {
        metadata(source).filter { audio(source, it.id).let { file -> file.exists() && file.length() > 0 } }
    }
    private fun metadata(source: PersonalPlexSource) = readIndex(index(source)).entries
    private fun indexed(source: PersonalPlexSource, id: String): Song? =
        readIndex(index(source)).byId[id] ?: readIndex(cacheIndex(source)).byId[id]
    fun song(source: PersonalPlexSource, id: String): Song? = synchronized(lock) {
        val file = audio(source, id)
        if (file.isFile && file.length() > 0) indexed(source, id) else null
    }

    /** A vote can arrive long after a song was saved for offline playback. */
    internal fun updateRating(source: PersonalPlexSource, id: String, rating: Double) = synchronized(lock) {
        for (file in listOf(index(source), cacheIndex(source))) {
            val snapshot = readIndex(file)
            val song = snapshot.byId[id] ?: continue
            if (song.rating == rating) continue
            val updated = snapshot.entries.map { if (it.id == id) it.copy(rating = rating) else it }
            if (file == index(source)) writeIndex(source, updated) else writeCache(source, updated)
        }
    }

    fun uri(source: PersonalPlexSource, id: String): String? = synchronized(lock) {
        val file = audio(source, id)
        if (file.isFile && file.length() > 0 && indexed(source, id) != null) Uri.fromFile(file).toString() else null
    }
    fun artworkUri(source: PersonalPlexSource, id: String): String? = synchronized(lock) {
        if (uri(source, id) == null) null
        else artwork(source, id).takeIf { it.isFile && it.length() > 0 }?.let { Uri.fromFile(it).toString() }
    }
    private fun needsArtwork(source: PersonalPlexSource, id: String): Boolean = artworkUri(source, id) == null &&
        System.currentTimeMillis() - artworkAttempt(source, id).lastModified() >= ARTWORK_RETRY_MS
    fun bytes(source: PersonalPlexSource) = songs(source).sumOf { audio(source, it.id).length() + artwork(source, it.id).length() }
    private fun generations(): JSONObject = runCatching { JSONObject(File(base, "generations.json").readText()) }.getOrDefault(JSONObject())
    private fun bump(key: String) = writeGenerations(generations().put(key, java.util.UUID.randomUUID().toString()))
    private fun writeGenerations(data: JSONObject) {
        base.mkdirs()
        val pending = File(base, "generations.tmp"); pending.writeText(data.toString())
        check(pending.renameTo(File(base, "generations.json")))
    }
    internal fun version(source: PersonalPlexSource, id: String, saved: Boolean = true): String = synchronized(lock) {
        val data = generations(); data.optString(if (saved) scope(source) else cacheTag(source)) + ":" + data.optString(if (saved) workName(source, id) else cacheWorkName(source, id))
    }
    fun enqueue(source: PersonalPlexSource, songs: List<Song>, wifiOnly: Boolean) = synchronized(lock) {
        require(songs.size <= 500) { "Download at most 500 tracks at a time" }
        val manager = WorkManager.getInstance(context)
        if (!generations().has(scope(source))) bump(scope(source))
        songs.distinctBy { it.id }.forEach { song ->
            if (uri(source, song.id) != null) {
                promote(source, song.id)
                if (!needsArtwork(source, song.id)) return@forEach
            }
            val request = OneTimeWorkRequestBuilder<OfflineDownloadWorker>()
                .setInputData(workDataOf("source" to scope(source), "track" to song.id, "title" to song.title, "generation" to version(source, song.id)))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
                .addTag(tag(source)).addTag("offline_music").addTag("offline_track:${digest(song.id)}").setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            manager.enqueueUniqueWork(workName(source, song.id), ExistingWorkPolicy.KEEP, request)
        }
    }
    fun cancel(source: PersonalPlexSource) = synchronized(lock) {
        bump(scope(source)); WorkManager.getInstance(context).cancelAllWorkByTag(tag(source)); Unit
    }
    internal fun cancelWork(source: PersonalPlexSource, work: WorkInfo) = synchronized(lock) {
        work.tags.firstOrNull { it.startsWith("offline_track:") }?.substringAfter(":")?.let { bump("${tag(source)}:$it") }
        WorkManager.getInstance(context).cancelWorkById(work.id); Unit
    }
    private fun clean(song: Song): Song {
        // Keep only the image path, so connected playback can resolve it using the
        // currently selected endpoint/token. No credentials or old hosts enter the index.
        val path = song.artworkUri?.let { it.toHttpUrlOrNull()?.encodedPath ?: it }
            ?.takeIf { it.startsWith("/library/metadata/") && '?' !in it && '#' !in it }
        return song.copy(streamUri = null, artworkUri = path, coverArt = "", addedByEmail = "")
    }
    private fun deleteFiles(source: PersonalPlexSource, id: String) {
        audio(source, id).delete(); artwork(source, id).delete(); artworkAttempt(source, id).delete()
    }
    private fun promote(source: PersonalPlexSource, id: String) {
        if (metadata(source).any { it.id == id }) return
        val cached = cachedSongs(source).firstOrNull { it.id == id } ?: return
        writeIndex(source, metadata(source) + cached)
        writeCache(source, cacheMetadata(source).filterNot { it.id == id })
    }
    internal fun promoteSaved(source: PersonalPlexSource, id: String) = synchronized(lock) { promote(source, id) }
    fun remove(source: PersonalPlexSource, id: String) = synchronized(lock) {
        WorkManager.getInstance(context).cancelUniqueWork(workName(source, id))
        bump(workName(source, id))
        writeIndex(source, metadata(source).filterNot { it.id == id })
        if (cacheMetadata(source).none { it.id == id }) deleteFiles(source, id)
    }
    fun clear(source: PersonalPlexSource) = synchronized(lock) {
        cancel(source)
        val saved = metadata(source)
        writeIndex(source, emptyList())
        saved.filter { song -> cacheMetadata(source).none { it.id == song.id } }.forEach { deleteFiles(source, it.id) }
    }
    fun clearAll() = synchronized(lock) {
        WorkManager.getInstance(context).cancelAllWorkByTag("offline_music")
        indexes.clear()
        base.deleteRecursively()
        Unit
    }

    /** Update a bounded moving window. Saved downloads never belong to the eviction pool. */
    fun syncQueueCache(source: PersonalPlexSource, queue: List<Song>, enabled: Boolean = cacheSettings.enabled,
                       count: Int = cacheSettings.count, wifiOnly: Boolean = cacheSettings.wifiOnly) = synchronized(lock) {
        val desired = if (enabled) queue.distinctBy { it.id }.take(count.coerceIn(1, 50)) else emptyList()
        val ids = desired.map { it.id }
        val previous = targets(source)
        val manager = WorkManager.getInstance(context)
        val versions = generations()
        if (updateCacheVersions(versions, cacheTag(source), previous, ids)) writeGenerations(versions)
        (previous - ids.toSet()).forEach { id -> manager.cancelUniqueWork(cacheWorkName(source, id)) }
        if (previous != ids) writeJson(targetsFile(source), JSONArray(ids))
        val cached = cacheMetadata(source)
        val removed = cached.filter { it.id !in ids }
        // Audio may already be cached from an older queue snapshot. Refresh its
        // credential-free metadata from the current queue so fields such as the
        // Plex rating are not frozen at the value present when audio was fetched.
        val desiredById = desired.associateBy { it.id }
        val refreshed = cached.filter { it.id in ids }.map { old -> desiredById[old.id]?.let(::clean) ?: old }
        if (cached != refreshed) writeCache(source, refreshed)
        removed.filter { song -> metadata(source).none { it.id == song.id } }.forEach { deleteFiles(source, it.id) }
        desired.filter { song -> metadata(source).none { it.id == song.id } &&
            (uri(source, song.id) == null || needsArtwork(source, song.id)) }.forEach { song ->
            val request = OneTimeWorkRequestBuilder<OfflineDownloadWorker>()
                .setInputData(workDataOf("source" to scope(source), "track" to song.id, "title" to song.title,
                    "saved" to false, "generation" to version(source, song.id, false)))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
                .addTag(cacheTag(source)).addTag("offline_music")
                .addTag(cacheRequestTag(source, song.id)).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            val policy = if (song.id in previous) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE
            manager.enqueueUniqueWork(cacheWorkName(source, song.id), policy, request)
        }
        // Repair pre-artwork saved downloads using their own Wi-Fi preference, without
        // re-downloading audio or making them part of the rolling eviction pool.
        val savedWifiOnly = context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
            .getString("local.downloadWifiOnly", null) != "false"
        val missing = songs(source).filter { needsArtwork(source, it.id) }.take(500)
        if (missing.isNotEmpty()) enqueue(source, missing, savedWifiOnly)
    }
    private fun cacheRequestTag(source: PersonalPlexSource, id: String) = "queue_cache_request:${digest(id)}:${digest(version(source, id, false))}"
    internal fun currentCacheWorks(source: PersonalPlexSource, works: List<WorkInfo>): List<WorkInfo> = synchronized(lock) {
        val wanted = targets(source).map { cacheRequestTag(source, it) }.toSet()
        works.filter { work -> work.tags.any { it in wanted } }
    }
    fun resetCacheWork(source: PersonalPlexSource) = synchronized(lock) {
        bump(cacheTag(source)); WorkManager.getInstance(context).cancelAllWorkByTag(cacheTag(source)); Unit
    }
    fun clearCache(source: PersonalPlexSource) = synchronized(lock) {
        bump(cacheTag(source)); WorkManager.getInstance(context).cancelAllWorkByTag(cacheTag(source))
        syncQueueCache(source, emptyList(), enabled = false)
    }
    internal fun commit(source: PersonalPlexSource, song: Song, partial: File, expectedVersion: String? = null, saved: Boolean = true) = synchronized(lock) {
        check(expectedVersion == null || expectedVersion == version(source, song.id, saved)) { "Download was removed or cancelled" }
        if (!saved) {
            check(song.id in targets(source)) { "Track left the queue cache window" }
            if (metadata(source).any { it.id == song.id } && uri(source, song.id) != null) return@synchronized
            check(cachedBytes(source) - audio(source, song.id).length() + partial.length() <= MAX_CACHE) { "Queue cache is full (512 MB)" }
        }
        check(base.walkTopDown().filter { it.isFile }.sumOf { it.length() } <= MAX_TOTAL) { "Offline storage is full (5 GB). Remove some downloads." }
        val previous = if (saved) metadata(source) else cacheMetadata(source)
        check(partial.renameTo(audio(source, song.id))) { "Could not save this download" }
        if (saved) {
            writeIndex(source, previous.filterNot { it.id == song.id } + clean(song))
            writeCache(source, cacheMetadata(source).filterNot { it.id == song.id })
        } else writeCache(source, previous.filterNot { it.id == song.id } + clean(song))
    }
    internal fun saveArtwork(source: PersonalPlexSource, song: Song, bytes: ByteArray?, expectedVersion: String, saved: Boolean) = synchronized(lock) {
        if (expectedVersion != version(source, song.id, saved) || uri(source, song.id) == null ||
            (!saved && song.id !in targets(source))) return@synchronized
        // Backfill a credential-free path even if downloading/extracting pixels failed.
        val path = clean(song).artworkUri
        if (path != null) {
            fun update(items: List<Song>) = items.map { if (it.id == song.id) it.copy(artworkUri = path) else it }
            writeIndex(source, update(metadata(source))); writeCache(source, update(cacheMetadata(source)))
        }
        if (bytes != null && bytes.isNotEmpty() && bytes.size <= MAX_ARTWORK &&
            base.walkTopDown().filter { it.isFile }.sumOf { it.length() } + bytes.size <= MAX_TOTAL &&
            (metadata(source).any { it.id == song.id } || cachedBytes(source) + bytes.size <= MAX_CACHE)) {
            val pending = File(directory(source), "${digest(song.id)}.cover.tmp")
            try { pending.writeBytes(bytes); check(pending.renameTo(artwork(source, song.id))) }
            finally { pending.delete() }
        }
        artworkAttempt(source, song.id).writeText("")
        notifyLocalArtworkChanged()
    }
    private fun writeCache(source: PersonalPlexSource, songs: List<Song>) = writeJson(cacheIndex(source), JSONArray().apply { songs.forEach { put(encodeSong(it)) } })
    private fun writeJson(target: File, data: JSONArray) {
        val pending = File(target.parentFile, target.name + ".tmp")
        pending.writeText(data.toString()); check(pending.renameTo(target)) { "Could not save offline index" }
        indexes.remove(target)
    }
    private fun writeIndex(source: PersonalPlexSource, songs: List<Song>) {
        val target = index(source); val pending = File(target.parentFile, "tracks.tmp")
        pending.writeText(JSONArray().apply { songs.forEach { put(encodeSong(it)) } }.toString())
        check(pending.renameTo(target)) { "Could not save downloads" }
        indexes.remove(target)
    }
    internal fun partial(source: PersonalPlexSource, id: String, attempt: String = "") = File(directory(source), "${digest(id)}$attempt.part")
    companion object {
        private val lock = Any()
        private val indexes = object : LinkedHashMap<File, Index>(8, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<File, Index>) = size > 6
        }
        const val MAX_TRACK = 256L * 1024 * 1024
        const val MAX_ARTWORK = 512 * 1024
        private const val ARTWORK_RETRY_MS = 6L * 60 * 60 * 1000
        const val MAX_CACHE = 512L * 1024 * 1024
        fun cacheTag(source: PersonalPlexSource) = "queue_cache:${scope(source)}"
        fun cacheWorkName(source: PersonalPlexSource, id: String) = "${cacheTag(source)}:${digest(id)}"
        const val MAX_TOTAL = 5L * 1024 * 1024 * 1024
        fun digest(value: String) = value.encodeUtf8().sha256().hex()

        /** Avoid a permanent tombstone for every track ever played. Give a
         * returning track a fresh version so an old worker cannot commit. */
        internal fun updateCacheVersions(data: JSONObject, tag: String, previous: List<String>, desired: List<String>): Boolean {
            var changed = false
            if (!data.has(tag)) {
                data.put(tag, java.util.UUID.randomUUID().toString())
                changed = true
            }
            val wanted = desired.associateBy { "$tag:${digest(it)}" }
            val obsolete = data.keys().asSequence().filter { it.startsWith("$tag:") && it !in wanted }.toList()
            for (key in obsolete) { data.remove(key); changed = true }
            for ((key, id) in wanted) {
                // Preserve in-flight work from before the upgrade, including
                // legacy first-time requests that may only have a group version.
                if (id !in previous) {
                    data.put(key, java.util.UUID.randomUUID().toString())
                    changed = true
                }
            }
            return changed
        }
        fun scope(source: PersonalPlexSource) = digest("${source.accountToken}\u0000${source.machineIdentifier}\u0000${source.libraryKey}")
        fun tag(source: PersonalPlexSource) = "offline_music:${scope(source)}"
        fun workName(source: PersonalPlexSource, id: String) = "${tag(source)}:${digest(id)}"
    }
}

class OfflineDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val api = AppStorage(applicationContext.getSharedPreferences("harmonicast", Context.MODE_PRIVATE))
        val source = api.profile.personalSource ?: return@withContext Result.failure()
        val id = inputData.getString("track") ?: return@withContext Result.failure()
        if (OfflineStore.scope(source) != inputData.getString("source")) return@withContext Result.failure()
        val store = OfflineStore(applicationContext)
        val saved = inputData.getBoolean("saved", true)
        val generation = inputData.getString("generation") ?: return@withContext Result.failure()
        if (generation != store.version(source, id, saved)) return@withContext Result.failure()
        if (store.uri(source, id) != null) {
            val cached = store.song(source, id) ?: return@withContext Result.failure()
            if (saved) store.promoteSaved(source, id)
            val song = try { LocalPlexClient(api.storage).track(source, id) ?: cached }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { cached }
            prepareArtwork(api, store, source, song, generation, saved)
            return@withContext Result.success()
        }
        val partial = store.partial(source, id, this@OfflineDownloadWorker.id.toString())
        try {
            setProgress(workDataOf("title" to inputData.getString("title"), "bytes" to 0L))
            val song = LocalPlexClient(api.storage).track(source, id) ?: return@withContext failure("Track is no longer available in Plex")
            val url = song.streamUri ?: return@withContext failure("Track has no downloadable audio")
            val client = OkHttpClient.Builder().callTimeout(8, TimeUnit.MINUTES).readTimeout(45, TimeUnit.SECONDS).build()
            val call = client.newCall(Request.Builder().url(url).build())
            val cancellation = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { response ->
                    if (response.code == 401 || response.code == 403) return@withContext failure("Plex access expired. Reconnect and retry.")
                    if (!response.isSuccessful) return@withContext if (runAttemptCount < 3) Result.retry() else failure("Plex could not download this track. Retry when connected.")
                    val body = response.body ?: return@withContext failure("Plex returned no audio")
                    val type = body.contentType()?.toString().orEmpty()
                    if (type.contains("text/") || type.contains("json") || type.contains("xml")) return@withContext failure("Plex returned a page instead of audio")
                    check(body.contentLength() <= OfflineStore.MAX_TRACK) { "Track exceeds the 256 MB download limit" }
                    var bytes = 0L
                    var lastProgress = 0L
                    body.byteStream().use { input -> partial.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            if (isStopped) throw kotlinx.coroutines.CancellationException()
                            val count = input.read(buffer); if (count < 0) break
                            bytes += count; check(bytes <= OfflineStore.MAX_TRACK) { "Track exceeds the 256 MB download limit" }
                            if (bytes == count.toLong()) {
                                val prefix = String(buffer, 0, minOf(count, 64), Charsets.UTF_8).trimStart().lowercase()
                                check(!prefix.startsWith("<") && !prefix.startsWith("{\"")) { "Plex returned a page instead of audio" }
                            }
                            output.write(buffer, 0, count)
                            if (bytes - lastProgress >= 1024 * 1024) {
                                setProgress(workDataOf("title" to song.title, "bytes" to bytes, "total" to body.contentLength()))
                                lastProgress = bytes
                            }
                        }
                    } }
                    check(bytes > 0 && (body.contentLength() < 0 || bytes == body.contentLength())) { "Download was incomplete" }
                }
            } finally { cancellation?.dispose() }
            coroutineContext.ensureActive()
            if (api.profile.personalSource?.let(OfflineStore::scope) != OfflineStore.scope(source)) return@withContext Result.failure()
            if (isStopped) throw kotlinx.coroutines.CancellationException()
            store.commit(source, song, partial, generation, saved)
            prepareArtwork(api, store, source, song, generation, saved)
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: java.io.IOException) { if (runAttemptCount < 3) Result.retry() else failure("Connection lost. Retry this download.") }
        catch (e: Exception) { failure(if (e is IllegalStateException) e.message ?: "Could not save audio" else "Could not download audio. Reconnect to Plex and retry.") }
        finally { partial.delete() }
    }
    private suspend fun prepareArtwork(api: AppStorage, store: OfflineStore, source: PersonalPlexSource,
                                       song: Song, generation: String, saved: Boolean) {
        try {
            if (store.artworkUri(source, song.id) != null) return
            val audioUri = store.uri(source, song.id) ?: return
            val bytes = OfflineArtwork.load(File(java.net.URI(audioUri)), song.artworkUri?.takeIf { it.startsWith("http") })
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!isStopped && api.profile.personalSource?.let(OfflineStore::scope) == OfflineStore.scope(source))
                store.saveArtwork(source, song, bytes, generation, saved)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { /* Complete audio remains playable when optional artwork fails. */ }
    }
    private fun failure(message: String) = Result.failure(workDataOf("error" to message, "track" to inputData.getString("track"), "title" to inputData.getString("title")))
}
