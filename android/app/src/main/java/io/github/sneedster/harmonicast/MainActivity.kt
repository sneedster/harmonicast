package io.github.sneedster.harmonicast

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.common.MediaItem
import coil.compose.AsyncImage
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

// Playback control is delegated to HarmonicastMediaService via MediaController.
// The ViewModel only reads state for display and forwards user commands.
class HarmonicastViewModel : ViewModel() {
    private lateinit var context: Context
    private lateinit var api: AppStorage
    private lateinit var core: HarmonicastCore
    private lateinit var plex: LocalPlexClient
    private var socket: CoreSubscription? = null
    private var socketReconnectJob: kotlinx.coroutines.Job? = null
    private var socketStopped = false
    var tvAuthorizationUrl by mutableStateOf(""); private set
    var offeringRoomPlayback by mutableStateOf(false)
        private set
    var colorSchemeName by mutableStateOf("Nocturne"); private set
    var transitionSettings by mutableStateOf(TransitionSettings()); private set
    fun saveTransitions(value: TransitionSettings) {
        try {
            value.save(api.storage)
            transitionSettings = TransitionSettings.read(api.storage)
            if (isActivePlayer) context.startService(PlaybackServiceRequests.create(context, HarmonicastMediaService.TRANSITION_SETTINGS_ACTION))
        } catch (e: Exception) {
            error = "Could not apply transition settings"
        }
    }
    var keepScreenOnWhileCharging by mutableStateOf(false); private set
    fun updateKeepScreenOnWhileCharging(enabled: Boolean) {
        keepScreenOnWhileCharging = enabled
        context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE).edit()
            .putBoolean("ui.keepScreenOnWhileCharging", enabled).apply()
    }
    fun selectColorScheme(name: String) {
        colorSchemeName = PlayerPalette.entries.firstOrNull { it.name == name }?.name ?: "Nocturne"
        context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE).edit().putString("ui.palette", colorSchemeName).apply()
    }
    val browseLibrary: MusicLibrary get() = core.library
    var ready by mutableStateOf(false); private set
    var loading by mutableStateOf(false); var error by mutableStateOf("")
    var notice by mutableStateOf(""); private set
    var queue by mutableStateOf<List<Song>>(emptyList()); var nowPlaying by mutableStateOf(NowPlaying())
    var playbackPosition by mutableFloatStateOf(0f); private set
    var artistDiscovery by mutableStateOf<ArtistDiscovery?>(null); private set
    var artistDiscoveryLoading by mutableStateOf(false); private set
    var artistDiscoveryError by mutableStateOf(""); private set
    private var artistGeneration = 0
    var isHost by mutableStateOf(false); var isActivePlayer by mutableStateOf(false)
    internal var musicTuning by mutableStateOf(MusicTuning()); private set
    var automaticPlexRatings by mutableStateOf(false); private set
    internal var minimumRating by mutableStateOf(MinimumRating()); private set
    var replayWindowDays by mutableIntStateOf(7); private set
    var trackRadioDistance by mutableDoubleStateOf(0.25); private set
    var automaticMixStatus by mutableStateOf(""); private set
    var ratedTrackShare by mutableIntStateOf(8); private set
    var settingsSaving by mutableStateOf(false); private set
    var configured by mutableStateOf(true)
    var needsPlexSetup by mutableStateOf(false); private set
    var isPlexSetupOwner by mutableStateOf(false); private set
    var plexServers by mutableStateOf<List<PlexServer>>(emptyList()); private set
    var plexLibraries by mutableStateOf<List<PlexLibrary>>(emptyList()); private set
    var selectedPlexServer by mutableStateOf<PlexServer?>(null); private set
    var plexSourceLabel by mutableStateOf(""); private set
    var playlists by mutableStateOf<List<PlexPlaylist>>(emptyList()); private set
    var playlistsLoading by mutableStateOf(false); private set
    internal var collectionProgress by mutableStateOf(""); private set
    private var collectionLoad: kotlinx.coroutines.Job? = null
    internal var incompleteOrder by mutableStateOf(false); private set
    internal var playlistBreaks by mutableStateOf<Map<Int, Int>>(emptyMap()); private set
    internal val deferredPlaylistCount get() = playlistBreaks.values.sum()
    private var queueView by mutableStateOf<QueueView?>(null)
    internal val nextJourney: QueueJourney? get() {
        if (!isActivePlayer || !isPersonalMode || nearbyRoomState.connected || playlistBreaks.containsKey(0) ||
            api.storage.read("local.offlinePlayback") == "true") return null
        return queueView?.journeyAfter(nowPlaying.song)
    }
    var query by mutableStateOf("")
    internal val songMatches = PersonalSearch(viewModelScope, Song::id)
    internal val albumMatches = PersonalSearch(viewModelScope, LibraryEntry::id)
    internal val artistMatches = PersonalSearch(viewModelScope, LibraryEntry::id)
    internal val searchLoading: Boolean get() = listOf(songMatches, albumMatches, artistMatches)
        .any { it.loading && it.items.isEmpty() }
    var controller by mutableStateOf<MediaController?>(null); private set
    private var playbackConnection: PlaybackConnection<MediaController>? = null
    var personalSetupActive by mutableStateOf(false); private set
    val isPersonalMode: Boolean get() = ::api.isInitialized && api.profile.mode == HomeMode.PERSONAL_PLEX
    val canWriteToPlex: Boolean get() = api.profile.personalSource?.canWriteToPlex == true
    internal val plexAccess: PlexAccessPolicy get() = PlexAccessPolicy.forSource(if (::api.isInitialized) api.profile.personalSource else null)
    val canRateTracks: Boolean get() = isPersonalMode && plexAccess.canRateTracks
    val personalSetupCanCancel: Boolean get() = ::api.isInitialized && api.profile.homeReady
    private var personalPin: PlexPin? = null
    private var personalAuthJob: kotlinx.coroutines.Job? = null
    private var personalToken = ""
    private var personalServerToken = ""
    private var personalServerBase = ""
    private var serverSelectionGeneration = 0
    var nearbyRoomState by mutableStateOf(NearbyRoomState()); private set
    private var nearbyRoomClient: NearbyRoomClient? = null
    private var nearbyRoomGeneration = 0L

    fun initialize(appContext: Context) {
        if (::api.isInitialized) return
        context = appContext.applicationContext
        api = AppStorage(context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE), context)
        colorSchemeName = context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE).getString("ui.palette", "Nocturne") ?: "Nocturne"
        keepScreenOnWhileCharging = context.getSharedPreferences("harmonicast", Context.MODE_PRIVATE)
            .getBoolean("ui.keepScreenOnWhileCharging", false)
        transitionSettings = TransitionSettings.read(api.storage)
        minimumRating = MinimumRating.read(api.storage)
        replayWindowDays = ReplayWindow(api.storage).days
        trackRadioDistance = TrackRadioSettings(api.storage).distance
        musicTuning = MusicTuningStore(api.storage).read()
        mixPresets = MixPresetStore(api.storage).read()
        mixDiscovery = MixPresetStore(api.storage).discovery
        automaticPlexRatings = AutomaticPlexRatings(api.storage).enabled
        plex = LocalPlexClient(api.storage)
        core = harmonicastCore(api)
        AcquisitionRuntime.get(context).start()
        ready = api.profile.homeReady
        if (ready) {
            // Local transport must remain usable even when Plex discovery is slow or fails.
            connectPlaybackService()
            refresh()
            viewModelScope.launch {
                loading = true
                try {
                    val saved = api.profile.personalSource
                    if (saved != null) {
                        val remote = plex.refreshRemoteSource(saved)
                        // A source change or sign-out during discovery must win.
                        if (api.profile.personalSource != saved) return@launch
                        if (remote != saved) {
                            cancelCollectionLoad()
                            playlistsLoading = false
                            api.profile.savePersonalSource(remote)
                            core = harmonicastCore(api)
                            context.startService(PlaybackServiceRequests.create(context, HarmonicastMediaService.RELOAD_PROFILE_ACTION))
                        }
                    }
                    connectPlaybackService()
                    refresh()
                } catch (e: Exception) {
                    refresh()
                    error = connectionError(e, "Could not connect to Plex remotely")
                } finally {
                    loading = false
                }
            }
        }
    }

    private fun localPlaybackConnection(): PlaybackConnection<MediaController> = playbackConnection
        ?: PlaybackConnection(
            create = {
                context.startService(PlaybackServiceRequests.create(context, PlaybackServiceRequests.ACTIVATE))
                val token = SessionToken(context, ComponentName(context, HarmonicastMediaService::class.java))
                MediaController.Builder(context, token).buildAsync()
            },
            connected = { it.isConnected },
            release = { MediaController.releaseFuture(com.google.common.util.concurrent.Futures.immediateFuture(it)) },
            changed = { controller = it },
            failed = {
                android.util.Log.e("Harmonicast", "Playback control connection failed", it)
                showTemporaryNotice("Playback controls could not connect. Tap again to retry.")
            },
            executor = ContextCompat.getMainExecutor(context),
        ).also { playbackConnection = it }

    private fun connectPlaybackService() {
        if (ready && !offeringRoomPlayback) localPlaybackConnection().connect()
    }

    private fun connectionError(error: Exception, fallback: String): String {
        val networkFailure = generateSequence<Throwable>(error) { it.cause }.any {
            it is java.net.UnknownHostException || it is java.net.ConnectException ||
                it is java.net.SocketTimeoutException || it is java.net.SocketException
        }
        val source = api.profile.personalSource
        if (networkFailure && source != null && api.offline?.availableSongs(source)?.isNotEmpty() == true) {
            return if (api.offline?.songs(source)?.isNotEmpty() == true) "Plex unavailable. Your downloads are ready to play."
                else "Plex unavailable. Cached queue tracks are ready to play."
        }
        return error.message ?: fallback
    }

    private fun withPlaybackController(command: (MediaController) -> Unit) {
        if (!ready || !isActivePlayer || offeringRoomPlayback) return
        localPlaybackConnection().connect(command)
    }

    private var artworkRevision by mutableIntStateOf(0)
    fun artworkUrl(song: Song): String? {
        // Shared covers observe backfill completion even when track identity is unchanged.
        artworkRevision
        return core.library.artworkUrl(song)
    }

    fun beginPersonalSetup(openUrl: (String) -> Unit) {
        personalAuthJob?.cancel()
        selectedPlexServer = null
        plexLibraries = emptyList()
        plexServers = emptyList()
        personalPin = null
        tvAuthorizationUrl = ""
        viewModelScope.launch {
            loading = true
            error = ""
            try {
                personalSetupActive = true
                personalToken = ""
                personalServerToken = ""
                val pending = plex.createPin()
                personalPin = pending
                startPersonalSignInPolling(pending)
                if (context.isTelevision()) tvAuthorizationUrl = plex.authorizationUrl(pending)
                else openUrl(plex.authorizationUrl(pending))
            } catch (e: Exception) {
                personalSetupActive = false
                error = e.message ?: "Could not start Plex sign-in"
            } finally {
                loading = false
            }
        }
    }

    internal fun sharedSetupSource(): PersonalPlexSource? = api.profile.personalSource
    internal fun sharedSetupService() = SharedPlexSetup(api.storage, { api.profile.personalSource })

    suspend fun currentPlexAccount(): PlexAccount {
        val source = api.profile.personalSource ?: error("Connect Plex first")
        return plex.account(source.accountToken)
    }

    fun beginPersonalSourceChange() {
        val source = api.profile.personalSource ?: return
        setGuestControl(false)
        personalAuthJob?.cancel()
        tvAuthorizationUrl = ""
        personalPin = null
        personalToken = source.accountToken
        personalServerToken = ""
        personalServerBase = ""
        selectedPlexServer = null
        plexLibraries = emptyList()
        plexServers = emptyList()
        error = ""
        personalSetupActive = true
        viewModelScope.launch {
            loading = true
            try {
                plexServers = plex.accessibleServers(source.accountToken)
                if (plexServers.isEmpty()) error = "No accessible Plex servers were found."
            } catch (e: Exception) {
                error = e.message ?: "Could not load accessible Plex servers"
            } finally {
                loading = false
            }
        }
    }

    fun cancelPersonalSetup() {
        if (!api.profile.homeReady) return
        personalAuthJob?.cancel()
        tvAuthorizationUrl = ""
        personalPin = null
        personalSetupActive = false
        loading = false
        selectedPlexServer = null
        plexLibraries = emptyList()
        plexServers = emptyList()
        error = ""
    }

    private fun resetLibraryViews() {
        clearSearch()
        artistGeneration++
        artistDiscovery = null
        artistDiscoveryLoading = false
        artistDiscoveryError = ""
        playbackPosition = 0f
        query = ""
        playlists = emptyList()
        cancelCollectionLoad()
        playlistBreaks = emptyMap()
        incompleteOrder = false
        queueView = null
        playlistsLoading = false
        queue = emptyList()
        nowPlaying = NowPlaying()
        automaticMixStatus = ""
    }

    fun signOutPersonalPlex() {
        if (!isPersonalMode) return
        AcquisitionRuntime.get(context).invalidateSharedAccess()
        setGuestControl(false)
        leaveNearbyRoom()
        personalAuthJob?.cancel()
        tvAuthorizationUrl = ""
        personalPin = null
        socketReconnectJob?.cancel()
        socket?.close()
        socket = null
        playbackConnection?.close()
        api.offline?.clearAll()
        api.profile.clearPersonalSource()
        personalToken = ""
        personalServerToken = ""
        personalServerBase = ""
        personalSetupActive = false
        loading = false
        selectedPlexServer = null
        plexServers = emptyList()
        plexLibraries = emptyList()
        plexSourceLabel = ""
        resetLibraryViews()
        core = harmonicastCore(api)
        ready = false
        error = ""
        context.startService(
            PlaybackServiceRequests.create(context, HarmonicastMediaService.RELOAD_PROFILE_ACTION)
        )
    }
    
    fun receiveAuth(uri: Uri) {
        if (uri.host == "plex-auth") {
            completePersonalSignIn()
            return
        }
    }

    private fun completePersonalSignIn() {
        val pending = personalPin ?: return
        if (personalAuthJob?.isActive != true) startPersonalSignInPolling(pending)
    }

    private fun startPersonalSignInPolling(pending: PlexPin) {
        personalAuthJob?.cancel()
        personalAuthJob = viewModelScope.launch {
            var lastFailure: Exception? = null
            try {
                repeat(180) {
                    val claimed = try {
                        plex.readPin(pending).also { lastFailure = null }
                    } catch (e: Exception) {
                        lastFailure = e
                        null
                    }
                    val token = claimed?.authToken
                    if (!token.isNullOrBlank()) {
                        tvAuthorizationUrl = ""
                        personalToken = token
                        plexServers = plex.accessibleServers(token)
                        if (plexServers.isEmpty()) error = "No accessible Plex servers were found."
                        return@launch
                    }
                    delay(1_000)
                }
                tvAuthorizationUrl = ""
                error = lastFailure?.message ?: "Plex sign-in timed out. Start it again to get a new PIN."
            } catch (e: Exception) {
                error = e.message ?: "Could not finish Plex sign-in"
            }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            artworkRevision++
            loading = true
            try {
                val connection = core.guests.policy()
                configured = connection.configured
                isHost = connection.isHost
                isActivePlayer = connection.isActivePlayer
                needsPlexSetup = connection.needsPlexSetup
                isPlexSetupOwner = connection.isSetupOwner
                if (configured) {
                    val captured = core
                    val view = captured.queue.view()
                    if (captured !== core) return@launch
                    queueView = view
                    queue = view.songs
                    val pages = PlaylistPages.read(api.storage)
                    playlistBreaks = pages.breaks(view.songs)
                    incompleteOrder = pages.incomplete
                    val state = core.playback.snapshot()
                    nowPlaying = state.nowPlaying
                    playbackPosition = state.positionSeconds.toFloat().coerceAtLeast(0f)
                    minimumRating = MinimumRating.read(api.storage)
                    replayWindowDays = ReplayWindow(api.storage).days
                    trackRadioDistance = TrackRadioSettings(api.storage).distance
                    automaticMixStatus = api.storage.read(ReplayWindow.STATUS_KEY).orEmpty()
                    musicTuning = MusicTuningStore(api.storage).read()
                    mixPresets = MixPresetStore(api.storage).read()
                    mixDiscovery = MixPresetStore(api.storage).discovery
                    automaticPlexRatings = AutomaticPlexRatings(api.storage).enabled
                    ratedTrackShare = core.queue.ratedTrackShare()
                    ensureSocket()
                    if (isHost) loadPlexSource()
                }
                // Refresh runs continuously. A transient network failure must not
                // leave its error visible after a later request succeeds.
                error = ""
            } catch (e: Exception) {
                error = connectionError(e, "Could not connect")
                if ((e.message ?: "").contains("Authentication required")) ready = false
            } finally {
                loading = false
            }
        }
    }

    private fun ensureSocket() {
        if (socketStopped || socket != null || !ready) return
        socket = core.observe(
            onEvent = { refresh() },
            onDisconnected = {
                socket = null
                if (!socketStopped) {
                    socketReconnectJob?.cancel()
                    socketReconnectJob = viewModelScope.launch {
                        delay(1_000)
                        ensureSocket()
                    }
                }
            },
        )
    }

    private fun loadPlexSource() {
        plexSourceLabel = api.profile.personalSource?.let { "${it.serverName} · ${it.libraryName}" }.orEmpty()
    }

    fun choosePlexServer(server: PlexServer) {
        val generation = ++serverSelectionGeneration
        val account = personalToken
        val token = server.accessToken ?: account
        fun current() = generation == serverSelectionGeneration && selectedPlexServer == server && account == personalToken
        selectedPlexServer = server
        plexLibraries = emptyList()
        personalServerToken = ""
        personalServerBase = ""
        error = ""
        viewModelScope.launch {
            loading = true
            try {
                // Never reuse another pending selection's endpoint or access token.
                val base = plex.connect(token, server)
                if (!current()) return@launch
                val libraries = plex.musicLibraries(base, token).filterNot {
                    it.title == "Harmonicast" || it.key == api.storage.read(SharedPlexSetup.libraryStorageKey(server.machineIdentifier))
                }
                if (!current()) return@launch
                personalServerToken = token
                personalServerBase = base
                plexLibraries = libraries
                if (libraries.isEmpty()) error = "This Plex server has no Music libraries."
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current()) error = e.message ?: "Could not reach that Plex server"
            } finally {
                if (current()) {
                    loading = false
                    if (plexLibraries.isEmpty()) selectedPlexServer = null
                }
            }
        }
    }

    fun selectPlexLibrary(library: PlexLibrary) {
        val server = selectedPlexServer ?: return
        if (library !in plexLibraries) return
        if (personalSetupActive) {
            AcquisitionRuntime.get(context).invalidateSharedAccess()
            val previous = api.profile.personalSource
            if (previous != null && (
                    previous.machineIdentifier != server.machineIdentifier || previous.libraryKey != library.key ||
                        previous.accountToken != personalToken
                )) {
                resetLibraryViews()
            }
            api.profile.savePersonalSource(PersonalPlexSource(
                token = personalServerToken,
                baseUrl = personalServerBase,
                machineIdentifier = server.machineIdentifier,
                serverName = server.name,
                libraryKey = library.key,
                libraryName = library.title,
                accountToken = personalToken,
                canWriteToPlex = server.owned,
            ))
            core = harmonicastCore(api)
            ready = api.profile.homeReady
            personalSetupActive = false
            context.startService(
                PlaybackServiceRequests.create(context, HarmonicastMediaService.RELOAD_PROFILE_ACTION)
            )
            connectPlaybackService()
            refresh()
            return
        }
    }

    fun offerRoomPlayback() {
        if (!NativePlaybackProtocol.playbackEligible(context) || !nearbyRoomState.connected || nearbyRoomState.busy) return
        offeringRoomPlayback = true
        playbackConnection?.close()
        context.stopService(Intent(context, HarmonicastMediaService::class.java))
        context.startService(Intent(context, NativePlaybackReceiver::class.java))
        viewModelScope.launch {
            repeat(40) {
                if (!offeringRoomPlayback || !nearbyRoomState.connected) return@launch
                val receiver = NativePlaybackReceiver.state.value
                if (receiver.code.isNotBlank() && !nearbyRoomState.busy) {
                    nearbyRoomClient?.offerPlayback(receiver.address, receiver.code)
                    return@launch
                }
                kotlinx.coroutines.delay(100)
            }
            stopOfferingRoomPlayback()
            error = "Could not offer playback. Check that both devices are on the same Wi-Fi."
        }
    }

    fun stopOfferingRoomPlayback() {
        if (!offeringRoomPlayback) return
        offeringRoomPlayback = false
        nearbyRoomClient?.withdrawPlayback()
        context.stopService(Intent(context, NativePlaybackReceiver::class.java))
    }

    fun transferPlayback(participant: String) {
        if (!plexAccess.canHostRoom) return
        context.startService(PlaybackServiceRequests.create(context, HarmonicastMediaService.TRANSFER_PLAYBACK_ACTION).putExtra("participant", participant))
    }

    fun takeBackPlayback() {
        context.startService(PlaybackServiceRequests.create(context, HarmonicastMediaService.TAKE_BACK_PLAYBACK_ACTION))
    }

    fun setGuestControl(enabled: Boolean) {
        if (enabled && !plexAccess.canHostRoom) return
        val action = if (enabled) HarmonicastMediaService.ENABLE_GUEST_CONTROL_ACTION
        else HarmonicastMediaService.DISABLE_GUEST_CONTROL_ACTION
        context.startService(PlaybackServiceRequests.create(context, action))
    }

    fun scanNearbyRoom() {
        if (!::context.isInitialized) return
        val generation = nearbyRoomGeneration
        val client = nearbyRoomClient ?: NearbyRoomClient(context) { state ->
            if (generation != nearbyRoomGeneration) return@NearbyRoomClient
            if (state.connected && !nearbyRoomState.connected) {
                controller?.pause()
                setGuestControl(false)
            }
            if (state.connected) cancelCollectionLoad()
            nearbyRoomState = state
            if (!state.connected && offeringRoomPlayback) stopOfferingRoomPlayback()
        }
            .also { nearbyRoomClient = it }
        client.scan()
    }

    fun joinNearbyRoom(roomCode: String) = nearbyRoomClient?.connect(roomCode)

    fun leaveNearbyRoom() {
        nearbyRoomGeneration++
        stopOfferingRoomPlayback()
        nearbyRoomClient?.close()
        nearbyRoomClient = null
        nearbyRoomState = NearbyRoomState()
        if (ready) connectPlaybackService()
    }

    fun loadNearbyQueue(offset: Int = 0) = nearbyRoomClient?.loadQueue(offset)
    fun searchNearbyRoom(query: String, offset: Int = 0) = nearbyRoomClient?.search(query, offset)
    internal suspend fun acquisitionNearby(action: String, value: String = "", offset: Int = 0): org.json.JSONObject =
        (nearbyRoomClient ?: throw IllegalArgumentException("Room disconnected")).acquisitionCall(action, value, offset)
    fun requestNearbySong(song: Song) = nearbyRoomClient?.request(song)
    fun voteNearby(up: Boolean) = nearbyRoomClient?.vote(up)

    internal fun cancelCollectionLoad() {
        collectionLoad?.cancel()
        collectionLoad = null
        collectionProgress = ""
    }

    private fun prepareCollection(title: String, block: suspend (HarmonicastCore) -> Unit) {
        if (!isActivePlayer || !isPersonalMode || nearbyRoomState.connected) return
        if (collectionLoad != null) {
            showTemporaryNotice("Finish or cancel the current selection first")
            return
        }
        val active = core
        collectionProgress = "Preparing $title…"
        val task = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try { block(active) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: PlaylistChanged) { if (active === core) error = "Playlist changed. Refresh it and select the song again." }
            catch (_: Exception) { if (active === core) error = "Couldn’t load $title. Try again." }
            finally {
                if (collectionLoad === coroutineContext[kotlinx.coroutines.Job]) {
                    collectionProgress = ""
                    collectionLoad = null
                }
            }
        }
        collectionLoad = task
        task.start()
    }

    fun loadAlbum(entry: LibraryEntry, action: PlaylistAction, loaded: List<Song>? = null) = prepareCollection(entry.title) { active ->
        val all = loaded ?: active.library.albumTracks(entry.id)
        val shuffle = action == PlaylistAction.SHUFFLE
        val playable = all.albumSelection(entry.id, shuffle)
        val tracks = if (shuffle) playable.filter { minimumRating.accepts(it.rating) } else playable
        if (active !== core || !isActivePlayer || nearbyRoomState.connected) return@prepareCollection
        if (tracks.isEmpty()) {
            error = if (playable.isEmpty()) "This album has no playable tracks" else ReplayWindow.EMPTY_MESSAGE
            return@prepareCollection
        }
        when (action) {
            PlaylistAction.PLAY, PlaylistAction.SHUFFLE -> {
                active.queue.startSelection(tracks)
                if (active === core) startQueuedCollection()
            }
            PlaylistAction.NEXT -> active.queue.addPlaylist(tracks, next = true)
            PlaylistAction.QUEUE -> active.queue.addPlaylist(tracks)
        }
        showTemporaryNotice("${entry.title} · ${tracks.size} tracks" +
            if (all.size > tracks.size) " · ${all.size - tracks.size} skipped" else "")
        refresh()
    }

    fun loadPlaylists() {
        if (playlistsLoading) return
        val active = core
        viewModelScope.launch {
            playlistsLoading = true
            try {
                val results = active.library.playlists()
                if (active === core) playlists = results
            } catch (e: Exception) {
                if (active === core) error = connectionError(e, "Could not load Plex playlists")
            } finally {
                if (active === core) playlistsLoading = false
            }
        }
    }

    fun loadPlaylist(playlist: PlexPlaylist, action: PlaylistAction, start: PlaylistStart? = null) = prepareCollection(playlist.title) { active ->
        val count = active.queue.loadPlaylist(playlist.id, action, start, smart = playlist.smart) { loaded, total ->
            check(active === core && isActivePlayer && !nearbyRoomState.connected) { "Player changed" }
            collectionProgress = if (loaded < total) "${playlist.title} · $loaded of $total"
                else "Loading the first tracks…"
        }
        if (active !== core || !isActivePlayer) return@prepareCollection
        if (count == 0) {
            error = if ((playlist.smart || action == PlaylistAction.SHUFFLE) && minimumRating != MinimumRating.OFF)
                ReplayWindow.EMPTY_MESSAGE else "${playlist.title} has no playable tracks"
            return@prepareCollection
        }
        if (action == PlaylistAction.PLAY || action == PlaylistAction.SHUFFLE) startQueuedCollection()
        showTemporaryNotice("${playlist.title} · $count tracks")
        refresh()
    }

    internal val searchLibrary: MusicLibrary get() = core.library

    private fun clearSearch() {
        songMatches.clear()
        albumMatches.clear()
        artistMatches.clear()
    }

    fun updateSearchQuery(value: String) {
        query = value
        search(300)
    }

    fun search(debounceMillis: Long = 0) {
        val term = query.trim()
        if (term.isEmpty()) { clearSearch(); return }
        val library = core.library
        songMatches.start(debounceMillis) { offset ->
            val page = library.findTracks(term, offset)
            ResultPage(page.songs, page.nextOffset, page.total)
        }
        fun collections(matches: PersonalSearch<LibraryEntry>, kind: BrowseKind) {
            matches.start(debounceMillis) { offset ->
                val page = library.browse(kind, BrowseOrder.TITLE, offset, query = term)
                ResultPage(page.entries, page.nextOffset, page.total)
            }
        }
        collections(albumMatches, BrowseKind.ALBUMS)
        collections(artistMatches, BrowseKind.ARTISTS)
    }

    fun add(song: Song) = coreAction { core.queue.add(song); refresh() }
    fun remove(index: Int, song: Song) {
        val view = queueView
        val id = view?.takeIf { it.songs.getOrNull(index) == song }?.rowId(index)
        val active = core
        coreAction {
            if (active !== core || view != null && id == null || !active.queue.removeAt(index, song, id))
                showTemporaryNotice("Queue changed. Select the track again.")
            refresh()
        }
    }
    fun vote(up: Boolean) {
        if (isPersonalMode && !canRateTracks) {
            notice = "Connect a personal Plex library to rate tracks"
            return
        }
        coreAction { core.guests.vote(up) }
    }
    fun claim() = coreAction { core.playback.claim(); refresh() }
    internal fun expandPlaylist() = prepareCollection("playlist tracks") { active ->
        active.queue.prefetchPlaylist(Int.MAX_VALUE)
        if (active === core) refresh()
    }

    fun clearQueue() = coreAction { cancelCollectionLoad(); core.queue.clear(); refresh() }
    fun saveAutomaticPlexRatings(enabled: Boolean) {
        if (!canRateTracks) return
        try {
            AutomaticPlexRatings(api.storage).enabled = enabled
            automaticPlexRatings = enabled
        } catch (e: Exception) { error = e.message ?: "Could not save automatic ratings" }
    }

    internal fun saveMusicTuning(value: MusicTuning) {
        if (!isPersonalMode || !isHost) return
        val current = MusicTuningStore(api.storage).read()
        val allowed = if (canRateTracks && automaticPlexRatings) value
            else current.copy(selection = value.selection)
        try {
            MusicTuningStore(api.storage).write(allowed)
            musicTuning = allowed
        } catch (e: Exception) {
            musicTuning = current
            error = e.message ?: "Could not save music tuning"
        }
    }

    fun saveTrackRadioDistance(distance: Double) {
        if (!isPersonalMode || !isHost) return
        try {
            TrackRadioSettings(api.storage).distance = distance
            trackRadioDistance = TrackRadioSettings(api.storage).distance
        } catch (e: Exception) { error = e.message ?: "Could not save Artist Radio sound match range" }
    }

    internal fun saveMinimumRating(step: Int) {
        if (!isPersonalMode || !isHost) return
        try {
            val minimum = MinimumRating(step)
            minimum.save(api.storage)
            minimumRating = minimum
            automaticMixStatus = ""
            notifyAutomaticSelectionChanged()
        } catch (e: Exception) { error = e.message ?: "Could not save minimum rating" }
    }

    fun saveReplayWindow(days: Int) {
        if (!isPersonalMode || !isHost) return
        try {
            ReplayWindow(api.storage).days = days
            replayWindowDays = days
            automaticMixStatus = ""
        } catch (e: Exception) { error = e.message ?: "Could not save replay window" }
    }

    fun saveRatedTrackShare(share: Int, announce: Boolean = true) {
        if (!isHost || settingsSaving) return
        val value = share.coerceIn(0, 10)
        viewModelScope.launch {
            settingsSaving = true
            try {
                core.queue.setRatedTrackShare(value)
                ratedTrackShare = value
                if (announce) showTemporaryNotice("Automatic mix saved")
            } catch (e: Exception) {
                error = e.message ?: "Could not save automatic mix"
            } finally { settingsSaving = false }
        }
    }

    internal val personalSource: PersonalPlexSource? get() = if (::api.isInitialized) api.profile.personalSource else null
    internal var mixPresets by mutableStateOf<List<MixPreset>>(emptyList()); private set
    internal var mixDiscovery by mutableStateOf(MixDiscovery.STANDARD); private set
    internal val downloadWifiOnly get() = if (::api.isInitialized) api.storage.read("local.downloadWifiOnly") != "false" else true
    internal fun saveDownloadWifiOnly(value: Boolean) = api.storage.write(mapOf("local.downloadWifiOnly" to value.toString()))
    internal fun saveMixPreset(name: String): Boolean {
        if (!isPersonalMode || !isHost) return false
        return try { mixPresets = MixPresetStore(api.storage).save(name); showTemporaryNotice("Mix preset saved"); true }
        catch (e: Exception) { error = e.message ?: "Could not save preset"; false }
    }
    internal fun removeMixPreset(id: String) {
        if (!isPersonalMode || !isHost) return
        try { MixPresetStore(api.storage).remove(id); mixPresets = MixPresetStore(api.storage).read() }
        catch (e: Exception) { error = e.message ?: "Could not remove preset" }
    }
    internal fun applyMixPreset(preset: MixPreset) {
        if (!isPersonalMode || !isHost) return
        try { MixPresetStore(api.storage).apply(preset); refresh(); showTemporaryNotice("${preset.name} applied to the next automatic batch") }
        catch (e: Exception) { error = e.message ?: "Could not apply preset" }
    }
    internal fun selectMixDiscovery(mode: MixDiscovery) {
        if (!isPersonalMode || !isHost) return
        try {
            MixPresetStore(api.storage).discovery = mode; mixDiscovery = mode
            showTemporaryNotice("${mode.title} selected for the next automatic batch")
        } catch (e: Exception) { error = e.message ?: "Could not select rediscovery mode" }
    }
    internal fun downloadSongs(songs: List<Song>) {
        val source = personalSource ?: return
        if (nearbyRoomState.connected) return
        try { api.offline?.enqueue(source, songs, downloadWifiOnly); showTemporaryNotice("Downloads queued. Open Downloads for progress.") }
        catch (e: Exception) { error = e.message ?: "Could not start downloads" }
    }
    internal fun downloadPlaylist(playlist: PlexPlaylist) {
        val active = core
        coreAction {
            val tracks = mutableListOf<Song>()
            var offset = 0
            do {
                val page = active.library.playlistPage(playlist.id, offset)
                tracks += page.tracks
                if (tracks.size > 500) throw IllegalArgumentException("Download playlists of at most 500 tracks")
                val next = page.nextOffset ?: break
                check(next > offset) { "Playlist could not load its next page" }
                offset = next
            } while (true)
            if (active !== core) return@coreAction
            downloadSongs(tracks)
        }
    }
    internal fun retryOffline(id: String?) {
        if (id == null) return
        downloadSongs(listOf(Song(id, "Track download", "")))
    }
    internal suspend fun listeningSnapshot(): ListeningSnapshot {
        val active = core
        val data = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            ListeningSnapshot(ListeningHistory(api.storage).read(System.currentTimeMillis()),
                ShuffleDeck.progress(api.storage.read(ShuffleDeck.KEY)), ShuffleReport.read(api.storage))
        }
        check(active === core && isPersonalMode && !nearbyRoomState.connected) { "Personal library changed" }
        return data
    }

    internal fun clearListeningHistory() {
        if (isPersonalMode && !nearbyRoomState.connected) ListeningHistory(api.storage).clear(System.currentTimeMillis())
    }

    internal fun smartPlaylists() = personalSource?.let { SmartPlaylistStore(api.storage, it) }

    internal suspend fun playSmart(rules: SmartRules, shuffle: Boolean, fromId: String?,
        progress: (Int, Int) -> Unit): Int = kotlinx.coroutines.coroutineScope {
        check(isActivePlayer && isPersonalMode && !nearbyRoomState.connected) { "Use your personal player" }
        val active = core
        cancelCollectionLoad()
        val owner = coroutineContext[kotlinx.coroutines.Job]
        collectionLoad = owner
        collectionProgress = "Checking smart playlist…"
        try {
            val count = active.queue.startSmart(rules, shuffle, fromId) { loaded, total ->
                collectionProgress = "Preparing ${formatCount(loaded)} of ${formatCount(total)}…"
                progress(loaded, total)
            }
            if (count > 0 && active === core && isActivePlayer && !nearbyRoomState.connected) {
                startQueuedCollection()
                refresh()
            }
            count
        } finally {
            if (collectionLoad === owner) {
                collectionLoad = null
                collectionProgress = ""
            }
        }
    }

    internal fun connectNext(target: QueueJourney, path: List<Song>) {
        val active = core
        coreAction {
            if (active !== core) return@coreAction
            val added = target.matches(nextJourney) && active.queue.connectNext(target.rowId, path)
            if (active !== core) return@coreAction
            if (added) showTemporaryNotice("Journey added · Your queue continues with ${target.to.title}")
            else showTemporaryNotice("The queue changed. Preview the journey again.")
            refresh()
        }
    }

    internal fun playSelection(tracks: List<Song>, queueOnly: Boolean = false, continueFromId: String? = null) {
        if (!isActivePlayer || tracks.isEmpty()) return
        if (!queueOnly) cancelCollectionLoad()
        val active = core
        coreAction {
            if (active !== core) return@coreAction
            if (queueOnly) active.queue.addPlaylist(tracks)
            else active.queue.startSelection(tracks, continueFromId)
            if (active !== core) return@coreAction
            if (!queueOnly && continueFromId == null) startQueuedCollection()
            else showTemporaryNotice("${tracks.size} songs queued")
            refresh()
        }
    }

    internal fun playOffline(songs: List<Song>, shuffle: Boolean = false) {
        if (!isActivePlayer || songs.isEmpty()) return
        cancelCollectionLoad()
        val active = core
        coreAction {
            if (active !== core) return@coreAction
            val tracks = if (shuffle) songs.shuffled() else songs
            val origin = if (shuffle) SongOrigin.DOWNLOAD_SHUFFLE else SongOrigin.DOWNLOADS
            active.queue.replace(tracks.map { it.copy(isManual = true, isRadio = false, isPlaylistTrack = true, origin = origin) }, offline = true)
            if (active === core) { startQueuedCollection(); refresh() }
        }
    }
    private var adventureBusy = false
    internal fun somewhereDifferent() {
        if (!isActivePlayer || !isPersonalMode || adventureBusy) return
        adventureBusy = true
        val active = core
        viewModelScope.launch {
            try {
                val count = active.queue.somewhereDifferent()
                if (active === core) {
                    if (count == 0) error = "No farther sonic matches found for this song"
                    else showTemporaryNotice("Taking a detour · $count tracks, then back to your radio")
                    refresh()
                }
            } catch (e: Exception) { error = e.message ?: "Could not start the detour" }
            finally { adventureBusy = false }
        }
    }

    var radioBusy by mutableStateOf(false)
        private set

    fun queueSimilar(sonic: Boolean = false) {
        if (!isActivePlayer || radioBusy) return
        cancelCollectionLoad()
        val station = if (sonic) "Sonic Radio" else "Artist Radio"
        val empty = if (sonic) SONIC_RADIO_EMPTY else ARTIST_RADIO_EMPTY_MESSAGE
        radioBusy = true
        val captured = core
        viewModelScope.launch {
            try {
                val added = if (sonic) captured.queue.sonicRadio() else captured.queue.radio()
                if (captured !== core) return@launch
                if (added > 0) showTemporaryNotice("$station ready · $added songs queued")
                else if (api.storage.read(ReplayWindow.STATUS_KEY) == empty) error = empty
                else if (captured.queue.songs().any { it.isRadio }) showTemporaryNotice("$station is already ready")
                else error = empty
                refresh()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (captured === core) error = "Could not start $station"
            } finally {
                radioBusy = false
            }
        }
    }

    private fun showTemporaryNotice(message: String) {
        notice = message
        viewModelScope.launch {
            delay(3_500)
            if (notice == message) notice = ""
        }
    }

    fun startRandomPlayback(mode: MixDiscovery = mixDiscovery) {
        if (!isActivePlayer) return
        cancelCollectionLoad()
        context.startService(PlaybackServiceRequests.create(context, HarmonicastMediaService.START_RANDOM_PLAYBACK_ACTION)
            .putExtra(HarmonicastMediaService.EXTRA_MIX_MODE, mode.name))
    }

    fun toggle() {
        nowPlaying.song ?: return
        if (HarmonicastMediaService.queueNotice.value.isNotEmpty() && isActivePlayer &&
            (controller?.playbackState == androidx.media3.common.Player.STATE_ENDED || controller?.playerError != null)) {
            retryQueue()
            return
        }
        // Queue the explicit button intent while a lost/missing controller reconnects.
        val pause = controller?.takeIf { it.isConnected && !HarmonicastMediaService.nativeOutputActive.value }
            ?.let { it.playerError == null && it.playWhenReady } ?: nowPlaying.isPlaying
        withPlaybackController { if (pause) it.pause() else it.play() }
    }

    fun previousSong() {
        withPlaybackController { it.seekToPrevious() }
    }

    private fun startQueuedCollection() {
        if (isActivePlayer) context.startService(PlaybackServiceRequests.create(context, HarmonicastMediaService.START_COLLECTION_ACTION))
    }

    internal fun retryQueue() {
        if (isActivePlayer && isPersonalMode && !nearbyRoomState.connected)
            context.startService(PlaybackServiceRequests.create(context, HarmonicastMediaService.RETRY_QUEUE_ACTION))
    }

    fun nextSong() {
        if (isActivePlayer) {
            context.startService(
                PlaybackServiceRequests.create(context, HarmonicastMediaService.SKIP_PLAYBACK_ACTION),
            )
        } else {
            coreAction { core.playback.skip() }
        }
    }
    fun playQueued(song: Song, queueIndex: Int = -1) {
        if (!isActivePlayer) return
        cancelCollectionLoad()
        val active = core
        val row = if (queueIndex < 0) null else queueView?.takeIf { it.songs.getOrNull(queueIndex) == song }?.rowId(queueIndex)
        if (queueIndex >= 0 && queueView != null && row == null) {
            showTemporaryNotice("Queue changed. Select the track again.")
            return
        }
        withPlaybackController {
            if (active !== core || !isActivePlayer) return@withPlaybackController
            val item = MediaItem.Builder().setMediaId(row ?: song.id)
            if (queueIndex >= 0) item.setRequestMetadata(MediaItem.RequestMetadata.Builder()
                .setExtras(Bundle().apply { putInt(HarmonicastMediaService.EXTRA_QUEUE_INDEX, queueIndex) }).build())
            it.setMediaItem(item.build())
            it.prepare()
            it.play()
        }
    }
    fun seekTo(seconds: Float) { withPlaybackController { it.seekTo((seconds.coerceAtLeast(0f) * 1_000).toLong()) } }

    fun loadArtistDiscovery(song: Song) {
        val generation = ++artistGeneration
        val library = core.library
        viewModelScope.launch {
            artistDiscoveryLoading = true
            artistDiscovery = null
            artistDiscoveryError = ""
            try {
                val result = library.discovery(song)
                if (generation == artistGeneration) artistDiscovery = result
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == artistGeneration) artistDiscoveryError = e.message ?: "Could not load artist discovery"
            } finally {
                if (generation == artistGeneration) artistDiscoveryLoading = false
            }
        }
    }

    private fun coreAction(block: suspend () -> Unit) {
        viewModelScope.launch {
            try { block() } catch (e: Exception) { error = e.message ?: "Request failed" }
        }
    }

    override fun onCleared() {
        nearbyRoomGeneration++
        socketStopped = true
        socketReconnectJob?.cancel()
        socket?.close()
        stopOfferingRoomPlayback()
        nearbyRoomClient?.close()
        playbackConnection?.close()
        super.onCleared()
    }

}

