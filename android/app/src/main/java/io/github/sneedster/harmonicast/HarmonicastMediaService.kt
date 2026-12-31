package io.github.sneedster.harmonicast

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.ConnectionResult
import androidx.media3.session.CommandButton
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import java.util.concurrent.atomic.AtomicReference
import androidx.compose.runtime.mutableStateOf

class HarmonicastMediaService : MediaLibraryService() {
    private lateinit var player: ExoPlayer
    private var mediaLibrarySession: MediaLibrarySession? = null
    private var bindingLegacyBrowser = false
    private lateinit var api: AppStorage
    private lateinit var core: HarmonicastCore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var webSocket: CoreSubscription? = null
    private var webSocketReconnectJob: kotlinx.coroutines.Job? = null
    private var webSocketGeneration = 0
    private var webSocketStopped = false
    private val currentIsAuto = AtomicReference(false)
    private val androidAutoControllers = mutableSetOf<MediaSession.ControllerInfo>()
    private val autoSearches = mutableMapOf<MediaSession.ControllerInfo, AutoLibrarySearch>()
    private lateinit var carConnection: androidx.car.app.connection.CarConnection
    private var carProjectionConnected: Boolean? = null
    private var guestRoomStartedForAuto = false
    private val carConnectionObserver = androidx.lifecycle.Observer<Int> { type ->
        val wasConnected = carProjectionConnected == true
        carProjectionConnected = type == androidx.car.app.connection.CarConnection.CONNECTION_TYPE_PROJECTION
        Log.i("HarmonicastAuto", "Car projection connected: $carProjectionConnected")
        // Only a new projection connection opens sharing. Repeated notifications must
        // not reopen a room the user closed, and pre-existing manual rooms stay theirs.
        if (carProjectionConnected == true && !wasConnected && !roomShareState.value.enabled && roomStartJob?.isActive != true) {
            enableGuestControl(startedForAuto = true)
        } else if (carProjectionConnected == false && guestRoomStartedForAuto) {
            disableGuestControl()
        }
        if (carProjectionConnected == true && androidAutoControllers.isNotEmpty()) claimAndroidAutoPlayback()
    }

