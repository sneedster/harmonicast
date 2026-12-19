package io.github.sneedster.harmonicast

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

private val ruleSaver = Saver<SmartRules, String>(
    save = { it.json().toString() },
    restore = { runCatching { SmartRules.read(JSONObject(it), validate = false) }.getOrNull() },
)

private val starters = listOf(
    "New and unplayed" to SmartRules(plays = SmartPlayCount.NEVER, added = SmartDate.QUARTER, order = SmartSort.NEWEST),
    "Favorites I’ve missed" to SmartRules(minRating = 8, heard = SmartDate.QUARTER, before = true, order = SmartSort.RATING),
    "The ’90s" to SmartRules(fromYear = "1990", throughYear = "1999", order = SmartSort.ARTIST),
)

internal fun SmartRules.summary(): String {
    val parts = listOfNotNull(
        artist.trim().takeIf { it.isNotBlank() }, album.trim().takeIf { it.isNotBlank() },
        title.trim().takeIf { it.isNotBlank() },
        when {
            fromYear.isNotEmpty() && throughYear == fromYear -> fromYear
            fromYear.isNotEmpty() && throughYear.isNotEmpty() -> "$fromYear–$throughYear"
            fromYear.isNotEmpty() -> "Since $fromYear"
            throughYear.isNotEmpty() -> "Through $throughYear"
            else -> null
        },
        genre?.name, mood?.name,
        when (minRating) { 0 -> null; -1 -> "Unrated"; else -> "Rated $minRating+" },
        plays.label.takeIf { plays != SmartPlayCount.ALL },
        if (added.days == 0) null else "Added in the last ${added.days} days",
        when { heard.days == 0 -> null; before -> "Not played in ${heard.days} days"; else -> "Played in ${heard.days} days" },
    )
    return if (parts.isEmpty()) "All songs · ${order.label}" else parts.joinToString(if (any) " or " else " · ")
}

private enum class SmartScreen { LIST, FILTERS, MATCHES }

