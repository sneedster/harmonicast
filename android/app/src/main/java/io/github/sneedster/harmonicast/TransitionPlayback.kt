package io.github.sneedster.harmonicast

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Report only completed handoffs. The second decoder's media clock includes
 * any real startup delay or buffering. A plan alone is never a completed mix. */
internal enum class JoinReason(val detail: String) {
    GAPLESS("Gapless mode is on."),
    ALBUM("The two tracks are in album order."),
    REPEAT("Both queue entries are the same recording."),
    EDGES("The recordings need their full intro and ending."),
    ANALYSIS("Matching loudness data was unavailable."),
    TIMING("There was too little time to start the mix."),
    BUFFERING("The second player was unavailable or still buffering."),
    BLEND("Smart mix"),
}

internal data class TrackJoin(val songId: String, val reason: JoinReason, val playedMs: Long = 0L) {
    val summary: String get() = when {
        reason != JoinReason.BLEND -> "Gapless · ${reason.detail}"
        playedMs < 100 -> "Smart mix · The incoming track had just started."
        else -> "Smart mix · ${String.format(java.util.Locale.getDefault(), "%.1f", playedMs / 1_000.0)} s of overlap"
    }
}

internal data class AudioHandoff(
    val selection: PreparedTrack,
    val level: Float,
    val player: ExoPlayer?,
    val join: TrackJoin,
    val fading: Boolean,
)

/**
 * Main-thread owner of one speculative track. Gapless joins use the same
 * decoder timeline. Only a measured overlap allocates a second player, which
 * becomes the session player without restarting the incoming track.
 */
