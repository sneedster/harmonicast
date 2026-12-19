package io.github.sneedster.harmonicast

import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import java.io.IOException
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class QueueRecoveryTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var message = ""
    private var retries = 0
    private var selected = true
    private val recovery = QueueRecovery(scope) { message = it }
    private fun tick(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun fail(error: Exception = IOException("Private connection string"), attempt: Int? = 0) {
        recovery.failed(error, attempt, { selected }) { retries++ }
    }
    @After fun stop() { recovery.reset(); scope.cancel() }

    @Test fun shortOutageBacksOffThreeTimesAndThenRequiresAnExplicitTap() {
        for ((attempt, time) in listOf(1000L, 3000L, 8000L).withIndex()) {
            fail(if (attempt == 0) IOException() else PlexRequestFailure(503), attempt)
            assertTrue(recovery.waiting)
            assertTrue(message.contains("retry ${attempt + 1} of 3"))
            tick(time - 1)
            assertEquals(attempt, retries)
            tick(1)
            assertEquals(attempt + 1, retries)
            assertFalse(recovery.waiting)
            assertEquals("", message)
        }
        fail(attempt = 3)
        tick(60_000)
        assertFalse(recovery.waiting)
        assertEquals(3, retries)
        assertTrue(message.isNotBlank() && "Private" !in message)
        recovery.retryByTap()
        recovery.retryByTap()
        assertEquals(4, retries)
    }

    @Test fun manualCommandsAndAuthenticationFailuresNeverRunUnattended() {
        fail(attempt = null)
        tick(20_000)
        recovery.retryNow()
        assertEquals(0, retries)
        recovery.retryByTap()
        assertEquals(1, retries)
        for (code in listOf(401, 403, 404)) {
            fail(PlexRequestFailure(code))
            assertFalse(recovery.waiting)
            recovery.retryNow()
            tick(30_000)
            assertEquals(1, retries)
        }
    }

    @Test fun aStreamRetryCanOnlyReopenTheSameSongOnAnExplicitTap() {
        fail()
        recovery.offerStreamRetry({ selected }) { retries++ }
        assertTrue(recovery.streamFailed)
        assertFalse(recovery.waiting)
        tick(30_000)
        recovery.retryNow()
        assertEquals(0, retries)
        selected = false
        recovery.retryByTap()
        assertEquals(0, retries)
        assertFalse(recovery.streamFailed)
        selected = true
        recovery.offerStreamRetry({ selected }) { retries++ }
        repeat(2) { recovery.retryByTap() }
        assertEquals(1, retries)
        assertEquals("", message)
    }

    @Test fun aNetworkOrQueueSignalCanRetryOnceAndCannotSkipTheNewSong() {
        fail()
        tick(200)
        recovery.retryNow()
        recovery.retryNow()
        tick(20_000)
        recovery.retryByTap()
        assertEquals(1, retries)
        assertEquals("", message)
    }

    @Test fun changesToQueueProfileOrPauseCancelOldRetries() {
        fail()
        selected = false
        tick(1_000)
        assertEquals(0, retries)
        assertFalse(recovery.waiting)
        assertEquals("", message)
        selected = true
        fail()
        recovery.reset()
        recovery.retryByTap()
        tick(5_000)
        assertEquals(0, retries)
    }
}
