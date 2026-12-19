package io.github.sneedster.harmonicast

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A source-scoped picker. Never put songs or authenticated artwork into saved instance state. */
@Composable internal fun MusicPicker(
    vm: HarmonicastViewModel,
    title: String,
    excluded: Set<String> = emptySet(),
    selectEntry: ((LibraryEntry) -> Unit)? = null,
    kind: BrowseKind = BrowseKind.ARTISTS,
    selectTrack: ((Song) -> Unit)? = null,
    library: MusicLibrary = vm.browseLibrary,
    close: () -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    val term = text.trim()
    BackHandler { close() }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsHeading(title, close)
        RemoteTextField(text, { text = it }, Modifier.fillMaxWidth(),
            label = { Text(when {
                selectEntry == null -> "Find a song"
                kind == BrowseKind.ALBUMS -> "Find an album"
                else -> "Find an artist"
            }) },
            leadingIcon = { Icon(Icons.Default.Search, null) })
        if (term.isEmpty()) {
            SettingsDescription("Search your Plex music library.")
            return@Column
        }
        key(library, term) {
            var artists by remember { mutableStateOf(emptyList<LibraryEntry>()) }
            var tracks by remember { mutableStateOf(emptyList<Song>()) }
            var offset by remember { mutableIntStateOf(0) }
            var next by remember { mutableStateOf<Int?>(null) }
            var busy by remember { mutableStateOf(true) }
            var failed by remember { mutableStateOf(false) }
            var attempt by remember { mutableIntStateOf(0) }
            LaunchedEffect(offset, attempt) {
                failed = false
                busy = true
                try {
                    if (offset == 0) delay(320)
                    if (selectEntry != null) {
                        val page = library.browse(kind, BrowseOrder.TITLE, offset, query = term)
                        artists = (artists + page.entries).distinctBy { it.id }
                        next = page.nextOffset?.takeIf { it > offset }
                    } else {
                        val page = library.findTracks(term, offset)
                        tracks = (tracks + page.songs.filter { it.streamUri != null }).distinctBy { it.id }
                        next = page.nextOffset?.takeIf { it > offset }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { failed = true }
                finally { busy = false }
            }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp)) {
                items(artists, key = { it.id }) { artist ->
                    val detail = if (kind == BrowseKind.ARTISTS) "Artist" else
                        listOfNotNull(artist.subtitle.takeIf { it.isNotBlank() }, artist.year?.toString()).joinToString(" · ")
                    ChoiceRow(artist.title, detail, artist.id !in excluded, { selectEntry?.invoke(artist) }) {
                        AsyncImage(artist.artwork, null, Modifier.size(46.dp).clip(RoundedCornerShape(24.dp)),
                            contentScale = ContentScale.Crop)
                    }
                }
                items(tracks, key = { it.id }) { song ->
                    ChoiceRow(song.title, listOf(song.artist, song.album).filter { it.isNotBlank() }.joinToString(" · "),
                        song.id !in excluded, { selectTrack?.invoke(song) }) { Cover(vm, song, 46.dp) }
                }
                item {
                    when {
                        busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        failed -> TextButton(onClick = { attempt++ }, modifier = Modifier.tvFocusFeedback()) {
                            Text("Couldn’t search Plex. Retry")
                        }
                        next != null -> OutlinedButton(onClick = { next?.let { offset = it } },
                            modifier = Modifier.fillMaxWidth().tvFocusFeedback()) { Text("More results") }
                        tracks.isEmpty() && artists.isEmpty() -> SettingsDescription("No matches in this library.")
                    }
                }
            }
        }
    }
}

@Composable internal fun ChoiceRow(
    title: String, detail: String, enabled: Boolean, click: () -> Unit,
    image: @Composable () -> Unit,
) {
    Surface(onClick = click, enabled = enabled, shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth().tvFocusFeedback()) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            image()
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(if (enabled) Icons.Default.ChevronRight else Icons.Default.Check, null)
        }
    }
}

private enum class Pick { ARTIST, START, END }