@Composable internal fun SmartPlaylistScreen(vm: HarmonicastViewModel, library: MusicLibrary,
    store: SmartPlaylistStore? = remember(library) { vm.smartPlaylists() }) {
    store ?: return
    var saved by remember(store) { mutableStateOf(store.read()) }
    var screen by rememberSaveable { mutableStateOf(SmartScreen.LIST) }
    var rules by rememberSaveable(stateSaver = ruleSaver) { mutableStateOf(SmartRules()) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var proposedName by rememberSaveable { mutableStateOf("") }
    var naming by rememberSaveable { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    val current = saved.firstOrNull { it.id == editing }
    val canPlay = vm.isActivePlayer && !vm.nearbyRoomState.connected
    fun open(name: String, from: SmartRules, id: String? = null, edit: Boolean = false) {
        editing = id
        proposedName = name
        rules = from
        screen = if (edit) SmartScreen.FILTERS else SmartScreen.MATCHES
    }
    fun back() {
        screen = if (screen == SmartScreen.MATCHES && current?.rules != rules) SmartScreen.FILTERS else SmartScreen.LIST
    }
    BackHandler(screen != SmartScreen.LIST) { back() }
    if (naming) {
        var problem by remember { mutableStateOf("") }
        PlaylistNameForm(if (editing == null) "Save smart playlist" else "Update smart playlist", proposedName,
            "Saved on this device. Matches update each time you open it.", 80, "Save", problem,
            cancel = { naming = false }) { name ->
            try {
                val result = store.save(editing, name, rules)
                saved = store.read()
                open(result.name, rules, result.id)
                naming = false
            } catch (e: IllegalArgumentException) { problem = e.message ?: "Check the playlist name." }
            catch (_: Exception) { problem = "Couldn’t save this smart playlist." }
        }
        return
    }
    if (removing && current != null) {
        var failed by remember { mutableStateOf(false) }
        FocusRestoringAlertDialog(onDismissRequest = { removing = false }, title = { Text("Remove ${current.name}?") },
            text = { Text(if (failed) "Couldn’t remove this list." else "Only these saved filters will be removed from this device. Your Plex music is safe.") },
            confirmButton = { TextButton(onClick = {
                try {
                    store.delete(current.id)
                    saved = store.read()
                    removing = false
                    screen = SmartScreen.LIST
                } catch (_: Exception) { failed = true }
            }, modifier = Modifier.tvFocusFeedback()) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { removing = false }, modifier = Modifier.tvFocusFeedback()) { Text("Cancel") } })
    }
    when (screen) {
        SmartScreen.LIST -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Button(onClick = { open("", SmartRules(), edit = true) }, modifier = Modifier.fillMaxWidth().tvFocusFeedback()) {
                    Icon(Icons.Default.Tune, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Filter library")
                }
            }
            item { Text("Smart playlists", style = MaterialTheme.typography.titleLarge) }
            if (saved.isEmpty()) item {
                SettingsDescription("Choose filters or try a starting point. Save your favorites here on this device.")
            }
            items(saved, key = { it.id }) { list ->
                ChoiceRow(list.name, list.rules.summary(), true, { open(list.name, list.rules, list.id) }) {
                    Icon(Icons.Default.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary)
                }
            }
            item { Text("Starting points", style = MaterialTheme.typography.titleMedium) }
            items(starters) { (name, initial) ->
                ChoiceRow(name, initial.summary(), true, { open(name, initial) }) {
                    Icon(Icons.Default.FilterList, null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
        SmartScreen.FILTERS -> Column(Modifier.fillMaxSize()) {
            var picking by rememberSaveable { mutableStateOf<SmartTag?>(null) }
            val scroll = rememberScrollState()
            picking?.let { tag ->
                TagSelector(library, tag, { picking = null }) { value ->
                    rules = if (tag == SmartTag.GENRE) rules.copy(genre = value) else rules.copy(mood = value)
                    picking = null
                }
                return@Column
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = ::back, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to smart playlists") }
                Text("Filters", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = { rules = SmartRules() }, modifier = Modifier.tvFocusFeedback()) { Text("Reset") }
                Button(onClick = { screen = SmartScreen.MATCHES }, enabled = rules.problem() == null,
                    modifier = Modifier.tvFocusFeedback()) { Text("Show songs") }
            }
            rules.problem()?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            RuleEditor(rules, scroll, { picking = it }) { rules = it }
        }
        SmartScreen.MATCHES -> SmartResults(vm, library, rules, proposedName, current != null, canPlay,
            ::back, edit = { screen = SmartScreen.FILTERS }, save = { naming = true }, remove = { removing = true })
    }
}

@Composable private fun SmartResults(vm: HarmonicastViewModel, library: MusicLibrary, rules: SmartRules, name: String,
    saved: Boolean, canPlay: Boolean, back: () -> Unit, edit: () -> Unit, save: () -> Unit, remove: () -> Unit) {
    val scope = rememberCoroutineScope()
    val results = remember(library, rules) { PersonalSearch<Song>(scope) { it.id } }
    var loading by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf("") }
    fun reload() {
        results.start { offset ->
            val page = library.smartPage(rules, offset)
            ResultPage(page.songs, page.nextOffset, page.total)
        }
    }
    LaunchedEffect(results) { reload() }
    fun start(shuffle: Boolean, fromId: String? = null) {
        if (loading != null) return
        message = "Checking matches…"
        loading = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val count = vm.playSmart(rules, shuffle, fromId) { loaded, total -> message = "Preparing ${formatCount(loaded)} of ${formatCount(total)}…" }
                message = if (count > 0) "Started from ${formatCount(count)} matching ${if (count == 1) "song" else "songs"}" else "No playable matches. Your queue is unchanged."
            } catch (e: CancellationException) { message = ""; throw e }
            catch (_: PlaylistChanged) { message = "That song is no longer available here. Refresh the matches." }
            catch (_: Exception) { message = "Couldn’t start the list. Refresh and try again." }
            finally { loading = null }
        }
        loading?.start()
    }
    val busy = loading != null
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                Text(name.ifBlank { "Matching songs" }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = ::reload, enabled = !busy, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.Refresh, "Refresh matches") }
                if (saved) IconButton(onClick = remove, enabled = !busy, modifier = Modifier.tvFocusFeedback()) {
                    Icon(Icons.Default.DeleteOutline, "Remove smart playlist")
                }
            }
            SettingsDescription(rules.summary())
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = edit, enabled = !busy, modifier = Modifier.tvFocusFeedback()) { Text("Edit filters") }
                TextButton(onClick = save, enabled = !busy, modifier = Modifier.tvFocusFeedback()) { Text(if (saved) "Update or rename" else "Save playlist") }
            }
            val play = canPlay && !busy && (results.total ?: 0) > 0
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick = { loading?.cancel() }, modifier = Modifier.tvFocusFeedback()) { Text("Cancel") }
            } else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(enabled = play, onClick = { start(false) }, modifier = Modifier.weight(1f).tvFocusFeedback()) {
                    Icon(Icons.Default.PlayArrow, null)
                    Text("Play all")
                }
                OutlinedButton(enabled = play, onClick = { start(true) }, modifier = Modifier.weight(1f).tvFocusFeedback()) {
                    Icon(Icons.Default.Shuffle, null)
                    Spacer(Modifier.width(6.dp))
                    Text("Shuffle all")
                }
            }
            if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.primary)
            results.total?.let { Text("${formatCount(it)} ${if (it == 1) "match" else "matches"} · ${rules.order.label}", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall) }
        }
        items(results.items, key = { it.id }) { song ->
            SongRow(vm, song, true, inset = 0.dp) { if (canPlay) start(false, song.id) }
        }
        item {
            when {
                results.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                results.failed || results.hasMore -> OutlinedButton(onClick = results::more,
                    modifier = Modifier.fillMaxWidth().tvFocusFeedback()) {
                    Text(if (results.failed) "Couldn’t load matches. Retry" else "Show more matches")
                }
                results.items.isEmpty() -> SettingsDescription("No playable matches. Try changing the filters.")
            }
        }
    }
}