    // Legacy Media3 controllers expire after inactivity, not when projection ends.
    // Use them only until the platform's initial connection query completes.
    private fun hasAndroidAutoAuthority() = carProjectionConnected ?: androidAutoControllers.isNotEmpty()
    private val cacheConnectivity by lazy { getSystemService(android.net.ConnectivityManager::class.java) }
    private val cacheNetworkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            scope.launch {
                if (::player.isInitialized) {
                    recovery.retryNow()
                    scheduleQueueCache()
                }
            }
        }
    }
    private var queueCacheJob: kotlinx.coroutines.Job? = null
    private var restoreJob: kotlinx.coroutines.Job? = null
    private var activated = false
    private var queueRefillJob: kotlinx.coroutines.Job? = null
    private var positionSaveJob: kotlinx.coroutines.Job? = null
    private var plexTimelineTracker = PlexTimelineTracker()
    private data class TimelineObservation(val epoch: Long, val target: PlaybackState, val timeline: PlexPlaybackTimeline)
    private var plexTimelineEpoch = 0L
    private var plexTimelineTarget: PlaybackState? = null
    private val plexTimelineUpdates = kotlinx.coroutines.channels.Channel<TimelineObservation>(
        capacity = 32, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    private var plexTimelineWorker: kotlinx.coroutines.Job? = null
    private var plexTimelineClosed = false
    private var previousMediaItem: MediaItem? = null
    private data class HistoryItem(val mediaItem: MediaItem, val isAuto: Boolean, val occurrence: Long)
    private var replaying: HistoryItem? = null
    private var occurrence = 0L
    private var recordedOccurrence = -1L
    private var failedOccurrence = -1L
    private var pauseGeneration = 0L
    private var statePublication: kotlinx.coroutines.Job? = null
    private var selectionRequest: ListenableFuture<*>? = null
    private val playbackHistory = PlaybackHistory<HistoryItem>()
    private val recovery = QueueRecovery(scope) { queueNotice.value = it }
    private val commands: TransportCommands = TransportCommands(scope,
        failed = { Log.w("HarmonicastMedia", "Transport failed (${it.javaClass.simpleName})") },
        idle = { reportPlexPlaybackState(); transitions.schedule() },
    )
    private val transitions: TransitionPlayback by lazy {
        TransitionPlayback(scope, { player }, { core as? LocalHarmonicastCore },
            { nativeOutput == null && !nativeOutputBusy && !commands.busy && !playbackHistory.hasForward &&
                selectionRequest?.isDone != false && !webSocketStopped },
            { TransitionSettings.read(api.storage) }, ::createMediaItem, { buildPlayer(false) },
            { Log.w("HarmonicastMedia", "Preparation failed (${it.javaClass.simpleName})") }, ::startBlend)
    }
    private data class RoomPlayer(val address: String, val code: String, val name: String)
    private val roomPlayers = mutableMapOf<String, RoomPlayer>()
    private var nativeParticipant: String? = null
    private var nativeOutput: NativePlaybackHost? = null
    private var nativeWakeLock: android.os.PowerManager.WakeLock? = null
    private var nativeOutputBusy = false
    private var nativeRequestGeneration = 0
    private var guestRoomGateway: GuestRoomGateway? = null
    private var nearbyRoomHost: NearbyRoomHost? = null
    private var roomStartJob: kotlinx.coroutines.Job? = null
    private var roomAccessGuard: PlexRoomAccessGuard? = null
    private var roomStartGeneration = 0
    private var guestRoomLifecycleJob: kotlinx.coroutines.Job? = null
    private val idleRecovery = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val power = context.getSystemService(android.os.PowerManager::class.java)
            if (!power.isDeviceIdleMode && ::player.isInitialized && nativeOutput == null &&
                player.playWhenReady && player.playerError?.errorCode in 2000..2009) {
                player.prepare()
            }
        }
    }

    companion object {
        private const val ROOT_ID = "harmonicast:root"
        const val EXTRA_QUEUE_INDEX = "queueIndex"
        internal const val RETRY_QUEUE_ACTION = "io.github.sneedster.harmonicast.RETRY_QUEUE"
        const val EXTRA_MIX_MODE = "mixMode"
        private const val QUEUE_ID = "harmonicast:queue"
        private const val QUEUE_PAGE_PREFIX = "harmonicast:queue-page:"
        private const val HOME_ID = "harmonicast:home"
        private const val PRESETS_ID = "harmonicast:presets"
        private const val PLAYLISTS_ID = "harmonicast:playlists"
        private const val PLAYLIST_ID_PREFIX = "harmonicast:playlist:"
        private const val PLAYLIST_PAGE_PREFIX = "harmonicast:playlist-page:"
        private const val SAVED_LIST_PREFIX = "harmonicast:saved:"
        private const val COMMAND_PLAY_SIMILAR = "io.github.sneedster.harmonicast.PLAY_SIMILAR"
        private const val COMMAND_VOTE_UP = "io.github.sneedster.harmonicast.VOTE_UP"
        private const val COMMAND_VOTE_DOWN = "io.github.sneedster.harmonicast.VOTE_DOWN"
        private val VOTE_UP_COMMAND = SessionCommand(COMMAND_VOTE_UP, Bundle())
        private val VOTE_DOWN_COMMAND = SessionCommand(COMMAND_VOTE_DOWN, Bundle())
        private const val COMMAND_CLEAR_QUEUE = "io.github.sneedster.harmonicast.CLEAR_QUEUE"
        const val CLAIM_PLAYBACK_ACTION = "io.github.sneedster.harmonicast.CLAIM_PLAYBACK"
        const val START_RANDOM_PLAYBACK_ACTION = "io.github.sneedster.harmonicast.START_RANDOM_PLAYBACK"
        const val START_COLLECTION_ACTION = "io.github.sneedster.harmonicast.START_COLLECTION"
        const val SKIP_PLAYBACK_ACTION = "io.github.sneedster.harmonicast.SKIP_PLAYBACK"
        const val TRANSITION_SETTINGS_ACTION = "io.github.sneedster.harmonicast.TRANSITION_SETTINGS"
        const val CACHE_SETTINGS_ACTION = "io.github.sneedster.harmonicast.CACHE_SETTINGS"
        const val RELOAD_PROFILE_ACTION = "io.github.sneedster.harmonicast.RELOAD_PROFILE"
        const val ENABLE_GUEST_CONTROL_ACTION = "io.github.sneedster.harmonicast.ENABLE_GUEST_CONTROL"
        const val TRANSFER_PLAYBACK_ACTION = "io.github.sneedster.harmonicast.TRANSFER_PLAYBACK"
        const val TAKE_BACK_PLAYBACK_ACTION = "io.github.sneedster.harmonicast.TAKE_BACK_PLAYBACK"
        internal val queueNotice = mutableStateOf("")
        internal val currentJoin = mutableStateOf<TrackJoin?>(null)
        val nativeOutputStatus = mutableStateOf("")
        val nativeOutputActive = mutableStateOf(false)
        const val DISABLE_GUEST_CONTROL_ACTION = "io.github.sneedster.harmonicast.DISABLE_GUEST_CONTROL"
        val roomShareState = mutableStateOf(RoomShareState())
        val roomPlaybackDevices = mutableStateOf<Map<String, String>>(emptyMap())
        private val PLAY_SIMILAR_COMMAND = SessionCommand(COMMAND_PLAY_SIMILAR, Bundle())
        private val CLEAR_QUEUE_COMMAND = SessionCommand(COMMAND_CLEAR_QUEUE, Bundle())
    }

    private val musicAttributes = AudioAttributes.Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).setUsage(C.USAGE_MEDIA).build()

    @OptIn(UnstableApi::class)
    private fun buildPlayer(focus: Boolean): ExoPlayer = ExoPlayer.Builder(this, equalizerRenderers(this))
        .setAudioAttributes(musicAttributes, focus)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()

    private fun observePlayer(exoPlayer: ExoPlayer) {
        exoPlayer.addListener(object : Player.Listener {
            private var resumeAfterClear = false

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                if (player !== exoPlayer) return
                transitions.cancelNext()
                Log.e("HarmonicastMedia", "Playback failed (${error.errorCodeName})")
                val source = api.profile.personalSource
                val item = exoPlayer.currentMediaItem
                if (nativeOutput != null || item == null) return
                val failedAt = occurrence
                failedOccurrence = failedAt
                val local = source?.let { api.offline?.uri(it, item.mediaId) }
                // A full download may finish after this track was prepared as a stream.
                // Retry once using that complete file, preserving position and intent.
                if (error.errorCode in 2000..2009 && local != null && item.localConfiguration?.uri?.scheme != "file") {
                    val position = exoPlayer.currentPosition
                    val play = exoPlayer.playWhenReady
                    exoPlayer.setMediaItem(item.buildUpon().setUri(local).build(), position)
                    exoPlayer.prepare()
                    exoPlayer.playWhenReady = play
                } else {
                    recovery.offerStreamRetry(current = {
                        player === exoPlayer && occurrence == failedAt && exoPlayer.playerError != null &&
                            nativeOutput == null && !nativeOutputBusy && !commands.busy && !webSocketStopped
                    }) {
                        // Preparing the same player retries the original position.
                        // Never dequeue or re-publish this as a new song.
                        exoPlayer.prepare()
                        exoPlayer.play()
                    }
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (player !== exoPlayer || nativeOutput != null) return
                if (state == Player.STATE_ENDED) {
                    // Clearing a rejected item may emit its own ENDED event.
                    // Only an actual track can complete here.
                    if (exoPlayer.currentMediaItem == null) return
                    reportPlexPlaybackState(PlexPlaybackState.STOPPED)
                    val handoff = transitions.finish()
                    if (handoff?.player != null) adoptPlayer(handoff)
                    else advance("ended")
                } else if (state == Player.STATE_IDLE) transitions.cancelNext()
            }

            override fun onEvents(player: Player, events: Player.Events) {
                // Gain automation can produce 50 volume-only callbacks a second.
                // A fade alone never changes the timeline or scrobble threshold.
                if (player === this@HarmonicastMediaService.player &&
                    (events.size() != 1 || !events.contains(Player.EVENT_VOLUME_CHANGED))) reportPlexPlaybackState()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (player !== exoPlayer) return
                transitions.syncOutro()
                if (!playWhenReady) {
                    pauseGeneration++
                    recovery.reset()
                }
            }

            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                if (player === exoPlayer) transitions.syncOutro()
            }

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo, reason: Int) {
                if (player === exoPlayer && (reason == Player.DISCONTINUITY_REASON_SEEK ||
                        reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)) {
                    recovery.reset()
                    transitions.seeked()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (player !== exoPlayer) return
                if (isPlaying) {
                    failedOccurrence = -1L
                    if (recovery.streamFailed) recovery.reset()
                }
                transitions.playingChanged(isPlaying)
                syncCurrentPlaybackState(isPlaying)
                if (isPlaying) startPositionSaving() else stopPositionSaving()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (player !== exoPlayer) return
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && mediaItem != null) {
                    val handoff = transitions.finish(mediaItem)
                    val previous = previousMediaItem
                    if (previous != null) {
                        reportPlexPlaybackState(PlexPlaybackState.STOPPED, previous)
                        recordPlaybackEvent(previous, "complete", 1.0)
                    }
                    if (handoff == null) {
                        // A new head won the race at the decoder boundary. Never
                        // consume that request on behalf of the item just replaced.
                        // clearMediaItems() may queue the null-item callback
                        // behind this event. Wait until that callback has
                        // published its new occurrence before advancing once.
                        transitions.cancelNext()
                        resumeAfterClear = true
                        player.clearMediaItems()
                        return
                    }
                    currentIsAuto.set(!handoff.selection.expected.isManual)
                    if (player.currentMediaItemIndex > 0) player.removeMediaItems(0, player.currentMediaItemIndex)
                    acceptCurrentItem(mediaItem, handoff)
                } else {
                    val resume = resumeAfterClear && mediaItem == null
                    resumeAfterClear = false
                    acceptCurrentItem(mediaItem)
                    if (resume) advance("ended")
                }
            }
        })
    }

    // Keep the speculative Media3 item private. The Request queue is the public list.
    @OptIn(UnstableApi::class)
    private fun sessionPlayer(exoPlayer: ExoPlayer): Player =
        object : QueueSessionPlayer(exoPlayer) {
            // Some Media3 clients share objects in-process. The platform
            // compatibility session also reads localConfiguration.uri into
            // METADATA_KEY_MEDIA_URI before IPC. Give both only public fields.
            // The service and receiver still use the original ExoPlayer item.
            override fun getCurrentMediaItem(): MediaItem? = exoPlayer.currentMediaItem?.let {
                MediaItem.Builder().setMediaId(it.mediaId).setMediaMetadata(it.mediaMetadata).build()
            }

            override fun play() {
                nativeOutput?.let { it.play(true); return }
                if (exoPlayer.playbackState == Player.STATE_ENDED && queueNotice.value.isNotEmpty()) {
                    recovery.retryByTap()
                    return
                }
                if (exoPlayer.playerError != null) exoPlayer.prepare()
                super.play()
            }
            override fun pause() { nativeOutput?.let { it.play(false); return }; super.pause() }
            override fun setPlayWhenReady(value: Boolean) { nativeOutput?.let { it.play(value); return }; super.setPlayWhenReady(value) }
            override fun prepare() {
                // The receiver already owns the prepared media while playback is
                // transferred. Media controllers may call prepare() before play();
                // reloading here would seek back to the stopped local player's
                // stale position every time the host resumed playback.
                if (nativeOutput != null) return
                super.prepare()
            }
            override fun seekTo(positionMs: Long) { nativeOutput?.let { it.seek(positionMs); return }; super.seekTo(positionMs) }
            override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
                nativeOutput?.let { it.seek(positionMs); return }; super.seekTo(mediaItemIndex, positionMs)
            }
            override fun stop() { nativeOutput?.let { it.play(false); return }; super.stop() }

            override fun hasNextMediaItem(): Boolean {
                return true
            }

            override fun seekToPrevious() {
                goBack()
            }

            override fun seekToPreviousMediaItem() {
                goBack(forcePrevious = true)
            }

            override fun seekToNext() {
                advance("skip")
            }

            override fun seekToNextMediaItem() {
                advance("skip")
            }
        }

    // Invalidate only the affected folder. Refreshing on every queue event
    // interrupts scrolling on head units that reload their current screen.
    private val mixChanges = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SmartPlaylistStore.KEY) refreshForYou()
        if (key == MixPresetStore.KEY) mediaLibrarySession?.notifyChildrenChanged(PRESETS_ID, autoPresets().size, null)
    }

    private fun refreshForYou() {
        mediaLibrarySession?.notifyChildrenChanged(HOME_ID, forYouItems().size, null)
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
        api = AppStorage(prefs, this)
        prefs.registerOnSharedPreferenceChangeListener(mixChanges)
        core = harmonicastCore(api)
        AcquisitionRuntime.get(this).start()

        val exoPlayer = buildPlayer(true)
        player = exoPlayer
        observePlayer(exoPlayer)
        val forwardingPlayer = sessionPlayer(exoPlayer)
        cacheConnectivity.registerDefaultNetworkCallback(cacheNetworkCallback)
        carConnection = androidx.car.app.connection.CarConnection(this)
        carConnection.type.observeForever(carConnectionObserver)
        androidx.core.content.ContextCompat.registerReceiver(
            this, idleRecovery,
            android.content.IntentFilter(android.os.PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        Log.d("HarmonicastMedia", "Playback service created")

        connectWebSocket()

        val callback = object : MediaLibrarySession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): ConnectionResult {
                val allowed = MediaControllerAccess.allowed(this@HarmonicastMediaService, controller)
                Log.i("HarmonicastMedia", "Controller ${controller.packageName} uid=${controller.uid} allowed=$allowed")
                if (!allowed) return ConnectionResult.reject()

                // The car is the authoritative playback endpoint while it is
                // connected. Claim immediately instead of leaving a phone or
                // browser session in control and waiting for a manual action.
                if (isAndroidAutoController(controller)) {
                    androidAutoControllers.add(controller)
                    if (hasAndroidAutoAuthority()) claimAndroidAutoPlayback()
                }

                // Android Auto is a MediaBrowser controller. The default
                // connection result does not grant the library commands it
                // uses to load the root, browse the request queue, or return
                // search results. Keep this explicit: a normal phone
                // MediaController happens to work with the defaults, which
                // otherwise makes an Auto regression easy to miss.
                // Starting a search and fetching its results need separate grants.
                val availableSessionCommands = ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    .add(SessionCommand.COMMAND_CODE_LIBRARY_SEARCH)
                    .add(SessionCommand.COMMAND_CODE_LIBRARY_GET_SEARCH_RESULT)
                    .add(SessionCommand.COMMAND_CODE_LIBRARY_GET_CHILDREN)
                    .add(SessionCommand.COMMAND_CODE_LIBRARY_GET_ITEM)
                    .add(SessionCommand.COMMAND_CODE_LIBRARY_GET_LIBRARY_ROOT)
                    .add(PLAY_SIMILAR_COMMAND)
                    .add(CLEAR_QUEUE_COMMAND)
                    .add(VOTE_UP_COMMAND)
                    .add(VOTE_DOWN_COMMAND)
                    .build()

                val availablePlayerCommands = ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                    .add(Player.COMMAND_PLAY_PAUSE)
                    .add(Player.COMMAND_STOP)
                    .add(Player.COMMAND_GET_METADATA)
                    .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
                    .build()
                    .withQueueControls()

                return ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(availableSessionCommands)
                    .setAvailablePlayerCommands(availablePlayerCommands)
                    .build()
            }

            override fun onDisconnected(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
            ) {
                autoSearches.remove(controller)?.clear()
                if (isAndroidAutoController(controller)) {
                    androidAutoControllers.remove(controller)
                }
                super.onDisconnected(session, controller)
            }

            override fun onGetLibraryRoot(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<MediaItem>> {
                val root = MediaItem.Builder()
                    .setMediaId(ROOT_ID)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .setTitle("Harmonicast")
                            .setDisplayTitle("Harmonicast")
                            .setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST)
                            .build()
                    )
                    .build()
                return Futures.immediateFuture(LibraryResult.ofItem(root, params))
            }

            override fun onGetChildren(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                if (page < 0 || pageSize <= 0) {
                    return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
                }
                // The host can page inside any folder, including a "More"
                // folder. Slice after building the absolute playback handles.
                // Legacy clients may request Int.MAX_VALUE rows at once.
                fun browsePage(items: List<MediaItem>): LibraryResult<ImmutableList<MediaItem>> {
                    val start = minOf(items.size.toLong(), page.toLong() * pageSize)
                    val end = minOf(items.size.toLong(), start + pageSize)
                    return LibraryResult.ofItemList(items.subList(start.toInt(), end.toInt()), params)
                }
                if (parentId == ROOT_ID) {
                    val items = listOf(
                        MediaItem.Builder().setMediaId(HOME_ID).setMediaMetadata(
                            MediaMetadata.Builder().setTitle("For you").setDisplayTitle("For you")
                                .setSubtitle("Library shuffle, mixes and smart playlists").setIsPlayable(false).setIsBrowsable(true)
                                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()
                        ).build(),
                        MediaItem.Builder().setMediaId(QUEUE_ID).setMediaMetadata(
                            MediaMetadata.Builder().setTitle("Request queue").setDisplayTitle("Request queue")
                                .setSubtitle("Tracks added by listeners").setIsPlayable(false).setIsBrowsable(true)
                                .setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST).build()
                        ).build(),
                        MediaItem.Builder().setMediaId(PLAYLISTS_ID).setMediaMetadata(
                            MediaMetadata.Builder().setTitle("Plex playlists").setDisplayTitle("Plex playlists")
                                .setSubtitle("Browse your personal playlists").setIsPlayable(false).setIsBrowsable(true)
                                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS).build()
                        ).build(),
                    )
                    val libraryRoot = if (api.profile.mode == HomeMode.PERSONAL_PLEX) listOf(
                        MediaItem.Builder().setMediaId(AutoLibraryBrowser.ROOT).setMediaMetadata(
                            MediaMetadata.Builder().setTitle("Library").setIsBrowsable(true).setIsPlayable(false)
                                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()).build()
                    ) else emptyList()
                    return Futures.immediateFuture(browsePage(items + libraryRoot))
                }
                if (parentId == HOME_ID) {
                    return Futures.immediateFuture(browsePage(forYouItems()))
                }
                if (parentId == PRESETS_ID) {
                    return Futures.immediateFuture(browsePage(autoPresets().map(::mixActionItem)))
                }
                if (AutoLibraryBrowser.handles(parentId)) {
                    return scope.future {
                        try {
                            val active = core
                            val nodes = AutoLibraryBrowser(active.library).children(parentId)
                            check(active === core)
                            val album = AutoLibraryBrowser.albumId(parentId)
                            val actions = if (album != null && nodes.isNotEmpty()) collectionActions(AutoCollection.ALBUM, album)
                                else emptyList()
                            val items = actions + nodes.mapIndexed { index, node -> node.song?.let { song ->
                                val track = createMediaItem(song)
                                if (album == null) track else track.buildUpon()
                                    .setMediaId(AutoCollection.ALBUM.from(album, PlaylistStart(index, song.id))).build()
                            } ?: MediaItem.Builder()
                                .setMediaId(SessionMediaItems.id(node.id)).setMediaMetadata(MediaMetadata.Builder().setTitle(SessionMediaItems.text(node.title))
                                    .setSubtitle(SessionMediaItems.text(node.subtitle)).setIsBrowsable(true).setIsPlayable(false)
                                    .setExtras(Bundle().apply {
                                        putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", if (node.id.contains("/browse/")) 2 else 1)
                                        putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 1)
                                    })
                                    .setArtworkUri(MediaArtworkProvider.uri(this@HarmonicastMediaService, node.artwork))
                                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()).build() }
                            browsePage(items)
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) { LibraryResult.ofError(SessionError.ERROR_UNKNOWN) }
                    }
                }
                if (parentId == QUEUE_ID || parentId.startsWith(QUEUE_PAGE_PREFIX)) {
                    return scope.future {
                        try {
                            val active = core
                            val view = active.queue.view()
                            check(active === core)
                            val start = if (parentId == QUEUE_ID) 0 else
                                parentId.removePrefix(QUEUE_PAGE_PREFIX).toInt().also { require(it >= 0) }
                            val end = minOf(view.songs.size.toLong(), start.toLong() + 100).toInt()
                            val items = buildList {
                                for (index in start until end) add(queueBrowserItem(view, index))
                                if (end < view.songs.size) add(MediaItem.Builder().setMediaId(QUEUE_PAGE_PREFIX + end)
                                    .setMediaMetadata(MediaMetadata.Builder().setTitle("More queued tracks")
                                        .setIsBrowsable(true).setIsPlayable(false)
                                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()).build())
                            }
                            browsePage(items)
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) { LibraryResult.ofError(SessionError.ERROR_BAD_VALUE) }
                    }
                }
                if (parentId.startsWith(SAVED_LIST_PREFIX)) {
                    val list = autoSmartLists().firstOrNull { it.id == parentId.removePrefix(SAVED_LIST_PREFIX) }
                        ?: return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
                    val actions = collectionActions(AutoCollection.SMART, list.id)
                    return Futures.immediateFuture(browsePage(actions))
                }
                if (parentId == PLAYLISTS_ID) {
                    return scope.future {
                        val active = core
                        val remote = try { active.library.playlists() }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) {
                            Log.w("HarmonicastMedia", "Could not browse Plex playlists")
                            null
                        }
                        if (active !== core) return@future LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                        val saved = savedSmartLists()
                        if (remote == null && saved.isEmpty()) return@future LibraryResult.ofError(SessionError.ERROR_UNKNOWN)
                        val items = saved.map { playlist ->
                            playlistFolder(SAVED_LIST_PREFIX + playlist.id, playlist.name, "Harmonicast smart playlist")
                        } + remote.orEmpty().map { playlist ->
                            val prefix = if (playlist.smart) "smart:" else ""
                            playlistFolder(PLAYLIST_ID_PREFIX + prefix + encode(playlist.id), playlist.title,
                                if (playlist.trackCount > 0) "${playlist.trackCount} tracks" else "Playlist")
                        }
                        browsePage(items)
                    }
                }
                if (parentId.startsWith(PLAYLIST_ID_PREFIX) || parentId.startsWith(PLAYLIST_PAGE_PREFIX)) {
                    return scope.future {
                        try {
                            val active = core
                            val later = parentId.startsWith(PLAYLIST_PAGE_PREFIX)
                            val raw = parentId.removePrefix(if (later) PLAYLIST_PAGE_PREFIX else PLAYLIST_ID_PREFIX)
                            val offset = if (later) raw.substringBefore(':').toInt().also { require(it > 0) } else 0
                            val handle = if (later) raw.substringAfter(':') else raw
                            val kind = if (handle.startsWith("smart:")) AutoCollection.PLEX_SMART else AutoCollection.PLAYLIST
                            val playlistId = java.net.URLDecoder.decode(handle.removePrefix("smart:"), "UTF-8")
                            val result = active.library.playlistPage(playlistId, offset)
                            check(active === core) { "Plex library changed" }
                            val items = buildList {
                                if (!later) addAll(collectionActions(kind, playlistId))
                                result.tracks.forEachIndexed { index, song ->
                                    val start = PlaylistStart(result.positions[index], song.id, result.occurrences.getOrNull(index)?.itemId)
                                    val id = kind.from(playlistId, start)
                                    add(createMediaItem(song).buildUpon().setMediaId(SessionMediaItems.id(id)).build())
                                }
                                result.nextOffset?.let { next ->
                                    require(next > offset)
                                    val id = PLAYLIST_PAGE_PREFIX + next + ":" + handle
                                    add(MediaItem.Builder().setMediaId(SessionMediaItems.id(id)).setMediaMetadata(
                                        MediaMetadata.Builder().setTitle("More tracks").setIsBrowsable(true).setIsPlayable(false)
                                            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()
                                    ).build())
                                }
                            }
                            browsePage(items)
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) {
                            Log.w("HarmonicastMedia", "Could not browse Plex playlist tracks")
                            LibraryResult.ofError(SessionError.ERROR_UNKNOWN)
                        }
                    }
                }
                return Futures.immediateFuture(browsePage(emptyList()))
            }

            override fun onGetItem(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                mediaId: String
            ): ListenableFuture<LibraryResult<MediaItem>> {
                if (AutoMix.handles(mediaId)) {
                    val choice = autoMix(mediaId)
                        ?: return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
                    return Futures.immediateFuture(LibraryResult.ofItem(mixActionItem(choice), null))
                }
                if (mediaId == PRESETS_ID || mediaId.startsWith(SAVED_LIST_PREFIX)) {
                    val choice = forYouItems().firstOrNull { it.mediaId == mediaId }
                        ?: return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
                    return Futures.immediateFuture(LibraryResult.ofItem(choice, null))
                }
                if (mediaId == ROOT_ID) {
                    return Futures.immediateFuture(LibraryResult.ofItem(
                        MediaItem.Builder()
                            .setMediaId(ROOT_ID)
                            .setMediaMetadata(
                                MediaMetadata.Builder()
                                    .setIsBrowsable(true)
                                    .setIsPlayable(false)
                                    .setTitle("Harmonicast")
                                    .setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST)
                                    .build()
                            )
                            .build(),
                        null
                    ))
                }
                return scope.future {
                    try {
                        if (mediaId.startsWith(QueueView.PREFIX)) {
                            val active = core
                            val view = active.queue.view()
                            val index = view.indexOfRow(mediaId)
                            if (index == null || active !== core) return@future LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                            return@future LibraryResult.ofItem(queueBrowserItem(view, index), null)
                        }
                        val current = core.playback.snapshot().nowPlaying.song
                        val song = current?.takeIf { it.id == mediaId }
                            ?: core.queue.songs().firstOrNull { it.id == mediaId }
                        if (song == null) LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                        else LibraryResult.ofItem(createMediaItem(song), null)
                    } catch (e: Exception) {
                        Log.e("HarmonicastMedia", "onGetItem failed", e)
                        LibraryResult.ofError(SessionError.ERROR_UNKNOWN)
                    }
                }
            }

            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>
            ): ListenableFuture<MutableList<MediaItem>> {
                Log.d("HarmonicastMedia", "onAddMediaItems: ${mediaItems.size} items")
                if (mediaItems.any { AutoCollection.handles(it.mediaId) }) {
                    return Futures.immediateFuture(mediaItems.map { playlistActionItem(it.mediaId, SessionMediaItems.text(it.mediaMetadata.title?.toString().orEmpty())) }.toMutableList())
                }
                return scope.future {
                    // Legacy controllers may send the entire browsed item, or
                    // only its ID. Never trust the controller's URI or metadata.
                    val active = core
                    val queuedSongs = active.queue.songs().asReversed().associateBy { it.id }
                    mediaItems.map { item ->
                        val query = item.requestMetadata.searchQuery
                        if (query != null) {
                            if (query.isBlank()) return@map core.playback.snapshot().nowPlaying.song?.let(::createMediaItem)
                                ?: requireNotNull(dequeueRandomItem()) { "No music available" }
                            val song = core.library.search(query).firstOrNull { it.streamUri != null }
                            requireNotNull(song) { "No music matched the voice request" }
                            return@map createMediaItem(song)
                        }
                        val song = queuedSongs[item.mediaId] ?: fetchPlexSong(item.mediaId)
                        check(active === core) { "Plex library changed" }
                        createMediaItem(active.library.refreshLegacyArtist(requireNotNull(song) { "Track unavailable" }))
                    }.toMutableList()
                }
            }

            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
                startIndex: Int,
                startPositionMs: Long,
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                replaceTransport()
                return resolveSelection(mediaSession, controller, mediaItems, startIndex, startPositionMs)
                    .also { selectionRequest = it }
            }

            private fun resolveSelection(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
                startIndex: Int,
                startPositionMs: Long,
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                val actionId = mediaItems.singleOrNull()?.mediaId.orEmpty()
                val queueIndex = mediaItems.singleOrNull()?.requestMetadata?.extras?.getInt(EXTRA_QUEUE_INDEX, -1) ?: -1
                val row = actionId.startsWith(QueueView.PREFIX)
                if (row || queueIndex >= 0) return scope.future {
                    val active = core
                    val view = active.queue.view()
                    val index = if (row) requireNotNull(view.indexOfRow(actionId)) { "Queue changed. Select the track again." }
                        else queueIndex
                    val song = requireNotNull(view.songs.getOrNull(index)?.takeIf { row || it.id == actionId }) {
                        "Queue changed. Select the track again."
                    }
                    val playable = active.library.refreshLegacyArtist(song)
                    check(active === core) { "Plex library changed" }
                    val item = createMediaItem(playable)
                    check(active.queue.removeAt(index, song, view.rowId(index))) { "Queue changed" }
                    refreshAndroidAutoQueue(refreshBrowser = true)
                    playbackHistory.discardForward()
                    currentIsAuto.set(false)
                    MediaSession.MediaItemsWithStartPosition(listOf(item), 0, 0)
                }
                if (AutoMix.handles(actionId)) {
                    return scope.future {
                        val mix = requireNotNull(autoMix(actionId)) { "Mix no longer available" }
                        mix.preset?.let { MixPresetStore(api.storage).apply(it) }
                        playbackHistory.discardForward()
                        player.currentMediaItem?.let { RecentTrackPlays(api.storage).record(it.mediaId, System.currentTimeMillis()) }
                        val item = dequeueRandomItem(mix.mode)
                        MediaSession.MediaItemsWithStartPosition(item?.let(::listOf) ?: emptyList(), 0, 0)
                    }
                }
                if (AutoCollection.handles(actionId)) {
                    return scope.future {
                        val active = core
                        val size = AutoCollection.parse(actionId).enqueue(active, ::autoSmartLists) { active === core }
                        check(active === core && size > 0) { "No playable tracks in this selection" }
                        val (item, isAuto) = requireNotNull(nextPlayable(active)) { "No playable tracks in this selection" }
                        check(active === core)
                        playbackHistory.discardForward()
                        currentIsAuto.set(isAuto)
                        refreshAndroidAutoQueue(refreshBrowser = true)
                        MediaSession.MediaItemsWithStartPosition(listOf(item), 0, 0)
                    }
                }
                currentIsAuto.set(false)
                return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            }

            override fun onPlaybackResumption(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
                val state = core.playback.snapshot()
                val saved = state.nowPlaying.song?.let { song ->
                    val playable = if (runCatching { core.library.streamUrl(song) }.isSuccess) core.library.refreshLegacyArtist(song)
                        else core.library.track(song.id)
                    playable?.let(::createMediaItem)
                }
                if (saved != null) {
                    currentIsAuto.set(state.isAutoQueue)
                    MediaSession.MediaItemsWithStartPosition(
                        listOf(saved),
                        0,
                        (state.positionSeconds * 1_000).toLong().coerceAtLeast(0),
                    )
                } else {
                    val item = dequeueRandomItem()
                    MediaSession.MediaItemsWithStartPosition(item?.let(::listOf) ?: emptyList(), 0, 0)
                }
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle,
            ): ListenableFuture<SessionResult> {
                return scope.future {
                    try {
                        when (customCommand.customAction) {
                            COMMAND_VOTE_UP, COMMAND_VOTE_DOWN -> {
                                if (!canRateCurrentTrack()) return@future SessionResult(SessionError.ERROR_INVALID_STATE)
                                core.guests.vote(customCommand.customAction == COMMAND_VOTE_UP)
                                refreshCurrentRating()
                                SessionResult(SessionResult.RESULT_SUCCESS)
                            }
                            COMMAND_PLAY_SIMILAR -> {
                                Log.d("HarmonicastMedia", "Android Auto requested Artist Radio queue")
                                val added = core.queue.radio()
                                updateCustomLayout(core.queue.songs().any { it.isRadio })
                                refreshAndroidAutoQueue(refreshBrowser = true)
                                Log.d("HarmonicastMedia", "Queued $added Artist Radio songs from Android Auto")
                                SessionResult(SessionResult.RESULT_SUCCESS, Bundle().apply { putInt("added", added) })
                            }
                            COMMAND_CLEAR_QUEUE -> {
                                Log.d("HarmonicastMedia", "Android Auto requested queue clear")
                                core.queue.clear()
                                updateCustomLayout(false)
                                refreshAndroidAutoQueue(refreshBrowser = true)
                                SessionResult(SessionResult.RESULT_SUCCESS)
                            }
                            CLAIM_PLAYBACK_ACTION -> {
                                Log.d("HarmonicastMedia", "Phone requested playback takeover")
                                core.playback.claim()
                                resumeSharedPlayback()
                                SessionResult(SessionResult.RESULT_SUCCESS)
                            }
                            else -> SessionResult(SessionError.ERROR_NOT_SUPPORTED)
                        }
                    } catch (e: Exception) {
                        Log.e("HarmonicastMedia", "Android Auto custom command failed", e)
                        SessionResult(SessionError.ERROR_UNKNOWN)
                    }
                }
            }

            override fun onSearch(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                Log.d("HarmonicastMedia", "onSearch for: $query")
                val search = autoSearches.getOrPut(browser) { AutoLibrarySearch(scope, { core.library }) }
                val pending = search.search(query)
                scope.launch {
                    try {
                        val results = pending.await()
                        Log.d("HarmonicastMedia", "Search results found: ${results.size}")
                        session.notifySearchResultChanged(browser, query, results.size, params)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        // Finish legacy requests for superseded prefixes without another Plex read.
                        if (kotlinx.coroutines.currentCoroutineContext().isActive) {
                            session.notifySearchResultChanged(browser, query, 0, params)
                        } else throw e
                    } catch (e: Exception) {
                        Log.e("HarmonicastMedia", "Search failed", e)
                        session.notifySearchResultChanged(browser, query, 0, params)
                    }
                }
                return Futures.immediateFuture(LibraryResult.ofVoid())
            }

            override fun onGetSearchResult(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                Log.d("HarmonicastMedia", "onGetSearchResult for: $query")
                return scope.future {
                    try {
                        val search = autoSearches.getOrPut(browser) { AutoLibrarySearch(scope, { core.library }) }
                        val items = search.page(query, page, pageSize).map(::createMediaItem)
                        Log.d("HarmonicastMedia", "Returning ${items.size} search items")
                        LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
                    } catch (e: Exception) {
                        Log.e("HarmonicastMedia", "Get search result failed", e)
                        LibraryResult.ofError(SessionError.ERROR_UNKNOWN)
                    }
                }
            }

        }

        val sessionActivityIntent = packageManager.getLaunchIntentForPackage(packageName)
        val sessionActivityPendingIntent = sessionActivityIntent?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        mediaLibrarySession = MediaLibrarySession.Builder(this, forwardingPlayer, callback).apply {
            // Media3 routes its own notification and headset intents using
            // the session's URI. Keep that route unique to this session.
            setId(java.util.UUID.randomUUID().toString())
            if (sessionActivityPendingIntent != null) {
                setSessionActivity(sessionActivityPendingIntent)
            }
            setCustomLayout(customLayout(false))
        }.build()

        Log.d("HarmonicastMedia", "Session built successfully")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // System media-button intents continue through Media3's own path.
        if (intent == null || !PlaybackServiceRequests.accepts(intent))
            return super.onStartCommand(intent, flags, startId)
        when (intent.action) {
            PlaybackServiceRequests.ACTIVATE -> activatePlayback()
            TRANSFER_PLAYBACK_ACTION -> {
                val participant = intent.getStringExtra("participant").orEmpty()
                roomPlayers[participant]?.takeIf { roomShareState.value.enabled }?.let {
                    transferNativePlayback(participant, it.address, it.code)
                }
            }
            TAKE_BACK_PLAYBACK_ACTION -> scope.launch { takeBackNativePlayback(true) }
            START_RANDOM_PLAYBACK_ACTION -> {
                replaceTransport()
                val requested = intent.getStringExtra(EXTRA_MIX_MODE)
                val mode = MixDiscovery.entries.firstOrNull { it.name == requested } ?: MixPresetStore(api.storage).discovery
                playbackHistory.discardForward()
                advance("skip", startMix = mode, startPlayback = true)
            }
            START_COLLECTION_ACTION -> {
                replaceTransport()
                playbackHistory.discardForward()
                advance("skip", startPlayback = true)
            }
            SKIP_PLAYBACK_ACTION -> advance("skip")
            RETRY_QUEUE_ACTION -> recovery.retryByTap()
            TRANSITION_SETTINGS_ACTION -> transitions.settingsChanged()
            CACHE_SETTINGS_ACTION -> {
                api.profile.personalSource?.let { api.offline?.resetCacheWork(it) }
                scheduleQueueCache()
            }
            RELOAD_PROFILE_ACTION -> reloadProfile()
            ENABLE_GUEST_CONTROL_ACTION -> enableGuestControl()
            DISABLE_GUEST_CONTROL_ACTION -> disableGuestControl()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (nativeOutput != null) showNativeOutputNotification()
        else super.onUpdateNotification(session, startInForegroundRequired)
    }

    private fun showNativeOutputNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        manager.createNotificationChannel(android.app.NotificationChannel("native-output", "Playback on another device", android.app.NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 56, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val takeBack = PendingIntent.getService(this, 56, PlaybackServiceRequests.create(this, TAKE_BACK_PLAYBACK_ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = android.app.Notification.Builder(this, "native-output")
            .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle("Harmonicast")
            .setContentText("Playing through another device").setOngoing(true).setContentIntent(open)
            .addAction(android.app.Notification.Action.Builder(null, "Take playback back", takeBack).build()).build()
        startForeground(1056, notification)
    }

    private fun transferNativePlayback(participant: String, address: String, code: String) {
        if (roomAccessGuard?.permitsRequests() != true) {
            nativeOutputStatus.value = "Playback transfer requires a configured Plex music library on both devices"
            return
        }
        if (hasAndroidAutoAuthority()) {
            nativeOutputStatus.value = "Android Auto is still connected. Disconnect from the car or wireless adapter before playing on the TV."
            return
        }
        if (nativeOutputBusy || nativeOutput != null) {
            nativeOutputStatus.value = "Take playback back before choosing another room player."
            return
        }
        val generation = ++nativeRequestGeneration
        nativeOutputBusy = true
        nativeOutputStatus.value = "Connecting to room player…"
        scope.launch {
            var candidate: NativePlaybackHost? = null
            try {
                require(player.currentMediaItem != null) { "Choose a track before transferring" }
                val output = NativePlaybackHost.pair(this@HarmonicastMediaService, address.trim(), code.trim())
                candidate = output
                if (generation != nativeRequestGeneration || participant !in roomPlayers || roomAccessGuard?.permitsRequests() != true) {
                    output.close(); return@launch
                }
                val current = player.currentMediaItem ?: run { output.close(); return@launch }
                val position = player.currentPosition
                val playing = player.playWhenReady
                nativeOutput = output
                nativeParticipant = participant
                transitions.reset()
                player.pause()
                player.stop()
                stopPositionSaving()
                output.load(current, position, playing)
                nativeWakeLock = (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                    .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Harmonicast:NativeOutput").also { it.acquire() }
                showNativeOutputNotification()
                nativeOutputActive.value = true
                nativeOutputStatus.value = "Playing on ${roomPlayers[participant]?.name ?: "room device"}"
                output.monitor(scope, update = { ended ->
                    if (nativeOutput === output) {
                        if (roomAccessGuard?.permitsRequests() != true) {
                            scope.launch { takeBackNativePlayback(false) }
                        } else {
                            publishNativePlayback(output)
                            if (ended) advance("ended")
                        }
                    }
                }, failed = {
                    if (nativeOutput === output) scope.launch { takeBackNativePlayback(false) }
                })
            } catch (e: Exception) {
                if (candidate != null && nativeOutput === candidate) {
                    nativeOutputBusy = false
                    takeBackNativePlayback(false)
                } else candidate?.close()
                nativeOutputStatus.value = NativePlaybackProtocol.connectionError(e)
            } finally { nativeOutputBusy = false }
        }
    }

    private suspend fun publishNativePlayback(output: NativePlaybackHost) {
        val item = player.currentMediaItem ?: return
        val metadata = item.mediaMetadata
        val saved = core.playback.snapshot().nowPlaying.song
        val song = if (saved?.id == item.mediaId) saved else core.library.track(item.mediaId)
            ?: Song(item.mediaId, metadata.title?.toString().orEmpty(), metadata.artist?.toString().orEmpty(), metadata.albumTitle?.toString().orEmpty())
        core.playback.publishAt(song, output.playing, currentIsAuto.get(), output.position / 1000.0)
        reportPlexPlaybackState()
    }

    private suspend fun takeBackNativePlayback(resume: Boolean) {
        if (nativeOutputBusy) return
        val output = nativeOutput ?: return
        nativeOutputBusy = true
        nativeParticipant?.let { roomPlayers.remove(it) }
        roomPlaybackDevices.value = roomPlayers.mapValues { it.value.name }
        val position = output.position
        val wasPlaying = output.playing
        try {
            val stopped = output.stop()
            // If the acknowledgement was lost, leave the phone paused. The receiver
            // has an independent five-second lease and cannot continue indefinitely.
            nativeOutput = null
            nativeParticipant = null
            nativeWakeLock?.let { if (it.isHeld) it.release() }
            nativeWakeLock = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            nativeOutputActive.value = false
            player.seekTo(position)
            player.prepare()
            player.playWhenReady = resume && stopped && wasPlaying
            syncCurrentPlaybackState(player.isPlaying)
            core.playback.savePosition(position / 1000.0)
            nativeOutputStatus.value = if (resume && stopped) "Playback returned to this device" else "Receiver disconnected; playback is paused here"
        } finally {
            nativeOutputBusy = false
            reportPlexPlaybackState()
            transitions.schedule()
        }
    }

    private fun enableGuestControl(startedForAuto: Boolean = false) {
        val source = api.profile.personalSource
        if (source == null || !PlexAccessPolicy.forSource(source).canHostRoom) {
            disableGuestControl("Choose a Plex music library and leave the joined room before hosting")
            return
        }
        if (roomShareState.value.enabled || roomStartJob?.isActive == true) return
        guestRoomStartedForAuto = startedForAuto
        val generation = ++roomStartGeneration
        val guard = PlexRoomAccessGuard(source, { api.profile.personalSource }, LocalPlexClient(api.storage)::canAccessMusicLibrary)
        roomAccessGuard = guard
        roomShareState.value = RoomShareState(checkingAccess = true)
        roomStartJob = scope.launch {
            val access = guard.refresh()
            if (generation != roomStartGeneration || roomAccessGuard !== guard) return@launch
            if (access != PlexRoomAccess.AVAILABLE) {
                disableGuestControl(when (access) {
                    PlexRoomAccess.DENIED -> "Plex access is unavailable for this music library. Choose an accessible library before hosting."
                    PlexRoomAccess.SOURCE_CHANGED -> "Plex source or room participation changed. Open the room again."
                    else -> "Could not verify Plex access. Check the connection and open the room again."
                })
                return@launch
            }
            startVerifiedGuestRoom(guard)
        }
    }

    internal fun startVerifiedGuestRoom(guard: PlexRoomAccessGuard, requestedPort: Int = DEFAULT_GUEST_ROOM_PORT) {
        if (!guard.permitsRequests()) return
        try {
            val gateway = GuestRoomGateway(
                this,
                core,
                requestedPort = requestedPort,
                bindAddress = runCatching { NativePlaybackProtocol.localAddress(this) }.getOrDefault("127.0.0.1"),
                displayToggle = {
                    scope.launch {
                        if (!guard.permitsRequests()) return@launch
                        if (player.currentMediaItem == null) advance("skip")
                        else if (nativeOutput != null) nativeOutput?.play(nativeOutput?.playing != true)
                        else if (player.isPlaying) player.pause() else player.play()
                    }
                },
                displaySkip = { if (guard.permitsRequests()) advance("skip") },
                accessAllowed = guard::permitsRequests,
            )
            guestRoomGateway = gateway
            val room = gateway.start()
            scope.launch {
                if (guestRoomGateway === gateway && guard.permitsRequests()) {
                    AcquisitionRuntime.get(this@HarmonicastMediaService).checkAccess(true)
                }
            }
            val nearby = NearbyRoomHost(this, core, room.roomCode, gateway::routeNearby, gateway::touchNearby,
                offerPlayer = { id, value ->
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        val data = runCatching { org.json.JSONObject(value) }.getOrNull()
                        val address = data?.optString("address").orEmpty()
                        val code = data?.optString("code").orEmpty()
                        if (!guard.permitsRequests() || guestRoomGateway !== gateway || !NativePlaybackProtocol.isLocalAddress(address) || code.length != 43) false
                        else {
                            roomPlayers[id] = RoomPlayer(address, code, data?.optString("name")?.take(40).orEmpty().ifBlank { id })
                            roomPlaybackDevices.value = roomPlayers.mapValues { it.value.name }
                            true
                        }
                    }
                },
                removePlayer = { id -> scope.launch {
                    roomPlayers.remove(id)
                    roomPlaybackDevices.value = roomPlayers.mapValues { it.value.name }
                    if (nativeParticipant == id) {
                        while (nativeOutputBusy) delay(50)
                        takeBackNativePlayback(false)
                    }
                } },
            )
            nearbyRoomHost = nearby
            roomShareState.value = room.copy(nearbyAvailable = nearby.start())
            monitorGuestRoom(gateway, guard)
            Log.d("HarmonicastMedia", "Guest room enabled: ${roomShareState.value.roomCode}")
        } catch (e: Exception) {
            guestRoomStartedForAuto = false
            guestRoomGateway?.stop()
            guestRoomGateway = null
            AcquisitionRuntime.get(this).apply { roomAllowed.value = false; roomId.value = "" }
            roomShareState.value = RoomShareState(error = "Could not start the same-Wi-Fi room controller")
            Log.e("HarmonicastMedia", "Could not enable guest room", e)
        }
    }

    private fun monitorGuestRoom(gateway: GuestRoomGateway, guard: PlexRoomAccessGuard) {
        guestRoomLifecycleJob?.cancel()
        guestRoomLifecycleJob = scope.launch {
            var checksUntilRefresh = 6
            while (guestRoomGateway === gateway) {
                delay(10_000)
                if (!guard.permitsRequests()) {
                    disableGuestControl("Room ended because the Plex source or room participation changed")
                    return@launch
                }
                if (--checksUntilRefresh == 0) {
                    checksUntilRefresh = 6
                    val access = guard.refresh()
                    if (guestRoomGateway !== gateway) return@launch
                    if (access in setOf(PlexRoomAccess.DENIED, PlexRoomAccess.SOURCE_CHANGED)) {
                        disableGuestControl("Room ended because Plex access to this music library changed")
                        player.stop()
                        player.clearMediaItems()
                        stopPositionSaving()
                        syncCurrentPlaybackState(false)
                        return@launch
                    }
                }
                if (!gateway.isActive()) {
                    disableGuestControl("Guest room expired after being idle or reaching its four-hour limit")
                    return@launch
                }
            }
        }
    }

    private fun disableGuestControl(message: String = "") {
        guestRoomStartedForAuto = false
        roomStartGeneration++
        roomStartJob?.cancel()
        roomStartJob = null
        roomAccessGuard?.close()
        roomAccessGuard = null
        AcquisitionRuntime.get(this).apply { roomAllowed.value = false; roomId.value = "" }
        nativeRequestGeneration++
        roomPlayers.clear()
        roomPlaybackDevices.value = emptyMap()
        if (nativeOutput != null) {
            val position = nativeOutput!!.position
            nativeOutput?.close()
            nativeOutput = null
            nativeParticipant = null
            nativeWakeLock?.let { if (it.isHeld) it.release() }
            nativeWakeLock = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            nativeOutputActive.value = false
            nativeOutputStatus.value = "Playback transfer ended"
            player.pause()
            player.seekTo(position)
            player.prepare()
            syncCurrentPlaybackState(false)
            scope.launch { core.playback.savePosition(position / 1000.0) }
        }
        guestRoomLifecycleJob?.cancel()
        guestRoomLifecycleJob = null
        guestRoomGateway?.stop()
        guestRoomGateway = null
        nearbyRoomHost?.stop()
        nearbyRoomHost = null
        roomShareState.value = RoomShareState(error = message)
        Log.d("HarmonicastMedia", "Guest room disabled")
    }

    private fun reloadProfile() {
        replaceTransport()
        transitions.reset()
        statePublication?.cancel()
        autoSearches.values.forEach { it.clear() }
        autoSearches.clear()
        reportPlexPlaybackState(PlexPlaybackState.STOPPED)
        queueCacheJob?.cancel(); queueRefillJob?.cancel()
        api.profile.personalSource?.let { api.offline?.resetCacheWork(it) }
        disableGuestControl()
        stopPositionSaving()
        webSocketGeneration += 1
        webSocketReconnectJob?.cancel()
        webSocketReconnectJob = null
        webSocket?.close()
        webSocket = null
        // Stop notifications still describe the old item and must use its original core.
        player.stop()
        player.clearMediaItems()
        api = AppStorage(getSharedPreferences("harmonicast", Context.MODE_PRIVATE), this)
        core = harmonicastCore(api)
        playbackHistory.clear()
        currentIsAuto.set(false)
        previousMediaItem = null
        connectWebSocket()
        refreshAndroidAutoQueue(refreshBrowser = true)
        refreshForYou()
        Log.d("HarmonicastMedia", "Playback profile reloaded: ${api.profile.mode}")
        restorePersonalPlaybackIfIdle()
    }

    private fun connectWebSocket() {
        if (webSocketStopped || !api.profile.homeReady) return
        webSocketReconnectJob?.cancel()
        val generation = ++webSocketGeneration
        webSocket = core.observe(onEvent = { event ->
            try {
                Log.d("HarmonicastMedia", "Core event: $event")
                if (event == CoreEvent.FORCE_SKIP) {
                    // A down-vote targets the displayed song even during its intro.
                    advance("forceSkip")
                } else if (event == CoreEvent.CHANGED) {
                    scope.launch {
                        if (generation != webSocketGeneration || webSocketStopped) return@launch
                        refreshCurrentRating()
                        scheduleQueueCache()
                    }
                } else if (event == CoreEvent.QUEUE_CHANGED) {
                    scope.launch {
                        if (generation != webSocketGeneration || webSocketStopped) return@launch
                        if (recovery.waiting && core is LocalHarmonicastCore &&
                            core.queue.songs().firstOrNull()?.isIndividualRequest == true) recovery.retryNow()
                        transitions.queueChanged()
                        refreshAndroidAutoQueue()
                        scheduleQueueCache()
                    }
                } else if (event == CoreEvent.PLAYER_SESSION_CHANGED) {
                    scope.launch {
                        try {
                            val isActive = core.playback.isActivePlayer()
                            if (hasAndroidAutoAuthority() && !isActive) {
                                // Another client just claimed playback. A
                                // connected Android Auto host always wins it
                                // back, then recreates its local timeline.
                                claimAndroidAutoPlayback()
                            } else if (isActive) {
                                resumeSharedPlayback()
                            } else {
                                Log.d("HarmonicastMedia", "Another device took over playback — pausing")
                                player.pause()
                                stopPositionSaving()
                                queueCacheJob?.cancel(); queueRefillJob?.cancel()
                                api.profile.personalSource?.let { api.offline?.resetCacheWork(it) }
                            }
                        } catch (e: Exception) {
                            Log.e("HarmonicastMedia", "Failed to check player status after session change", e)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("HarmonicastMedia", "Failed to parse WS message", e)
            }
        }, onDisconnected = {
            scope.launch {
                if (webSocketStopped || generation != webSocketGeneration) return@launch
                Log.w("HarmonicastMedia", "Command WebSocket disconnected; reconnecting")
                webSocket = null
                webSocketReconnectJob?.cancel()
                webSocketReconnectJob = scope.launch {
                    delay(1_000)
                    if (!webSocketStopped && generation == webSocketGeneration) {
                        connectWebSocket()
                    }
                }
            }
        })
    }

    private fun isAndroidAutoController(controller: MediaSession.ControllerInfo) =
        controller.packageName == MediaControllerAccess.ANDROID_AUTO && MediaControllerAccess.allowed(this, controller)

    private fun claimAndroidAutoPlayback() {
        if (nativeOutput != null) {
            scope.launch { while (nativeOutputBusy) delay(50); takeBackNativePlayback(false); claimAndroidAutoPlayback() }
            return
        }
        scope.launch {
            try {
                Log.d("HarmonicastMedia", "Android Auto connected — claiming playback")
                core.playback.claim()
                if (!activated) activatePlayback()
                else if (player.currentMediaItem == null && restoreJob?.isActive != true) resumeSharedPlayback()
            } catch (e: Exception) {
                Log.e("HarmonicastMedia", "Android Auto could not claim playback", e)
            }
        }
    }

    /** Refresh Android Auto's stable browsable Request queue state. */
    private fun refreshAndroidAutoQueue(refreshBrowser: Boolean = false) {
        scope.launch {
            try {
                val songs = fetchQueueSongs()
                updateCustomLayout(songs.any { it.isRadio })
                // Do not invalidate the browsed Request queue here. DHU
                // reloads the current browse screen on every invalidation,
                // which prevents scrolling while a live queue is changing.
                // Explicit queue actions
                // originating in Auto request one refresh so its cached
                // browser list promptly reflects a deliberate add or clear.
                if (refreshBrowser) {
                    mediaLibrarySession?.notifyChildrenChanged(QUEUE_ID, minOf(101, songs.size), null)
                }
            } catch (e: Exception) {
                Log.e("HarmonicastMedia", "Failed to refresh Android Auto queue", e)
            }
        }
    }

    private fun queueBrowserItem(view: QueueView, index: Int) =
        createMediaItem(view.songs[index]).buildUpon().setMediaId(view.rowId(index)).build()

    private suspend fun fetchQueueSongs(): List<Song> = core.queue.songs()

    private suspend fun fetchPlexSong(id: String): Song? = try {
        core.library.track(id)
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: Exception) {
        Log.w("HarmonicastMedia", "Could not resolve Plex metadata (${e.javaClass.simpleName})")
        null
    }

    /**
     * A player claim switches the active playback session, but it does not
     * transfer the old device's ExoPlayer timeline. Recreate that timeline on
     * the newly active device from the shared now-playing state so Media3 has
     * an actual stream to control.
     */
    private suspend fun resumeSharedPlayback() {
        val state = core.playback.snapshot()
        val song = state.nowPlaying.song?.let { core.library.refreshLegacyArtist(it) } ?: return
        if (song.id.isBlank()) return

        currentIsAuto.set(state.isAutoQueue)
        val positionMs = (state.positionSeconds * 1_000).toLong().coerceAtLeast(0L)
        if (player.currentMediaItem?.mediaId != song.id) {
            player.setMediaItem(createMediaItem(song), positionMs)
            player.prepare()
        } else {
            player.seekTo(positionMs)
        }

        if (state.nowPlaying.isPlaying) {
            Log.d("HarmonicastMedia", "Resuming shared playback on this device")
            player.play()
        } else {
            player.pause()
        }
    }

    @OptIn(UnstableApi::class)
    private fun customLayout(radioQueueActive: Boolean) = listOf(
        CommandButton.Builder(CommandButton.ICON_THUMB_UP_UNFILLED)
            .setSessionCommand(VOTE_UP_COMMAND)
            .setDisplayName("Thumbs up")
            .setEnabled(canRateCurrentTrack())
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build(),
        CommandButton.Builder(CommandButton.ICON_THUMB_DOWN_UNFILLED)
            .setSessionCommand(VOTE_DOWN_COMMAND)
            .setDisplayName("Thumbs down")
            .setEnabled(canRateCurrentTrack())
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build(),
        CommandButton.Builder(if (radioQueueActive) CommandButton.ICON_CHECK_CIRCLE_FILLED else CommandButton.ICON_RADIO)
            .setSessionCommand(PLAY_SIMILAR_COMMAND)
            .setDisplayName(if (radioQueueActive) "Radio queue ready" else "Queue Artist Radio")
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build(),
        CommandButton.Builder(CommandButton.ICON_QUEUE_REMOVE)
            .setSessionCommand(CLEAR_QUEUE_COMMAND)
            .setDisplayName("Clear upcoming queue")
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build(),
    )

    private fun autoPresets(): List<AutoMix> {
        if (NearbyGuestParticipation.active || !api.profile.homeReady) return emptyList()
        return (builtInMixPresets + MixPresetStore(api.storage).read()).map { AutoMix(it.discovery, it) }
    }

    private fun autoMix(id: String): AutoMix? =
        AutoMix.builtIn.firstOrNull { it.id == id } ?: autoPresets().firstOrNull { it.id == id }

    private fun mixActionItem(mix: AutoMix) =
        playlistActionItem(mix.id, mix.title, if (mix.preset == null) null else "Apply and play · ${mix.mode.title}")

    private fun autoSmartLists(): List<SavedPlaylist> =
        if (NearbyGuestParticipation.active) emptyList() else smartPlaylistStarters + savedSmartLists()

    private fun forYouItems(): List<MediaItem> = buildList {
        addAll(AutoMix.builtIn.map(::mixActionItem))
        for (list in autoSmartLists()) {
            add(playlistFolder(SAVED_LIST_PREFIX + list.id, list.name, "Harmonicast smart playlist"))
        }
        if (api.profile.homeReady && !NearbyGuestParticipation.active)
            add(playlistFolder(PRESETS_ID, "Mix presets", "Apply preset settings and start listening"))
    }

    private fun savedSmartLists(): List<SavedPlaylist> = api.profile.personalSource
        ?.takeUnless { NearbyGuestParticipation.active }?.let { SmartPlaylistStore(api.storage, it).read() }.orEmpty()

    private fun playlistFolder(id: String, title: String, subtitle: String) = MediaItem.Builder()
        .setMediaId(SessionMediaItems.id(id))
        .setMediaMetadata(MediaMetadata.Builder()
            .setTitle(SessionMediaItems.text(title)).setDisplayTitle(SessionMediaItems.text(title))
            .setSubtitle(subtitle).setIsPlayable(false).setIsBrowsable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST).build()).build()

    private fun collectionActions(kind: AutoCollection, id: String) = listOf(
        playlistActionItem(kind.play(id), "Play ${kind.label}"),
        playlistActionItem(kind.play(id, shuffle = true), "Shuffle ${kind.label}"),
    )

    private fun playlistActionItem(id: String, title: String, subtitle: String? = null) = MediaItem.Builder()
        .setMediaId(SessionMediaItems.id(id))
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(SessionMediaItems.text(title)).setDisplayTitle(SessionMediaItems.text(title))
                .setSubtitle(subtitle)
                .setIsPlayable(true).setIsBrowsable(false).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()
        ).build()

    private var radioQueueActive = false

    private fun canRateCurrentTrack() = player.currentMediaItem != null &&
        PlexAccessPolicy.forSource(api.profile.personalSource).canRateTracks

    private suspend fun refreshCurrentRating() {
        try {
            val activeCore = core
            val song = activeCore.playback.snapshot().nowPlaying.song ?: return
            if (core !== activeCore) return
            val item = player.currentMediaItem ?: return
            if (item.mediaId != song.id) return
            val metadata = AutoTrackRating.apply(item.mediaMetadata, song.rating).buildUpon()
                .setArtworkUri(MediaArtworkProvider.uri(this@HarmonicastMediaService, activeCore.library.artworkUrl(song))).build()
            if (metadata != item.mediaMetadata) {
                player.replaceMediaItem(player.currentMediaItemIndex, item.buildUpon().setMediaMetadata(metadata).build())
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("HarmonicastMedia", "Could not refresh track rating", e)
        }
    }

    private fun updateCustomLayout(radioQueueActive: Boolean) {
        this.radioQueueActive = radioQueueActive
        mediaLibrarySession?.setCustomLayout(customLayout(radioQueueActive))
    }

    private fun replaceTransport() {
        recovery.reset()
        activated = true
        restoreJob?.cancel()
        selectionRequest?.cancel(false)
        selectionRequest = null
        commands.reset()
        transitions.cancelNext()
        playbackHistory.discardForward()
    }

    private fun startBlend() {
        val old = player
        val previousOccurrence = occurrence
        val handoff = transitions.finish { join, completed ->
            recordOutgoing(old, completed, previousOccurrence)
            if (occurrence == previousOccurrence + 1) currentJoin.value = join
        } ?: return
        reportPlexPlaybackState(PlexPlaybackState.STOPPED)
        adoptPlayer(handoff)
    }

    private fun recordOutgoing(old: ExoPlayer, completed: Boolean, at: Long) {
        val item = old.currentMediaItem ?: return
        if (completed) recordPlaybackEvent(item, "complete", 1.0, at)
        else {
            val progress = if (old.duration > 0) (old.currentPosition.toDouble() / old.duration).coerceIn(0.0, 1.0) else 0.0
            recordPlaybackEvent(item, "skip", progress, at)
        }
    }

    /** Make the already-playing second decoder the sole owner of focus and controls. */
    private fun adoptPlayer(handoff: AudioHandoff, skipped: Boolean = false) {
        val old = player
        val incoming = checkNotNull(handoff.player)
        if (!handoff.fading) recordOutgoing(old, !skipped, occurrence)
        if (skipped) old.pause()
        currentIsAuto.set(!handoff.selection.expected.isManual)
        player = incoming
        observePlayer(incoming)
        mediaLibrarySession?.setPlayer(sessionPlayer(incoming))
        old.setAudioAttributes(musicAttributes, false)
        incoming.setAudioAttributes(musicAttributes, true)
        acceptCurrentItem(incoming.currentMediaItem, handoff)
        if (incoming.isPlaying) startPositionSaving() else stopPositionSaving()
        // Let Media3 finish dispatching the outgoing player's final callbacks.
        if (!handoff.fading) scope.launch { old.release() }
    }

    private fun acceptCurrentItem(item: MediaItem?, handoff: AudioHandoff? = null) {
        recovery.reset()
        currentJoin.value = handoff?.takeUnless { it.fading }?.join
        occurrence++
        previousMediaItem = item
        if (item != null) playbackHistory.record(replaying ?: HistoryItem(item, currentIsAuto.get(), occurrence))
        replaying = null
        if (handoff?.fading != true) transitions.trackChanged(handoff?.level)
        updateCustomLayout(radioQueueActive)
        syncCurrentPlaybackState(player.isPlaying)
        scheduleQueueCache()
    }

    private fun localSong(item: MediaItem): Song {
        val metadata = item.mediaMetadata
        return (item.localConfiguration?.tag as? Song)?.takeIf { it.id == item.mediaId } ?:
            Song(item.mediaId, metadata.title?.toString().orEmpty(), metadata.artist?.toString().orEmpty(),
                metadata.albumTitle?.toString().orEmpty(), duration = ((metadata.extras?.getLong("harmonicast.durationMs") ?: 0L) / 1000).toInt(),
                coverArt = metadata.extras?.getString("harmonicast.coverArt").orEmpty(),
                artworkUri = MediaArtworkProvider.source(this, metadata.artworkUri), albumArtist = metadata.albumArtist?.toString())
    }

    private fun syncCurrentPlaybackState(isPlaying: Boolean) {
        reportPlexPlaybackState()
        statePublication?.cancel()
        if (nativeOutput != null) return
        val item = player.currentMediaItem ?: return
        val song = localSong(item)
        val isAuto = currentIsAuto.get()
        val active = core
        val expected = occurrence
        statePublication = scope.launch {
            try {
                if (active !== core || expected != occurrence || nativeOutput != null) return@launch
                active.playback.publishAt(song, isPlaying, isAuto, player.currentPosition / 1000.0)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                Log.w("HarmonicastMedia", "Failed to sync play state (${e.javaClass.simpleName})")
            }
        }
    }

    private fun startPositionSaving() {
        stopPositionSaving()
        positionSaveJob = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(2000)
                // ExoPlayer reports milliseconds; the Harmonicast API stores
                // seconds so browser and Android hosts can resume consistently.
                val positionSeconds = player.currentPosition / 1000.0
                reportPlexPlaybackState()
                if (positionSeconds >= 0) {
                    try {
                        core.playback.savePosition(positionSeconds)
                    } catch (e: Exception) {
                        Log.e("HarmonicastMedia", "Failed to save position", e)
                    }
                }
            }
        }
    }

    private fun stopPositionSaving() {
        positionSaveJob?.cancel()
        positionSaveJob = null
    }

    private fun invalidatePlexTimeline() {
        plexTimelineEpoch += 1
        plexTimelineTarget = null
        plexTimelineTracker = PlexTimelineTracker()
    }

    /** Sample on the player thread; deliver serially without holding up cached playback. */
    private fun reportPlexPlaybackState(forceState: PlexPlaybackState? = null, finished: MediaItem? = null) {
        if (plexTimelineClosed || !::player.isInitialized || !::core.isInitialized) return
        val target = core.playback
        if (!target.canReportTimeline()) {
            // Discard the session without crediting the gap or emitting an offline stop.
            invalidatePlexTimeline()
            return
        }
        if (plexTimelineTarget !== target) {
            invalidatePlexTimeline()
            plexTimelineTarget = target
        }
        if (forceState == null && (commands.busy || nativeOutputBusy)) return
        val item = finished ?: player.currentMediaItem
        val output = nativeOutput
        val state = forceState ?: when {
            item == null -> PlexPlaybackState.STOPPED
            output != null -> if (output.playing) PlexPlaybackState.PLAYING else PlexPlaybackState.PAUSED
            player.playbackState == Player.STATE_ENDED || player.playbackState == Player.STATE_IDLE -> PlexPlaybackState.STOPPED
            player.isPlaying -> PlexPlaybackState.PLAYING
            else -> PlexPlaybackState.PAUSED
        }
        val duration = player.duration.takeIf { finished == null && it > 0 }
            ?: item?.mediaMetadata?.extras?.getLong("harmonicast.durationMs") ?: 0L
        val updates = plexTimelineTracker.update(item?.mediaId, state,
            if (finished != null) duration else output?.position ?: player.currentPosition, duration, android.os.SystemClock.elapsedRealtime())
        if (updates.isEmpty()) return
        if (plexTimelineWorker?.isActive != true) plexTimelineWorker = scope.launch {
            for ((epoch, queuedTarget, timeline) in plexTimelineUpdates) {
                if (epoch != plexTimelineEpoch) continue
                if (queuedTarget !== core.playback || !queuedTarget.canReportTimeline()) {
                    invalidatePlexTimeline()
                    continue
                }
                try { queuedTarget.reportTimeline(timeline) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) {
                    // Never print credential-bearing request URLs or exception messages.
                    Log.w("HarmonicastMedia", "Plex playback report failed (${e.javaClass.simpleName})")
                }
            }
        }
        updates.forEach { plexTimelineUpdates.trySend(TimelineObservation(plexTimelineEpoch, target, it)) }
    }

    private fun playHistoryItem(item: HistoryItem, playWhenReady: Boolean) {
        currentIsAuto.set(item.isAuto)
        replaying = item
        player.setMediaItem(item.mediaItem, 0)
        val output = nativeOutput
        if (output != null) output.load(item.mediaItem, 0, playWhenReady)
        else { player.prepare(); player.playWhenReady = playWhenReady }
        syncCurrentPlaybackState(playWhenReady)
    }

    private fun goBack(forcePrevious: Boolean = false) {
        recovery.reset()
        transitions.cancelNext()
        commands.submit {
            awaitSelection()
            if (player.currentMediaItem == null) return@submit
            val previous = playbackHistory.previous(nativeOutput?.position ?: player.currentPosition, forcePrevious)
            if (previous == null) {
                if (nativeOutput != null) nativeOutput?.seek(0) else player.seekTo(0)
                if (nativeOutput == null && player.playbackState == Player.STATE_ENDED) player.prepare()
            } else {
                playHistoryItem(previous, nativeOutput?.playing ?: player.playWhenReady)
            }
            core.playback.savePosition(0.0)
        }
    }

    private suspend fun awaitSelection() {
        val pending = selectionRequest
        if (pending != null && !pending.isDone) {
            pending.await()
            // Let the session apply the resolved item before relative transport.
            kotlinx.coroutines.yield()
        }
    }

    private fun advance(
        reason: String,
        startMix: MixDiscovery? = null,
        retryAttempt: Int = 0,
        startPlayback: Boolean = false,
    ) {
        // Room and guest callbacks can arrive on network threads.
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            scope.launch { advance(reason, startMix, retryAttempt, startPlayback) }
            return
        }
        recovery.reset()
        if (reason != "ended") restoreJob?.cancel()
        if (reason == "skip" && !startPlayback) {
            if (transitions.endOutro()) return
            transitions.skipIntoBlend()?.let { handoff ->
                reportPlexPlaybackState(PlexPlaybackState.STOPPED)
                adoptPlayer(handoff, skipped = true)
                return
            }
        }
        val endedAt = occurrence
        val pauseAtRequest = pauseGeneration
        val prediction = transitions.cancelNext()
        commands.submit {
            awaitSelection()
            if (reason == "ended" && occurrence != endedAt) return@submit
            val active = core
            val current = player.currentMediaItem
            val position = nativeOutput?.position ?: player.currentPosition
            val progress = if (player.duration > 0) (position.toDouble() / player.duration).coerceIn(0.0, 1.0) else 0.0
            recovery.reset()
            // The completion belongs to the outgoing occurrence. A failed
            // lookup or a later Retry must not turn that completion into a skip.
            if (current != null && reason == "ended") recordPlaybackEvent(current, "complete", 1.0)
            val replay = playbackHistory.next()
            val at = occurrence
            val next = try {
                if (replay == null) nextPlayable(active, startMix, prediction) else null
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                Log.w("HarmonicastMedia", "Next song unavailable (${e.javaClass.simpleName})")
                val epoch = (active as? LocalHarmonicastCore)?.mixEpoch()
                val natural = reason == "ended" && nativeOutput == null && player.playWhenReady
                recovery.failed(e, if (natural) retryAttempt else null, current = {
                    active === core && occurrence == at && pauseGeneration == pauseAtRequest &&
                        (active as? LocalHarmonicastCore)?.mixEpoch() == epoch &&
                        (!natural || (nativeOutput == null && !nativeOutputBusy && player.playWhenReady))
                }) { advance(reason, retryAttempt = retryAttempt + 1, startPlayback = startPlayback) }
                return@submit
            }
            currentCoroutineContext().ensureActive()
            if (active !== core) return@submit
            reportPlexPlaybackState(PlexPlaybackState.STOPPED)
            if (current != null && reason != "ended") recordPlaybackEvent(current, "skip", progress)
            // Browsing forward while paused must stay silent, including
            // replay from history. Play/Shuffle and a fresh queue can start
            // playback, unless a newer pause arrived during the lookup.
            val output = nativeOutput
            val keepPlaying = if (output == null) player.playWhenReady else output.playing || reason == "ended"
            val play = pauseAtRequest == pauseGeneration && (startPlayback || current == null || keepPlaying)
            if (replay != null) {
                playHistoryItem(replay, playWhenReady = play)
            } else if (next != null) {
                val (item, automatic) = next
                currentIsAuto.set(automatic)
                player.setMediaItem(item, 0)
                if (output != null) {
                    output.load(item, 0, play)
                    active.playback.publishAt(localSong(item), play, automatic, 0.0)
                } else {
                    player.prepare()
                    player.playWhenReady = play
                }
            } else {
                currentIsAuto.set(false)
                nativeOutput?.play(false)
                player.stop()
                player.clearMediaItems()
                active.playback.publish(null, isPlaying = false)
            }
        }
    }

    /** Do not consume a request until a playable MediaItem exists and this
     * command still owns the same queue. Network waits are never under the lock. */
    private suspend fun nextPlayable(active: HarmonicastCore, startMix: MixDiscovery? = null,
        prediction: PreparedTrack? = null): Pair<MediaItem, Boolean>? {
        if (active !is LocalHarmonicastCore) {
            val next = if (startMix != null) active.queue.startAutomaticMix(startMix) else active.queue.dequeueWithAutomaticFallback()
            return next.song?.let { createMediaItem(it) to !next.isManual }
        }
        if (startMix != null) active.queue.resetAutomaticTail(startMix)
        val epoch = active.mixEpoch()
        var refilled = false
        var ready = prediction?.takeIf { active.stillNext(it) }
        while (true) {
            currentCoroutineContext().ensureActive()
            if (active !== core || epoch != active.mixEpoch()) throw kotlinx.coroutines.CancellationException("Queue replaced")
            val selected = ready ?: active.prepareNext(requirePlayable = true)
            ready = null
            currentCoroutineContext().ensureActive()
            if (active !== core || epoch != active.mixEpoch()) throw kotlinx.coroutines.CancellationException("Queue replaced")
            if (selected == null) {
                if (refilled) return null
                refilled = true
                active.refillForPlayback(epoch)
                continue
            }
            val item = createMediaItem(selected.song)
            if (active.consumePrepared(selected)) return item to !selected.expected.isManual
            // A writer either changed the head or is about to commit. Don't spin.
            kotlinx.coroutines.yield()
        }
    }

    private fun recordPlaybackEvent(item: MediaItem, event: String, progress: Double, at: Long = occurrence) {
        // Moving on from an unavailable song says nothing about preference.
        // Keep it out of skips and automatic rating adjustments until it plays.
        if (recordedOccurrence >= at || event == "skip" && failedOccurrence == at) return
        recordedOccurrence = at
        val eventCore = core
        val song = localSong(item)
        // Record locally before the next selection. A Plex rating write may
        // suspend, but must never hold a decoder boundary or a transport tap.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { eventCore.playback.recordEvent(song, event, progress) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { Log.w("HarmonicastMedia", "Failed to record $event (${e.javaClass.simpleName})") }
        }
    }

    /** Enables the shared auto queue and returns its next playable track. */
    private suspend fun dequeueRandomItem(startMix: MixDiscovery? = null): MediaItem? = try {
        val active = core
        nextPlayable(active, startMix)?.takeIf { active === core }?.let { (item, isAuto) ->
            currentIsAuto.set(isAuto)
            item
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("HarmonicastMedia", "Failed to start random playback", e)
        null
    }

    private fun activatePlayback() {
        if (activated) return
        activated = true
        restorePersonalPlaybackIfIdle()
    }

    /** Restore the persisted personal track, or start the selected mix when none exists. */
    private fun restorePersonalPlaybackIfIdle() {
        if (api.profile.mode != HomeMode.PERSONAL_PLEX) return
        restoreJob?.cancel()
        restoreJob = scope.launch {
            try {
                if (player.currentMediaItem != null) return@launch
                val state = core.playback.snapshot()
                val savedSong = state.nowPlaying.song
                if (savedSong != null) {
                    val playable = if (runCatching { core.library.streamUrl(savedSong) }.isSuccess) {
                        core.library.refreshLegacyArtist(savedSong)
                    } else {
                        core.library.track(savedSong.id)
                    }
                    if (!isActive || player.currentMediaItem != null) return@launch
                    if (playable != null) {
                        currentIsAuto.set(state.isAutoQueue)
                        player.setMediaItem(createMediaItem(playable), (state.positionSeconds * 1_000).toLong())
                        player.prepare()
                        if (state.nowPlaying.isPlaying) player.play()
                        Log.d("HarmonicastMedia", "Restored personal playback")
                        return@launch
                    }
                }
                val (item, isAuto) = nextPlayable(core) ?: return@launch
                if (!isActive || player.currentMediaItem != null) return@launch
                currentIsAuto.set(isAuto)
                player.setMediaItem(item, 0)
                player.prepare()
                player.play()
                Log.d("HarmonicastMedia", "Started personal automatic queue")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("HarmonicastMedia", "Could not start personal automatic queue", e)
            }
        }
    }

    /** Prefetch on the playback host; browsing a remote/guest queue must not download it. */
    private fun scheduleQueueCache() {
        queueCacheJob?.cancel()
        val captured = core
        val source = api.profile.personalSource ?: return
        val store = api.offline ?: return
        if (api.profile.mode != HomeMode.PERSONAL_PLEX) return
        queueCacheJob = scope.launch {
            delay(400)
            try {
                if (captured !== core || !captured.playback.isActivePlayer()) return@launch
                val state = captured.playback.snapshot()
                val waiting = captured.queue.songs()
                val pages = PlaylistPages.read(api.storage)
                val boundary = pages.segments.firstOrNull()?.let { pages.boundary(waiting, it) }
                // Do not download later albums out of order across a page that
                // hasn't been expanded yet. Fetch the next IDs before that gap.
                val queue = listOfNotNull(state.nowPlaying.song) + waiting.take(boundary ?: waiting.size)
                kotlinx.coroutines.withContext(Dispatchers.IO) { store.syncQueueCache(source, queue) }
                val cache = store.cacheSettings
                val ahead = if (cache.enabled) cache.count else 3
                val playlist = boundary != null && boundary <= ahead && state.nowPlaying.isPlaying
                val automatic = boundary == null && !pages.finite && cache.enabled && state.isAutoQueue &&
                    api.storage.read("local.radioActive") != "true"
                if (captured === core && (playlist || automatic) && store.connected() &&
                    api.storage.read("local.offlinePlayback") != "true" && queueRefillJob?.isActive != true) {
                    queueRefillJob = scope.launch {
                        try {
                            if (playlist) captured.queue.prefetchPlaylist(ahead)
                            else captured.queue.enableAutomaticPlayback()
                        }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Exception) { Log.w("HarmonicastCache", "Queue top-up waits for Plex (${e.javaClass.simpleName})") }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { Log.w("HarmonicastCache", "Could not update queue cache (${e.javaClass.simpleName})") }
        }
    }

    private fun createMediaItem(song: Song): MediaItem = SessionMediaItems.track(
        this, song, core.library.streamUrl(song), core.library.artworkUrl(song),
    )

    override fun onBind(intent: Intent?): android.os.IBinder? {
        // Legacy Android Auto browsers need a binder before the authenticated
        // controller exists. Media3 looks it up synchronously during onBind.
        bindingLegacyBrowser = intent?.action == android.service.media.MediaBrowserService.SERVICE_INTERFACE
        return try {
            super.onBind(intent)
        } finally {
            bindingLegacyBrowser = false
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        // A button for a stale or missing session also triggers an anonymous
        // lookup. Unlike a browser bind it never reaches onConnect. The live
        // session's own pending intents already route directly through Media3.
        val allowed = (bindingLegacyBrowser && MediaControllerAccess.legacySessionLookup(controllerInfo)) ||
            MediaControllerAccess.allowed(this, controllerInfo)
        if (!allowed) Log.i("HarmonicastMedia", "Denied session ${controllerInfo.packageName} uid=${controllerInfo.uid}")
        return mediaLibrarySession.takeIf { allowed }
    }

    override fun onDestroy() {
        getSharedPreferences("harmonicast", Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(mixChanges)
        replaceTransport()
        transitions.reset()
        currentJoin.value = null
        statePublication?.cancel()
        autoSearches.values.forEach { it.clear() }
        autoSearches.clear()
        reportPlexPlaybackState(PlexPlaybackState.STOPPED)
        plexTimelineClosed = true
        plexTimelineUpdates.close()
        runCatching { cacheConnectivity.unregisterNetworkCallback(cacheNetworkCallback) }
        queueCacheJob?.cancel(); queueRefillJob?.cancel()
        if (::carConnection.isInitialized) carConnection.type.removeObserver(carConnectionObserver)
        unregisterReceiver(idleRecovery)
        stopPositionSaving()
        disableGuestControl()
        webSocketStopped = true
        webSocketGeneration += 1
        webSocketReconnectJob?.cancel()
        webSocketReconnectJob = null
        webSocket?.close()
        webSocket = null
        mediaLibrarySession?.run {
            player.release()
            release()
            mediaLibrarySession = null
        }
        super.onDestroy()
    }
}