@Composable internal fun DiscoveryBuilder(vm: HarmonicastViewModel, journey: Boolean, close: () -> Unit, player: () -> Unit,
    albums: Boolean = false, library: MusicLibrary = vm.browseLibrary) {
    val scope = rememberCoroutineScope()
    val artists = remember(library) { mutableStateListOf<LibraryEntry>() }
    var from by remember(library) { mutableStateOf(vm.nowPlaying.song) }
    var to by remember(library) { mutableStateOf<Song?>(null) }
    var includeRecent by rememberSaveable { mutableStateOf(false) }
    var length by rememberSaveable { mutableIntStateOf(1) }
    val lengths = listOf(20, 40, 60, 100)
    val limits = listOf(null, 1, 2, 3, 5, 10, 20)
    var limit by rememberSaveable { mutableIntStateOf(0) }
    val unit = if (albums) "album" else "artist"
    var picker by remember { mutableStateOf<Pick?>(null) }
    var preview by remember(library) { mutableStateOf(emptyList<Song>()) }
    var status by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var connection by remember(library) { mutableStateOf<QueueJourney?>(null) }
    val next = if (journey && to == null) vm.nextJourney?.takeIf { it.from.id == from?.id } else null
    val title = when { journey -> "Sonic journey"; albums -> "Album mix"; else -> "Artist mix" }

    fun build(target: QueueJourney? = null) {
        if (loading) return
        status = ""
        connection = null
        loading = true
        scope.launch {
            try {
                if (journey) {
                    val path = library.sonicJourney(target?.from ?: checkNotNull(from), target?.to ?: checkNotNull(to))
                    when {
                        path.isEmpty() -> status = "Plex couldn’t connect these songs. Choose a different pair or check sonic analysis."
                        target == null -> preview = path
                        !target.matches(vm.nextJourney) -> status = "The queue changed. Preview the journey again."
                        else -> {
                            preview = target.preview(path, vm.queue)
                            if (preview.isEmpty()) status = "No extra songs to insert between these two tracks."
                            else connection = target
                        }
                    }
                } else {
                    val result = if (albums) library.albumMix(artists.toList(), lengths[length], includeRecent, limits[limit])
                        else library.artistMix(artists.toList(), lengths[length], includeRecent, limits[limit])
                    preview = result.tracks
                    if (result.unavailable.isNotEmpty()) status = "No eligible songs for " + result.unavailable.joinToString()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status = if (journey) "Couldn’t load a sonic path. Check Plex and its sonic analysis."
                else "Couldn’t load the selected ${unit}s. Check Plex and try again." }
            finally { loading = false }
        }
    }

    if (picker != null) {
        TvFocusPage("discovery-picker-$picker") {
            if (picker == Pick.ARTIST) MusicPicker(vm, "Add an $unit", artists.map { it.id }.toSet(),
                selectEntry = { artists.add(it); status = ""; picker = null },
                kind = if (albums) BrowseKind.ALBUMS else BrowseKind.ARTISTS, library = library) { picker = null }
            else MusicPicker(vm, if (picker == Pick.START) "Starting song" else "Destination song",
                setOfNotNull(if (picker == Pick.START) to?.id else from?.id),
                selectTrack = { if (picker == Pick.START) from = it else to = it; status = ""; picker = null },
                library = library) { picker = null }
        }
        return
    }

    fun back() {
        if (preview.isNotEmpty()) { preview = emptyList(); connection = null; status = "" } else close()
    }
    BackHandler(preview.isNotEmpty()) { back() }
    val showing = preview.isNotEmpty()
    key(showing) {
        LazyColumn(contentPadding = PaddingValues(horizontal = 22.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item { SettingsHeading(title, ::back) }
            if (showing) {
                item {
                    val target = connection
                    if (target != null) {
                        JourneyInsertion(vm, target, preview, player)
                        return@item
                    }
                    val continuing = journey && vm.nowPlaying.song?.id == preview.first().id
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("${preview.size} songs · ${preview.sumOf { it.duration.toLong() } / 60} min",
                            style = MaterialTheme.typography.titleMedium)
                        SettingsDescription(if (continuing) "Continue replaces the mix after this song. Individual requests stay first. Add to queue keeps the mix and adds the remaining songs."
                            else "Play now replaces the mix and keeps individual requests. Add to queue keeps the current mix.")
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = {
                                if (continuing) vm.playSelection(preview.drop(1), continueFromId = preview.first().id)
                                else vm.playSelection(preview)
                                player()
                            }, enabled = vm.isActivePlayer && !loading, modifier = Modifier.weight(1f).tvFocusFeedback()) {
                                Text(if (continuing) "Continue" else "Play now")
                            }
                            OutlinedButton(onClick = {
                                vm.playSelection(if (continuing) preview.drop(1) else preview, queueOnly = true)
                                close()
                            },
                                enabled = vm.isActivePlayer && !loading, modifier = Modifier.weight(1f).tvFocusFeedback()) {
                                Text("Add to queue")
                            }
                        }
                        if (!journey) TextButton(onClick = { build() }, enabled = !loading,
                            modifier = Modifier.tvFocusFeedback()) { Text("Mix again") }
                    }
                }
            } else if (journey) {
                item {
                    SettingsDescription("Choose two songs. Plex uses its sonic analysis to find a path between them.")
                }
                item {
                    Endpoint(vm, from, "Start", !loading) { picker = Pick.START }
                }
                item {
                    Endpoint(vm, to, "Finish", !loading) { picker = Pick.END }
                }
                if (next != null) item {
                    OutlinedButton(onClick = { build(next) }, enabled = !loading,
                        modifier = Modifier.fillMaxWidth().tvFocusFeedback()) {
                        Text("Connect to next song")
                    }
                    SettingsDescription("Preview a path to ${next.to.title} and keep the rest of your queue.")
                }
                item {
                    Button(onClick = { build() }, enabled = !loading && from != null && to != null && from?.id != to?.id,
                        modifier = Modifier.fillMaxWidth().tvFocusFeedback()) { Text("Preview journey") }
                }
            } else {
                item { SettingsDescription("Pick 2 to 8 ${unit}s. The mix shares space between them and avoids duplicate recordings.") }
                items(artists, key = { it.id }) { artist ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        AsyncImage(artist.artwork, null, Modifier.size(46.dp).clip(RoundedCornerShape(24.dp)), contentScale = ContentScale.Crop)
                        Column(Modifier.weight(1f)) {
                            Text(artist.title, style = MaterialTheme.typography.titleMedium)
                            if (albums) SettingsDescription(artist.subtitle)
                        }
                        IconButton(onClick = { artists.remove(artist); status = "" }, enabled = !loading, modifier = Modifier.tvFocusFeedback()) {
                            Icon(Icons.Default.Close, "Remove ${artist.title}")
                        }
                    }
                }
                item {
                    OutlinedButton(onClick = { picker = Pick.ARTIST }, enabled = artists.size < 8 && !loading,
                        modifier = Modifier.fillMaxWidth().tvFocusFeedback()) {
                        Icon(Icons.Default.Add, null)
                        Text("Add $unit")
                    }
                }
                item { SteppedSetting("Mix length", "Fewer songs may be available.", length,
                    lengths.map { "$it songs" }, !loading) { length = it } }
                item { SteppedSetting("Songs per $unit", "Limit how often one $unit can appear in this mix.", limit,
                    limits.map { it?.toString() ?: "No limit" }, !loading) { limit = it } }
                if (vm.replayWindowDays > 0) item {
                    SettingsToggle("Include recent plays", "Ignore the ${vm.replayWindowDays}-day repeat window for this mix only.",
                        includeRecent, !loading) { includeRecent = it }
                }
                item {
                    Button(onClick = { build() }, enabled = artists.size >= 2 && !loading,
                        modifier = Modifier.fillMaxWidth().tvFocusFeedback()) { Text("Preview mix") }
                }
            }
            if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (status.isNotBlank()) item { SettingsDescription(status) }
            itemsIndexed(preview) { index, song ->
                val role = when {
                    connection == null -> null
                    index == 0 -> "Current song"
                    index == preview.lastIndex -> "Already queued"
                    else -> "To insert"
                }
                PreviewTrack(vm, index + 1, song, role)
            }
        }
    }
}

