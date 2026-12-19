package io.github.sneedster.harmonicast

import android.content.Context
import android.content.Intent
import java.util.UUID

/**
 * The library service must be exported for Auto. App-only start actions do
 * not pass through MediaSession.onConnect. Bind them to this process and
 * never put this value in a browsable item, URL, notification text or log.
 * A notification's immutable PendingIntent can only invoke its own action.
 */
internal object PlaybackServiceRequests {
    const val ACTIVATE = "io.github.sneedster.harmonicast.ACTIVATE"
    private const val EXTRA = "io.github.sneedster.harmonicast.REQUEST"
    private val process = UUID.randomUUID().toString()

    fun create(context: Context, action: String): Intent =
        Intent(context, HarmonicastMediaService::class.java).setAction(action).putExtra(EXTRA, process)

    fun accepts(intent: Intent): Boolean {
        if (intent.action?.startsWith("io.github.sneedster.harmonicast.") != true) return false
        return runCatching { intent.getStringExtra(EXTRA) == process }.getOrDefault(false)
    }
}