@Composable internal fun PlaylistNameForm(title: String, initial: String, detail: String, limit: Int, action: String,
    problem: String, cancel: () -> Unit, submit: (String) -> Unit) {
    var name by rememberSaveable(initial) { mutableStateOf(initial) }
    BackHandler(onBack = cancel)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        RemoteTextField(name, { name = it.take(limit) }, Modifier.fillMaxWidth(), label = { Text("Playlist name") })
        SettingsDescription(detail)
        if (problem.isNotEmpty()) Text(problem, color = MaterialTheme.colorScheme.error)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { submit(name.trim()) }, enabled = name.isNotBlank() && name.length <= limit,
                modifier = Modifier.tvFocusFeedback()) { Text(action) }
            TextButton(onClick = cancel, modifier = Modifier.tvFocusFeedback()) { Text("Cancel") }
        }
    }
}

@Composable private fun RuleEditor(rules: SmartRules, scroll: androidx.compose.foundation.ScrollState,
    pick: (SmartTag) -> Unit, change: (SmartRules) -> Unit) {
    val years = KeyboardOptions(keyboardType = KeyboardType.Number)
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!rules.any, { change(rules.copy(any = false)) }, { Text("Match all") }, modifier = Modifier.tvFocusFeedback())
            FilterChip(rules.any, { change(rules.copy(any = true)) }, { Text("Match any") }, modifier = Modifier.tvFocusFeedback())
        }
        RuleMenu("Sort by", SmartSort.entries, rules.order, { it.label }) { change(rules.copy(order = it)) }
        RemoteTextField(rules.artist, { change(rules.copy(artist = it.take(160))) }, Modifier.fillMaxWidth(),
            label = { Text("Artist contains") })
        RemoteTextField(rules.album, { change(rules.copy(album = it.take(160))) }, Modifier.fillMaxWidth(),
            label = { Text("Album contains") })
        RemoteTextField(rules.title, { change(rules.copy(title = it.take(160))) }, Modifier.fillMaxWidth(),
            label = { Text("Song title contains") })
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            RemoteTextField(rules.fromYear, { change(rules.copy(fromYear = it.filter(Char::isDigit).take(4))) },
                Modifier.weight(1f), label = { Text("From year") }, keyboardOptions = years, allowVoice = false)
            RemoteTextField(rules.throughYear, { change(rules.copy(throughYear = it.filter(Char::isDigit).take(4))) },
                Modifier.weight(1f), label = { Text("Through year") }, keyboardOptions = years, allowVoice = false)
        }
        SmartTag.entries.forEach { tag ->
            val chosen = if (tag == SmartTag.GENRE) rules.genre else rules.mood
            RuleButton(tag.label, chosen?.name ?: "Any") { pick(tag) }
        }
        RuleMenu("Your rating", (-1..10).toList(), rules.minRating, { rating -> when (rating) {
            -1 -> "Unrated"
            0 -> "Any rating"
            10 -> "10 out of 10"
            else -> "At least $rating / 10"
        } }) { change(rules.copy(minRating = it)) }
        RuleMenu("Plays", SmartPlayCount.entries, rules.plays, { it.label }) { change(rules.copy(plays = it)) }
        RuleMenu("Added", SmartDate.entries, rules.added, { it.label }) { change(rules.copy(added = it)) }
        RuleMenu("Last played", SmartDate.entries, rules.heard, { it.label }) { change(rules.copy(heard = it)) }
        if (rules.heard != SmartDate.ALL) {
            SettingsToggle("Exclude recent plays", "Match songs outside this period, including unplayed tracks.",
                rules.before, true) { change(rules.copy(before = it)) }
        }
    }
}