internal class TransitionPlayback(
    private val scope: CoroutineScope,
    private val active: () -> ExoPlayer,
    private val source: () -> LocalHarmonicastCore?,
    private val allowed: () -> Boolean,
    private val preferences: () -> TransitionSettings,
    private val mediaItem: (Song) -> MediaItem,
    private val newPlayer: () -> ExoPlayer,
    private val failed: (Exception) -> Unit,
    private val onAudibleIntro: () -> Unit,
) {
    private class Outro(val player: ExoPlayer, val join: TrackJoin, val ended: (TrackJoin, Boolean) -> Unit) {
        var playedMs = join.playedMs
    }
    private var outro: Outro? = null
    private var preparation: Job? = null
    private var leveling: Job? = null
    private var pausedStandby: Job? = null
    private var level = 1f
    private var nextLevel = 1f
    private var expected: PreparedTrack? = null
    private var secondary: ExoPlayer? = null
    private var secondaryListener: Player.Listener? = null
    private var resolving = false
    private var overlapping = false
    private var deferredSettings = false
    private var staged = false
    private var gaplessReason = JoinReason.GAPLESS

    /** Never destroy a playing intro to change the next transition. If a
     * blend is audible, carry the new settings to the handoff instead. */
    fun settingsChanged() {
        deferredSettings = true
        if (!overlapping) trackChanged(level)
    }

    /** Also called after adopting an already audible incoming track. */
    fun trackChanged(knownLevel: Float? = null) {
        val recheckLevel = knownLevel == null || deferredSettings
        deferredSettings = false
        reset()
        val player = active()
        val settings = preferences()
        level = knownLevel ?: 1f
        player.volume = level
        val song = player.currentMediaItem?.localConfiguration?.tag as? Song ?: return
        val core = source() ?: return
        if (recheckLevel && (settings.levelVolume || level != 1f)) {
            leveling = scope.launch {
                val target = if (settings.levelVolume) {
                    sound(core, song, settings.mode == TransitionMode.SMART)?.level(song.albumSequenceId != null) ?: 1f
                } else 1f
                val from = level
                if (target == from) return@launch
                // Smooth a late gain lookup, including enabling leveling mid-track.
                for (step in 1..20) {
                    if (overlapping) return@launch
                    level = from + (target - from) * step / 20f
                    player.volume = level
                    delay(20)
                }
            }
        }
        schedule()
    }

    fun playingChanged(playing: Boolean) {
        pausedStandby?.cancel()
        pausedStandby = null
        val current = active()
        // At STATE_ENDED, isPlaying becomes false even though playWhenReady
        // remains true. Do not translate that callback into a user pause.
        val ending = !playing && current.playWhenReady && current.playbackState == Player.STATE_ENDED
        if (overlapping && !ending) secondary?.playWhenReady = playing
        if (playing) schedule()
        else if (!ending && !overlapping && !staged && preparation?.isActive == true) {
            // On a long pause release an unused decoder. A partially audible
            // blend stays in place so resuming cannot replay the intro.
            pausedStandby = scope.launch {
                delay(15_000)
                if (current === active() && !current.isPlaying && !overlapping && !staged) cancelNext()
            }
        }
    }

    /** A buffering intro can still be paused or lose focus without another
     * isPlaying change. Only play the outro while playback is requested. */
    fun syncOutro() {
        val old = outro?.player ?: return
        val current = active()
        old.playWhenReady = current.playWhenReady &&
            current.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
    }

    fun queueChanged() {
        val prediction = expected
        if (prediction != null && source()?.stillNext(prediction) == true) return
        if (prediction != null || resolving) cancelNext()
        if (deferredSettings) settingsChanged() else schedule()
    }

    fun seeked() {
        cancelNext()
        if (deferredSettings) settingsChanged() else schedule()
    }

    /** Re-evaluate on play, transport idle, duration discovery and queue changes. */
    fun schedule() {
        if (preparation?.isActive == true || expected != null || !allowed()) return
        val player = active()
        val core = source() ?: return
        val current = player.currentMediaItem ?: return
        val settings = preferences()
        if (!player.isPlaying || settings.mode == TransitionMode.OFF) return
        preparation = scope.launch {
            try {
                while (player.duration <= 0 || remaining(player) > 35_000) {
                    if (player.duration <= 0) delay(1000)
                    else delay((remaining(player) - 35_000).coerceIn(50, 30_000))
                    if (!allowed() || !player.isPlaying) return@launch
                }
                if (!allowed() || !player.isPlaying || remaining(player) <= 0) return@launch
                resolving = true
                val epoch = core.mixEpoch()
                val prediction = core.prepareNext(requirePlayable = true) ?: run {
                    if (core.mixEpoch() != epoch) return@launch
                    core.refillForPlayback(epoch)
                    if (core.mixEpoch() != epoch) return@launch
                    core.prepareNext(requirePlayable = true)
                } ?: return@launch
                currentCoroutineContext().ensureActive()
                if (!allowed() || core.mixEpoch() != epoch || !core.stillNext(prediction)) return@launch
                resolving = false
                expected = prediction
                val next = mediaItem(prediction.song)
                val first = current.localConfiguration?.tag as? Song
                val second = prediction.song
                val smart = settings.mode == TransitionMode.SMART && first != null && first.id != second.id &&
                    (first.albumSequenceId == null || first.albumSequenceId != second.albumSequenceId)
                val budget = (remaining(player) - 1500).coerceIn(0L, 4000L)
                val pair = if (smart || settings.levelVolume) withTimeoutOrNull(budget) {
                    coroutineScope {
                        val a = async { if (smart) sound(core, first, true) else null }
                        val b = async { sound(core, second, smart) }
                        a.await() to b.await()
                    }
                } else null
                currentCoroutineContext().ensureActive()
                if (!allowed() || !core.stillNext(prediction)) {
                    cancelNext()
                    return@launch
                }
                nextLevel = if (settings.levelVolume) pair?.second?.level(second.albumSequenceId != null) ?: 1f else 1f
                // An old Plex analysis for a replaced file can describe a
                // different ending. Never fade the wrong part of that recording.
                val outgoing = pair?.first?.takeIf { kotlin.math.abs(it.durationMs - player.duration) <= 750 }
                val plan = SmartTransitions.plan(outgoing, pair?.second, settings)
                if (plan == null || remaining(player) < plan.overlapMs + 250) {
                    val incoming = pair?.second
                    val reason = when {
                        settings.mode == TransitionMode.GAPLESS -> JoinReason.GAPLESS
                        first?.id == second.id -> JoinReason.REPEAT
                        first?.albumSequenceId != null && first.albumSequenceId == second.albumSequenceId -> JoinReason.ALBUM
                        outgoing != null && incoming != null && outgoing.followedBy(incoming) -> JoinReason.ALBUM
                        plan != null || budget == 0L -> JoinReason.TIMING
                        outgoing?.edges == null || incoming?.edges == null -> JoinReason.ANALYSIS
                        else -> JoinReason.EDGES
                    }
                    queueGapless(player, next, reason)
                } else {
                    blend(core, player, prediction, next, plan)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive) {
                    failed(e)
                    cancelNext()
                }
            } finally {
                if (preparation === currentCoroutineContext()[Job]) resolving = false
            }
        }
    }

    private suspend fun sound(core: LocalHarmonicastCore, song: Song, edges: Boolean): TrackSound? = try {
        core.soundFor(song, edges)
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { null } // Optional analysis can never veto a playable song.

    private fun remaining(player: Player) = player.duration - player.currentPosition

    private fun queueGapless(player: ExoPlayer, next: MediaItem, reason: JoinReason = JoinReason.BUFFERING) {
        if (player.mediaItemCount != 1 || player.playbackState == Player.STATE_ENDED) {
            cancelNext()
            return
        }
        gaplessReason = reason
        staged = true
        player.addMediaItem(next)
    }

    private suspend fun blend(core: LocalHarmonicastCore, player: ExoPlayer, prediction: PreparedTrack,
        next: MediaItem, plan: BlendPlan) {
        // Don't open a second audio stream for the entire song.
        while (remaining(player) > plan.overlapMs + 12_000 || !player.isPlaying) {
            delay(if (!player.isPlaying) 250 else (remaining(player) - plan.overlapMs - 12_000).coerceIn(50, 2000))
        }
        val incoming = try { newPlayer() } catch (e: Exception) {
            failed(e)
            queueGapless(player, next)
            return
        }
        secondary = incoming
        fun fallback(reason: JoinReason = JoinReason.BUFFERING) {
            if (secondary !== incoming) return
            secondary = null
            overlapping = false
            player.volume = level
            secondaryListener = null
            incoming.release()
            if (core.stillNext(prediction) && allowed()) queueGapless(player, next, reason) else cancelNext()
        }
        try {
            incoming.volume = 0f
            incoming.playbackParameters = player.playbackParameters
            val listener = object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    // Run outside the callback on a failed secondary player's event thread.
                    scope.launch { fallback() }
                }
            }
            secondaryListener = listener
            incoming.addListener(listener)
            incoming.setMediaItem(next)
            incoming.prepare()
            while (secondary === incoming || outro?.player === player) {
                val left = remaining(player)
                if (outro != null) {
                    // Sample here so a later seek isn't counted as overlap.
                    outro?.playedMs = incoming.currentPosition
                    if (left <= 0 || player.playbackState != Player.STATE_READY) {
                        endOutro(completed = left <= 0 || player.playbackState == Player.STATE_ENDED)
                        return
                    }
                }
                if (left <= 0) return
                if (!player.isPlaying) {
                    delay(200)
                    continue
                }
                if (left > plan.overlapMs) {
                    delay((left - plan.overlapMs).coerceIn(10, 500))
                    continue
                }
                if (!overlapping) {
                    val analyzed = plan.incomingDurationMs
                    if (incoming.playbackState != Player.STATE_READY || !core.stillNext(prediction) || !allowed()) {
                        fallback()
                        return
                    }
                    if (analyzed != null && (incoming.duration <= 0 || kotlin.math.abs(incoming.duration - analyzed) > 750)) {
                        fallback(JoinReason.ANALYSIS)
                        return
                    }
                    overlapping = true
                    incoming.volume = plan.gains(0).second * nextLevel
                    incoming.play()
                }
                if (incoming.playbackState != Player.STATE_READY) {
                    val recovering = incoming.playbackState == Player.STATE_BUFFERING && incoming.currentPosition > 0L
                    if (recovering) {
                        // An audible intro is already underway. Let the same decoder
                        // recover, and preserve it at handoff even if still buffering.
                        player.volume = level
                        delay(40)
                        continue
                    }
                    fallback()
                    return
                }
                // Buffering or late startup may put the incoming clock behind.
                // Keep the original outro audible until the new track catches up.
                val elapsed = (plan.overlapMs - left).coerceAtMost(incoming.currentPosition + 150)
                val (outGain, inGain) = plan.gains(elapsed)
                player.volume = level * outGain
                incoming.volume = nextLevel * inGain
                // play() can start a silent lead-in. Wait for both the media
                // clock and the gain envelope before changing Now Playing.
                if (secondary === incoming && inGain > 0f && incoming.isPlaying && incoming.currentPosition > 0L) {
                    onAudibleIntro()
                }
                delay(20)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            failed(e)
            if (outro?.player === player) endOutro(completed = false) else fallback()
        }
    }

    /** A Next tap during audible overlap should not replay the start. A silent
     * standby or a changed queue still goes through ordinary transport. */
    fun skipIntoBlend(): AudioHandoff? {
        if (!overlapping || !active().isPlaying || secondary?.isPlaying != true ||
            (secondary?.currentPosition ?: 0L) <= 0L) return null
        return finish()
    }

    /** Only an exact, still-eligible occurrence can leave the request queue. */
    fun finish(automaticItem: MediaItem? = null, onOutroEnd: ((TrackJoin, Boolean) -> Unit)? = null): AudioHandoff? {
        val prediction = expected ?: return null
        val incoming = secondary
        val started = if (automaticItem != null) staged && automaticItem.mediaId == prediction.song.id
            else overlapping && incoming?.currentMediaItem?.mediaId == prediction.song.id &&
                incoming.playWhenReady && (incoming.playbackState == Player.STATE_READY ||
                    incoming.playbackState == Player.STATE_BUFFERING && incoming.currentPosition > 0L)
        if (!started || !allowed() || source()?.consumePrepared(prediction) != true) return null
        expected = null
        staged = false
        secondaryListener?.let { incoming?.removeListener(it) }
        secondaryListener = null
        secondary = null
        val join = if (incoming == null) TrackJoin(prediction.song.id, gaplessReason)
            else TrackJoin(prediction.song.id, JoinReason.BLEND, incoming.currentPosition.coerceAtLeast(0))
        if (onOutroEnd != null && incoming != null) {
            // Ownership changes once. Keep this same gain loop running until
            // the outro ends, with no reset or seek of the incoming player.
            outro = Outro(active(), join, onOutroEnd)
        } else {
            preparation?.cancel()
            preparation = null
            overlapping = false
        }
        return AudioHandoff(prediction, nextLevel, incoming, join, fading = outro != null)
    }

    fun endOutro(completed: Boolean = false, reschedule: Boolean = true): Boolean {
        val tail = outro ?: return false
        outro = null
        preparation?.cancel()
        preparation = null
        overlapping = false
        level = nextLevel
        active().volume = level
        tail.ended(tail.join.copy(playedMs = tail.playedMs), completed)
        tail.player.release()
        if (reschedule) trackChanged(level)
        return true
    }

    fun cancelNext(): PreparedTrack? {
        endOutro(reschedule = false)
        pausedStandby?.cancel()
        pausedStandby = null
        val prediction = expected
        preparation?.cancel()
        preparation = null
        resolving = false
        expected = null
        val old = secondary
        secondaryListener = null
        secondary = null
        if (overlapping) active().volume = level
        overlapping = false
        old?.release()
        if (staged) {
            staged = false
            val player = active()
            val start = player.currentMediaItemIndex + 1
            if (start in 1 until player.mediaItemCount) player.removeMediaItems(start, player.mediaItemCount)
        }
        return prediction
    }

    fun reset() {
        cancelNext()
        leveling?.cancel()
        leveling = null
    }
}
