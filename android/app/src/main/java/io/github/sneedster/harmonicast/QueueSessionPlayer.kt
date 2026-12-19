package io.github.sneedster.harmonicast

import androidx.annotation.OptIn
import androidx.media3.common.*
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi

// The queue and history live in the service. The decoder only knows about
// the current item and, sometimes, a speculative gapless successor.
@OptIn(UnstableApi::class)
internal fun Player.Commands.withQueueControls(): Player.Commands = buildUpon()
    .remove(Player.COMMAND_GET_TIMELINE)
    .remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
    .remove(Player.COMMAND_SEEK_TO_MEDIA_ITEM)
    .remove(Player.COMMAND_SET_SHUFFLE_MODE)
    .remove(Player.COMMAND_SET_REPEAT_MODE)
    .add(Player.COMMAND_SEEK_TO_NEXT)
    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
    .build()

/** Apply the same command policy at connection and on every decoder update.
 * ForwardingPlayer normally forwards raw availability changes. Those can
 * silently disable Previous or Next in a connected controller after prepare. */
@OptIn(UnstableApi::class)
internal abstract class QueueSessionPlayer(player: Player) : ForwardingPlayer(player) {
    private var lastDecoderCommands: Player.Commands? = null
    private var sessionCommands = Player.Commands.EMPTY

    override fun getAvailableCommands(): Player.Commands {
        val raw = super.getAvailableCommands()
        if (lastDecoderCommands != raw) {
            sessionCommands = raw.withQueueControls()
            lastDecoderCommands = raw
        }
        return sessionCommands
    }

    override fun isCommandAvailable(command: Int) = availableCommands.contains(command)

    override fun addListener(listener: Player.Listener) {
        super.addListener(QueueListener(listener).also { it.announced = availableCommands })
    }

    override fun removeListener(listener: Player.Listener) {
        super.removeListener(QueueListener(listener))
    }

    // Equality depends only on the original listener, just as it does in
    // ForwardingPlayer. This also lets setPlayer detach from the old decoder.
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    private data class QueueListener(val target: Player.Listener) : Player.Listener {
        lateinit var announced: Player.Commands
        private var changed = false

        override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
            val visible = availableCommands.withQueueControls()
            if (visible == announced) return
            announced = visible
            changed = true
            target.onAvailableCommandsChanged(visible)
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (!events.contains(Player.EVENT_AVAILABLE_COMMANDS_CHANGED)) {
                target.onEvents(player, events)
                return
            }
            if (changed) {
                changed = false
                target.onEvents(player, events)
                return
            }
            // A private preload alone must not trigger a public command event.
            if (events.size() == 1) return
            val remaining = FlagSet.Builder()
            for (i in 0 until events.size()) {
                val event = events.get(i)
                if (event != Player.EVENT_AVAILABLE_COMMANDS_CHANGED) remaining.add(event)
            }
            target.onEvents(player, Player.Events(remaining.build()))
        }

        // Player.Listener uses Java default no-ops. Kotlin's "by target"
        // skips those methods, so the session would miss every other event.
        override fun onTimelineChanged(timeline: Timeline, reason: Int) = target.onTimelineChanged(timeline, reason)
        override fun onMediaItemTransition(item: MediaItem?, reason: Int) = target.onMediaItemTransition(item, reason)
        override fun onTracksChanged(tracks: Tracks) = target.onTracksChanged(tracks)
        override fun onMediaMetadataChanged(metadata: MediaMetadata) = target.onMediaMetadataChanged(metadata)
        override fun onPlaylistMetadataChanged(metadata: MediaMetadata) = target.onPlaylistMetadataChanged(metadata)
        override fun onIsLoadingChanged(loading: Boolean) = target.onIsLoadingChanged(loading)
        override fun onLoadingChanged(loading: Boolean) = target.onLoadingChanged(loading)
        override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) =
            target.onTrackSelectionParametersChanged(parameters)
        override fun onPlayerStateChanged(ready: Boolean, state: Int) = target.onPlayerStateChanged(ready, state)
        override fun onPlaybackStateChanged(state: Int) = target.onPlaybackStateChanged(state)
        override fun onPlayWhenReadyChanged(ready: Boolean, reason: Int) = target.onPlayWhenReadyChanged(ready, reason)
        override fun onPlaybackSuppressionReasonChanged(reason: Int) = target.onPlaybackSuppressionReasonChanged(reason)
        override fun onIsPlayingChanged(playing: Boolean) = target.onIsPlayingChanged(playing)
        override fun onRepeatModeChanged(mode: Int) = target.onRepeatModeChanged(mode)
        override fun onShuffleModeEnabledChanged(enabled: Boolean) = target.onShuffleModeEnabledChanged(enabled)
        override fun onPlayerError(error: PlaybackException) = target.onPlayerError(error)
        override fun onPlayerErrorChanged(error: PlaybackException?) = target.onPlayerErrorChanged(error)
        override fun onPositionDiscontinuity(reason: Int) = target.onPositionDiscontinuity(reason)
        override fun onPositionDiscontinuity(before: Player.PositionInfo, after: Player.PositionInfo, reason: Int) =
            target.onPositionDiscontinuity(before, after, reason)
        override fun onPlaybackParametersChanged(parameters: PlaybackParameters) = target.onPlaybackParametersChanged(parameters)
        override fun onSeekBackIncrementChanged(ms: Long) = target.onSeekBackIncrementChanged(ms)
        override fun onSeekForwardIncrementChanged(ms: Long) = target.onSeekForwardIncrementChanged(ms)
        override fun onMaxSeekToPreviousPositionChanged(ms: Long) = target.onMaxSeekToPreviousPositionChanged(ms)
        override fun onAudioSessionIdChanged(id: Int) = target.onAudioSessionIdChanged(id)
        override fun onAudioAttributesChanged(attributes: AudioAttributes) = target.onAudioAttributesChanged(attributes)
        override fun onVolumeChanged(volume: Float) = target.onVolumeChanged(volume)
        override fun onSkipSilenceEnabledChanged(enabled: Boolean) = target.onSkipSilenceEnabledChanged(enabled)
        override fun onDeviceInfoChanged(info: DeviceInfo) = target.onDeviceInfoChanged(info)
        override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) = target.onDeviceVolumeChanged(volume, muted)
        override fun onVideoSizeChanged(size: VideoSize) = target.onVideoSizeChanged(size)
        override fun onSurfaceSizeChanged(width: Int, height: Int) = target.onSurfaceSizeChanged(width, height)
        override fun onRenderedFirstFrame() = target.onRenderedFirstFrame()
        override fun onCues(cues: List<Cue>) = target.onCues(cues)
        override fun onCues(cues: CueGroup) = target.onCues(cues)
        override fun onMetadata(metadata: Metadata) = target.onMetadata(metadata)
    }
}
