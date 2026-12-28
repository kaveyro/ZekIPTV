package com.zekikoese

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.zekikoese.ui.LocalIsTv
import com.zekikoese.ui.LoadingPlaceholder
import com.zekikoese.ui.tvFocusFrame
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.delay

/** Sprungweite (Einträge) beim Blättern mit den Vor-/Zurückspulen-Tasten in langen Listen. */
private const val PAGE_JUMP = 10

/** So viele Sendungen zeigt die Suche zunächst — Filme und Serien sollen nicht weit nach unten rutschen. */
private const val PROGRAMME_PREVIEW = 5

/** Zeitfenster für das zweite „Zurück“ zum Beenden (Handy). */
private const val EXIT_CONFIRM_MS = 3_000L

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun MainScreen(mainViewModel: MainViewModel = viewModel()) {
    val destination by mainViewModel.currentDestination
    val search by mainViewModel.searchQuery
    val selectedGroup by mainViewModel.selectedGroup
    val vodCategory by mainViewModel.selectedVodCategory
    val seriesCategory by mainViewModel.selectedSeriesCategory
    val xtreamAvailable by mainViewModel.xtreamAvailable
    val favorites by mainViewModel.favorites

    var actionsChannel by remember { mutableStateOf<Channel?>(null) }
    var detailProgramme by remember { mutableStateOf<Pair<Channel, EpgProgramme>?>(null) }
    val isTvUi = LocalIsTv.current

    // Erststart ohne Playlist: Assistent statt leerer Oberfläche.
    val showWelcome = mainViewModel.startupDone.value && mainViewModel.playlists.value.isEmpty() &&
        !mainViewModel.welcomeDismissed.value

    // Zurück auf Home beendet die App nicht sofort: TV — erst zur Navigations-Rail (von dort
    // beendet ein weiteres Zurück); Handy — zweimal drücken (Hinweis per Snackbar).
    val railFocus = remember { FocusRequester() }
    var railFocused by remember { mutableStateOf(false) }
    var exitArmed by remember { mutableStateOf(false) }
    LaunchedEffect(exitArmed) {
        if (exitArmed) {
            delay(EXIT_CONFIRM_MS)
            exitArmed = false
        }
    }
    val atHome = destination == NavDestination.HOME
    val guardHome = !showWelcome && if (isTvUi) !railFocused else !exitArmed

    BackHandler(enabled = !atHome || guardHome) {
        when {
            atHome && isTvUi -> runCatching { railFocus.requestFocus() }
            atHome -> {
                exitArmed = true
                mainViewModel.showMessage("Zum Beenden erneut „Zurück“ drücken")
            }
            destination == NavDestination.LIVE && selectedGroup != null ->
                mainViewModel.selectGroup(null)
            destination == NavDestination.MOVIES && vodCategory != null ->
                mainViewModel.selectVodCategory(null)
            destination == NavDestination.SERIES && seriesCategory != null ->
                mainViewModel.selectSeriesCategory(null)
            destination == NavDestination.SEARCH && search.isNotEmpty() ->
                mainViewModel.onSearchChange("")
            // Handy: der TV-Guide wird aus Live-TV geöffnet — Zurück führt dorthin.
            destination == NavDestination.GUIDE && !isTvUi ->
                mainViewModel.navigate(NavDestination.LIVE)
            else -> mainViewModel.navigate(NavDestination.HOME)
        }
    }

    val mainContent: @Composable () -> Unit = {
        AnimatedContent(
            targetState = destination,
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "destinationTransition"
        ) { dest ->
            when (dest) {
                NavDestination.SEARCH -> SearchScreen(
                    mainViewModel,
                    onProgrammeClick = { detailProgramme = it.channel to it.programme }
                ) { actionsChannel = it }
                NavDestination.HOME -> HomeScreen(mainViewModel) { actionsChannel = it }
                NavDestination.LIVE -> LiveScreen(mainViewModel) { actionsChannel = it }
                NavDestination.GUIDE -> GuideScreen(mainViewModel)
                NavDestination.MOVIES -> VodContent(mainViewModel)
                NavDestination.SERIES -> SeriesContent(mainViewModel)
                NavDestination.SETTINGS -> SettingsScreen(mainViewModel)
            }
        }
    }

    if (showWelcome) {
        WelcomeScreen(mainViewModel)
    } else if (isTvUi) {
        Box(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.fillMaxSize().padding(start = 72.dp)) {
                mainContent()
            }
            NavRail(
                current = destination,
                xtreamAvailable = xtreamAvailable,
                onNavigate = mainViewModel::navigate,
                focusRequester = railFocus,
                onFocusChange = { railFocused = it }
            )
        }
    } else {
        PhoneMainScreen(mainViewModel) {
            mainContent()
        }
    }

    val dialogChannel = actionsChannel
    if (dialogChannel != null) {
        ChannelActionsDialog(
            channel = dialogChannel,
            isFavorite = dialogChannel.key in favorites,
            hasEpg = mainViewModel.programmesFor(dialogChannel).isNotEmpty(),
            onShowEpg = {
                actionsChannel = null
                mainViewModel.openEpgFor(dialogChannel)
            },
            onToggleFavorite = { mainViewModel.toggleFavorite(dialogChannel) },
            onDismiss = { actionsChannel = null }
        )
    }

    val xtreamSuggestion by mainViewModel.xtreamSuggestion
    val showXtreamDialog by mainViewModel.xtreamSuggestionDialog
    val suggestion = xtreamSuggestion
    if (suggestion != null && showXtreamDialog) {
        XtreamSuggestionDialog(
            suggestion = suggestion,
            onLink = mainViewModel::linkXtreamSuggestion,
            onConvert = mainViewModel::convertXtreamSuggestion,
            onLater = { mainViewModel.xtreamSuggestionDialog.value = false },
            onNever = mainViewModel::dismissXtreamSuggestion
        )
    }

    val update by mainViewModel.availableUpdate
    val showUpdateDialog by mainViewModel.updateDialog
    val release = update
    if (release != null && showUpdateDialog && suggestion == null) {
        UpdateDialog(
            release = release,
            inProgress = mainViewModel.updateInProgress.value,
            status = mainViewModel.updateStatus.value,
            onInstall = mainViewModel::installUpdate,
            onLater = mainViewModel::dismissUpdateDialog
        )
    }

    if (mainViewModel.showPlaylistDialog.value) {
        PlaylistInputDialog(
            onConfirm = { name, url -> mainViewModel.addPlaylist(name, url) },
            onConfirmXtream = { name, server, user, pass -> mainViewModel.addXtreamLogin(name, server, user, pass) },
            onDismiss = {
                mainViewModel.showPlaylistDialog.value = false
                mainViewModel.playlistDialogXtream.value = false
            },
            initialXtream = mainViewModel.playlistDialogXtream.value
        )
    }

    val epgDialogChannel by mainViewModel.epgChannel
    if (epgDialogChannel != null) {
        val channel = epgDialogChannel!!
        EpgDayDialog(
            channelName = channel.name,
            programmes = mainViewModel.programmesFor(channel),
            catchupFrom = mainViewModel.catchupFrom(channel),
            onPlayCatchup = { programme -> mainViewModel.playCatchup(channel, programme) },
            onShowDetails = { programme -> detailProgramme = channel to programme },
            onDismiss = { mainViewModel.closeEpg() }
        )
    }
    detailProgramme?.let { (channel, programme) ->
        ProgrammeDialog(
            mainViewModel = mainViewModel,
            channel = channel,
            programme = programme,
            onTune = {
                mainViewModel.closeEpg()
                mainViewModel.selectChannel(channel, mainViewModel.channelsForGroup(null))
            },
            // Aus der Suche: weiter zum ganzen Tag. Aus dem Tagesprogramm heraus überflüssig.
            onShowDay = if (epgDialogChannel == null) {
                { mainViewModel.openEpgFor(channel) }
            } else null,
            onDismiss = { detailProgramme = null }
        )
    }
}