enum class PlaylistAction { PLAY, SHUFFLE, NEXT, QUEUE }

private fun Context.isTelevision(): Boolean =
    packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
        packageManager.hasSystemFeature(PackageManager.FEATURE_TELEVISION)

@Composable private fun useBigScreenLayout(): Boolean {
    val config = LocalConfiguration.current
    return LocalContext.current.isTelevision() ||
        (config.screenWidthDp >= 720 && config.screenWidthDp > config.screenHeightDp)
}

class MainActivity : ComponentActivity() {
    private var authUri by mutableStateOf<Uri?>(null)
    private var pluggedIn = false
    private val displayPreferences by lazy { getSharedPreferences("harmonicast", Context.MODE_PRIVATE) }
    private val displayPreferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "ui.keepScreenOnWhileCharging") updateScreenAwake()
    }
    private val chargingReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            pluggedIn = intent.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0
            updateScreenAwake()
        }
    }

    private fun updateScreenAwake() {
        val keepAwake = isTelevision() || (pluggedIn && displayPreferences.getBoolean("ui.keepScreenOnWhileCharging", false))
        if (keepAwake) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onStart() {
        super.onStart()
        displayPreferences.registerOnSharedPreferenceChangeListener(displayPreferenceListener)
        val battery = ContextCompat.registerReceiver(this, chargingReceiver,
            android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        pluggedIn = (battery?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        updateScreenAwake()
    }

    override fun onStop() {
        unregisterReceiver(chargingReceiver)
        displayPreferences.unregisterOnSharedPreferenceChangeListener(displayPreferenceListener)
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        authUri = intent?.data
        if (isTelevision()) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            val vm: HarmonicastViewModel = viewModel()
            LaunchedEffect(Unit) { vm.initialize(applicationContext) }
            LaunchedEffect(authUri) { authUri?.let(vm::receiveAuth) }
            LaunchedEffect(vm.ready) {
                while (vm.ready) {
                    delay(5_000)
                    vm.refresh()
                }
            }
            TvFocusHost { HarmonicastApp(vm) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        authUri = intent.data
    }
}

@Composable private fun HarmonicastApp(vm: HarmonicastViewModel) {
    MaterialTheme(colorScheme = playerColors(vm.colorSchemeName)) {
        UpdatePrompt()
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
        ) {
            when {
                vm.nearbyRoomState.connected -> NearbyGuestScreen(vm)
                vm.personalSetupActive -> PersonalSetupPage(vm)
                !vm.ready -> Login(vm)
                else -> Home(vm)
            }
        }
    }
}

@Composable private fun NearbyGuestScreen(vm: HarmonicastViewModel) {
    val room = vm.nearbyRoomState
    var search by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(WindowInsets.safeDrawing.asPaddingValues())
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Harmonicast", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Text("Room ${room.roomCode}", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            }
            TextButton(onClick = vm::leaveNearbyRoom, modifier = Modifier.tvFocusFeedback()) {
                Icon(Icons.AutoMirrored.Filled.Logout, "Leave room")
                Spacer(Modifier.width(6.dp))
                Text("Leave")
            }
        }
        if (vm.plexAccess.canOfferPlayback) {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Room playback", style = MaterialTheme.typography.titleMedium)
                    if (vm.offeringRoomPlayback) {
                        Text(NativePlaybackReceiver.state.value.message)
                        OutlinedButton(onClick = vm::stopOfferingRoomPlayback, enabled = !room.busy, modifier = Modifier.tvFocusFeedback()) { Text("Stop playing here") }
                    } else {
                        Text("Let the host play the room's music here. Both devices need the same Wi-Fi for audio.")
                        Button(onClick = vm::offerRoomPlayback, enabled = !room.busy, modifier = Modifier.tvFocusFeedback()) { Text("Offer this device as player") }
                    }
                }
            }
        }
        Surface(shape = RoundedCornerShape(50), color = Color(0xff30243a)) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.BluetoothConnected, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(7.dp))
                Text("Nearby guest · connected", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
        }
        ElevatedCard(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("NOW PLAYING", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    GuestArtwork(room.title, 116.dp, room.artwork)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (room.title.isBlank()) "Nothing is playing" else room.title,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (room.artist.isNotBlank()) Text(room.artist, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (room.album.isNotBlank()) Text(room.album, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                if (room.isPlaying) Icons.Default.GraphicEq else Icons.Default.PauseCircle,
                                null,
                                Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (room.isPlaying) "Room is playing" else "Room is paused", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                if (room.durationSeconds > 0) {
                    LinearProgressIndicator(
                        progress = { (room.positionSeconds.toFloat() / room.durationSeconds).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(50)),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(formatDuration(room.positionSeconds), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(formatDuration(room.durationSeconds), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilterChip(
                        selected = room.vote < 0,
                        onClick = { vm.voteNearby(false) },
                        enabled = !room.busy && room.title.isNotBlank(),
                        label = { Text(if (room.vote < 0) "Voted down" else "Vote down") },
                        leadingIcon = { Icon(Icons.Default.ThumbDown, null, Modifier.size(18.dp)) },
                        modifier = Modifier.tvFocusFeedback().then(Modifier.weight(1f)),
                    )
                    FilterChip(
                        selected = room.vote > 0,
                        onClick = { vm.voteNearby(true) },
                        enabled = !room.busy && room.title.isNotBlank(),
                        label = { Text(if (room.vote > 0) "Voted up" else "Vote up") },
                        leadingIcon = { Icon(Icons.Default.ThumbUp, null, Modifier.size(18.dp)) },
                        modifier = Modifier.tvFocusFeedback().then(Modifier.weight(1f)),
                    )
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Request music", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("Search the host's library and add something to the shared queue.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            RemoteTextField(
                value = search,
                onValueChange = { search = it },
                label = { Text("Song, artist, or album") },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { vm.searchNearbyRoom(search) },
                enabled = search.isNotBlank() && !room.busy,
                modifier = Modifier.tvFocusFeedback().then(Modifier.fillMaxWidth()),
                shape = RoundedCornerShape(14.dp),
            ) {
                Icon(Icons.Default.Search, null)
                Spacer(Modifier.width(8.dp))
                Text("Search host library")
            }
        }
        NearbyAcquisitionEntry(vm, search)
        room.searchResults.forEach { song ->
            GuestSongCard(song, actionLabel = "Request", enabled = !room.busy) { vm.requestNearbySong(song) }
        }
        if (room.searchResults.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(
                    onClick = { vm.searchNearbyRoom(search, (room.searchOffset - NearbyRoomWire.PAGE_SIZE).coerceAtLeast(0)) },
                    enabled = room.searchOffset > 0 && !room.busy,
                 modifier = Modifier.tvFocusFeedback()) { Text("Previous results") }
                TextButton(
                    onClick = { vm.searchNearbyRoom(search, room.searchOffset + NearbyRoomWire.PAGE_SIZE) },
                    enabled = room.searchHasMore && !room.busy,
                 modifier = Modifier.tvFocusFeedback()) { Text("More results") }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Up next", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("Shared request queue", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = { vm.loadNearbyQueue(room.queueOffset) }, enabled = !room.busy, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.Refresh, "Refresh queue") }
        }
        if (room.queue.isEmpty() && !room.busy) {
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = Color(0xff242029)) {
                Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Filled.QueueMusic, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Text("The request queue is empty", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        room.queue.forEachIndexed { index, song ->
            GuestSongCard(song, queueNumber = room.queueOffset + index + 1)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(
                onClick = { vm.loadNearbyQueue((room.queueOffset - NearbyRoomWire.PAGE_SIZE).coerceAtLeast(0)) },
                enabled = room.queueOffset > 0 && !room.busy,
             modifier = Modifier.tvFocusFeedback()) { Text("Previous") }
            TextButton(
                onClick = { vm.loadNearbyQueue(room.queueOffset + NearbyRoomWire.PAGE_SIZE) },
                enabled = room.queueHasMore && !room.busy,
             modifier = Modifier.tvFocusFeedback()) { Text("More") }
        }
        if (room.busy) LinearProgressIndicator(Modifier.fillMaxWidth().clip(RoundedCornerShape(50)))
        if (room.message.isNotBlank()) GuestNotice(room.message, false)
        if (room.error.isNotBlank()) GuestNotice(room.error, true)
        Spacer(Modifier.height(6.dp))
    }
}

@Composable private fun GuestArtwork(seed: String, size: androidx.compose.ui.unit.Dp, artwork: ByteArray? = null) {
    val colors = listOf(Color(0xff6f3b82), Color(0xff315c70), Color(0xff72532d), Color(0xff5b456f), Color(0xff386252))
    val color = colors[(seed.hashCode().toLong().let { if (it < 0) -it else it } % colors.size).toInt()]
    val shape = RoundedCornerShape(if (size >= 100.dp) 22.dp else 12.dp)
    val bitmap = remember(artwork) {
        artwork?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.asImageBitmap()
    }
    Surface(Modifier.size(size), shape = shape, color = color) {
        Box(contentAlignment = Alignment.Center) {
            if (bitmap == null) {
                Icon(Icons.Default.Album, null, Modifier.size(size * 0.52f), tint = Color.White.copy(alpha = 0.9f))
            } else {
                Image(bitmap, null, Modifier.fillMaxSize().clip(shape), contentScale = ContentScale.Crop)
            }
        }
    }
}

@Composable private fun GuestSongCard(
    song: Song,
    queueNumber: Int? = null,
    actionLabel: String? = null,
    enabled: Boolean = true,
    onAction: () -> Unit = {},
) {
    ElevatedCard(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = Color(0xff242029)),
        shape = RoundedCornerShape(16.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(11.dp), verticalAlignment = Alignment.CenterVertically) {
            if (queueNumber != null) {
                Surface(Modifier.size(46.dp), shape = RoundedCornerShape(12.dp), color = Color(0xff453259)) {
                    Box(contentAlignment = Alignment.Center) { Text(queueNumber.toString(), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSecondaryContainer) }
                }
            } else GuestArtwork(song.title, 48.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(song.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(song.artist, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (song.album.isNotBlank()) Text(song.album, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (actionLabel != null) {
                FilledTonalButton(onClick = onAction, enabled = enabled, contentPadding = PaddingValues(horizontal = 13.dp, vertical = 8.dp)) {
                    Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable private fun GuestNotice(message: String, error: Boolean) {
    val background = if (error) MaterialTheme.colorScheme.errorContainer else Color(0xff30243a)
    val foreground = if (error) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = background) {
        Row(Modifier.padding(13.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (error) Icons.Default.ErrorOutline else Icons.Default.CheckCircle, null, tint = foreground)
            Spacer(Modifier.width(9.dp))
            Text(message, color = foreground)
        }
    }
}

@Composable private fun PersonalSetupPage(vm: HarmonicastViewModel) {
    val context = LocalContext.current
    Box(Modifier.fillMaxSize().padding(28.dp), Alignment.Center) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(if (vm.personalSetupCanCancel) "Change Plex music" else "Set up personal mode", style = MaterialTheme.typography.headlineSmall)
            Text("Choose the Plex server and Music library this device will play directly.")
            if (vm.tvAuthorizationUrl.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(220.dp)) { RoomQrCode(vm.tvAuthorizationUrl, "Sign in to Plex on your phone") }
                    Text("Scan with your phone to sign in to Plex.\nThis TV will continue automatically.", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                }
            }
            PersonalPlexSetup(vm)
            if (vm.plexServers.isEmpty() && vm.tvAuthorizationUrl.isBlank()) {
                OutlinedButton(
                    onClick = {
                        vm.beginPersonalSetup { url ->
                            CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(url))
                        }
                    },
                    enabled = !vm.loading,
                    modifier = Modifier.tvFocusFeedback().then(Modifier.fillMaxWidth()),
                ) {
                    Text("Restart Plex sign-in")
                }
            }
            if (vm.personalSetupCanCancel) {
                OutlinedButton(onClick = vm::cancelPersonalSetup, modifier = Modifier.tvFocusFeedback().then(Modifier.fillMaxWidth())) {
                    Text("Cancel")
                }
            }
            if (vm.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (vm.error.isNotBlank()) Text(vm.error, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable private fun Login(vm: HarmonicastViewModel) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val dismissKeyboard = {
        focusManager.clearFocus()
        keyboardController?.hide()
    }
    val nearbyPermissions = remember { bluetoothPermissions(advertise = false) }
    val nearbyPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (nearbyPermissions.all {
                result[it] == true || ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }) vm.scanNearbyRoom()
        else vm.error = "Nearby devices permission is required to find a room"
    }
    Box(Modifier.fillMaxSize().padding(28.dp), Alignment.Center) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Harmonicast", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
            Text("Your personal Plex music player.")
            Button(
                onClick = {
                    vm.beginPersonalSetup { url ->
                        CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(url))
                    }
                },
                enabled = !vm.loading,
                modifier = Modifier.tvFocusFeedback().then(Modifier.fillMaxWidth()),
            ) {
                Icon(Icons.AutoMirrored.Filled.Login, null)
                Spacer(Modifier.width(8.dp))
                Text("Sign in with Plex")
            }
            if (vm.personalSetupActive) {
                PersonalPlexSetup(vm)
            }
            HorizontalDivider()
            Text("Guest mode", style = MaterialTheme.typography.titleSmall)
            Text("Join a nearby host over Bluetooth. This phone keeps its current internet connection and does not need Plex credentials.")
            Button(
                onClick = {
                    dismissKeyboard()
                    if (nearbyPermissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) {
                        vm.scanNearbyRoom()
                    } else nearbyPermissionLauncher.launch(nearbyPermissions)
                },
                enabled = !vm.nearbyRoomState.scanning,
                modifier = Modifier.tvFocusFeedback().then(Modifier.fillMaxWidth()),
            ) {
                Text(if (vm.nearbyRoomState.scanning) "Looking for nearby rooms…" else if (vm.nearbyRoomState.availableRooms.size > 1) "Scan again" else "Join nearby room")
            }
            val nearby = vm.nearbyRoomState
            if (!nearby.connected && nearby.availableRooms.size > 1) {
                Text("Choose a nearby room", style = MaterialTheme.typography.titleMedium)
                nearby.availableRooms.forEach { roomCode ->
                    OutlinedButton(
                        onClick = {
                            dismissKeyboard()
                            vm.joinNearbyRoom(roomCode)
                        },
                        modifier = Modifier.tvFocusFeedback().then(Modifier.fillMaxWidth()),
                    ) {
                        Icon(Icons.Default.BluetoothConnected, null)
                        Spacer(Modifier.width(8.dp))
                        Text("Room $roomCode")
                    }
                }
            }
            if (!nearby.connected && nearby.message.isNotBlank()) {
                Text(nearby.message, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (nearby.connected) {
                Text("Connected to room ${nearby.roomCode}", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (nearby.title.isBlank()) "Nothing is playing" else "${nearby.title} — ${nearby.artist}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = vm::leaveNearbyRoom, modifier = Modifier.tvFocusFeedback().then(Modifier.fillMaxWidth())) { Text("Leave room") }
            } else if (nearby.error.isNotBlank()) {
                Text(nearby.error, color = MaterialTheme.colorScheme.error)
            }
            if (vm.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (vm.error.isNotBlank()) Text(vm.error, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable private fun PersonalPlexSetup(vm: HarmonicastViewModel) {
    val television = LocalContext.current.isTelevision()
    val firstChoice = remember { FocusRequester() }
    val selectedServerId = vm.selectedPlexServer?.machineIdentifier
    LaunchedEffect(television, selectedServerId, vm.plexServers.size, vm.plexLibraries.size) {
        val hasChoice = if (selectedServerId == null) vm.plexServers.isNotEmpty() else vm.plexLibraries.isNotEmpty()
        if (television && hasChoice) firstChoice.requestFocus()
    }
    when {
        vm.plexServers.isEmpty() -> Text("Finish signing in with Plex, then return here.")
        vm.selectedPlexServer == null -> {
            Text("Choose your Plex server", style = MaterialTheme.typography.titleMedium)
            vm.plexServers.forEachIndexed { index, server ->
                OutlinedButton(
                    onClick = { vm.choosePlexServer(server) },
                    modifier = Modifier.tvFocusFeedback().then(Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(firstChoice) else Modifier)),
                ) {
                    Text(if (server.owned) server.name else "${server.name} · Shared")
                }
            }
        }
        else -> {
            Text("${vm.selectedPlexServer?.name} — choose a Music library", style = MaterialTheme.typography.titleMedium)
            vm.plexLibraries.forEachIndexed { index, library ->
                Button(
                    onClick = { vm.selectPlexLibrary(library) },
                    modifier = Modifier.tvFocusFeedback().then(Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(firstChoice) else Modifier)),
                ) {
                    Text(library.title)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun Home(vm: HarmonicastViewModel) {
    var tab by remember { mutableIntStateOf(0) }
    if (!vm.configured) {
        PlexMusicSetup(vm)
        return
    }
    if (vm.isPersonalMode) { NocturneHome(vm); return }
    if (useBigScreenLayout()) { BigScreenHome(vm); return }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Harmonicast")
                        Text(
                            "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                            style = MaterialTheme.typography.labelSmall,
                        )
                        if (vm.plexSourceLabel.isNotBlank()) {
                            Text(vm.plexSourceLabel, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                },
                actions = {
                    if (vm.loading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    if (vm.isHost && !vm.isActivePlayer) {
                        IconButton(onClick = { vm.claim() }, modifier = Modifier.tvFocusFeedback()) {
                            Icon(Icons.Default.PlayCircle, contentDescription = "Take control of playback on this device")
                        }
                    }
                    if (vm.isHost && vm.nowPlaying.song != null) {
                        IconButton(onClick = { vm.queueSimilar() }, enabled = vm.isActivePlayer && !vm.radioBusy, modifier = Modifier.tvFocusFeedback()) {
                            Icon(Icons.Default.AutoAwesome, contentDescription = "Start Artist Radio")
                        }
                    }
                    IconButton(onClick = { vm.refresh() }, modifier = Modifier.tvFocusFeedback()) {
                        Icon(imageVector = Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                }
            )
        },
        bottomBar = {
            Column(Modifier.navigationBarsPadding()) {
                PhonePlayerControls(vm)
                NavigationBar(Modifier.height(56.dp), windowInsets = WindowInsets(0, 0, 0, 0)) {
                    val items = listOf(
                        "Now playing" to Icons.Default.MusicNote,
                        "Queue" to Icons.AutoMirrored.Filled.QueueMusic,
                        "Search" to Icons.Default.Search,
                        "Playlists" to Icons.AutoMirrored.Filled.PlaylistPlay,
                        "Settings" to Icons.Default.Settings,
                    )
                    items.forEachIndexed { index, item ->
                        NavigationBarItem(
                            selected = tab == index,
                            onClick = { tab = index },
                            icon = { Icon(item.second, item.first) },
                            label = null,
                            alwaysShowLabel = false,
                        )
                    }
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad)) {
            when (tab) {
                0 -> Now(vm) { term -> vm.query = term; vm.search(); tab = 2 }
                1 -> Queue(vm)
                2 -> Search(vm)
                3 -> PlaylistsScreen(vm)
                else -> SettingsScreen(vm)
            }
            val message = vm.error.ifBlank { vm.notice }
            if (message.isNotBlank()) {
                Snackbar(modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp), action = {}) {
                    Text(message)
                }
            }
        }
    }
}

@Composable private fun TvAction(
    label: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.tvFocusFeedback().then(modifier.onFocusChanged { focused = it.isFocused }
            .border(if (focused) 3.dp else 0.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(12.dp))),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected || focused) MaterialTheme.colorScheme.primary else Color(0xff30243a),
            contentColor = if (selected || focused) Color(0xff211429) else Color.White,
        ),
    ) { Text(label, maxLines = 1) }
}

@Composable private fun BigScreenHome(vm: HarmonicastViewModel) {
    var tab by remember { mutableIntStateOf(0) }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { first.requestFocus() }
    BackHandler(tab != 0) { tab = 0; first.requestFocus() }
    Row(Modifier.fillMaxSize().padding(WindowInsets.safeDrawing.asPaddingValues()).padding(24.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Column(Modifier.width(156.dp).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Harmonicast", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.labelSmall)
            Spacer(Modifier.height(12.dp))
            listOf("Now playing", "Queue", "Search", "Playlists", "Settings").forEachIndexed { index, label ->
                TvAction(label, Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier), selected = tab == index) { tab = index }
            }
        }
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    0 -> BigScreenNow(vm)
                    1 -> Queue(vm)
                    2 -> Search(vm)
                    3 -> PlaylistsScreen(vm)
                    else -> SettingsScreen(vm)
                }
            }
            if (tab != 0 && vm.nowPlaying.song != null) {
                Text("${vm.nowPlaying.song?.title} · ${vm.nowPlaying.song?.artist}", maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.primary)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvAction("Previous", enabled = vm.isActivePlayer) { vm.previousSong() }
                TvAction(if (vm.nowPlaying.isPlaying) "Pause" else "Play", enabled = vm.isActivePlayer) {
                    if (vm.nowPlaying.song == null) vm.startRandomPlayback() else vm.toggle()
                }
                TvAction("Next", enabled = vm.isActivePlayer) { vm.nextSong() }
            }
            val message = vm.error.ifBlank { vm.notice }
            if (message.isNotBlank()) Text(message, maxLines = 2, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable private fun BigScreenNow(vm: HarmonicastViewModel) {
    val song = vm.nowPlaying.song
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val artSize = minOf(maxHeight * 0.85f, maxWidth * 0.43f)
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(28.dp), verticalAlignment = Alignment.CenterVertically) {
            if (song != null) Cover(vm, song, artSize)
            else Icon(Icons.Default.Album, null, Modifier.size(artSize), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(if (vm.nowPlaying.isPlaying) "NOW PLAYING" else "READY TO PLAY", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                Text(song?.title ?: "Your music, on the big screen", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(song?.artist.orEmpty(), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
                Text(song?.album.orEmpty(), style = MaterialTheme.typography.titleMedium)
                if (song != null && song.duration > 0) {
                    LinearProgressIndicator(progress = { (vm.playbackPosition / song.duration.toFloat()).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    Text("${formatDuration(vm.playbackPosition.toInt())} / ${formatDuration(song.duration.toInt())}")
                }
                if (song != null && vm.canRateTracks) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TvAction("Vote down") { vm.vote(false) }
                        TvAction("Vote up") { vm.vote(true) }
                    }
                }
                if (vm.isHost && !vm.isActivePlayer) TvAction("Play on this device") { vm.claim() }
            }
        }
    }
}

@Composable internal fun PlaylistsScreen(vm: HarmonicastViewModel) {
    if (!vm.isPersonalMode) {
        Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
            Text("Plex playlists become available when this device moves to personal mode.", textAlign = TextAlign.Center)
        }
        return
    }
    LaunchedEffect(Unit) { vm.loadPlaylists() }
    Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Plex playlists", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = vm::loadPlaylists, enabled = !vm.playlistsLoading, modifier = Modifier.tvFocusFeedback()) {
                Icon(Icons.Default.Refresh, "Refresh playlists")
            }
        }
        CollectionProgress(vm)
        if (vm.playlistsLoading && vm.playlists.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!vm.playlistsLoading && vm.playlists.isEmpty()) {
            Text(
                if (vm.isPersonalMode && !vm.canWriteToPlex) {
                    "No audio playlists were found for this Plex user. Plex playlists belong to their creator, so the server owner's playlists do not appear automatically."
                } else {
                    "No audio playlists were found in this Plex account."
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(vm.playlists, key = PlexPlaylist::id) { playlist ->
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(playlist.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        if (playlist.trackCount > 0) Text("${playlist.trackCount} tracks", style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { vm.loadPlaylist(playlist, PlaylistAction.PLAY) }, modifier = Modifier.tvFocusFeedback()) { Text("Play") }
                            TextButton(onClick = { vm.loadPlaylist(playlist, PlaylistAction.SHUFFLE) }, modifier = Modifier.tvFocusFeedback()) { Text("Shuffle") }
                            TextButton(onClick = { vm.loadPlaylist(playlist, PlaylistAction.NEXT) }, modifier = Modifier.tvFocusFeedback()) { Text("Next") }
                            TextButton(onClick = { vm.loadPlaylist(playlist, PlaylistAction.QUEUE) }, modifier = Modifier.tvFocusFeedback()) { Text("Queue") }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun PlexMusicSetup(vm: HarmonicastViewModel) {
    Box(Modifier.fillMaxSize().padding(28.dp), Alignment.Center) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!vm.needsPlexSetup) {
                Text("Plex source needs setup", style = MaterialTheme.typography.headlineSmall)
                Text("Sign in again with the Plex account that owns the server to finish setup.")
            } else if (!vm.isPlexSetupOwner) {
                Text("Plex setup is in progress", style = MaterialTheme.typography.headlineSmall)
                Text("The Plex account that began setup must choose the server and Music library before anyone else can use this installation.")
            } else {
                Text("Choose your Plex music", style = MaterialTheme.typography.headlineSmall)
                Text("Select a Plex server you own, then choose its Music library. Plex sharing controls guest access.")
                if (vm.loading) CircularProgressIndicator()
                if (vm.selectedPlexServer == null) {
                    vm.plexServers.forEach { server ->
                        OutlinedButton(onClick = { vm.choosePlexServer(server) }, modifier = Modifier.tvFocusFeedback().then(Modifier.fillMaxWidth())) {
                            Text(server.name)
                        }
                    }
                    if (!vm.loading && vm.plexServers.isEmpty()) Text("No owned Plex servers were found.")
                } else {
                    Text("${vm.selectedPlexServer?.name} — choose a Music library", style = MaterialTheme.typography.titleSmall)
                    vm.plexLibraries.forEach { library ->
                        Button(onClick = { vm.selectPlexLibrary(library) }, modifier = Modifier.tvFocusFeedback().then(Modifier.fillMaxWidth())) {
                            Text(library.title)
                        }
                    }
                }
            }
            if (vm.error.isNotBlank()) Text(vm.error, color = MaterialTheme.colorScheme.error)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun Now(vm: HarmonicastViewModel, onSearch: (String) -> Unit) {
    val song = vm.nowPlaying.song
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 8.dp)) {
        val artworkSize = minOf((maxWidth - 20.dp).coerceAtLeast(180.dp), maxHeight * 0.43f)
        var detailsOpen by remember(song?.id) { mutableStateOf(false) }
        if (detailsOpen && song != null) {
            ArtistDiscoveryPage(vm, song) { detailsOpen = false }
        } else TrackSwipePage(song?.id, vm.isHost, vm.isActivePlayer, vm::nextSong, vm::previousSong) { Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
        if (song != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .pointerInput(song.id) {
                        var upward = 0f
                        detectVerticalDragGestures(onVerticalDrag = { change, amount ->
                            if (amount < 0) { change.consume(); upward -= amount }
                        }, onDragEnd = {
                            if (upward > 90f) { detailsOpen = true; vm.loadArtistDiscovery(song) }
                            upward = 0f
                        })
                    },
                contentAlignment = Alignment.Center,
            ) {
                Cover(
                    vm,
                    song,
                    artworkSize,
                )
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    song.artist,
                    modifier = Modifier.tvFocusFeedback().clickable { onSearch(song.artist) }.padding(vertical = 1.dp),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(song.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (song.album.isNotBlank()) {
                    val albumLabel = song.year?.let { "${song.album} ($it)" } ?: song.album
                    Text(
                        albumLabel,
                        modifier = Modifier.tvFocusFeedback().clickable { onSearch(song.album) }.padding(vertical = 1.dp),
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                PlexRatingStars(song.rating, Modifier.padding(top = 3.dp))
            }

        } else {
            Spacer(Modifier.height(100.dp))
            Text("Nothing is playing")
            if (vm.isHost) {
                Button({ vm.claim() }, enabled = !vm.isActivePlayer, modifier = Modifier.tvFocusFeedback()) { Text("Take control on this device") }
                Button({ vm.startRandomPlayback(MixDiscovery.SHUFFLE) }, enabled = vm.isActivePlayer, modifier = Modifier.tvFocusFeedback()) { Text("Shuffle library") }
            }
        }
        }
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun PhonePlayerControls(vm: HarmonicastViewModel, floating: Boolean = false, compact: Boolean = false) {
    val song = vm.nowPlaying.song ?: return
    var scrubPosition by remember(song.id) { mutableFloatStateOf(vm.playbackPosition) }
    var isScrubbing by remember(song.id) { mutableStateOf(false) }
    val duration = song.duration.toFloat().coerceAtLeast(0f)
    LaunchedEffect(song.id, vm.playbackPosition, isScrubbing) {
        if (!isScrubbing) scrubPosition = vm.playbackPosition.coerceIn(0f, duration)
    }
    LaunchedEffect(song.id, vm.nowPlaying.isPlaying, duration, isScrubbing) {
        while (vm.nowPlaying.isPlaying && duration > 0f && !isScrubbing) {
            delay(500)
            scrubPosition = (scrubPosition + 0.5f).coerceAtMost(duration)
        }
    }

    Surface(color = if (floating) Color.Transparent else MaterialTheme.colorScheme.surface, tonalElevation = if (floating) 0.dp else 3.dp) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = if (compact) 0.dp else 16.dp, vertical = if (compact) 0.dp else 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.fillMaxWidth()) {
                if (duration > 0f) {
                    Slider(
                        value = scrubPosition.coerceIn(0f, duration),
                        onValueChange = {
                            isScrubbing = true
                            scrubPosition = it
                        },
                        onValueChangeFinished = {
                            vm.seekTo(scrubPosition)
                            isScrubbing = false
                        },
                        valueRange = 0f..duration,
                        enabled = vm.isActivePlayer,
                        modifier = Modifier.tvFocusFeedback().then(Modifier.height(24.dp)),
                        thumb = {},
                        track = { sliderState ->
                            SliderDefaults.Track(
                                sliderState = sliderState,
                                modifier = Modifier.height(3.dp),
                                enabled = vm.isActivePlayer,
                                drawStopIndicator = null,
                                thumbTrackGapSize = 0.dp,
                                trackInsideCornerSize = 0.dp,
                            )
                        },
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(formatDuration(scrubPosition.toInt()), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(formatDuration(duration.toInt()), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(formatDuration(vm.playbackPosition.toInt()), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("Loading duration…", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (vm.canRateTracks) {
                    IconButton(onClick = { vm.vote(false) }, modifier = Modifier.tvFocusFeedback().then(Modifier.size(48.dp))) {
                        Icon(Icons.Default.ThumbDown, "Vote down")
                    }
                } else Spacer(Modifier.size(48.dp))
                IconButton(onClick = { vm.previousSong() }, enabled = vm.isActivePlayer, modifier = Modifier.tvFocusFeedback().then(Modifier.size(48.dp))) {
                    Icon(Icons.Default.SkipPrevious, "Previous track or restart", modifier = Modifier.size(32.dp))
                }
                FilledIconButton(onClick = { vm.toggle() }, enabled = vm.isActivePlayer, modifier = Modifier.tvFocusFeedback().then(Modifier.size(if (compact) 56.dp else 64.dp))) {
                    Icon(if (vm.nowPlaying.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, if (vm.nowPlaying.isPlaying) "Pause" else "Play", modifier = Modifier.size(36.dp))
                }
                IconButton(onClick = { vm.nextSong() }, enabled = vm.isHost, modifier = Modifier.tvFocusFeedback().then(Modifier.size(48.dp))) {
                    Icon(Icons.Default.SkipNext, "Next", modifier = Modifier.size(32.dp))
                }
                if (vm.canRateTracks) {
                    IconButton(onClick = { vm.vote(true) }, modifier = Modifier.tvFocusFeedback().then(Modifier.size(48.dp))) {
                        Icon(Icons.Default.ThumbUp, "Vote up")
                    }
                } else Spacer(Modifier.size(48.dp))
            }
            if (vm.isHost && !vm.isActivePlayer) Button({ vm.claim() }, modifier = Modifier.tvFocusFeedback()) { Text("Take control on this device") }
        }
    }
}

@Composable internal fun ArtistDiscoveryPage(vm: HarmonicastViewModel, song: Song, close: () -> Unit) {
    ArtistDiscoveryContent(song, vm.artistDiscovery, vm.artistDiscoveryLoading, vm.artistDiscoveryError, close)
}

@Composable internal fun ArtistDiscoveryContent(
    song: Song,
    info: ArtistDiscovery?,
    loading: Boolean,
    error: String,
    close: () -> Unit,
) {
    key(song.id) {
        var selectedTab by androidx.compose.runtime.saveable.rememberSaveable { mutableIntStateOf(0) }
        val artistScroll = rememberScrollState()
        val albumScroll = rememberScrollState()
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val photoHeight = minOf(200.dp, maxHeight * .28f)
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // Only the header owns the dismissal gesture; reading never dismisses the page.
                Column(Modifier.pointerInput(close) {
                    var downward = 0f
                    detectVerticalDragGestures(
                        onDragStart = { downward = 0f },
                        onVerticalDrag = { change, dragAmount ->
                            downward = (downward + dragAmount).coerceAtLeast(0f)
                            if (downward > 90.dp.toPx()) { downward = 0f; close() }
                            change.consume()
                        },
                    )
                }) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Artist discovery", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        TextButton(onClick = close, modifier = Modifier.tvFocusFeedback()) { Text("Down") }
                    }
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(Modifier.fillMaxWidth().height(photoHeight), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.Person, null, Modifier.size(photoHeight * .4f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                AsyncImage(
                                    model = info?.artistArtworkUri,
                                    contentDescription = "Artist photo",
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Crop,
                                )
                            }
                        }
                        Text(info?.name ?: song.albumArtist?.ifBlank { song.artist } ?: song.artist,
                            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                TabRow(selectedTabIndex = selectedTab) {
                    listOf("Artist", "Album").forEachIndexed { index, title ->
                        Tab(selected = selectedTab == index, onClick = { selectedTab = index },
                            modifier = Modifier.tvFocusFeedback(), text = { Text(title) })
                    }
                }
                Column(
                    Modifier.fillMaxWidth().weight(1f)
                        .verticalScroll(if (selectedTab == 0) artistScroll else albumScroll)
                        .padding(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    when {
                        loading -> CircularProgressIndicator()
                        error.isNotBlank() -> Text(error, color = MaterialTheme.colorScheme.error)
                        selectedTab == 0 -> {
                            if (!info?.genres.isNullOrEmpty()) Text(info!!.genres.joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(info?.bio?.ifBlank { "No artist biography available." } ?: "No artist biography available.",
                                style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Justify)
                            if (!info?.similarArtists.isNullOrEmpty()) {
                                Text("Similar artists", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text(info!!.similarArtists.joinToString(" · "), style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                        else -> {
                            Text(info?.albumName?.ifBlank { song.album } ?: song.album,
                                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            info?.albumYear?.let { Text(it.toString(), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            Text(info?.albumSummary?.ifBlank { "No album review available." } ?: "No album review available.",
                                style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Justify)
                        }
                    }
                }
            }
        }
    }
}

private fun formatDuration(totalSeconds: Int): String {
    val seconds = totalSeconds.coerceAtLeast(0)
    return "%d:%02d".format(seconds / 60, seconds % 60)
}

internal fun bluetoothPermissions(advertise: Boolean): Array<String> = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && advertise -> arrayOf(
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
    )
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
    )
    else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
}

@Composable internal fun RoomQrCode(value: String, description: String) {
    val bitmap = remember(value) {
        val matrix = QRCodeWriter().encode(
            value,
            BarcodeFormat.QR_CODE,
            640,
            640,
            mapOf(EncodeHintType.MARGIN to 1),
        )
        val pixels = IntArray(matrix.width * matrix.height) { index ->
            if (matrix[index % matrix.width, index / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }
        Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.RGB_565).apply {
            setPixels(pixels, 0, matrix.width, 0, 0, matrix.width, matrix.height)
        }.asImageBitmap()
    }
    Surface(modifier = Modifier.widthIn(max = 280.dp), color = Color.White, shape = RoundedCornerShape(14.dp)) {
        Image(bitmap, description, Modifier.fillMaxWidth().aspectRatio(1f).padding(10.dp))
    }
}

@Composable internal fun Queue(vm: HarmonicastViewModel, openInsights: (() -> Unit)? = null) {
    var confirmClear by remember { mutableStateOf(false) }
    if (confirmClear) {
        FocusRestoringAlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear queue?") },
            text = { Text("This removes every upcoming track from the shared queue. The current song will keep playing.") },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; vm.clearQueue() }, modifier = Modifier.tvFocusFeedback()) { Text("Clear queue") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }, modifier = Modifier.tvFocusFeedback()) { Text("Cancel") } },
        )
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Row(
                Modifier.fillMaxWidth().padding(20.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    DisplayTitle("Up next")
                    val caption = if (vm.deferredPlaylistCount > 0) "${vm.queue.size} loaded · ${vm.deferredPlaylistCount} more in playlists"
                        else "${vm.queue.size} tracks · requests before automatic picks"
                    Text(caption, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (openInsights != null) IconButton(onClick = openInsights, modifier = Modifier.tvFocusFeedback()) {
                    Icon(Icons.Default.BarChart, "Shuffle report")
                }
                if (vm.isHost && (vm.queue.isNotEmpty() || vm.deferredPlaylistCount > 0 || vm.incompleteOrder)) {
                    TextButton(onClick = { confirmClear = true }, modifier = Modifier.tvFocusFeedback()) {
                        Icon(Icons.Default.DeleteSweep, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Clear")
                    }
                }
            }
        }
        if (vm.collectionProgress.isNotEmpty()) item { CollectionProgress(vm) }
        if (vm.incompleteOrder) item {
            Text("Part of a saved playlist couldn’t be restored. Reopen the playlist to load it again.",
                Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
        }
        if (vm.queue.isEmpty() && vm.deferredPlaylistCount == 0) item {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.AutoMirrored.Filled.QueueMusic, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                Text("Room for your next favorite", style = MaterialTheme.typography.titleLarge)
                Text("Add music from your library or search. Automatic picks follow when enabled.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val first = vm.playlistBreaks.keys.minOrNull()
        itemsIndexed(vm.queue, key = { index, song -> "$index:${song.id}" }) { index, song ->
            vm.playlistBreaks[index]?.let { PlaylistContinuation(vm, it, first == index) }
            SongRow(vm, song, false, index)
        }
        vm.playlistBreaks[vm.queue.size]?.let { more -> item { PlaylistContinuation(vm, more, first == vm.queue.size) } }
    }
}

@Composable private fun PlaylistContinuation(vm: HarmonicastViewModel, count: Int, first: Boolean) {
    Surface(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(16.dp)) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("$count more playlist tracks", style = MaterialTheme.typography.titleSmall)
                Text("Loads automatically as you listen.", style = MaterialTheme.typography.bodySmall)
            }
            if (first && vm.isActivePlayer) {
                TextButton(onClick = vm::expandPlaylist, enabled = vm.collectionProgress.isEmpty(),
                    modifier = Modifier.tvFocusFeedback()) { Text("Load more") }
            }
        }
    }
}

@Composable internal fun Search(vm: HarmonicastViewModel, openAlbum: ((LibraryEntry) -> Unit)? = null) {
    var selectedAlbum by remember { mutableStateOf<LibraryEntry?>(null) }
    BackHandler(selectedAlbum != null) { selectedAlbum = null }
    selectedAlbum?.let { album ->
        AlbumPage(vm, vm.searchLibrary, album) { selectedAlbum = null }
        return
    }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
            DisplayTitle("Find your sound.")
            Text("Songs, artists and albums in your library", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(Modifier.padding(horizontal = 24.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RemoteTextField(vm.query, { vm.updateSearchQuery(it) }, label = { Text("Search music") }, singleLine = true,
                shape = RoundedCornerShape(20.dp),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { vm.search() }), modifier = Modifier.weight(1f))
            IconButton(onClick = { vm.search() }, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.Search, "Search") }
        }
        PersonalAcquisitionEntry(vm)
        SearchResults(vm) { entry ->
            if (openAlbum != null) openAlbum(entry)
            else if (entry.kind == BrowseKind.ALBUMS) selectedAlbum = entry
            else vm.updateSearchQuery(entry.title)
        }
    }
}

@Composable internal fun SongRow(vm: HarmonicastViewModel, song: Song, add: Boolean, queueIndex: Int = -1,
    inset: androidx.compose.ui.unit.Dp = 20.dp, playFromHere: (() -> Unit)? = null) {
    var focused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    ListItem(
        colors = ListItemDefaults.colors(containerColor = if (focused) colors.secondaryContainer else colors.surface.copy(alpha = .6f)),
        modifier = Modifier.padding(horizontal = inset, vertical = 4.dp).clip(RoundedCornerShape(16.dp))
            .onFocusChanged { focused = it.hasFocus }
            .tvFocusFeedback().clickable(
                enabled = vm.isActivePlayer && (!add || vm.isPersonalMode && !vm.nearbyRoomState.connected),
                onClickLabel = if (playFromHere == null) "Play song" else "Play from here",
            ) { if (playFromHere == null) vm.playQueued(song, queueIndex) else playFromHere() },
        headlineContent = { Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Column {
                Text("${song.artist}${if (song.addedByEmail.isNotBlank()) " · ${song.addedByEmail}" else ""}",
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!add && vm.isPersonalMode) Text(song.selectionReason().name,
                    color = colors.primary, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        leadingContent = { Cover(vm, song, 48.dp) },
        trailingContent = {
            if (add) IconButton(onClick = { vm.add(song) }, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.Add, "Add to queue") }
            else if (vm.isHost) IconButton(onClick = { vm.remove(queueIndex, song) }, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.Delete, "Remove from queue") }
        }
    )
}

@Composable internal fun Cover(vm: HarmonicastViewModel, song: Song, size: androidx.compose.ui.unit.Dp, modifier: Modifier = Modifier) {
    val url = vm.artworkUrl(song)
    val shape = RoundedCornerShape(if (size >= 180.dp) 24.dp else 12.dp)
    val coverModifier = Modifier.size(size).clip(shape).then(modifier)
    if (url == null) Icon(Icons.Default.Album, null, coverModifier) else AsyncImage(url, null, coverModifier, contentScale = ContentScale.Crop)
}
