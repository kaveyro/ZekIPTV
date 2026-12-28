package com.zekikoese

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.zekikoese.ui.LocalIsTv
import com.zekikoese.ui.tvFocusFrame
import kotlinx.coroutines.android.awaitFrame

/** Episodenliste einer Serie (nach Staffel/Episode sortiert), komplett D-Pad-bedienbar. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EpisodesScreen(mainViewModel: MainViewModel) {
    val series by mainViewModel.selectedSeries
    val episodes by mainViewModel.seriesEpisodes
    val episodesState by mainViewModel.episodesState
    val resumePositions by mainViewModel.resumePositions
    val favorites by mainViewModel.favorites

    val isFavorite = series?.let { mainViewModel.seriesFavKey(it) in favorites } ?: false
    val isTv = LocalIsTv.current

    val watched by mainViewModel.watched

    fun isStarted(episode: SeriesEpisode) = (resumePositions[mainViewModel.episodeKey(episode)] ?: 0L) > 10_000
    fun isWatched(episode: SeriesEpisode) = mainViewModel.episodeKey(episode) in watched

    // Hier geht es weiter: angefangene bzw. nächste ungesehene Folge.
    val next = nextEpisodeToWatch(episodes, ::isStarted, ::isWatched)
    val seasons = remember(episodes) { episodes.map { it.season }.distinct() }
    var chosenSeason by remember(series?.id) { mutableStateOf<Int?>(null) }
    // Staffel beim Öffnen festhalten — ein Gesehen-Haken soll die Ansicht nicht umspringen lassen.
    LaunchedEffect(episodes) {
        if (chosenSeason == null && episodes.isNotEmpty()) chosenSeason = (next ?: episodes.first()).season
    }
    val season = chosenSeason ?: next?.season ?: seasons.firstOrNull()
    val shown = remember(episodes, season) { episodes.filter { it.season == season } }
    val startIndex = remember(shown) { shown.indexOfFirst { it.id == next?.id }.coerceAtLeast(0) }
    val listState = rememberLazyListState()

    // TV: Fokus auf die Folge, mit der es weitergeht, sobald die Liste geladen ist.
    val firstEpisodeFocus = remember { FocusRequester() }
    LaunchedEffect(shown) {
        if (shown.isNotEmpty()) listState.scrollToItem(startIndex)
    }
    LaunchedEffect(episodes.isNotEmpty()) {
        if (!isTv || episodes.isEmpty()) return@LaunchedEffect
        listState.scrollToItem(startIndex)
        repeat(10) {
            awaitFrame()
            if (runCatching { firstEpisodeFocus.requestFocus() }.isSuccess) return@LaunchedEffect
        }
    }

    // Zurück-Taste schließt die Episodenliste.
    BackHandler { mainViewModel.closeSeries() }

    Box(modifier = Modifier.fillMaxSize()) {
        // Serien-Cover als dezenter Hero-Backdrop mit Scrim-Verlauf zum Hintergrund.
        if (series?.cover != null) {
            AsyncImage(
                model = series?.cover,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alpha = 0.3f,
                modifier = Modifier.fillMaxSize()
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                MaterialTheme.colorScheme.background.copy(alpha = 0.6f),
                                MaterialTheme.colorScheme.background.copy(alpha = 0.94f),
                                MaterialTheme.colorScheme.background
                            )
                        )
                    )
            )
        }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // Handy: oben Platz für den überlagerten Zurück-Button lassen.
            .padding(start = 28.dp, end = 28.dp, top = if (isTv) 28.dp else 64.dp, bottom = 28.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (series?.cover != null) {
                AsyncImage(
                    model = series?.cover,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(72.dp).clip(RoundedCornerShape(10.dp))
                )
                Spacer(Modifier.width(20.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = series?.name ?: "Serie",
                    style = MaterialTheme.typography.displaySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (series != null) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (episodes.isNotEmpty()) {
                            val target = next ?: episodes.first()
                            TvButton(
                                text = if (next != null) "Weiter mit ${episodeCode(target)}" else "Abspielen",
                                onClick = { mainViewModel.playEpisode(target) },
                                icon = Icons.Filled.PlayArrow
                            )
                        }
                        TvButton(
                            text = if (isFavorite) "Favorit" else "Zu Favoriten",
                            onClick = { mainViewModel.toggleSeriesFavorite(series!!) },
                            containerColor = Color.Transparent,
                            contentColor = if (isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            borderColor = if (isFavorite) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            icon = Icons.Filled.Star,
                            iconTint = if (isFavorite) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                        )
                    }
                }
            }
        }

        // Metadaten + Beschreibung der Serie (aus dem Anbieter-Katalog)
        val meta = listOfNotNull(
            series?.releaseDate?.take(4),
            series?.genre,
            series?.rating?.let { "★ $it" }
        ).joinToString("  ·  ")
        if (meta.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = meta,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
        }
        val plot = series?.plot
        if (plot != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = plot,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (seasons.size > 1) {
            Spacer(Modifier.height(12.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(seasons) { number ->
                    GroupChip(if (number == 0) "Extras" else "Staffel $number", selected = number == season) {
                        chosenSeason = number
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        Box(modifier = Modifier.fillMaxSize()) {
            if (episodes.isEmpty()) {
                when (val state = episodesState) {
                    is ContentState.Error -> EmptyState(
                        icon = Icons.Filled.Info,
                        title = "Episoden nicht verfügbar",
                        subtitle = state.message,
                        modifier = Modifier.align(Alignment.TopCenter),
                        action = { TvButton(text = "Erneut versuchen", onClick = { mainViewModel.retryEpisodes() }) }
                    )
                    ContentState.Ready -> EmptyState(
                        icon = Icons.Filled.Info,
                        title = "Keine Episoden",
                        subtitle = "Der Anbieter hat für diese Serie keine Episoden hinterlegt.",
                        modifier = Modifier.align(Alignment.TopCenter)
                    )
                    else -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(shown, key = { _, it -> it.id }) { index, episode ->
                        EpisodeRow(
                            episode = episode,
                            modifier = if (index == startIndex) Modifier.focusRequester(firstEpisodeFocus) else Modifier,
                            hasResume = isStarted(episode),
                            isWatched = isWatched(episode),
                            onClick = { mainViewModel.playEpisode(episode) },
                            // Lange drücken: gesehen/ungesehen umschalten.
                            onLongClick = { mainViewModel.episodeKey(episode)?.let(mainViewModel::toggleWatched) }
                        )
                    }
                }
            }
        }
    }

        // Smartphone: sichtbarer Zurück-Button oben links.
        if (!isTv) {
            PhoneBackButton(
                onClick = { mainViewModel.closeSeries() },
                modifier = Modifier.align(Alignment.TopStart).padding(12.dp),
                tint = MaterialTheme.colorScheme.onSurface,
                container = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
            )
        }
    }
}

@Composable
private fun EpisodeRow(
    episode: SeriesEpisode,
    hasResume: Boolean,
    isWatched: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .tvFocusFrame(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "${episode.episode}. ${episode.title}",
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isWatched) 0.6f else 1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium
            )
            val details = listOfNotNull(
                "▶ Weiterschauen".takeIf { hasResume },
                episode.duration
            ).joinToString("  ·  ")
            if (details.isNotEmpty()) {
                Text(
                    text = details,
                    color = if (hasResume) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (episode.plot != null) {
                Text(
                    text = episode.plot,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        if (isWatched) {
            Spacer(Modifier.width(12.dp))
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = "Gesehen",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}