/**
 * Handy: umschließt einen scrollenden Inhalt mit Pull-to-Refresh. Auf dem TV wird der Inhalt
 * unverändert gerendert (kein Touch, D-Pad-Fokuslogik bleibt unberührt).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhoneRefreshable(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    content: @Composable () -> Unit
) {
    if (LocalIsTv.current) {
        content()
    } else {
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxSize()
        ) {
            content()
        }
    }
}

@Composable
internal fun ScreenTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.headlineMedium,
        modifier = Modifier.padding(bottom = 16.dp)
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchScreen(
    mainViewModel: MainViewModel,
    onProgrammeClick: (ProgrammeHit) -> Unit,
    onChannelLongPress: (Channel) -> Unit
) {
    val search by mainViewModel.searchQuery
    val history by mainViewModel.searchHistory
    val focusManager = LocalFocusManager.current
    val escapeDownOnDpad = Modifier.onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
            focusManager.moveFocus(FocusDirection.Down)
            true
        } else {
            false
        }
    }

    val voiceLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!spoken.isNullOrBlank()) mainViewModel.onSearchChange(spoken)
    }
    var voiceAvailable by remember { mutableStateOf(true) }

    Column(modifier = Modifier.fillMaxSize().padding(start = 16.dp, end = 32.dp, top = 24.dp, bottom = 24.dp)) {
        ScreenTitle("Suche")
        OutlinedTextField(
            value = search,
            onValueChange = mainViewModel::onSearchChange,
            label = { Text("Sender, Sendungen, Filme, Serien…") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().then(escapeDownOnDpad)
        )
        if (search.isBlank()) {
            Spacer(Modifier.height(16.dp))
            if (voiceAvailable) {
                GroupChip("Sprachsuche", selected = false, iconRes = R.drawable.ic_mic) {
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(RecognizerIntent.EXTRA_PROMPT, "Wonach suchst du?")
                    runCatching { voiceLauncher.launch(intent) }
                        .onFailure { voiceAvailable = false }
                }
                Spacer(Modifier.height(20.dp))
            }
            if (history.isNotEmpty()) {
                Text(
                    text = "Zuletzt gesucht:",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    history.forEach { query ->
                        GroupChip(query, selected = false) { mainViewModel.onSearchChange(query) }
                    }
                }
            }
            EmptyState(
                icon = Icons.Filled.Info,
                title = "Suchbegriff eingeben",
                subtitle = "Durchsucht Sender, TV-Programm, Filme und Serien."
            )
        } else {
            SearchResults(mainViewModel, onProgrammeClick, onChannelLongPress)
        }
    }
}

@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(top = 80.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f),
            modifier = Modifier.size(100.dp)
        )
        Spacer(Modifier.height(24.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 48.dp)
        )
        if (action != null) {
            Spacer(Modifier.height(24.dp))
            action()
        }
    }
}

@Composable
private fun SearchResults(
    mainViewModel: MainViewModel,
    onProgrammeClick: (ProgrammeHit) -> Unit,
    onChannelLongPress: (Channel) -> Unit
) {
    val hits by mainViewModel.searchHits
    val channels = hits.channels
    val vod = hits.vod
    val series = hits.series
    val now by mainViewModel.epgTick
    // Inzwischen beendete Sendungen fallen weg (die Suche selbst läuft nur bei neuer Eingabe).
    val programmes = remember(hits.programmes, now) { hits.programmes.filter { it.programme.stopMs > now } }
    val reminders by mainViewModel.reminders
    val watched by mainViewModel.watched
    val catalogsLoading = mainViewModel.vodState.value == ContentState.Loading ||
        mainViewModel.seriesState.value == ContentState.Loading
    val favorites by mainViewModel.favorites
    val query by mainViewModel.searchQuery
    val isTv = LocalIsTv.current

    // Scroll-Position über Detailseite/Player hinweg behalten (nur für denselben Suchbegriff).
    val saved = mainViewModel.searchScroll
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = if (saved.first == query) saved.second else 0,
        initialFirstVisibleItemScrollOffset = if (saved.first == query) saved.third else 0
    )
    DisposableEffect(listState) {
        onDispose {
            mainViewModel.searchScroll = Triple(query, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
        }
    }
    var shownQuery by remember { mutableStateOf(query) }
    LaunchedEffect(query) {
        if (query != shownQuery) {
            shownQuery = query
            listState.scrollToItem(0)
        }
    }

    // TV: nach Detailseite/Player den zuletzt geöffneten Treffer wieder fokussieren.
    val resultFocus = remember { FocusRequester() }
    val pendingFocus by mainViewModel.pendingSearchFocus
    LaunchedEffect(pendingFocus) {
        if (!pendingFocus) return@LaunchedEffect
        if (isTv && mainViewModel.searchFocusKey != null) {
            repeat(10) {
                awaitFrame()
                if (runCatching { resultFocus.requestFocus() }.isSuccess) {
                    mainViewModel.pendingSearchFocus.value = false
                    return@LaunchedEffect
                }
            }
        }
        mainViewModel.pendingSearchFocus.value = false
    }
    fun focusTarget(key: String) =
        if (key == mainViewModel.searchFocusKey) Modifier.focusRequester(resultFocus) else Modifier

    // „Alle anzeigen“: Der Knopf verschwindet — auf dem TV den Fokus auf die erste neue Zeile setzen.
    val showAllProgrammes = mainViewModel.searchProgrammesExpanded.value == hits.query
    val firstExtraFocus = remember { FocusRequester() }
    var expandedNow by remember { mutableStateOf(false) }
    LaunchedEffect(expandedNow) {
        if (!expandedNow) return@LaunchedEffect
        repeat(10) {
            awaitFrame()
            if (!isTv || runCatching { firstExtraFocus.requestFocus() }.isSuccess) {
                expandedNow = false
                return@LaunchedEffect
            }
        }
        expandedNow = false
    }

    if (channels.isEmpty() && vod.isEmpty() && series.isEmpty() && programmes.isEmpty()) {
        // Solange noch gesucht oder geladen wird, nicht voreilig „Keine Treffer“ melden.
        if (hits.query != query.trim() || catalogsLoading) {
            EmptyState(
                icon = Icons.Filled.Search,
                title = "Suche läuft…",
                subtitle = if (catalogsLoading) "Filme und Serien werden noch geladen." else ""
            )
            return
        }
        EmptyState(
            icon = Icons.Filled.Search,
            title = "Keine Treffer",
            subtitle = "Versuche es mit einem anderen Suchbegriff."
        )
        return
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val columns = (maxWidth / 168.dp).toInt().coerceIn(2, 8)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (channels.isNotEmpty()) {
                item { SearchSectionTitle("Sender (${channels.size})") }
                items(channels, key = { "c" + it.url + it.name }) { channel ->
                    val key = "c" + channel.url
                    ChannelRow(
                        channel = channel,
                        isFavorite = channel.key in favorites,
                        epg = mainViewModel.epgFor(channel),
                        modifier = focusTarget(key),
                        onClick = {
                            mainViewModel.searchFocusKey = key
                            mainViewModel.recordSearchQuery()
                            // Aus der Suche heraus wird in der vollständigen Liste gezappt.
                            mainViewModel.selectChannel(channel, mainViewModel.channelsForGroup(null))
                        },
                        onLongClick = { onChannelLongPress(channel) },
                        onMore = { onChannelLongPress(channel) }
                    )
                }
            }
            if (programmes.isNotEmpty()) {
                item { SearchSectionTitle("Im TV-Programm (${programmes.size})") }
                val shown = if (showAllProgrammes) programmes else programmes.take(PROGRAMME_PREVIEW)
                itemsIndexed(shown, key = { _, hit -> programmeHitKey(hit) }) { index, hit ->
                    val key = programmeHitKey(hit)
                    ProgrammeRow(
                        hit = hit,
                        now = now,
                        hasReminder = reminders.any {
                            it.channelKey == hit.channel.key && it.startMs == hit.programme.startMs
                        },
                        modifier = focusTarget(key)
                            .then(if (index == PROGRAMME_PREVIEW) Modifier.focusRequester(firstExtraFocus) else Modifier),
                        onClick = {
                            mainViewModel.searchFocusKey = key
                            mainViewModel.recordSearchQuery()
                            onProgrammeClick(hit)
                        }
                    )
                }
                if (shown.size < programmes.size) {
                    item(key = "programmes_all") {
                        TvButton(
                            text = "Alle ${programmes.size} Sendungen anzeigen",
                            onClick = {
                                mainViewModel.searchProgrammesExpanded.value = hits.query
                                expandedNow = true
                            },
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }
            if (vod.isNotEmpty()) {
                item { SearchSectionTitle("Filme (${vod.size})") }
                posterRows(vod, columns, keyOf = { "v" + it.id }) { item, key, cell ->
                    PosterCard(
                        title = item.name,
                        icon = item.icon,
                        isFavorite = mainViewModel.vodFavKey(item) in favorites,
                        isWatched = mainViewModel.vodKey(item) in watched,
                        modifier = cell.then(focusTarget(key)),
                        onClick = {
                            mainViewModel.searchFocusKey = key
                            mainViewModel.recordSearchQuery()
                            mainViewModel.openVod(item)
                        },
                        onLongClick = { mainViewModel.toggleVodFavorite(item) },
                        onFocusChange = { focused ->
                            if (focused) mainViewModel.focusedBackdrop.value = item.icon
                        }
                    )
                }
            }
            if (series.isNotEmpty()) {
                item { SearchSectionTitle("Serien (${series.size})") }
                posterRows(series, columns, keyOf = { "s" + it.id }) { item, key, cell ->
                    PosterCard(
                        title = item.name,
                        icon = item.cover,
                        isFavorite = mainViewModel.seriesFavKey(item) in favorites,
                        modifier = cell.then(focusTarget(key)),
                        onClick = {
                            mainViewModel.searchFocusKey = key
                            mainViewModel.recordSearchQuery()
                            mainViewModel.openSeries(item)
                        },
                        onLongClick = { mainViewModel.toggleSeriesFavorite(item) },
                        onFocusChange = { focused ->
                            if (focused) mainViewModel.focusedBackdrop.value = item.cover
                        }
                    )
                }
            }
            item { Spacer(Modifier.height(32.dp)) }
        }
    }
}

/** Poster-Treffer zeilenweise als Listeneinträge — so bleiben auch tausende Treffer flüssig. */
private fun <T> LazyListScope.posterRows(
    items: List<T>,
    columns: Int,
    keyOf: (T) -> String,
    card: @Composable (item: T, key: String, cell: Modifier) -> Unit
) {
    items(items.chunked(columns), key = { row -> "row" + keyOf(row.first()) }) { row ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            row.forEach { card(it, keyOf(it), Modifier.weight(1f)) }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/** Überschrift eines Katalogs mit Sortier-Auswahl daneben. */
@Composable
private fun CatalogTitle(title: String, sort: CatalogSort, onSort: (CatalogSort) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Box(modifier = Modifier.weight(1f)) { ScreenTitle(title) }
        TvButton(
            text = "Sortierung: ${sort.label}",
            onClick = { choosing = true },
            modifier = Modifier.padding(bottom = 16.dp),
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        )
    }
    if (choosing) {
        CategoryPickerDialog(
            entries = CatalogSort.entries.map { CategoryEntry(it.id, it.label, null) },
            selectedKey = sort.id,
            onSelect = { onSort(CatalogSort.of(it.orEmpty())) },
            onDismiss = { choosing = false },
            title = "Sortierung"
        )
    }
}

@Composable
private fun LiveScreen(
    mainViewModel: MainViewModel,
    onChannelLongPress: (Channel) -> Unit
) {
    val uiState by mainViewModel.uiState
    val channels by mainViewModel.visibleChannels
    val groups by mainViewModel.groups
    val groupCounts by mainViewModel.groupCounts
    val allCount by mainViewModel.unhiddenChannelCount
    val selectedGroup by mainViewModel.selectedGroup
    val favorites by mainViewModel.favorites
    val lastWatchedKey by mainViewModel.lastWatchedKey
    val hasChannels = channels.isNotEmpty() || groups.isNotEmpty()

    val isTv = LocalIsTv.current
    val listState = rememberLazyListState()
    val listFocusRequester = remember { FocusRequester() }
    val targetFocusIndex = mainViewModel.lastFocusedIndex.coerceIn(0, maxOf(0, channels.lastIndex))
    val pendingListFocus by mainViewModel.pendingListFocus

    var focusedIndex by remember { mutableStateOf(0) }
    var focusedChannel by remember { mutableStateOf<Channel?>(null) }
    // Stabile Keys: Fokus und Position springen beim Filterwechsel/Neuladen nicht.
    val channelKeys = remember(channels) { stableChannelKeys(channels) }

    // Pull-to-Refresh (Handy): nur solange sichtbar, bis das Neuladen abgeschlossen ist.
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(uiState) {
        if (uiState !is PlaylistUiState.Loading) refreshing = false
    }

    LaunchedEffect(pendingListFocus, channels.size) {
        if (!pendingListFocus || channels.isEmpty()) return@LaunchedEffect
        listState.scrollToItem(targetFocusIndex)
        if (!isTv) {
            mainViewModel.pendingListFocus.value = false
            return@LaunchedEffect
        }
        repeat(10) {
            awaitFrame()
            if (runCatching { listFocusRequester.requestFocus() }.isSuccess) {
                mainViewModel.pendingListFocus.value = false
                return@LaunchedEffect
            }
        }
        mainViewModel.pendingListFocus.value = false
    }

    fun jumpBy(delta: Int) {
        if (channels.isEmpty()) return
        mainViewModel.lastFocusedIndex = (focusedIndex + delta).coerceIn(0, channels.lastIndex)
        mainViewModel.pendingListFocus.value = true
    }

    val categoryEntries = buildList {
        add(CategoryEntry(null, "Alle", allCount))
        groups.forEach { add(CategoryEntry(it, it, groupCounts[it])) }
    }

    Column(modifier = Modifier.fillMaxSize().padding(start = 16.dp, end = 32.dp, top = 24.dp, bottom = 24.dp)) {
        if (isTv) {
            ScreenTitle("Live-TV")
        } else {
            // Handy: der TV-Guide hat keinen Platz in der unteren Leiste — Einstieg hier.
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.weight(1f)) { ScreenTitle("Live-TV") }
                if (hasChannels) {
                    TvButton(
                        text = "TV-Guide",
                        onClick = { mainViewModel.navigate(NavDestination.GUIDE) },
                        modifier = Modifier.padding(bottom = 16.dp),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        icon = Icons.Filled.DateRange
                    )
                }
            }
        }

        if (!isTv && groups.isNotEmpty()) {
            PhoneCategoryPicker(
                entries = categoryEntries,
                selectedKey = selectedGroup,
                onSelect = mainViewModel::selectGroup
            )
            Spacer(Modifier.height(12.dp))
        }

        Row(modifier = Modifier.fillMaxSize()) {
            if (isTv && groups.isNotEmpty()) {
                CategoryColumn(
                    entries = categoryEntries,
                    selectedKey = selectedGroup,
                    onSelect = { group ->
                        mainViewModel.pendingListFocus.value = false
                        mainViewModel.selectGroup(group)
                    }
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                PhoneRefreshable(
                    isRefreshing = refreshing,
                    onRefresh = { refreshing = true; mainViewModel.refreshLive() }
                ) {
                    when (uiState) {
                        is PlaylistUiState.Loading -> {
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(8) {
                                    Box(modifier = Modifier.fillMaxWidth().height(70.dp).clip(RoundedCornerShape(12.dp))) {
                                        LoadingPlaceholder()
                                    }
                                }
                            }
                        }
                        is PlaylistUiState.Error -> {
                            val context = LocalContext.current
                            val localNetworkDenied by mainViewModel.localNetworkDenied
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                EmptyState(
                                    icon = Icons.Filled.Info,
                                    title = "Fehler",
                                    subtitle = (uiState as PlaylistUiState.Error).message
                                )
                                Spacer(Modifier.height(24.dp))
                                // Neu laden direkt aus dem Fehlerzustand (Pull-to-Refresh greift hier
                                // nicht, und auf dem TV gibt es ihn ohnehin nicht).
                                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    TvButton(text = "Erneut versuchen", onClick = { mainViewModel.loadPlaylist() })
                                    // Nach zweimaligem Ablehnen fragt Android nicht mehr nach — dann nur
                                    // noch über die App-Einstellungen erlaubbar.
                                    if (localNetworkDenied) {
                                        TvButton(
                                            text = "App-Einstellungen öffnen",
                                            onClick = {
                                                runCatching {
                                                    context.startActivity(
                                                        Intent(
                                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                            Uri.fromParts("package", context.packageName, null)
                                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    )
                                                }
                                            },
                                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                                        )
                                    }
                                }
                            }
                        }
                        else -> {
                            if (channels.isEmpty()) {
                                if (hasChannels || !mainViewModel.startupDone.value) {
                                    EmptyState(
                                        icon = Icons.Filled.Info,
                                        title = "Keine Sender",
                                        subtitle = "In dieser Kategorie gibt es keine Treffer."
                                    )
                                } else {
                                    EmptyState(
                                        icon = Icons.Filled.Info,
                                        title = "Noch keine Sender",
                                        subtitle = "Füge eine M3U-Playlist oder deinen Xtream-Zugang hinzu.",
                                        action = {
                                            TvButton(
                                                text = "Playlist hinzufügen",
                                                onClick = { mainViewModel.showPlaylistDialog.value = true }
                                            )
                                        }
                                    )
                                }
                            } else {
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .onPreviewKeyEvent { event ->
                                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                            when (event.key) {
                                                Key.Menu -> focusedChannel?.let { onChannelLongPress(it); true } ?: false
                                                Key.MediaFastForward -> { jumpBy(+PAGE_JUMP); true }
                                                Key.MediaRewind -> { jumpBy(-PAGE_JUMP); true }
                                                else -> false
                                            }
                                        },
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    itemsIndexed(channels, key = { index, _ -> channelKeys[index] }) { index, channel ->
                                        ChannelRow(
                                            channel = channel,
                                            isFavorite = channel.key in favorites,
                                            epg = mainViewModel.epgFor(channel),
                                            showGroup = selectedGroup == null,
                                            isCurrent = channel.key == lastWatchedKey,
                                            number = mainViewModel.channelNumberOf(channel),
                                            modifier = if (index == targetFocusIndex) {
                                                Modifier.focusRequester(listFocusRequester)
                                            } else Modifier,
                                            onClick = { mainViewModel.selectChannel(channel) },
                                            onLongClick = { onChannelLongPress(channel) },
                                            onMore = { onChannelLongPress(channel) },
                                            onFocusChange = { focused ->
                                                if (focused) {
                                                    focusedIndex = index
                                                    focusedChannel = channel
                                                }
                                            }
                                        )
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

@Composable
private fun VodContent(mainViewModel: MainViewModel) {
    val vod by mainViewModel.visibleVod
    val allItems by mainViewModel.vodItems
    val shownCount by mainViewModel.shownVodCount
    val categories by mainViewModel.shownVodCategories
    val categoryCounts by mainViewModel.vodCategoryCounts
    val favCount by mainViewModel.vodFavoriteCount
    val selectedCategory by mainViewModel.selectedVodCategory
    val contentState by mainViewModel.vodState
    val favorites by mainViewModel.favorites

    val isTv = LocalIsTv.current
    // Scroll-Position aus dem ViewModel: der Bildschirm wird während Detailseite/Player verworfen.
    val gridState = rememberLazyGridState(mainViewModel.vodScroll.first, mainViewModel.vodScroll.second)
    DisposableEffect(gridState) {
        onDispose { mainViewModel.vodScroll = gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset }
    }
    // Neue Sortierung: wieder oben beginnen.
    val sort by mainViewModel.vodSort
    val watched by mainViewModel.watched
    var shownSort by remember { mutableStateOf(sort) }
    LaunchedEffect(vod) {
        if (sort != shownSort) {
            shownSort = sort
            gridState.scrollToItem(0)
        }
    }
    val gridFocusRequester = remember { FocusRequester() }
    val pendingFocus by mainViewModel.pendingVodFocus
    val targetIndex = mainViewModel.vodFocusIndex.coerceIn(0, maxOf(0, vod.lastIndex))

    // Pull-to-Refresh (Handy): sichtbar, bis der Katalog neu geladen ist.
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(contentState) {
        if (contentState !is ContentState.Loading) refreshing = false
    }

    LaunchedEffect(pendingFocus, vod.size) {
        if (!pendingFocus || vod.isEmpty()) return@LaunchedEffect
        // Nur scrollen, wenn das Ziel nicht ohnehin sichtbar ist (sonst springt die Ansicht).
        if (gridState.layoutInfo.visibleItemsInfo.none { it.index == targetIndex }) {
            gridState.scrollToItem(targetIndex)
        }
        if (!isTv) {
            mainViewModel.pendingVodFocus.value = false
            return@LaunchedEffect
        }
        repeat(10) {
            awaitFrame()
            if (runCatching { gridFocusRequester.requestFocus() }.isSuccess) {
                mainViewModel.pendingVodFocus.value = false
                return@LaunchedEffect
            }
        }
        mainViewModel.pendingVodFocus.value = false
    }

    val categoryEntries = buildList {
        add(CategoryEntry(null, "Alle", shownCount))
        add(CategoryEntry(MainViewModel.FAV_CATEGORY, "★ Favoriten", favCount))
        categories.forEach { (id, name) -> add(CategoryEntry(id, name, categoryCounts[id])) }
    }

    Column(modifier = Modifier.fillMaxSize().padding(start = 16.dp, end = 32.dp, top = 24.dp, bottom = 24.dp)) {
        CatalogTitle("Filme", sort) { mainViewModel.setVodSort(it) }

        if (!isTv && categories.isNotEmpty()) {
            PhoneCategoryPicker(
                entries = categoryEntries,
                selectedKey = selectedCategory,
                onSelect = mainViewModel::selectVodCategory
            )
            Spacer(Modifier.height(12.dp))
        }

        Row(modifier = Modifier.fillMaxSize()) {
            if (isTv && categories.isNotEmpty()) {
                CategoryColumn(
                    entries = categoryEntries,
                    selectedKey = selectedCategory,
                    onSelect = { category ->
                        mainViewModel.pendingVodFocus.value = false
                        mainViewModel.selectVodCategory(category)
                    }
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                PhoneRefreshable(
                    isRefreshing = refreshing,
                    onRefresh = { refreshing = true; mainViewModel.refreshMovies() }
                ) {
                    if (vod.isEmpty()) {
                        when (val current = contentState) {
                            is ContentState.Error -> EmptyState(
                                icon = Icons.Filled.Info,
                                title = "Filme nicht verfügbar",
                                subtitle = current.message,
                                action = { TvButton(text = "Erneut versuchen", onClick = { mainViewModel.refreshMovies() }) }
                            )
                            ContentState.Ready -> EmptyState(
                                icon = Icons.Filled.Info,
                                title = "Keine Filme",
                                subtitle = if (allItems.isEmpty()) "Der Anbieter stellt keine Filme bereit." else "In dieser Kategorie gibt es keine Treffer."
                            )
                            // Platzhalter im selben Raster wie die PosterCards (gleiche Abstände).
                            else -> PosterGridPlaceholder()
                        }
                    } else {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Adaptive(minSize = 150.dp),
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            itemsIndexed(vod, key = { _, item -> item.id }) { index, item ->
                                PosterCard(
                                    title = item.name,
                                    icon = item.icon,
                                    isFavorite = mainViewModel.vodFavKey(item) in favorites,
                                    isWatched = mainViewModel.vodKey(item) in watched,
                                    modifier = if (index == targetIndex) {
                                        Modifier.focusRequester(gridFocusRequester)
                                    } else Modifier,
                                    onClick = {
                                        // Handy: Antippen fokussiert nicht — Index hier merken.
                                        mainViewModel.vodFocusIndex = index
                                        mainViewModel.openVod(item)
                                    },
                                    onLongClick = { mainViewModel.toggleVodFavorite(item) },
                                    onFocusChange = { focused ->
                                        if (focused) {
                                            mainViewModel.vodFocusIndex = index
                                            mainViewModel.focusedBackdrop.value = item.icon
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SeriesContent(mainViewModel: MainViewModel) {
    val series by mainViewModel.visibleSeries
    val allItems by mainViewModel.seriesItems
    val shownCount by mainViewModel.shownSeriesCount
    val categories by mainViewModel.shownSeriesCategories
    val categoryCounts by mainViewModel.seriesCategoryCounts
    val favCount by mainViewModel.seriesFavoriteCount
    val selectedCategory by mainViewModel.selectedSeriesCategory
    val contentState by mainViewModel.seriesState
    val favorites by mainViewModel.favorites

    val isTv = LocalIsTv.current
    // Scroll-Position aus dem ViewModel: der Bildschirm wird während Detailseite/Player verworfen.
    val gridState = rememberLazyGridState(mainViewModel.seriesScroll.first, mainViewModel.seriesScroll.second)
    DisposableEffect(gridState) {
        onDispose { mainViewModel.seriesScroll = gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset }
    }
    // Neue Sortierung: wieder oben beginnen.
    val sort by mainViewModel.seriesSort
    var shownSort by remember { mutableStateOf(sort) }
    LaunchedEffect(series) {
        if (sort != shownSort) {
            shownSort = sort
            gridState.scrollToItem(0)
        }
    }
    val gridFocusRequester = remember { FocusRequester() }
    val pendingFocus by mainViewModel.pendingSeriesFocus
    val targetIndex = mainViewModel.seriesFocusIndex.coerceIn(0, maxOf(0, series.lastIndex))

    // Pull-to-Refresh (Handy): sichtbar, bis der Katalog neu geladen ist.
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(contentState) {
        if (contentState !is ContentState.Loading) refreshing = false
    }

    LaunchedEffect(pendingFocus, series.size) {
        if (!pendingFocus || series.isEmpty()) return@LaunchedEffect
        // Nur scrollen, wenn das Ziel nicht ohnehin sichtbar ist (sonst springt die Ansicht).
        if (gridState.layoutInfo.visibleItemsInfo.none { it.index == targetIndex }) {
            gridState.scrollToItem(targetIndex)
        }
        if (!isTv) {
            mainViewModel.pendingSeriesFocus.value = false
            return@LaunchedEffect
        }
        repeat(10) {
            awaitFrame()
            if (runCatching { gridFocusRequester.requestFocus() }.isSuccess) {
                mainViewModel.pendingSeriesFocus.value = false
                return@LaunchedEffect
            }
        }
        mainViewModel.pendingSeriesFocus.value = false
    }

    val categoryEntries = buildList {
        add(CategoryEntry(null, "Alle", shownCount))
        add(CategoryEntry(MainViewModel.FAV_CATEGORY, "★ Favoriten", favCount))
        categories.forEach { (id, name) -> add(CategoryEntry(id, name, categoryCounts[id])) }
    }

    Column(modifier = Modifier.fillMaxSize().padding(start = 16.dp, end = 32.dp, top = 24.dp, bottom = 24.dp)) {
        CatalogTitle("Serien", sort) { mainViewModel.setSeriesSort(it) }

        if (!isTv && categories.isNotEmpty()) {
            PhoneCategoryPicker(
                entries = categoryEntries,
                selectedKey = selectedCategory,
                onSelect = mainViewModel::selectSeriesCategory
            )
            Spacer(Modifier.height(12.dp))
        }

        Row(modifier = Modifier.fillMaxSize()) {
            if (isTv && categories.isNotEmpty()) {
                CategoryColumn(
                    entries = categoryEntries,
                    selectedKey = selectedCategory,
                    onSelect = { category ->
                        mainViewModel.pendingSeriesFocus.value = false
                        mainViewModel.selectSeriesCategory(category)
                    }
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                PhoneRefreshable(
                    isRefreshing = refreshing,
                    onRefresh = { refreshing = true; mainViewModel.refreshSeries() }
                ) {
                    if (series.isEmpty()) {
                        when (val current = contentState) {
                            is ContentState.Error -> EmptyState(
                                icon = Icons.Filled.Info,
                                title = "Serien nicht verfügbar",
                                subtitle = current.message,
                                action = { TvButton(text = "Erneut versuchen", onClick = { mainViewModel.refreshSeries() }) }
                            )
                            ContentState.Ready -> EmptyState(
                                icon = Icons.Filled.Info,
                                title = "Keine Serien",
                                subtitle = if (allItems.isEmpty()) "Der Anbieter stellt keine Serien bereit." else "In dieser Kategorie gibt es keine Treffer."
                            )
                            // Platzhalter im selben Raster wie die PosterCards (gleiche Abstände).
                            else -> PosterGridPlaceholder()
                        }
                    } else {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Adaptive(minSize = 150.dp),
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            itemsIndexed(series, key = { _, item -> item.id }) { index, item ->
                                PosterCard(
                                    title = item.name,
                                    icon = item.cover,
                                    isFavorite = mainViewModel.seriesFavKey(item) in favorites,
                                    modifier = if (index == targetIndex) {
                                        Modifier.focusRequester(gridFocusRequester)
                                    } else Modifier,
                                    onClick = {
                                        mainViewModel.seriesFocusIndex = index
                                        mainViewModel.openSeries(item)
                                    },
                                    onLongClick = { mainViewModel.toggleSeriesFavorite(item) },
                                    onFocusChange = { focused ->
                                        if (focused) {
                                            mainViewModel.seriesFocusIndex = index
                                            mainViewModel.focusedBackdrop.value = item.cover
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Lade-Platzhalter mit denselben Abständen wie das Poster-Raster (kein Layoutsprung). */
@Composable
private fun PosterGridPlaceholder() {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 150.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        items(10) {
            Box(
                modifier = Modifier
                    .padding(16.dp)
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(8.dp))
            ) {
                LoadingPlaceholder()
            }
        }
    }
}

/**
 * Logo/Poster mit Initiale als Ersatz — auch wenn das Bild nicht lädt (tote Logo-Links sind in
 * Playlists häufig); sonst bliebe eine leere Kachel stehen.
 */
@Composable
internal fun ImageOrInitial(
    model: String?,
    name: String,
    textStyle: TextStyle,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit
) {
    var failed by remember(model) { mutableStateOf(false) }
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        if (model == null || failed) {
            Text(
                text = name.trim().take(1).uppercase(),
                style = textStyle,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
            )
        } else {
            AsyncImage(
                model = model,
                contentDescription = null,
                contentScale = contentScale,
                onError = { failed = true },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
private fun SearchSectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)
    )
}

@Composable
private fun PosterCard(
    title: String,
    icon: String?,
    isFavorite: Boolean,
    modifier: Modifier = Modifier,
    isWatched: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onFocusChange: ((Boolean) -> Unit)? = null
) {
    Column(
        modifier = modifier
            .tvFocusFrame(
                onClick = onClick,
                onLongClick = onLongClick,
                focusedScale = 1.05f,
                restColor = Color.Transparent,
                onFocusChange = onFocusChange,
                focusRoom = 10.dp
            )
            .padding(6.dp)
    ) {
        Box {
            ImageOrInitial(
                model = icon,
                name = title,
                contentScale = ContentScale.Crop,
                textStyle = MaterialTheme.typography.headlineLarge,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            )
            if (isFavorite) {
                Icon(
                    imageVector = Icons.Filled.Star,
                    contentDescription = "Favorit",
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp)
                )
            }
            if (isWatched) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = "Gesehen",
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .size(22.dp)
                        .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(11.dp))
                        .padding(3.dp)
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = title,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

private fun programmeHitKey(hit: ProgrammeHit) = "p" + hit.programme.channelId + "@" + hit.programme.startMs

/** Sendung als Suchtreffer: Titel, Zeit und Sender. */
@Composable
private fun ProgrammeRow(
    hit: ProgrammeHit,
    now: Long,
    hasReminder: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val programme = hit.programme
    val running = programme.startMs <= now
    Row(
        modifier = modifier
            .fillMaxWidth()
            .tvFocusFrame(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ImageOrInitial(
            model = hit.channel.logo,
            name = hit.channel.name,
            textStyle = MaterialTheme.typography.titleLarge,
            modifier = Modifier.size(40.dp).clip(RoundedCornerShape(6.dp))
        )
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = programme.title,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = (if (running) "Läuft jetzt · " else "") + "${programmeTimeLabel(programme, now)} · ${hit.channel.name}",
                color = if (running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall
            )
        }
        if (hasReminder) {
            Icon(
                imageVector = Icons.Filled.Notifications,
                contentDescription = "Erinnerung gesetzt",
                tint = MaterialTheme.colorScheme.tertiary
            )
        }
    }
}

@Composable
internal fun ChannelRow(
    channel: Channel,
    isFavorite: Boolean,
    epg: EpgNowNext,
    modifier: Modifier = Modifier,
    showGroup: Boolean = false,
    isCurrent: Boolean = false,
    number: Int? = null,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMore: (() -> Unit)? = null,
    onFocusChange: ((Boolean) -> Unit)? = null
) {
    val fg = MaterialTheme.colorScheme.onSurface

    Row(
        modifier = modifier
            .fillMaxWidth()
            .tvFocusFrame(
                onClick = onClick,
                onLongClick = onLongClick,
                onFocusChange = onFocusChange,
                isSelected = isCurrent
            )
            .padding(start = 16.dp, end = if (onMore != null && !LocalIsTv.current) 4.dp else 16.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Feste Logo-Spalte (Initiale als Platzhalter), damit die Namen bündig untereinander stehen.
        ImageOrInitial(
            model = channel.logo,
            name = channel.name,
            textStyle = MaterialTheme.typography.titleLarge,
            modifier = Modifier.size(40.dp).clip(RoundedCornerShape(6.dp))
        )
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Feste Sendernummer (für die Direktwahl per Zifferntasten im Player).
                if (number != null) {
                    Text(
                        text = number.toString(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(end = 8.dp)
                    )
                }
                if (isCurrent) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = "Aktueller Sender",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    text = channel.name,
                    color = if (isCurrent) MaterialTheme.colorScheme.primary else fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (showGroup && channel.group != null) {
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = channel.group,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        // Begrenzt statt gewichtet: sonst bekommt die Gruppe genauso viel Platz wie der Name.
                        modifier = Modifier.alpha(0.6f).widthIn(max = 140.dp)
                    )
                }
            }
            if (epg.now != null) {
                Text(
                    text = buildString {
                        append("Jetzt: ${epg.now}")
                        if (epg.next != null) append("  ·  Gleich: ${epg.next}")
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall
                )
                val progress = epg.progress
                if (progress != null) {
                    Spacer(Modifier.height(4.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress)
                                .height(3.dp)
                                .background(MaterialTheme.colorScheme.primary)
                        )
                    }
                }
            }
        }
        if (isFavorite) {
            Icon(
                imageVector = Icons.Filled.Star,
                contentDescription = "Favorit",
                tint = MaterialTheme.colorScheme.tertiary
            )
        }
        // Handy: Sender-Aktionen auch ohne Langdruck erreichbar.
        if (onMore != null && !LocalIsTv.current) {
            IconButton(onClick = onMore) {
                Icon(
                    imageVector = Icons.Filled.MoreVert,
                    contentDescription = "Sender-Aktionen",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun MediaRow(
    title: String,
    subtitle: String?,
    icon: String?,
    showResume: Boolean,
    onClick: () -> Unit
) {
    val fg = MaterialTheme.colorScheme.onSurface

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusFrame(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            AsyncImage(
                model = icon,
                contentDescription = null,
                modifier = Modifier.size(48.dp).clip(RoundedCornerShape(6.dp))
            )
            Spacer(Modifier.width(16.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium
            )
            val sub = buildString {
                if (subtitle != null) append(subtitle)
                if (showResume) {
                    if (isNotEmpty()) append("  ·  ")
                    append("▶ Weiterschauen")
                }
            }
            if (sub.isNotEmpty()) {
                Text(
                    text = sub,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
internal fun GroupChip(
    label: String,
    selected: Boolean,
    iconRes: Int? = null,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .tvFocusFrame(
                onClick = onClick,
                shape = RoundedCornerShape(20.dp),
                restColor = MaterialTheme.colorScheme.surfaceVariant,
                isSelected = selected
            )
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        if (selected) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp).padding(end = 8.dp)
            )
        } else if (iconRes != null) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = label,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            style = MaterialTheme.typography.labelLarge
        )
    }
}

@Composable
fun TvButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.primary,
    contentColor: Color = MaterialTheme.colorScheme.onPrimary,
    borderColor: Color = Color.Transparent,
    shape: Shape = RoundedCornerShape(12.dp),
    icon: ImageVector? = null,
    iconTint: Color = contentColor
) {
    Row(
        modifier = modifier
            .tvFocusFrame(
                onClick = onClick,
                restColor = containerColor,
                shape = shape,
                unfocusedBorderColor = borderColor,
                unfocusedBorderWidth = if (borderColor != Color.Transparent) 1.5.dp else 0.dp
            )
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        if (icon != null) {
            Icon(imageVector = icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = text,
            color = contentColor,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
    }
}
