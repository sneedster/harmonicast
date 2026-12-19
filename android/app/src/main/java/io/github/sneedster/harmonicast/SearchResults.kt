package io.github.sneedster.harmonicast

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage

private enum class Results(val label: String) { ALL("All"), SONGS("Songs"), ARTISTS("Artists"), ALBUMS("Albums") }

@Composable internal fun SearchResults(vm: HarmonicastViewModel, open: (LibraryEntry) -> Unit) {
    val songs = vm.songMatches
    val albums = vm.albumMatches
    val artists = vm.artistMatches
    var selected by rememberSaveable(vm.query) { mutableStateOf(Results.ALL) }
    if (vm.query.isBlank()) return
    val all = selected == Results.ALL
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 22.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Results.entries.forEach { category ->
            FilterChip(selected = selected == category, onClick = { selected = category },
                label = { Text(category.label) }, modifier = Modifier.tvFocusFeedback())
        }
    }
    key(vm.query, selected) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
            if (all || selected == Results.ARTISTS) resultGroup(Results.ARTISTS, artists, all, LibraryEntry::id,
                { selected = Results.ARTISTS }) { SearchCollection(it, open) }
            if (all || selected == Results.ALBUMS) resultGroup(Results.ALBUMS, albums, all, LibraryEntry::id,
                { selected = Results.ALBUMS }) { SearchCollection(it, open) }
            if (all || selected == Results.SONGS) resultGroup(Results.SONGS, songs, false, Song::id,
                { selected = Results.SONGS }) { SongRow(vm, it, true) }
            if (when (selected) {
                Results.SONGS -> songs.noMatches()
                Results.ARTISTS -> artists.noMatches()
                Results.ALBUMS -> albums.noMatches()
                Results.ALL -> songs.noMatches() && albums.noMatches() && artists.noMatches()
            }) item {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("No matches", style = MaterialTheme.typography.titleMedium)
                    SettingsDescription(if (all) "Try a different song, artist or album." else "Try another category or search term.")
                }
            }
        }
    }
}

private fun PersonalSearch<*>.noMatches() = items.isEmpty() && !loading && !failed && !hasMore

private fun <T> LazyListScope.resultGroup(
    category: Results, matches: PersonalSearch<T>, preview: Boolean, id: (T) -> String,
    seeAll: () -> Unit, row: @Composable (T) -> Unit,
) {
    if (matches.noMatches()) return
    val visible = if (preview) matches.items.take(3) else matches.items
    val total = matches.total?.takeIf { it > 0 }
    item {
        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(category.label + (total?.let { " · $it" } ?: ""), modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium)
            if (preview && (matches.items.size > visible.size || matches.hasMore)) {
                TextButton(onClick = seeAll, modifier = Modifier.tvFocusFeedback()) { Text("See all") }
            }
        }
    }
    items(visible, key = { "${category.name}:${id(it)}" }) { row(it) }
    item {
        val modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 8.dp)
        when {
            matches.loading -> LinearProgressIndicator(modifier)
            matches.failed -> TextButton(onClick = matches::more, modifier = modifier.tvFocusFeedback()) {
                Text("Couldn’t load ${category.label.lowercase()}. Retry")
            }
            !preview && matches.hasMore -> OutlinedButton(onClick = matches::more, modifier = modifier.tvFocusFeedback()) {
                Text("More ${category.label.lowercase()}")
            }
        }
    }
}

@Composable private fun SearchCollection(entry: LibraryEntry, open: (LibraryEntry) -> Unit) {
    val artist = entry.kind == BrowseKind.ARTISTS
    Box(Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
        ChoiceRow(entry.title,
            if (artist) "Albums & releases" else listOfNotNull(entry.subtitle.takeIf(String::isNotBlank), entry.year).joinToString(" · "),
            true, { open(entry) }) {
            AsyncImage(entry.artwork, null, Modifier.size(48.dp).clip(if (artist) CircleShape else RoundedCornerShape(8.dp)),
                contentScale = ContentScale.Crop)
        }
    }
}
