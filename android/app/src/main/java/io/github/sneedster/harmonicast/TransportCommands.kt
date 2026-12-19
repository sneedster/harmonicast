package io.github.sneedster.harmonicast

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Main-thread transport. Relative actions are FIFO. An explicit new selection
 * invalidates both the old waiters and the operation currently talking to Plex.
 */
internal class TransportCommands(
    private val scope: CoroutineScope,
    private val failed: (Exception) -> Unit,
    private val idle: () -> Unit = {},
) {
    private val actions = ArrayDeque<suspend () -> Unit>()
    private var worker: Job? = null
    val busy: Boolean get() = worker != null

    fun reset() {
        actions.clear()
        val old = worker
        worker = null
        old?.cancel()
    }

    fun submit(action: suspend () -> Unit) {
        actions.addLast(action)
        if (worker != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (actions.isNotEmpty()) {
                    currentCoroutineContext().ensureActive()
                    try {
                        actions.removeFirst().invoke()
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        failed(e)
                    } catch (e: Exception) {
                        failed(e)
                    }
                }
            } finally {
                if (worker === currentCoroutineContext()[Job]) {
                    worker = null
                    idle()
                }
            }
        }
        worker = job
        job.start()
    }
}
