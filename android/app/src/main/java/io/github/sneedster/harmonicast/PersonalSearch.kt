package io.github.sneedster.harmonicast

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal data class ResultPage<T>(val items: List<T>, val next: Int?, val total: Int? = null)

/** Each result type advances by the server's raw offset, independently of
 * duplicate/unavailable rows, errors, and the other two search requests. */
internal class PersonalSearch<T>(
    private val scope: CoroutineScope,
    private val id: (T) -> String,
) {
    var items by mutableStateOf(emptyList<T>())
        private set
    var loading by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var total by mutableStateOf<Int?>(null)
        private set
    private var offset by mutableStateOf<Int?>(null)
    val hasMore: Boolean get() = offset != null
    private var job: Job? = null
    private var generation = 0L
    private var fetch: (suspend (Int) -> ResultPage<T>)? = null

    fun clear() {
        generation++
        job?.cancel()
        job = null
        items = emptyList()
        offset = null
        total = null
        loading = false
        failed = false
        fetch = null
    }

    fun start(debounceMillis: Long = 0, request: suspend (Int) -> ResultPage<T>) {
        clear()
        offset = 0
        fetch = request
        load(debounceMillis)
    }

    fun more() = load(0)

    private fun load(debounceMillis: Long) {
        val next = offset ?: return
        val request = fetch ?: return
        val expected = generation
        if (loading) return
        loading = true
        failed = false
        job = scope.launch {
            try {
                delay(debounceMillis)
                val page = request(next)
                currentCoroutineContext().ensureActive()
                if (expected != generation) return@launch
                require(page.next == null || page.next > next) { "Plex did not advance the result page" }
                items = (items + page.items).distinctBy(id)
                total = page.total
                offset = page.next
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (expected == generation) failed = true }
            finally { if (expected == generation) loading = false }
        }
    }
}
