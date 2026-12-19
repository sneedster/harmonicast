package io.github.sneedster.harmonicast

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException

/** A temporary failure to read the queue is not end of playback. Only a
 * natural song end can retry unattended. A failed button press must never
 * skip a different song several seconds later. All calls use the main thread. */
internal class QueueRecovery(
    private val scope: CoroutineScope,
    private val notice: (String) -> Unit,
) {
    private var timer: Job? = null
    private var action: (() -> Unit)? = null
    val waiting get() = timer != null
    var streamFailed = false
        private set

    fun reset() {
        timer?.cancel()
        timer = null
        action = null
        streamFailed = false
        notice("")
    }

    fun retryNow() {
        if (waiting) retryByTap()
    }

    /** A delayed tap from an old notice never becomes a normal Skip. */
    fun retryByTap() {
        val retry = action ?: return
        reset()
        retry()
    }

    /** Media3 has already exhausted its own file or stream retries. Keep
     * this distinct from waiting for metadata for the following queue row. */
    fun offerStreamRetry(current: () -> Boolean, retry: () -> Unit) {
        reset()
        streamFailed = true
        action = { if (current()) retry() }
        notice("Couldn’t play this song. Retry or choose Next.")
    }

    fun failed(error: Exception, attempt: Int?, current: () -> Boolean, retry: () -> Unit) {
        reset()
        if (!current()) return
        action = { if (current()) retry() }
        val status = (error as? PlexRequestFailure)?.status
        val transient = error is IOException || status == 408 || status == 429 || status in 500..599
        val after = if (transient && attempt != null) delays.getOrNull(attempt) else null
        if (after == null) {
            notice(when (status) {
                401, 403 -> "Plex denied access. Check your account and music library."
                else -> "Couldn’t load the next song. The queue is still here."
            })
            return
        }
        notice("Waiting for Plex · retry ${checkNotNull(attempt) + 1} of ${delays.size}")
        timer = scope.launch {
            delay(after)
            timer = null
            retryByTap()
        }
    }

    private companion object {
        val delays = longArrayOf(1_000L, 3_000L, 8_000L)
    }
}
