package io.github.sneedster.harmonicast

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class ListeningPage(val label: String) { WEEK("This week"), HISTORY("History"), SHUFFLE("Shuffle") }
private enum class Ranking(val label: String) { ARTISTS("Artists"), TRACKS("Songs"), ALBUMS("Albums"), SOURCES("Sources") }

internal fun formatCount(count: Int): String = java.text.NumberFormat.getIntegerInstance().format(count)

private fun displayTime(at: Long): String = DateTimeFormatter.ofPattern("MMM d · h:mm a")
    .format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()))

@Composable internal fun SelectionDialog(song: Song, join: TrackJoin? = null, close: () -> Unit) {
    val reason = song.selectionReason()
    FocusRestoringAlertDialog(onDismissRequest = close, title = { Text("Why this song?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(song.title, style = MaterialTheme.typography.titleLarge)
                Text(reason.name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Text(reason.detail)
                if (join != null && join.songId == song.id) {
                    Text("How it started", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Text(join.summary)
                }
            }
        }, confirmButton = {
            TextButton(onClick = close, modifier = Modifier.tvFocusFeedback()) { Text("Close") }
        })
}

@Composable internal fun ListeningScreen(vm: HarmonicastViewModel, library: MusicLibrary, shuffle: Boolean,
    close: () -> Unit, player: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(if (shuffle) ListeningPage.SHUFFLE else ListeningPage.WEEK) }
    var snapshot by remember(library) { mutableStateOf<ListeningSnapshot?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    BackHandler(onBack = close)
    val canRead = vm.isPersonalMode && !vm.nearbyRoomState.connected
    LaunchedEffect(library, vm.nowPlaying.song?.id, vm.queue, attempt, canRead) {
        if (!canRead) { snapshot = null; return@LaunchedEffect }
        failed = false
        try { snapshot = vm.listeningSnapshot() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    if (confirming && canRead) {
        FocusRestoringAlertDialog(onDismissRequest = { confirming = false }, title = { Text("Clear listening history?") },
            text = { Text("Remove this device’s listening history and weekly statistics. Plex play counts, ratings and repeat protection stay intact.") },
            confirmButton = { TextButton(onClick = {
                confirming = false
                try { vm.clearListeningHistory(); snapshot = null; attempt++ }
                catch (_: Exception) { failed = true }
            }, modifier = Modifier.tvFocusFeedback()) { Text("Clear history") } },
            dismissButton = { TextButton(onClick = { confirming = false }, modifier = Modifier.tvFocusFeedback()) { Text("Cancel") } })
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 22.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = close, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            DisplayTitle("Listening", Modifier.weight(1f))
            IconButton(onClick = { attempt++ }, modifier = Modifier.tvFocusFeedback()) { Icon(Icons.Default.Refresh, "Refresh listening history") }
        }
        if (!canRead) {
            SettingsDescription("Return to your personal library to view listening history.")
            return@Column
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ListeningPage.entries.forEach { tab ->
                FilterChip(page == tab, { page = tab }, { Text(tab.label) }, modifier = Modifier.tvFocusFeedback())
            }
        }
        if (failed) {
            TextButton(onClick = { attempt++ }, modifier = Modifier.tvFocusFeedback()) { Text("Couldn’t load listening history. Retry") }
            return@Column
        }
        val result = snapshot
        if (result == null) { LinearProgressIndicator(Modifier.fillMaxWidth()); return@Column }
        when (page) {
            ListeningPage.WEEK -> ListeningWeek(result.stats)
            ListeningPage.HISTORY -> HistoryList(result.stats, vm.isActivePlayer, { confirming = true }) { song ->
                vm.playQueued(song)
                player()
            }
            ListeningPage.SHUFFLE -> ShuffleDetails(library, result, vm.replayWindowDays, vm.minimumRating)
        }
    }
}

@Composable private fun ListeningWeek(summary: ListeningStats) {
    var ranking by rememberSaveable { mutableStateOf(Ranking.ARTISTS) }
    val rows = when (ranking) {
        Ranking.ARTISTS -> summary.artists
        Ranking.TRACKS -> summary.tracks
        Ranking.ALBUMS -> summary.albums
        Ranking.SOURCES -> summary.origins
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(22.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Last 7 days · this device", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("Finished" to summary.played, "Songs" to summary.distinctSongs,
                            "Artists" to summary.distinctArtists, "Skipped" to summary.skipped).forEach { (label, count) ->
                            Column(Modifier.weight(1f)) {
                                Text(count.toString(), style = MaterialTheme.typography.headlineMedium)
                                Text(label, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    val scale = maxOf(1, summary.days.maxOf { it.played })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Bottom) {
                        summary.days.forEach { day ->
                            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(day.played.toString(), style = MaterialTheme.typography.labelSmall)
                                Spacer(Modifier.padding(vertical = 6.dp).height((2 + 65 * day.played / scale).dp)
                                    .fillMaxWidth(.65f).background(if (day.played == 0) MaterialTheme.colorScheme.outline
                                        else MaterialTheme.colorScheme.primary, RoundedCornerShape(6.dp)))
                                Text(day.date.format(DateTimeFormatter.ofPattern("EEE")), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    Text(when (val previous = summary.lastWeek) {
                        null -> "Earlier days are outside the saved history."
                        0 -> "No finishes recorded in the prior 7 days."
                        summary.played -> "Same number of finishes as the prior 7 days."
                        else -> {
                            val change = kotlin.math.abs(summary.played - previous)
                            val direction = if (previous < summary.played) "more" else "fewer"
                            "$change $direction ${if (change == 1) "finish" else "finishes"} than the prior 7 days."
                        }
                    }, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            Text("Most played", style = MaterialTheme.typography.titleLarge)
            SettingsDescription("Songs and artists count distinct tracks and performers that reached the end.")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Ranking.entries.forEach { option ->
                    FilterChip(ranking == option, { ranking = option }, { Text(option.label) }, modifier = Modifier.tvFocusFeedback())
                }
            }
        }
        itemsIndexed(rows.take(10)) { i, item ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text((i + 1).toString(), Modifier.widthIn(min = 18.dp), color = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (item.detail.isNotBlank()) Text(item.detail, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(item.count.toString(), style = MaterialTheme.typography.titleMedium)
            }
        }
        if (rows.isEmpty()) item { SettingsDescription("Nothing recorded in this category this week.") }
        item { SettingsDescription("Based on the last 500 finishes and skips on this device. Includes today so far." +
            if (summary.atLimit) " Older days may be incomplete." else "") }
    }
}

@Composable private fun HistoryList(summary: ListeningStats, canPlay: Boolean, clear: () -> Unit, play: (Song) -> Unit) {
    var skips by rememberSaveable { mutableStateOf(true) }
    val rows = summary.events.filter { skips || it.completed }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            SettingsDescription("Up to 500 finishes and skips in this library on this device.")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                FilterChip(skips, { skips = !skips }, label = { Text("Include skips") }, modifier = Modifier.tvFocusFeedback())
                TextButton(onClick = clear, enabled = summary.events.isNotEmpty(), modifier = Modifier.tvFocusFeedback()) { Text("Clear device history") }
            }
        }
        if (rows.isEmpty()) item { SettingsDescription("No listening events to show.") }
        items(rows) { event ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${displayTime(event.at)} · ${if (event.completed) "Finished" else "Skipped"}",
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Text(event.song.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${event.song.artist} · ${event.song.selectionReason().name}", maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
                IconButton(enabled = canPlay, onClick = { play(event.song) }, modifier = Modifier.tvFocusFeedback()) {
                    Icon(Icons.Default.PlayArrow, "Play ${event.song.title} again")
                }
            }
        }
    }
}

@Composable private fun ShuffleDetails(library: MusicLibrary, snapshot: ListeningSnapshot, days: Int, minimum: MinimumRating) {
    val scope = rememberCoroutineScope()
    var report by remember(library, days, minimum) { mutableStateOf<ShuffleReport?>(null) }
    var progress by remember { mutableStateOf("") }
    var running by remember { mutableStateOf<Job?>(null) }
    var failed by remember { mutableStateOf(false) }
    fun scan() {
        if (running != null) return
        progress = "Contacting Plex…"
        failed = false
        running = scope.launch(start = CoroutineStart.LAZY) {
            try {
                report = library.scanShuffle { checked, total -> progress = "Checked $checked of $total tracks" }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { running = null }
        }
        running?.start()
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Text("Shuffle library", style = MaterialTheme.typography.titleLarge)
            val deck = snapshot.deck
            if (deck == null) SettingsDescription("Start Shuffle library to begin a pass.")
            else {
                Text("${formatCount(deck.cursor)} of ${formatCount(deck.size)} positions checked", Modifier.padding(vertical = 8.dp),
                    style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                LinearProgressIndicator(progress = { deck.cursor.toFloat() / deck.size }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                SettingsDescription("Includes queued and excluded tracks. A new pass starts after the last position or when the library size changes.")
            }
        }
        item {
            Text("What can play?", style = MaterialTheme.typography.titleMedium)
            SettingsDescription("Check your full library using the current queue, minimum rating and repeat window. This reads metadata from Plex and can use mobile data. Shuffle order stays intact.")
            if (running == null) {
                Button(onClick = ::scan, modifier = Modifier.fillMaxWidth().tvFocusFeedback()) {
                    Text(if (report == null) "Check library" else "Check again")
                }
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 10.dp))
                Text(progress)
                TextButton(onClick = { running?.cancel() }, modifier = Modifier.tvFocusFeedback()) { Text("Cancel") }
            }
            if (failed) Text("Couldn’t complete the check. The connection or library may have changed.", color = MaterialTheme.colorScheme.error)
        }
        report?.let { row -> item { ReportCard("Library at start of check", row) } }
        snapshot.batch?.let { row -> item { ReportCard("Last shuffle batch", row) } }
        item {
            SettingsDescription("Minimum rating · ${minimum.label}. Unrated songs pass this filter.")
            SettingsDescription("The repeat window is ${if (days == 0) "off" else "$days day" + if (days == 1) "" else "s"}. Change it in Settings → Automatic mix. Each position is counted once per check. Local history takes priority when Plex also reports a recent play.")
        }
    }
}

@Composable private fun ReportCard(title: String, report: ShuffleReport) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text("${displayTime(report.at)} · " + if (report.days == 0) "Repeats allowed" else "${report.days}-day window",
                style = MaterialTheme.typography.bodySmall)
            Text("${formatCount(report.eligible)} eligible of ${formatCount(report.checked)}", color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleLarge)
            report.added?.let { Text("$it added to the queue") }
            Text("Minimum rating · ${MinimumRating.LABELS[report.minimumStep]}", style = MaterialTheme.typography.bodySmall)
            val reasons = listOf("Already playing" to report.current, "Already queued" to report.queued,
                "Below minimum rating" to report.belowMinimum,
                "Recent on this device" to report.local, "Recent in Plex" to report.plex,
                "Missing metadata or stream" to report.unavailable, "Repeated IDs" to report.duplicate)
            reasons.filter { it.second > 0 }.forEach { (label, count) ->
                Row(Modifier.fillMaxWidth()) {
                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text(count.toString(), fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