@Composable private fun JourneyInsertion(vm: HarmonicastViewModel, target: QueueJourney, path: List<Song>, player: () -> Unit) {
    val extra = path.size - 2
    val count = if (extra == 1) "1 song" else "$extra songs"
    val current = target.matches(vm.nextJourney) && target.preview(path, vm.queue) == path
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val seconds = path.subList(1, path.lastIndex).sumOf { it.duration.toLong() }
        val duration = when {
            seconds <= 0 -> ""
            seconds < 60 -> " · $seconds s"
            else -> " · ${seconds / 60} min"
        }
        Text("$count to add$duration", style = MaterialTheme.typography.titleMedium)
        SettingsDescription(if (current) "Your current song keeps playing. Everything already queued stays in order."
            else "The queue changed. Go back and preview the journey again.")
        Button(onClick = { vm.connectNext(target, path); player() }, enabled = current,
            modifier = Modifier.fillMaxWidth().tvFocusFeedback()) { Text("Insert $count") }
    }
}

@Composable private fun Endpoint(vm: HarmonicastViewModel, song: Song?, label: String, enabled: Boolean, select: () -> Unit) {
    if (song == null) OutlinedButton(onClick = select, enabled = enabled, modifier = Modifier.fillMaxWidth().tvFocusFeedback()) {
        Text("Choose ${label.lowercase()} song")
    } else ChoiceRow(song.title, "$label · ${song.artist}", enabled, select) { Cover(vm, song, 52.dp) }
}

@Composable internal fun PreviewTrack(vm: HarmonicastViewModel, number: Int, song: Song, role: String? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(number.toString(), modifier = Modifier.widthIn(min = 24.dp), color = MaterialTheme.colorScheme.primary)
        Cover(vm, song, 44.dp)
        Column(Modifier.weight(1f)) {
            Text(song.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (role == null) song.artist else "$role · ${song.artist}",
                color = if (role != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