@Composable private fun RuleButton(title: String, value: String, click: () -> Unit) {
    Surface(onClick = click, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().tvFocusFeedback()) {
        Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Default.ArrowDropDown, null)
        }
    }
}

@Composable private fun <T> RuleMenu(title: String, values: List<T>, value: T, label: (T) -> String, select: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        RuleButton(title, label(value)) { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.heightIn(max = 360.dp)) {
            values.forEach { option ->
                DropdownMenuItem(text = { Text(label(option)) }, onClick = { open = false; select(option) },
                    trailingIcon = { if (option == value) Icon(Icons.Default.Check, "Selected") }, modifier = Modifier.tvFocusFeedback())
            }
        }
    }
}

@Composable private fun TagSelector(library: MusicLibrary, type: SmartTag, close: () -> Unit, choose: (LibraryTag?) -> Unit) {
    var query by remember { mutableStateOf("") }
    var tags by remember { mutableStateOf<List<LibraryTag>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(library, type, attempt) {
        failed = false
        try { tags = library.smartTags(type) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val visible = tags?.filter { it.name.contains(query.trim(), ignoreCase = true) }.orEmpty()
    BackHandler(onBack = close)
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = close, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to filters") }
            Text(type.label, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = { choose(null) }, modifier = Modifier.tvFocusFeedback()) { Text("Any") }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            RemoteTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("Filter choices") })
            when {
                failed -> TextButton(onClick = { attempt++ }, modifier = Modifier.tvFocusFeedback()) { Text("Couldn’t load choices. Retry") }
                tags == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                visible.isEmpty() -> SettingsDescription("No matching tags.")
                else -> LazyColumn(Modifier.weight(1f)) {
                    items(visible, key = { it.id }) { tag ->
                        DropdownMenuItem(text = { Text(tag.name) }, onClick = { choose(tag) }, modifier = Modifier.tvFocusFeedback())
                    }
                }
            }
        }
    }
}
