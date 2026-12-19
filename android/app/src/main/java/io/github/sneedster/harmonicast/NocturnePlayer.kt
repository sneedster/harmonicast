package io.github.sneedster.harmonicast

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.automirrored.filled.StarHalf
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable internal fun NocturnePlayer(vm: HarmonicastViewModel, search: (String) -> Unit) {
    val song = vm.nowPlaying.song
    var details by remember(song?.id) { mutableStateOf(false) }
    var moreActions by remember { mutableStateOf(false) }
    var explaining by remember(song?.id) { mutableStateOf(false) }
    if (explaining && song != null) {
        val join = if (vm.isPersonalMode && !vm.nearbyRoomState.connected && !HarmonicastMediaService.nativeOutputActive.value)
            HarmonicastMediaService.currentJoin.value else null
        SelectionDialog(song, join) { explaining = false }
    }
    BackHandler(details) { details = false }
    if (details && song != null) {
        ArtistDiscoveryPage(vm, song) { details = false }
        return
    }
    if (song == null) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            DisplayTitle("Make room for music.")
            Button(onClick = { vm.startRandomPlayback() }, enabled = vm.isActivePlayer, modifier = Modifier.tvFocusFeedback()) { Text(if (vm.mixDiscovery == MixDiscovery.STANDARD) "Start your mix" else vm.mixDiscovery.title) }
        }
        return
    }
    val colors = MaterialTheme.colorScheme
    val demoContext = androidx.compose.ui.platform.LocalContext.current
    val demo = remember(demoContext) { DemoSettings(demoContext) }
    val milk = isTvDevice() && demo.scene == DemoScene.MILKDROP &&
        android.provider.Settings.Global.getFloat(demoContext.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
    var expanded by remember { mutableStateOf(false) }
    var advance by remember { mutableIntStateOf(0) }
    BackHandler(milk && expanded) { expanded = false }
    Box(Modifier.fillMaxSize()) {
    if (milk) {
        MilkDropLayer(vm.nowPlaying.isPlaying, advance, Modifier.fillMaxSize())
        if (expanded) {
            val focus = remember { FocusRequester() }
            Box(Modifier.fillMaxSize().focusRequester(focus).clickable(onClickLabel = "Next MilkDrop preset") { advance++ })
            LaunchedEffect(Unit) { focus.requestFocus() }
            return@Box
        }
        Box(Modifier.fillMaxSize().background(colors.surface.copy(alpha = .52f)))
    } else if (isTvDevice() && demo.scene != DemoScene.OFF && demo.scene != DemoScene.MILKDROP) {
        DemoVisualizer(demo.scene, demo.neon, vm.nowPlaying.isPlaying, Modifier.fillMaxSize())
    }
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        val wide = maxWidth >= 480.dp && maxWidth > maxHeight
        val compact = wide && maxHeight < 380.dp
        val artSize = if (wide) minOf(maxWidth * .36f, maxHeight - if (compact) 56.dp else 16.dp).coerceAtLeast(64.dp)
            else minOf(maxWidth, maxHeight - 320.dp).coerceAtLeast(100.dp)
        val artwork: @Composable () -> Unit = {
            TrackSwipePage(song.id, vm.isHost, vm.isActivePlayer, vm::nextSong, vm::previousSong,
                modifier = Modifier.size(artSize).testTag("now-playing-artwork")) {
                Crossfade(song, animationSpec = tween(280), label = "Now playing artwork") { track ->
                    Box(Modifier.shadow(28.dp, RoundedCornerShape(24.dp), spotColor = colors.primary.copy(alpha = .4f))
                        .background(colors.surfaceVariant, RoundedCornerShape(24.dp))
                        .pointerInput(track.id, vm.isHost) {
                            var upward = 0f
                            detectVerticalDragGestures(onDragStart = { upward = 0f }, onVerticalDrag = { change, amount ->
                                upward -= amount; change.consume()
                            }, onDragEnd = {
                                if (upward > 80.dp.toPx()) { details = true; vm.loadArtistDiscovery(track) }
                            })
                        }) { Cover(vm, track, artSize) }
                }
            }
        }
        val information: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(if (vm.nowPlaying.isPlaying) "NOW PLAYING" else "PAUSED", color = colors.primary,
                        letterSpacing = 3.sp, fontSize = 11.sp, modifier = Modifier.weight(1f))
                    PlexRatingStars(song.rating)
                }
                Text(song.title, fontFamily = FontFamily.Serif,
                    fontSize = if (compact) 24.sp else if (wide) 36.sp else 27.sp,
                    lineHeight = if (compact) 28.sp else if (wide) 40.sp else 31.sp,
                    maxLines = 1, softWrap = false,
                    modifier = Modifier.fillMaxWidth().basicMarquee(iterations = Int.MAX_VALUE))
                Text(song.artist, fontSize = if (compact) 16.sp else 18.sp,
                    color = colors.primary, maxLines = 1, softWrap = false,
                    modifier = Modifier.fillMaxWidth().basicMarquee(iterations = Int.MAX_VALUE)
                        .tvFocusFeedback().clickable { search(song.artist) })
                if (song.album.isNotBlank()) Text(song.album + (song.year?.let { " · $it" } ?: ""),
                    color = colors.onSurfaceVariant, maxLines = 1, softWrap = false,
                    modifier = Modifier.fillMaxWidth().basicMarquee(iterations = Int.MAX_VALUE)
                        .tvFocusFeedback().clickable { search(song.album) })
            }
        }
        val extraActions: @Composable () -> Unit = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                if (milk) IconButton(onClick = { expanded = true }, modifier = Modifier.tvFocusFeedback()) {
                    Icon(Icons.Default.Fullscreen, "Full screen MilkDrop")
                }
                PrivateTrackRepairAction(song, vm.isPersonalMode && vm.canWriteToPlex && !vm.nearbyRoomState.connected)
                if (compact) {
                    IconButton(onClick = { vm.queueSimilar() }, enabled = vm.isActivePlayer && !vm.radioBusy, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.Radio, "Artist Radio") }
                    IconButton(onClick = { details = true; vm.loadArtistDiscovery(song) }, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.Info, "Discover") }
                } else {
                    TextButton(onClick = { vm.queueSimilar() }, enabled = vm.isActivePlayer && !vm.radioBusy, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.Radio, null, Modifier.size(19.dp)); Text(" Artist Radio") }
                    TextButton(onClick = { details = true; vm.loadArtistDiscovery(song) }, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.Info, null, Modifier.size(19.dp)); Text(" Discover") }
                }
                Box {
                    IconButton(onClick = { moreActions = true }, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.MoreVert, "More listening actions") }
                    DropdownMenu(expanded = moreActions, onDismissRequest = { moreActions = false }) {
                        DropdownMenuItem(text = { Text("Why this song?") },
                            onClick = { moreActions = false; explaining = true })
                        DropdownMenuItem(text = { Text("Start Sonic Radio") },
                            enabled = vm.isActivePlayer && vm.isPersonalMode && !vm.radioBusy,
                            onClick = { moreActions = false; vm.queueSimilar(sonic = true) })
                        DropdownMenuItem(text = { Text("Take me somewhere different") }, enabled = vm.isActivePlayer && vm.isPersonalMode,
                            onClick = { moreActions = false; vm.somewhereDifferent() })
                        DropdownMenuItem(text = { Text("Download track") }, enabled = vm.isPersonalMode && !vm.nearbyRoomState.connected,
                            onClick = { moreActions = false; vm.downloadSongs(listOf(song)) })
                        DropdownMenuItem(text = { Text("Download queued tracks") }, enabled = vm.isPersonalMode && vm.queue.isNotEmpty() && !vm.nearbyRoomState.connected,
                            onClick = { moreActions = false; vm.downloadSongs(vm.queue) })
                    }
                }
            }
        }
        val controls: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth()) {
                PhonePlayerControls(vm, floating = true, compact = compact)
                if (!compact) extraActions()
            }
        }
        if (wide) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(if (compact) 20.dp else 36.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.width(artSize), horizontalAlignment = Alignment.CenterHorizontally) {
                artwork()
                if (compact) extraActions()
            }
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 16.dp)) {
                // Keep transport visible; long metadata or large fonts can scroll independently.
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) { information() }
                controls()
            }
        } else Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Transport and discovery actions own their space. Artwork and metadata
            // can scroll on shorter screens without pushing buttons below navigation.
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                artwork()
                information()
            }
            controls()
        }
    }
    }
}

/** Plex stores tenths on a ten-point scale; votes move one point (half a star). */
@Composable internal fun PlexRatingStars(rating: Double?, modifier: Modifier = Modifier) {
    val value = (rating ?: 0.0).coerceIn(0.0, 10.0)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(5) { index ->
            val icon = when {
                value >= (index + 1) * 2 -> Icons.Default.Star
                value >= index * 2 + 1 -> Icons.AutoMirrored.Filled.StarHalf
                else -> Icons.Outlined.StarBorder
            }
            Icon(icon, if (index == 0) "Plex rating $value out of 10" else null,
                Modifier.size(17.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Text(if (rating == null) "Unrated" else String.format(java.util.Locale.ROOT, "%.1f / 10", value),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
