package io.github.sneedster.harmonicast

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private data class ConfirmPlaylistEdit(val action: PlaylistEdit, val message: String, val button: String)
private data class PlaylistRow(val song: Song, val occurrence: PlaylistOccurrence?, val position: Int)

@Composable internal fun CollectionProgress(vm: HarmonicastViewModel) {
    if (vm.collectionProgress.isEmpty()) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(vm.collectionProgress, maxLines = 2, style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        TextButton(onClick = vm::cancelCollectionLoad, modifier = Modifier.tvFocusFeedback()) { Text("Cancel") }
    }
}

@Composable internal fun NocturnePlaylists(vm: HarmonicastViewModel, library: MusicLibrary) {
    val focusState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var filter by rememberSaveable { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    var result by remember(library) { mutableStateOf<Result<List<PlexPlaylist>>?>(null) }
    val scope = rememberCoroutineScope()
    val owner = vm.plexAccess.canWriteToPlex && !vm.nearbyRoomState.connected
    var naming by rememberSaveable { mutableStateOf(false) }
    var newTitle by rememberSaveable { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf<ConfirmPlaylistEdit?>(null) }
    var writing by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(library, attempt) {
        refreshing = true
        try {
            val lists = library.playlists()
            if (lists.none { it.id == selected }) selected = null
            result = Result.success(lists)
            revision++
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { result = Result.failure(e) }
        finally { refreshing = false }
    }
    val playlist = result?.getOrNull()?.firstOrNull { it.id == selected }
    val enabled = owner && !writing && !refreshing && playlist?.smart != true
    fun refresh() { refreshing = true; attempt++ }
    fun edit(action: PlaylistEdit) {
        if (!enabled) return
        writing = true
        message = ""
        scope.launch {
            try {
                selected = library.editPlaylist(action)
                if (action is PlaylistEdit.Create) filter = ""
                message = when (action) {
                    is PlaylistEdit.Create -> "Playlist created in Plex."
                    is PlaylistEdit.Rename -> "Playlist renamed."
                    is PlaylistEdit.Append -> "Plex accepted the song. It may skip duplicates."
                    is PlaylistEdit.Move -> "Playlist order updated."
                    is PlaylistEdit.Remove -> "Removed one entry from the playlist."
                }
            } catch (e: CancellationException) { throw e }
            catch (_: PlaylistChanged) { message = "The playlist changed elsewhere. Review the refreshed order." }
            catch (_: Exception) { message = "Couldn’t confirm the edit. Check the playlist before trying again." }
            finally { writing = false; refresh() }
        }
    }
    BackHandler(selected != null || writing) { if (!writing) { selected = null; message = "" } }
    if (naming && enabled) {
        PlaylistNameForm(if (playlist == null) "New Plex playlist" else "Rename Plex playlist", playlist?.title ?: newTitle,
            if (playlist == null) "Choose a first song next. You’ll confirm before creating the playlist on Plex."
            else "This changes the playlist name on Plex.", 128, if (playlist == null) "Choose a song" else "Rename",
            problem = "", cancel = { naming = false }) { name ->
            naming = false
            if (playlist != null) edit(PlaylistEdit.Rename(playlist, name))
            else { newTitle = name; picking = true }
        }
        return
    }
    if (picking && enabled) {
        MusicPicker(vm, if (playlist == null) "First song" else "Add a song", library = library, selectTrack = { song ->
            picking = false
            val label = "“${song.title}” by ${song.artist}"
            confirming = if (playlist == null) ConfirmPlaylistEdit(PlaylistEdit.Create(newTitle, song.id),
                "Create “$newTitle” on Plex with $label as its first song?", "Create")
                else ConfirmPlaylistEdit(PlaylistEdit.Append(playlist, song.id),
                    "Add $label to “${playlist.title}” on Plex?", "Add")
        }) { picking = false }
        return
    }
    confirming?.let { pending ->
        FocusRestoringAlertDialog(onDismissRequest = { confirming = null },
            title = { Text(if (pending.action is PlaylistEdit.Remove) "Remove playlist entry?" else "Save to Plex?") },
            text = { Text(pending.message) },
            confirmButton = { TextButton(onClick = { confirming = null; edit(pending.action) }, enabled = enabled,
                modifier = Modifier.tvFocusFeedback()) { Text(pending.button) } },
            dismissButton = { TextButton(onClick = { confirming = null }, modifier = Modifier.tvFocusFeedback()) { Text("Cancel") } })
    }
    if (writing || refreshing && result != null) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    if (playlist != null) {
        focusState.SaveableStateProvider(playlist.id) {
            TvFocusPage("playlist:${playlist.id}") {
                PlaylistDestination(vm, library, playlist, revision, owner, enabled, writing, ::refresh,
                    rename = { naming = true }, add = { picking = true }, move = ::edit, remove = { song, item ->
                        confirming = ConfirmPlaylistEdit(PlaylistEdit.Remove(playlist, item),
                            "Remove “${song.title}” at position ${item.position + 1} from “${playlist.title}”? The song stays in your library.",
                            "Remove")
                    }) { selected = null; message = "" }
            }
        }
        return
    }
    focusState.SaveableStateProvider("list") {
    TvFocusPage("playlists:list") {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RemoteTextField(filter, { filter = it }, singleLine = true, label = { Text("Filter playlists") },
                shape = RoundedCornerShape(18.dp), modifier = Modifier.weight(1f))
            if (owner) IconButton(onClick = { selected = null; newTitle = ""; naming = true }, enabled = enabled,
                modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.Add, "Create Plex playlist") }
            IconButton(onClick = ::refresh, enabled = !refreshing && !writing,
                modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.Refresh, "Refresh playlists") }
        }
        when {
            result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            result!!.isFailure -> { Text("Couldn’t load playlists."); TextButton(onClick = { attempt++ }, modifier = Modifier.tvFocusFeedback()) { Text("Try again") } }
            result!!.getOrThrow().isEmpty() -> Text("No audio playlists in this Plex account. Playlists belong to their creator.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> {
                val visible = result!!.getOrThrow().filter { it.title.contains(filter, ignoreCase = true) }.sortedBy { it.title.lowercase() }
                if (visible.isEmpty()) Text("No playlists match this filter.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyVerticalGrid(state = gridState, columns = GridCells.Adaptive(180.dp), contentPadding = PaddingValues(vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    items(visible, key = { it.id }) { entry ->
                        var focused by remember { mutableStateOf(false) }
                        val colors = MaterialTheme.colorScheme
                        Surface(onClick = { selected = entry.id; message = "" }, shape = RoundedCornerShape(20.dp),
                            modifier = Modifier.tvFocusFeedback().then(Modifier.onFocusChanged { focused = it.hasFocus }),
                            border = BorderStroke(if (focused) 2.dp else 1.dp, colors.primary.copy(alpha = if (focused) 1f else .2f))) {
                            Column(Modifier.background(Brush.linearGradient(listOf(colors.secondaryContainer, colors.surface))).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Icon(Icons.AutoMirrored.Filled.QueueMusic, null, Modifier.size(48.dp), tint = colors.primary)
                                Text(entry.title, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                                Text("${entry.trackCount} tracks" + if (entry.smart) " · Smart" else "", color = colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
    }
    }
}

@Composable private fun PlaylistDestination(vm: HarmonicastViewModel, library: MusicLibrary, playlist: PlexPlaylist,
    revision: Int, owner: Boolean, enabled: Boolean, writing: Boolean, refresh: () -> Unit,
    rename: () -> Unit, add: () -> Unit, move: (PlaylistEdit.Move) -> Unit,
    remove: (Song, PlaylistOccurrence) -> Unit, back: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    var offset by rememberSaveable(playlist.id) { mutableIntStateOf(0) }
    var nextOffset by remember { mutableStateOf<Int?>(null) }
    var loadedRevision by remember { mutableIntStateOf(-1) }
    var totalTracks by remember(playlist) { mutableIntStateOf(playlist.trackCount) }
    var rows by remember { mutableStateOf<List<PlaylistRow>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var editing by rememberSaveable(playlist.id) { mutableStateOf(false) }
    val showEditor = owner && editing && !playlist.smart
    LaunchedEffect(library, playlist.id, revision, offset, attempt) {
        loading = true
        failed = false
        try {
            // After a move or removal, reload through the last visible page and
            // swap the rows together. Avoid stale duplicates at page boundaries.
            var start = if (loadedRevision == revision) nextOffset ?: 0 else 0
            val updated = if (start > 0) rows.toMutableList() else mutableListOf()
            var next: Int?
            do {
                val page = library.playlistPage(playlist.id, start)
                page.total?.let { totalTracks = it }
                updated += page.tracks.mapIndexed { i, song -> PlaylistRow(song, page.occurrences.getOrNull(i), page.positions[i]) }
                next = page.nextOffset
                if (next == null || next > offset) break
                require(next > start)
                start = next
            } while (true)
            rows = updated
            nextOffset = next
            loadedRevision = revision
        } catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true }
        finally { loading = false }
    }
    val readyToPlay = vm.collectionProgress.isEmpty() && vm.isActivePlayer && (rows.isNotEmpty() || nextOffset != null)
    val editable = enabled && !loading && !failed && revision == loadedRevision
    BackHandler(showEditor) { if (!writing) editing = false }
    LazyColumn(contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = back, enabled = !writing, modifier = Modifier.tvFocusFeedback()) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, null)
                    Text(" Playlists")
                }
                Spacer(Modifier.weight(1f))
                if (owner && !playlist.smart) TextButton(onClick = { editing = !editing }, enabled = !writing,
                    modifier = Modifier.tvFocusFeedback()) { Text(if (showEditor) "Done" else "Edit playlist") }
                IconButton(onClick = refresh, enabled = !writing && !loading, modifier = Modifier.tvFocusFeedback()) {
                    Icon(Icons.Default.Refresh, "Refresh playlist")
                }
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("PLEX PLAYLIST", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                DisplayTitle(playlist.title)
                Text("$totalTracks tracks", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("${rows.size} playable tracks loaded", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                CollectionProgress(vm)
                if (playlist.smart) SettingsDescription("Plex manages the songs in this smart playlist.")
                if (showEditor) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = add, enabled = editable, modifier = Modifier.tvFocusFeedback()) { Text("Add song") }
                        OutlinedButton(onClick = rename, enabled = enabled, modifier = Modifier.tvFocusFeedback()) { Text("Rename") }
                    }
                    SettingsDescription("Moves save directly to Plex. Only playable songs in this library can be edited.")
                    return@Column
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { vm.loadPlaylist(playlist, PlaylistAction.PLAY) }, enabled = readyToPlay, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.PlayArrow, null); Text("Play") }
                    OutlinedButton(onClick = { vm.loadPlaylist(playlist, PlaylistAction.SHUFFLE) }, enabled = readyToPlay, modifier = Modifier.tvFocusFeedback()) { Text("Shuffle") }
                }
                TextButton(onClick = { vm.downloadPlaylist(playlist) }, enabled = !vm.nearbyRoomState.connected, modifier = Modifier.tvFocusFeedback()) { Text("Download playlist") }
                Row {
                    TextButton(onClick = { vm.loadPlaylist(playlist, PlaylistAction.NEXT) }, enabled = readyToPlay, modifier = Modifier.tvFocusFeedback()) { Text("Play next") }
                    TextButton(onClick = { vm.loadPlaylist(playlist, PlaylistAction.QUEUE) }, enabled = readyToPlay, modifier = Modifier.tvFocusFeedback()) { Text("Add to queue") }
                }
            }
        }
        itemsIndexed(rows) { index, entry ->
            if (!showEditor) SongRow(vm, entry.song, true, inset = 0.dp) {
                vm.loadPlaylist(playlist, PlaylistAction.PLAY,
                    PlaylistStart(entry.position, entry.song.id, entry.occurrence?.itemId))
            }
            else {
                val current = entry.occurrence
                val above = rows.getOrNull(index - 1)?.occurrence?.takeIf { it.position + 1 == current?.position }
                val below = rows.getOrNull(index + 1)?.occurrence?.takeIf { it.position - 1 == current?.position }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { PreviewTrack(vm, (current?.position ?: index) + 1, entry.song) }
                    if (current != null) {
                        IconButton(onClick = { above?.let { move(PlaylistEdit.Move(playlist, current, it)) } },
                            enabled = editable && above != null, modifier = Modifier.tvFocusFeedback()) {
                            Icon(Icons.Default.KeyboardArrowUp, "Move entry ${current.position + 1} up")
                        }
                        IconButton(onClick = { below?.let { move(PlaylistEdit.Move(playlist, current, it)) } },
                            enabled = editable && below != null, modifier = Modifier.tvFocusFeedback()) {
                            Icon(Icons.Default.KeyboardArrowDown, "Move entry ${current.position + 1} down")
                        }
                        IconButton(onClick = { remove(entry.song, current) }, enabled = editable,
                            modifier = Modifier.tvFocusFeedback()) {
                            Icon(Icons.Default.RemoveCircleOutline, "Remove entry ${current.position + 1}")
                        }
                    }
                }
            }
        }
        item {
            when {
                loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                failed -> { Text("Couldn’t load playlist tracks."); TextButton(onClick = { attempt++ }, modifier = Modifier.tvFocusFeedback()) { Text("Try again") } }
                nextOffset != null -> OutlinedButton(onClick = { offset = nextOffset!! }, modifier = Modifier.tvFocusFeedback().then(Modifier.fillMaxWidth())) { Text("Load more tracks") }
                rows.isEmpty() -> Text("No playable tracks in this playlist.")
            }
        }
    }
}
