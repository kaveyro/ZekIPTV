package com.zekikoese

import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Aus den Stream-URLs einer M3U erkannter und beim Anbieter bestätigter Xtream-Zugang. */
data class XtreamSuggestion(
    val playlistUrl: String,
    val account: XtreamAccount,
    val info: XtreamAccountInfo,
    val output: String
)

sealed interface PlaylistUiState {
    data object Idle : PlaylistUiState
    data object Loading : PlaylistUiState
    data object Success : PlaylistUiState
    data class Error(val message: String) : PlaylistUiState
}

/** Ziel-Bereiche der linken Navigations-Rail. */
enum class NavDestination { SEARCH, HOME, LIVE, GUIDE, MOVIES, SERIES, SETTINGS }

/**
 * "Jetzt läuft"-Info eines Senders: aktueller/nächster Titel + Fortschritt (0..1), dazu die
 * Zeiten für die Info-Leiste im Player (Beginn/Ende der laufenden, Beginn der nächsten Sendung).
 */
data class EpgNowNext(
    val now: String?,
    val next: String?,
    val progress: Float?,
    val nowStartMs: Long? = null,
    val nowStopMs: Long? = null,
    val nextStartMs: Long? = null
)

/** Eintrag der "Weiter schauen"-Reihe auf dem Home-Bildschirm. */
data class ContinueWatchingItem(
    val key: String,
    val url: String,
    val title: String,
    val poster: String?,
    val positionMs: Long,
    val durationMs: Long,
    val seriesId: Int? = null,
    val category: String? = null
) {
    /** Noch nicht angefangen: die nächste Folge einer Serie. */
    val isUpNext: Boolean get() = positionMs <= 10_000

    /** Fortschritt 0..1, sofern die Gesamtdauer bekannt ist. */
    val progress: Float? get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else null
}

/** Treffer der globalen Suche; [query] = Suchbegriff, für den sie gelten. */
data class SearchHits(
    val query: String = "",
    val channels: List<Channel> = emptyList(),
    val vod: List<VodItem> = emptyList(),
    val series: List<SeriesItem> = emptyList(),
    val programmes: List<ProgrammeHit> = emptyList()
)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val repository = PlaylistRepository(app.applicationContext)

    // Alle geladenen Kanäle (Quelle für Filterung).
    private val allChannels = mutableStateOf<List<Channel>>(emptyList())

    val url = mutableStateOf("")
    val uiState = mutableStateOf<PlaylistUiState>(PlaylistUiState.Idle)
    val selectedChannel = mutableStateOf<Channel?>(null)
    val favorites = mutableStateOf<Set<String>>(emptySet())

    // Navigation (linke Rail)
    val currentDestination = mutableStateOf(NavDestination.HOME)

    // Einstellungen
    val playlists = mutableStateOf<List<PlaylistEntry>>(emptyList())
    val themeMode = mutableStateOf("dark") // dark | light | system
    val uiModeOverride = mutableStateOf("auto") // auto | tv | phone (Bedienoberfläche)
    val epgSources = mutableStateOf<Set<String>>(emptySet())
    val epgInfo = mutableStateOf("")
    val epgLoading = mutableStateOf(false)
    val epgUpdatedAt = mutableStateOf<Long?>(null) // Zeitpunkt des aktuellen EPG-Stands
    val autoplayLast = mutableStateOf(false)
    val resizeMode = mutableStateOf("fit") // fit | zoom | fill (Bildformat im Player)
    val autoFrameRate = mutableStateOf(false) // TV: Bildwiederholrate an das Video anpassen
    val timeshift = mutableStateOf(false) // Live-TV pausieren/zurückspulen (lokale Aufnahme)
    val dpadZap = mutableStateOf(false) // TV: HOCH/RUNTER im Player schaltet um
    val vodSort = mutableStateOf(CatalogSort.PROVIDER)
    val seriesSort = mutableStateOf(CatalogSort.PROVIDER)

    // Jugendschutz: PIN schützt ausgeblendete Kategorien und den Backup-Import.
    val parentalPin = mutableStateOf("")
    val parentalUnlocked = mutableStateOf(false) // gilt nur in den Einstellungen, höchstens 10 min
    private var unlockedAt = 0L
    val parentalLocked: Boolean get() = parentalPin.value.isNotEmpty() && !parentalUnlocked.value

    // Xtream (Filme/Serien) — verfügbar, wenn die Playlist-URL eine get.php-URL ist oder ein
    // aus den Streams erkannter Zugang mit der M3U verknüpft wurde.
    val xtreamAvailable = mutableStateOf(false)
    private var xtream: XtreamApi? = null
    val xtreamAccount = mutableStateOf<XtreamAccount?>(null)
    val xtreamLinked = mutableStateOf(false) // true = verknüpft (M3U bleibt), false = get.php
    private val xtreamLinks = mutableStateOf<Map<String, XtreamAccount>>(emptyMap())
    private val xtreamDismissed = mutableStateOf<Set<String>>(emptySet())
    val xtreamSuggestion = mutableStateOf<XtreamSuggestion?>(null)
    val xtreamSuggestionDialog = mutableStateOf(false) // Hinweis-Dialog einmal pro Erkennung
    private var suggestionJob: Job? = null

    // Android 17+: Zugriff auf Geräte im Heimnetz (lokale Playlists/Streams) braucht eine
    // Laufzeit-Berechtigung. MainActivity fragt sie an, sobald dieser State true wird.
    val localNetworkPermissionRequest = mutableStateOf(false)
    val localNetworkDenied = mutableStateOf(false)

    // App-Updates aus GitHub-Releases (Sideload-App ohne Play Store).
    val availableUpdate = mutableStateOf<AppRelease?>(null)
    val updateDialog = mutableStateOf(false)
    val updateStatus = mutableStateOf("")
    val updateInProgress = mutableStateOf(false)
    private var updateJob: Job? = null
    private var afterLocalNetworkPermission: (() -> Unit)? = null
    // Kataloge in der gewählten Sortierung; die Reihenfolge des Anbieters bleibt separat erhalten.
    val vodItems = mutableStateOf<List<VodItem>>(emptyList())
    private var vodCatalog: List<VodItem> = emptyList()
    private var seriesCatalog: List<SeriesItem> = emptyList()
    private var vodLoadedAt = 0L
    private var seriesLoadedAt = 0L
    val vodCategories = mutableStateOf<Map<String, String>>(emptyMap())
    val selectedVodCategory = mutableStateOf<String?>(null)
    val seriesItems = mutableStateOf<List<SeriesItem>>(emptyList())
    val seriesCategories = mutableStateOf<Map<String, String>>(emptyMap())
    val selectedSeriesCategory = mutableStateOf<String?>(null)
    val selectedSeries = mutableStateOf<SeriesItem?>(null)
    val seriesEpisodes = mutableStateOf<List<SeriesEpisode>>(emptyList())
    // Ladezustände der Anbieter-Kataloge — getrennt, damit ein Fehler nicht im falschen Bereich erscheint.
    val vodState = mutableStateOf<ContentState>(ContentState.Idle)
    val seriesState = mutableStateOf<ContentState>(ContentState.Idle)
    val episodesState = mutableStateOf<ContentState>(ContentState.Idle)

    // Kurze Rückmeldungen (Snackbar), z. B. nach dem Umschalten eines Favoriten.
    val message = mutableStateOf<UiMessage?>(null)

    // Dialog "Playlist hinzufügen" — auch aus den Leerzuständen von Home/Live-TV erreichbar.
    val showPlaylistDialog = mutableStateOf(false)
    val playlistDialogXtream = mutableStateOf(false) // Dialog im Xtream-Login-Modus öffnen

    // true, sobald gespeicherte Playlists/Sender geladen sind. Vorher ist "keine Sender" kein
    // echter Leerzustand — sonst blitzt kurz "Playlist hinzufügen" auf und zieht den TV-Fokus.
    val startupDone = mutableStateOf(false)

    // Erststart-Assistent ohne Playlist: "Einstellungen öffnen" blendet ihn bis zum Neustart aus.
    val welcomeDismissed = mutableStateOf(false)

    // TV-Guide: true, sobald EPG-Daten vorliegen; Fokus beim Betreten auf die laufende Sendung.
    val epgAvailable = mutableStateOf(false)
    val pendingGuideFocus = mutableStateOf(false)

    // Xtream-Konto (Ablaufdatum, Verbindungen) und Catch-up-Archiv (Stream-ID -> Tage).
    val accountInfo = mutableStateOf<XtreamAccountInfo?>(null)
    val accountInfoError = mutableStateOf("")
    private val archiveDays = mutableStateOf<Map<String, Int>>(emptyMap())
    private var archiveJob: Job? = null

    // VOD-Detail-Seite
    val selectedVod = mutableStateOf<VodItem?>(null)
    val vodInfo = mutableStateOf<VodInfo?>(null)
    val vodInfoState = mutableStateOf<ContentState>(ContentState.Idle)

    // Programmführer (Tagesprogramm eines Senders)
    val epgChannel = mutableStateOf<Channel?>(null)

    // Sender-Rücksprung ("letzter Sender")
    private var previousChannel: Channel? = null

    // Liste, aus der die Wiedergabe gestartet wurde (Live-Kategorie, Favoriten, Overlay …) —
    // darin wird gezappt, unabhängig davon, welche Kategorie im Live-Bereich gewählt ist.
    private var zapList: List<Channel> = emptyList()

    // Wiedergabe (VOD/Episoden; Live läuft über selectedChannel)
    val playingMedia = mutableStateOf<PlayingMedia?>(null)
    val resumePositions = mutableStateOf<Map<String, Long>>(emptyMap())

    val watched = mutableStateOf<Set<String>>(emptySet()) // gesehene Filme/Episoden (Schlüssel)

    // Serie der laufenden Episode — für „Nächste Folge“.
    private data class SeriesRef(val id: Int, val name: String, val cover: String?, val category: String?)
    private var queueSeries: SeriesRef? = null
    private val episodeQueue = mutableStateOf<List<SeriesEpisode>>(emptyList())

    // Home: zuletzt gesehene Sender (Schlüssel, neueste zuerst) + Metadaten angefangener Streams
    private val recentChannelKeys = mutableStateOf<List<String>>(emptyList())
    private val watchMeta = mutableStateOf<Map<String, WatchMeta>>(emptyMap())
    val sleepTimerMinutes = mutableStateOf<Int?>(null)
    private var sleepJob: Job? = null
    val sleepWarningSeconds = mutableStateOf<Int?>(null) // letzte Minute vor dem Abschalten

    // Erinnerungen an kommende Sendungen; fällig = Hinweis in der App anzeigen.
    val reminders = mutableStateOf<List<Reminder>>(emptyList())
    val dueReminder = mutableStateOf<Reminder?>(null)
    val notificationPermissionRequest = mutableStateOf(false)
    private var pendingChannelKey: String? = null // aus einer Benachrichtigung, bis die Sender geladen sind

    // Laufende Ladevorgänge — verhindern parallele Doppel-Downloads.
    private var playlistJob: Job? = null
    private var accountJob: Job? = null
    private var epgJob: Job? = null
    private var vodJob: Job? = null
    private var seriesJob: Job? = null

    // EPG: EPG-Kanal-ID (kleingeschrieben) -> Sendungen; Namens-Fallback über epgNameToId.
    private var epgData: Map<String, List<EpgProgramme>> = emptyMap()
    private var epgNameToId: Map<String, String> = emptyMap()
    private val epgVersion = mutableStateOf(0) // steigt mit jedem neuen Stand (für die Suche)

    // Abgleich mit dem Stand, den der RefreshWorker im Hintergrund schreibt (siehe refreshStale).
    private var channelsSavedAt = 0L
    private var epgAttemptAt = 0L
    private var initialLoadDone = false
    private var staleJob: Job? = null

    // Kanal -> aufgelöste EPG-ID (null = kein EPG). Erspart die Namens-Normalisierung bei jeder
    // Recomposition; wird bei jedem neuen EPG-Stand geleert. Nur auf dem Main-Thread genutzt.
    private val epgIdCache = HashMap<Channel, String?>()

    // Minuten-Ticker: UI liest diesen State, damit "Jetzt läuft"/Fortschritt aktuell bleibt.
    val epgTick = mutableStateOf(0L)

    // Filter-Zustände
    val searchQuery = mutableStateOf("")
    val selectedGroup = mutableStateOf<String?>(null) // null = "Alle"

    // Ausgeblendete Live-Kategorien (Einstellungen) — erscheinen weder im Filter noch in "Alle"/Suche.
    val hiddenGroups = mutableStateOf<Set<String>>(emptySet())
    // Ausgeblendete Film-/Serien-Kategorien aller Anbieter ("host|ID") — dieselbe Nummer bedeutet
    // bei jedem Anbieter etwas anderes. Darunter nur die des aktiven Anbieters (IDs).
    private val hiddenVodStored = mutableStateOf<Set<String>>(emptySet())
    private val hiddenSeriesStored = mutableStateOf<Set<String>>(emptySet())
    val hiddenVodCategories: State<Set<String>> = derivedStateOf { currentCategories(hiddenVodStored.value) }
    val hiddenSeriesCategories: State<Set<String>> = derivedStateOf { currentCategories(hiddenSeriesStored.value) }

    private fun categoryPrefix(): String = xtreamAccount.value?.let { providerHost(it.baseUrl) }.orEmpty() + "|"

    private fun currentCategories(stored: Set<String>): Set<String> {
        val prefix = categoryPrefix()
        // Einträge ohne Anbieter stammen aus älteren Versionen (Umstellung läuft beim Start).
        return stored.mapNotNullTo(HashSet()) {
            if (it.startsWith(prefix)) it.removePrefix(prefix) else it.takeIf { id -> '|' !in id }
        }
    }

    // Suchverlauf (letzte Suchbegriffe, neueste zuerst).
    val searchHistory = mutableStateOf<List<String>>(emptyList())

    // Gruppenfilter des Senderlisten-Overlays im Player — überlebt Schließen/Öffnen des Overlays.
    val playerOverlayGroup = mutableStateOf<String?>(null)

    // Fokus-Index, damit nach Rückkehr aus dem Player der zuletzt gewählte Kanal fokussiert bleibt.
    var lastFocusedIndex: Int = 0

    // Nur wenn true stellt MainScreen den Listen-Fokus her (Erstladung / Rückkehr aus dem Player).
    val pendingListFocus = mutableStateOf(false)

    // Fokus-Wiederherstellung der Poster-Grids (Filme/Serien) und der Home-Reihen.
    var vodFocusIndex: Int = 0
    var seriesFocusIndex: Int = 0
    val pendingVodFocus = mutableStateOf(false)
    val pendingSeriesFocus = mutableStateOf(false)
    val pendingHomeFocus = mutableStateOf(true) // App-Start: Fokus auf den Inhalt statt auf die Rail

    // Scroll-Positionen (Index, Offset) — der Hauptbildschirm wird während Detailseite/Player
    // verworfen; ohne diese Werte stünden Raster und Suche danach wieder ganz oben.
    var vodScroll: Pair<Int, Int> = 0 to 0
    var seriesScroll: Pair<Int, Int> = 0 to 0
    var searchScroll: Triple<String, Int, Int> = Triple("", 0, 0) // (Suchbegriff, Index, Offset)

    // Suche: zuletzt geöffneter Treffer (Key) — nach Detailseite/Player wieder fokussieren (TV).
    var searchFocusKey: String? = null
    val searchProgrammesExpanded = mutableStateOf("") // Suchbegriff, zu dem alle Sendungen gezeigt werden
    val pendingSearchFocus = mutableStateOf(false)

    // Immersiver Hintergrund: URL des aktuell fokussierten Elements (Logo/Poster).
    val focusedBackdrop = mutableStateOf<String?>(null)

    /** Gruppen für die Kategorie-Auswahl: "★ Favoriten" (falls vorhanden) + group-title-Werte. */
    val groups: State<List<String>> = derivedStateOf {
        buildList {
            // Nur zeigen, wenn es LIVE-Favoriten gibt — der Favoriten-Speicher enthält auch
            // Film-/Serien-Favoriten, und eine leere Pseudogruppe leert sonst die Senderliste.
            if (favoriteChannels.value.isNotEmpty()) add(FAVORITES_GROUP)
            addAll(
                allChannels.value.mapNotNull { it.group }.distinct().sorted()
                    .filter { it !in hiddenGroups.value }
            )
        }
    }

    /** Alle Gruppen der Playlist (inkl. ausgeblendeter) — für die Verwaltung in den Einstellungen. */
    val allGroups: State<List<String>> = derivedStateOf {
        allChannels.value.mapNotNull { it.group }.distinct().sorted()
    }

    /** Senderanzahl je Gruppe (für die Kategorie-Spalte), inkl. Favoriten-Pseudogruppe. */
    val groupCounts: State<Map<String, Int>> = derivedStateOf {
        buildMap<String, Int> {
            allChannels.value.forEach { channel ->
                channel.group?.let { put(it, (get(it) ?: 0) + 1) }
            }
            put(FAVORITES_GROUP, favoriteChannels.value.size)
        }
    }

    /** Anzahl der Sender unter "Alle" (ausgeblendete Kategorien nicht mitgezählt). */
    val unhiddenChannelCount: State<Int> = derivedStateOf {
        allChannels.value.count { it.group == null || it.group !in hiddenGroups.value }
    }

    /** Kanäle der gewählten Gruppe. */
    val visibleChannels: State<List<Channel>> = derivedStateOf { channelsForGroup(selectedGroup.value) }

    /** Feste Sendernummern (für Info-Leiste und Direktwahl), siehe [channelNumberIndex]. */
    private val channelNumbers: State<Map<String, Int>> = derivedStateOf {
        channelNumberIndex(channelsForGroup(null))
    }

    private val channelsByNumber: State<Map<Int, Channel>> = derivedStateOf {
        val numbers = channelNumbers.value
        buildMap {
            channelsForGroup(null).forEach { channel ->
                numbers[channel.url]?.let { if (it !in this) put(it, channel) }
            }
        }
    }

    fun channelNumberOf(channel: Channel): Int? = channelNumbers.value[channel.url]

    /** Zuletzt gesehener Sender — wird in der Live-Liste markiert. */
    val lastWatchedKey: State<String?> = derivedStateOf { recentChannelKeys.value.firstOrNull() }

    /** Nach Kategorie gefilterte Filme (FAV_CATEGORY = nur Favoriten). */
    val visibleVod: State<List<VodItem>> = derivedStateOf {
        val category = selectedVodCategory.value
        val hidden = hiddenVodCategories.value
        val locked = parentalPin.value.isNotEmpty()
        val favs = favorites.value
        vodItems.value.filter { item ->
            when (category) {
                null -> item.categoryId == null || item.categoryId !in hidden
                // Mit Jugendschutz-PIN bleiben auch Favoriten ausgeblendeter Kategorien verborgen.
                FAV_CATEGORY -> vodFavKey(item) in favs && !(locked && item.categoryId in hidden)
                else -> item.categoryId == category
            }
        }
    }

    /** Nach Kategorie gefilterte Serien (FAV_CATEGORY = nur Favoriten). */
    val visibleSeries: State<List<SeriesItem>> = derivedStateOf {
        val category = selectedSeriesCategory.value
        val hidden = hiddenSeriesCategories.value
        val locked = parentalPin.value.isNotEmpty()
        val favs = favorites.value
        seriesItems.value.filter { item ->
            when (category) {
                null -> item.categoryId == null || item.categoryId !in hidden
                FAV_CATEGORY -> seriesFavKey(item) in favs && !(locked && item.categoryId in hidden)
                else -> item.categoryId == category
            }
        }
    }

    /** Film-Kategorien ohne die ausgeblendeten (für Kategorie-Spalte und Auswahl). */
    val shownVodCategories: State<Map<String, String>> = derivedStateOf {
        vodCategories.value.filterKeys { it !in hiddenVodCategories.value }
    }

    /** Serien-Kategorien ohne die ausgeblendeten. */
    val shownSeriesCategories: State<Map<String, String>> = derivedStateOf {
        seriesCategories.value.filterKeys { it !in hiddenSeriesCategories.value }
    }

    /** Anzahl der Filme unter „Alle“ (ohne ausgeblendete Kategorien). */
    val shownVodCount: State<Int> = derivedStateOf {
        vodItems.value.count { it.categoryId == null || it.categoryId !in hiddenVodCategories.value }
    }

    /** Anzahl der Serien unter „Alle“ (ohne ausgeblendete Kategorien). */
    val shownSeriesCount: State<Int> = derivedStateOf {
        seriesItems.value.count { it.categoryId == null || it.categoryId !in hiddenSeriesCategories.value }
    }

    /** Titelanzahl je Film-Kategorie (für die Kategorie-Spalte). */
    val vodCategoryCounts: State<Map<String, Int>> = derivedStateOf {
        vodItems.value.mapNotNull { it.categoryId }.groupingBy { it }.eachCount()
    }

    /** Titelanzahl je Serien-Kategorie (für die Kategorie-Spalte). */
    val seriesCategoryCounts: State<Map<String, Int>> = derivedStateOf {
        seriesItems.value.mapNotNull { it.categoryId }.groupingBy { it }.eachCount()
    }

    /** Anzahl favorisierter Filme (für die ★-Kategorie). */
    val vodFavoriteCount: State<Int> = derivedStateOf {
        val hidden = if (parentalPin.value.isNotEmpty()) hiddenVodCategories.value else emptySet()
        val favs = favorites.value
        vodItems.value.count { vodFavKey(it) in favs && it.categoryId !in hidden }
    }

    /** Anzahl favorisierter Serien (für die ★-Kategorie). */
    val seriesFavoriteCount: State<Int> = derivedStateOf {
        val hidden = if (parentalPin.value.isNotEmpty()) hiddenSeriesCategories.value else emptySet()
        val favs = favorites.value
        seriesItems.value.count { seriesFavKey(it) in favs && it.categoryId !in hidden }
    }

    // ---------- Home-Reihen ----------

    /** Zuletzt gesehene Sender (gegen die geladene Playlist aufgelöst). */
    val recentChannels: State<List<Channel>> = derivedStateOf {
        val keys = recentChannelKeys.value
        val wanted = keys.toHashSet()
        val byKey = allChannels.value.filter { it.key in wanted }.associateBy { it.key }
        keys.mapNotNull { byKey[it] }.filterNot(::hiddenByParental)
    }

    /** Favorisierte Sender (Home-Reihe und ★-Gruppe; VOD/Serien-Favoriten laufen über die Tabs). */
    val favoriteChannels: State<List<Channel>> = derivedStateOf {
        val favs = favorites.value
        allChannels.value.filter { it.key in favs }.distinctBy { it.key }.filterNot(::hiddenByParental)
    }

    /**
     * Mit Jugendschutz-PIN erscheinen Sender ausgeblendeter Kategorien auch nicht auf Home und
     * unter den Favoriten.
     */
    private fun hiddenByParental(channel: Channel): Boolean =
        parentalPin.value.isNotEmpty() && channel.group != null && channel.group in hiddenGroups.value

    /** Angefangene Filme/Episoden und nächste Folgen (mit PIN ohne die gesperrter Kategorien). */
    val continueWatching: State<List<ContinueWatchingItem>> = derivedStateOf {
        val locked = parentalPin.value.isNotEmpty()
        val hiddenVod = hiddenVodStored.value
        val hiddenSeries = hiddenSeriesStored.value
        continueWatchingItems(watchMeta.value, resumePositions.value) { key, meta ->
            locked && isWatchHidden(key, meta, hiddenVod, hiddenSeries)
        }
    }

    /** Kategorie eines Titels samt Anbieter, wie sie in „Weiter schauen“ gespeichert wird. */
    private fun scopedCategory(id: String?): String = categoryPrefix() + id.orEmpty()

    /** Kategorien älterer „Weiter schauen“-Einträge aus dem gespeicherten Katalog nachtragen. */
    private fun fillWatchCategories() {
        val catalog = catalogKey() ?: return
        val host = providerHost(xtreamAccount.value?.baseUrl ?: return)
        viewModelScope.launch { repository.fillWatchCategories(catalog, host) }
    }

    /** Beginnt einen Titel aus „Weiter schauen“ von vorn. */
    fun restartWatching(item: ContinueWatchingItem) {
        saveResume(item.key, 0)
        playContinueWatching(item)
    }

    /** Entfernt einen Titel (bei Serien alle Folgen) aus „Weiter schauen“, samt Position. */
    fun removeWatching(item: ContinueWatchingItem) {
        dropWatching(item)
        showMessage("„${item.title}“ aus „Weiter schauen“ entfernt")
    }

    private fun dropWatching(item: ContinueWatchingItem) {
        val group = watchGroup(item.key, item.seriesId)
        val keys = watchMeta.value.filter { (key, meta) -> watchGroup(key, meta.seriesId) == group }.keys + item.key
        watchMeta.value = watchMeta.value - keys
        resumePositions.value = resumePositions.value - keys
        pendingHomeFocus.value = true // die fokussierte Karte ist weg
        viewModelScope.launch { repository.removeWatching(keys) }
    }

    /** Hakt einen Titel aus „Weiter schauen“ ab; bei Serien rückt die nächste Folge nach. */
    fun finishWatching(item: ContinueWatchingItem) {
        dropWatching(item)
        showMessage("Als gesehen markiert")
        viewModelScope.launch {
            repository.setWatched(item.key, true)
            val api = xtream ?: return@launch
            val series = seriesOf(item, api) ?: return@launch
            val episodes = onIo { api.getSeriesEpisodes(series.id) }.getOrNull() ?: return@launch
            val index = episodes.indexOfFirst { api.episodeKey(it.id) == item.key }
            if (index >= 0) episodes.getOrNull(index + 1)?.let { offerEpisode(api, series, it) }
        }
    }

    /** Serie eines „Weiter schauen“-Eintrags; null bei Filmen und Titeln eines anderen Anbieters. */
    private fun seriesOf(item: ContinueWatchingItem, api: XtreamApi): SeriesRef? {
        val seriesId = item.seriesId ?: return null
        if (item.key != api.episodeKey(item.key.substringAfterLast('/'))) return null
        val name = seriesCatalog.firstOrNull { it.id == seriesId }?.name ?: item.title.replace(EPISODE_SUFFIX, "")
        return SeriesRef(seriesId, name, item.poster, item.category)
    }

    /** Nimmt die nächste Folge in „Weiter schauen“ auf. */
    private suspend fun offerEpisode(api: XtreamApi, series: SeriesRef, episode: SeriesEpisode) {
        repository.saveWatchMeta(
            api.episodeKey(episode.id), api.episodeStreamUrl(episode), episodeTitle(series, episode),
            series.cover, series.id, series.category, upNext = true
        )
    }

    private fun episodeTitle(series: SeriesRef, episode: SeriesEpisode): String =
        "${series.name} ${episodeCode(episode)} – ${episode.title}"

    /** Startet einen angefangenen Titel erneut — der Player setzt über resumeFor() automatisch fort. */
    fun playContinueWatching(item: ContinueWatchingItem) {
        val api = xtream
        val streamUrl = api?.currentUrl(item.key, item.url) ?: item.url
        playingMedia.value = PlayingMedia(streamUrl, item.title, isLive = false, key = item.key)
        // Rückt in der Reihe nach vorn.
        viewModelScope.launch {
            repository.saveWatchMeta(item.key, streamUrl, item.title, item.poster, item.seriesId, item.category)
        }
        // Folgen der Serie nachladen, damit am Ende die nächste angeboten werden kann.
        episodeQueue.value = emptyList()
        if (api == null) return
        val series = seriesOf(item, api) ?: return
        queueSeries = series
        viewModelScope.launch {
            val episodes = onIo { api.getSeriesEpisodes(series.id) }.getOrNull() ?: return@launch
            if (queueSeries === series && playingMedia.value?.key == item.key) episodeQueue.value = episodes
        }
    }

    /** Folge nach der laufenden Episode; null bei Filmen, am Serienende oder solange unbekannt. */
    val upNext: State<SeriesEpisode?> = derivedStateOf { playingMedia.value?.let { episodeAfter(it.key) } }

    private fun episodeAfter(key: String): SeriesEpisode? {
        val api = xtream ?: return null
        val queue = episodeQueue.value
        val index = queue.indexOfFirst { api.episodeKey(it.id) == key }
        return if (index < 0) null else queue.getOrNull(index + 1)
    }

    fun playNextEpisode() {
        val next = upNext.value ?: return
        startEpisode(queueSeries ?: return, next)
    }

    // ---------- Globale Suche (über Live + Filme + Serien, ignoriert Kategorien) ----------

    /**
     * Treffer, sortiert nach Nähe zum Suchbegriff. Berechnet wird abseits des Main-Threads und
     * erst nach einer kurzen Tipp-Pause — sonst ruckelt die Eingabe bei großen Katalogen.
     */
    val searchHits = mutableStateOf(SearchHits())

    private data class SearchInput(
        val query: String,
        val channels: List<Channel>,
        val hiddenGroups: Set<String>,
        val vod: List<VodItem>,
        val hiddenVod: Set<String>,
        val series: List<SeriesItem>,
        val hiddenSeries: Set<String>,
        val epgVersion: Int
    )

    private suspend fun observeSearch() {
        // Zuordnung Sender -> Programm: nur neu aufbauen, wenn sich Sender oder EPG ändern.
        var guide = emptyList<Pair<Channel, String>>()
        var guideFor: Any? = null
        snapshotFlow {
            SearchInput(
                searchQuery.value.trim(), allChannels.value, hiddenGroups.value,
                vodItems.value, hiddenVodCategories.value, seriesItems.value, hiddenSeriesCategories.value,
                epgVersion.value
            )
        }.collectLatest { input ->
            if (input.query.isEmpty()) {
                searchHits.value = SearchHits()
                return@collectLatest
            }
            delay(SEARCH_DEBOUNCE_MS)
            val programmes = epgData
            val names = epgNameToId
            val guideSource = Triple(input.channels, input.hiddenGroups, input.epgVersion)
            if (guideFor != guideSource) {
                guide = withContext(Dispatchers.Default) {
                    channelsWithGuide(input.channels.filter { it.group !in input.hiddenGroups }, programmes, names)
                }
                guideFor = guideSource
            }
            searchHits.value = withContext(Dispatchers.Default) {
                SearchHits(
                    query = input.query,
                    // Derselbe Sender steht oft in mehreren Gruppen — sonst doppelte LazyColumn-Keys.
                    channels = rankedMatches(input.channels.filter { it.group !in input.hiddenGroups }, input.query) { it.name }
                        .distinctBy { it.url },
                    vod = rankedMatches(input.vod.filter { it.categoryId !in input.hiddenVod }, input.query) { it.name },
                    series = rankedMatches(input.series.filter { it.categoryId !in input.hiddenSeries }, input.query) { it.name },
                    programmes = searchProgrammes(input.query, guide, programmes, System.currentTimeMillis())
                )
            }
        }
    }

    /**
     * Führt [block] auf dem IO-Thread aus. Wurde der Ladevorgang inzwischen abgebrochen (z. B.
     * andere Playlist gewählt), endet er hier — statt sein Ergebnis noch einzutragen.
     * Nach einem kurzen Verbindungsaussetzer folgt ein zweiter Versuch.
     */
    private suspend fun <T> onIo(block: suspend () -> T): Result<T> {
        val result = runCatching { withContext(Dispatchers.IO) { block() } }
        currentCoroutineContext().ensureActive()
        if (result.exceptionOrNull()?.let(::isTransientError) != true) return result
        delay(RETRY_DELAY_MS)
        val second = runCatching { withContext(Dispatchers.IO) { block() } }
        currentCoroutineContext().ensureActive()
        return second
    }

    /** Alle bekannten Xtream-Zugänge (für die Umstellung älterer Schlüssel). */
    private fun knownAccounts(): List<XtreamAccount> =
        (playlists.value.mapNotNull { detectXtream(it.url) } + xtreamLinks.value.values).distinct()

    private fun accountOf(playlistUrl: String): XtreamAccount? =
        detectXtream(playlistUrl) ?: xtreamLinks.value[playlistUrl]

    init {
        // Persistierte Daten laden -> App startet ohne erneute Eingabe/Netzabruf.
        viewModelScope.launch {
            url.value = repository.urlFlow.first()
            themeMode.value = repository.themeFlow.first()
            uiModeOverride.value = repository.uiModeFlow.first()
            resizeMode.value = repository.resizeModeFlow.first()
            autoFrameRate.value = repository.autoFrameRateFlow.first()
            timeshift.value = repository.timeshiftFlow.first()
            parentalPin.value = repository.parentalPinFlow.first()
            epgSources.value = repository.epgSourcesFlow.first()
            autoplayLast.value = repository.autoplayFlow.first()
            dpadZap.value = repository.dpadZapFlow.first()
            vodSort.value = CatalogSort.of(repository.vodSortFlow.first())
            seriesSort.value = CatalogSort.of(repository.seriesSortFlow.first())

            var storedPlaylists = repository.playlistsFlow.first()
            // Migration: eine früher gespeicherte Einzel-URL in den Playlist-Manager übernehmen.
            if (storedPlaylists.isEmpty() && url.value.isNotBlank()) {
                storedPlaylists = listOf(PlaylistEntry("Meine Playlist", url.value))
                repository.savePlaylists(storedPlaylists)
            }
            playlists.value = storedPlaylists
            xtreamLinks.value = repository.xtreamLinksFlow.first()
            xtreamDismissed.value = repository.xtreamDismissedFlow.first()
            // Vor den Sendern: Autostart und Home dürfen Gesperrtes auch nicht kurz zeigen.
            hiddenGroups.value = repository.hiddenGroupsFlow.first()
            hiddenVodStored.value = repository.hiddenVodCategoriesFlow.first()
            hiddenSeriesStored.value = repository.hiddenSeriesCategoriesFlow.first()

            setupXtream(url.value, autoAddEpg = false)

            channelsSavedAt = repository.channelsSavedAt() ?: 0L
            val stored = repository.loadChannels()
            val saved = withContext(Dispatchers.Default) { withStableKeys(stored, accountOf(url.value)) }
            // Ältere Einträge auf Schlüssel ohne Zugangsdaten umstellen, bevor sie gelesen werden.
            migrateKeys(saved)
            fillWatchCategories()
            resumePositions.value = repository.resumePositionsFlow.first()
            if (saved.isNotEmpty()) {
                allChannels.value = saved
                uiState.value = PlaylistUiState.Success
                pendingListFocus.value = true
                loadedUrl = url.value
                checkXtreamSuggestion(url.value, saved)
                requestLocalNetworkIfNeeded(streamSample(saved) + epgSources.value)
            }
            startupDone.value = true

            // EPG: vorhandenen Stand sofort zeigen (auch einen älteren), bei Bedarf im Hintergrund
            // neu laden.
            val cached = repository.loadEpgCache()
            if (cached != null) showStoredEpg(cached)
            val stale = cached == null || System.currentTimeMillis() - cached.savedAt > REFRESH_AFTER_MS
            if (stale && saved.isNotEmpty()) refreshEpg()
            initialLoadDone = true

            // Aus einer Erinnerung geöffnet: deren Sender hat Vorrang vor dem Autostart.
            if (openPendingChannel()) return@launch

            // Autostart: zuletzt gesehenen Sender direkt abspielen.
            if (autoplayLast.value && saved.isNotEmpty()) {
                val last = repository.lastChannelFlow.first()
                allChannels.value.find { it.key == last }?.takeUnless(::hiddenByParental)?.let { selectChannel(it) }
            }
        }
        // Favoriten laufend beobachten. Verschwindet die Favoriten-Pseudogruppe (kein
        // Live-Favorit mehr), darf sie nicht als leerer Filter hängen bleiben.
        viewModelScope.launch {
            repository.favoritesFlow.collect { favs ->
                favorites.value = favs
                if (favoriteChannels.value.isEmpty()) {
                    if (selectedGroup.value == FAVORITES_GROUP) selectedGroup.value = null
                    if (playerOverlayGroup.value == FAVORITES_GROUP) playerOverlayGroup.value = null
                }
            }
        }
        // Home-Reihen laufend beobachten (zuletzt gesehen / weiter schauen).
        viewModelScope.launch {
            repository.recentChannelsFlow.collect { recentChannelKeys.value = it }
        }
        viewModelScope.launch {
            repository.watchMetaFlow.collect { watchMeta.value = it }
        }
        viewModelScope.launch {
            repository.watchedFlow.collect { watched.value = it }
        }
        viewModelScope.launch {
            repository.remindersFlow.collect { reminders.value = it }
        }
        viewModelScope.launch { observeSearch() }
        // Ausgeblendete Kategorien + Suchverlauf laufend beobachten.
        viewModelScope.launch {
            repository.hiddenGroupsFlow.collect { hiddenGroups.value = it }
        }
        viewModelScope.launch {
            repository.hiddenVodCategoriesFlow.collect { ids ->
                hiddenVodStored.value = ids
                if (selectedVodCategory.value in hiddenVodCategories.value) selectedVodCategory.value = null
            }
        }
        viewModelScope.launch {
            repository.hiddenSeriesCategoriesFlow.collect { ids ->
                hiddenSeriesStored.value = ids
                if (selectedSeriesCategory.value in hiddenSeriesCategories.value) selectedSeriesCategory.value = null
            }
        }
        viewModelScope.launch {
            repository.searchHistoryFlow.collect { searchHistory.value = it }
        }
        // Update-Prüfung höchstens einmal am Tag automatisch.
        viewModelScope.launch {
            if (System.currentTimeMillis() - repository.lastUpdateCheckFlow.first() > UPDATE_CHECK_INTERVAL_MS) {
                checkForUpdates(manual = false)
            }
        }
        // Minuten-Ticker für "Jetzt läuft"/Fortschrittsbalken.
        viewModelScope.launch {
            while (true) {
                epgTick.value = System.currentTimeMillis()
                checkReminders()
                relockIfExpired()
                refreshStale()
                delay(60_000)
            }
        }
    }

    private suspend fun migrateKeys(channels: List<Channel>) {
        val derived = withContext(Dispatchers.Default) {
            // Nur wenn die Sender auch wirklich so verschlüsselt wurden (siehe withStableKeys).
            if (channels.any { it.key != it.url }) detectXtreamFromChannels(channels) else null
        }
        repository.migrateStreamKeys((knownAccounts() + listOfNotNull(derived)).distinct())
    }

    fun onSearchChange(value: String) {
        val newSearch = searchQuery.value.isBlank()
        searchQuery.value = value
        // Globale Suche braucht die Filme-/Serien-Kataloge — bei Bedarf nachladen. Nach einem
        // Fehler erst bei der nächsten Suche erneut, nicht bei jedem Tastendruck.
        if (value.isNotBlank() && xtream != null) {
            if (vodItems.value.isEmpty() && (newSearch || vodState.value == ContentState.Idle)) loadVod()
            if (seriesItems.value.isEmpty() && (newSearch || seriesState.value == ContentState.Idle)) loadSeries()
        }
    }

    /** Merkt den aktuellen Suchbegriff im Verlauf (beim Öffnen eines Treffers aufgerufen). */
    fun recordSearchQuery() {
        val query = searchQuery.value.trim()
        if (query.length < 2) return
        viewModelScope.launch { repository.addSearchQuery(query) }
    }

    fun selectGroup(group: String?) {
        selectedGroup.value = group
    }

    /** Live-Kategorien aus- ([hide] = true) bzw. einblenden — mehrere auf einmal, ein Speichervorgang. */
    fun setGroupsHidden(groups: Collection<String>, hide: Boolean) {
        if (parentalLocked) return
        keepUnlocked()
        val updated = if (hide) hiddenGroups.value + groups else hiddenGroups.value - groups.toSet()
        if (selectedGroup.value in updated) selectedGroup.value = null
        if (playerOverlayGroup.value in updated) playerOverlayGroup.value = null
        hiddenGroups.value = updated
        viewModelScope.launch { repository.saveHiddenGroups(updated) }
    }

    /** Film-Kategorien aus- ([hide] = true) bzw. einblenden. */
    fun setVodCategoriesHidden(ids: Collection<String>, hide: Boolean) {
        if (parentalLocked) return
        keepUnlocked()
        val scoped = ids.map { categoryPrefix() + it }.toSet()
        val updated = if (hide) hiddenVodStored.value + scoped else hiddenVodStored.value - scoped - ids.toSet()
        hiddenVodStored.value = updated
        if (selectedVodCategory.value in hiddenVodCategories.value) selectedVodCategory.value = null
        viewModelScope.launch { repository.saveHiddenVodCategories(updated) }
    }

    /** Serien-Kategorien aus- ([hide] = true) bzw. einblenden. */
    fun setSeriesCategoriesHidden(ids: Collection<String>, hide: Boolean) {
        if (parentalLocked) return
        keepUnlocked()
        val scoped = ids.map { categoryPrefix() + it }.toSet()
        val updated = if (hide) hiddenSeriesStored.value + scoped else hiddenSeriesStored.value - scoped - ids.toSet()
        hiddenSeriesStored.value = updated
        if (selectedSeriesCategory.value in hiddenSeriesCategories.value) selectedSeriesCategory.value = null
        viewModelScope.launch { repository.saveHiddenSeriesCategories(updated) }
    }

    /** Film-/Serien-Kataloge laden, falls noch nicht geschehen (für die Kategorie-Verwaltung). */
    fun ensureCatalogs() {
        if (xtream == null) return
        ensureVod()
        ensureSeries()
    }

    /** Kanäle einer Gruppe (für die Senderlisten-Overlay im Player, unabhängig vom globalen Filter). */
    fun channelsForGroup(group: String?): List<Channel> = when (group) {
        null -> {
            val hidden = hiddenGroups.value
            if (hidden.isEmpty()) allChannels.value else allChannels.value.filter { it.group !in hidden }
        }
        FAVORITES_GROUP -> favoriteChannels.value
        else -> allChannels.value.filter { it.group == group }
    }

    fun setThemeMode(mode: String) {
        themeMode.value = mode
        viewModelScope.launch { repository.saveTheme(mode) }
    }

    fun setAutoplayLast(enabled: Boolean) {
        autoplayLast.value = enabled
        viewModelScope.launch { repository.saveAutoplay(enabled) }
    }

    fun setUiMode(mode: String) {
        uiModeOverride.value = mode
        viewModelScope.launch { repository.saveUiMode(mode) }
    }

    /** Entsperrt die Jugendschutz-Einstellungen; false bei falscher PIN. */
    fun unlockParental(pin: String): Boolean {
        val ok = pin == parentalPin.value
        if (ok) {
            parentalUnlocked.value = true
            keepUnlocked()
        }
        return ok
    }

    private fun keepUnlocked() {
        unlockedAt = SystemClock.elapsedRealtime()
    }

    /** Sperrt den Jugendschutz wieder, wenn die PIN-Eingabe schon länger zurückliegt. */
    fun relockIfExpired() {
        if (parentalUnlocked.value && SystemClock.elapsedRealtime() - unlockedAt > UNLOCK_DURATION_MS) {
            parentalUnlocked.value = false
        }
    }

    /** Setzt (oder entfernt mit leerem Wert) die Jugendschutz-PIN. Nur im entsperrten Zustand. */
    fun setParentalPin(pin: String) {
        if (parentalLocked) return
        val trimmed = pin.trim()
        parentalPin.value = trimmed
        parentalUnlocked.value = trimmed.isNotEmpty() // wer die PIN setzt, bleibt entsperrt
        keepUnlocked()
        viewModelScope.launch { repository.saveParentalPin(trimmed) }
    }

    fun setTimeshift(enabled: Boolean) {
        timeshift.value = enabled
        viewModelScope.launch { repository.saveTimeshift(enabled) }
    }

    fun setDpadZap(enabled: Boolean) {
        dpadZap.value = enabled
        viewModelScope.launch { repository.saveDpadZap(enabled) }
    }

    /** Sortierung der Filme ändern (neu sortiert wird abseits des Main-Threads). */
    fun setVodSort(sort: CatalogSort) {
        vodSort.value = sort
        vodFocusIndex = 0
        vodScroll = 0 to 0
        viewModelScope.launch {
            repository.saveVodSort(sort.id)
            vodItems.value = sortedVod(vodCatalog)
        }
    }

    fun setSeriesSort(sort: CatalogSort) {
        seriesSort.value = sort
        seriesFocusIndex = 0
        seriesScroll = 0 to 0
        viewModelScope.launch {
            repository.saveSeriesSort(sort.id)
            seriesItems.value = sortedSeries(seriesCatalog)
        }
    }

    private suspend fun sortedVod(items: List<VodItem>): List<VodItem> {
        val sort = vodSort.value
        return withContext(Dispatchers.Default) { sortedCatalog(items, sort, { it.name }, { it.added }, { it.rating }) }
    }

    private suspend fun sortedSeries(items: List<SeriesItem>): List<SeriesItem> {
        val sort = seriesSort.value
        return withContext(Dispatchers.Default) { sortedCatalog(items, sort, { it.name }, { it.added }, { it.rating }) }
    }

    fun setAutoFrameRate(enabled: Boolean) {
        autoFrameRate.value = enabled
        viewModelScope.launch { repository.saveAutoFrameRate(enabled) }
    }

    /** Bildformat durchschalten: Anpassen -> Zoom -> Strecken -> Anpassen. */
    fun cycleResizeMode() {
        val next = when (resizeMode.value) {
            "fit" -> "zoom"
            "zoom" -> "fill"
            else -> "fit"
        }
        resizeMode.value = next
        viewModelScope.launch { repository.saveResizeMode(next) }
    }

    // ---------- Navigation / Xtream-Inhalte ----------

    fun navigate(dest: NavDestination) {
        currentDestination.value = dest
        // Entsperrt wird nur für die Verwaltung in den Einstellungen.
        if (dest != NavDestination.SETTINGS) parentalUnlocked.value = false
        if (dest != NavDestination.SEARCH) searchQuery.value = ""
        // Backdrop zurücksetzen beim Bereichswechsel.
        focusedBackdrop.value = null

        // Nach OK auf der Rail den Fokus direkt in den Inhalt setzen (statt auf der Rail zu bleiben).
        when (dest) {
            NavDestination.HOME -> pendingHomeFocus.value = true
            NavDestination.LIVE -> pendingListFocus.value = true
            NavDestination.GUIDE -> {
                // Archiv-Info für Catch-up direkt aus dem Raster (einmal pro Playlist).
                loadArchiveInfo()
                pendingGuideFocus.value = true
            }
            NavDestination.MOVIES -> {
                ensureVod()
                pendingVodFocus.value = true
            }
            NavDestination.SERIES -> {
                ensureSeries()
                pendingSeriesFocus.value = true
            }
            else -> Unit
        }
    }

    private fun setupXtream(playlistUrl: String, autoAddEpg: Boolean) {
        // Laufende Abrufe des bisherigen Anbieters gehören nicht mehr zu dieser Playlist.
        listOf(vodJob, seriesJob, accountJob, archiveJob).forEach { it?.cancel() }
        val native = detectXtream(playlistUrl)
        val account = accountOf(playlistUrl)
        xtream = account?.let { XtreamApi(it, openReader = Http::openReader) }
        xtreamAccount.value = account
        xtreamLinked.value = native == null && account != null
        xtreamAvailable.value = xtream != null
        accountInfo.value = null
        archiveDays.value = emptyMap()
        accountInfoError.value = ""
        archiveJob = null
        account?.let { viewModelScope.launch { repository.migrateProviderScope(providerHost(it.baseUrl)) } }
        // Archiv-Info (get_live_streams, oft mehrere MB) erst beim Öffnen des Tagesprogramms laden.
        if (xtream != null) refreshAccountInfo()
        // Ohne Xtream gibt es keine Filme/Serien-Bereiche mehr — ggf. dorthin navigierte Nutzer umleiten.
        if (xtream == null && currentDestination.value in setOf(NavDestination.MOVIES, NavDestination.SERIES)) {
            currentDestination.value = NavDestination.HOME
        }
        // Anbieter-EPG automatisch als Quelle ergänzen: dessen Kanal-IDs matchen die Playlist exakt.
        if (autoAddEpg) {
            // Ohne eigenen Refresh: der Aufrufer (loadPlaylist) lädt das EPG direkt danach.
            xtream?.epgUrl()?.let { addAutoEpgSource(playlistUrl, it) }
        }
    }

    /** Ergänzt eine EPG-Quelle, die zur Playlist gehört und mit ihr wieder entfernt wird. */
    private fun addAutoEpgSource(playlistUrl: String, source: String) {
        if (source in epgSources.value) return
        addEpgSource(source, refresh = false)
        viewModelScope.launch { repository.addAutoEpgSources(playlistUrl, listOf(source)) }
    }

    /**
     * EPG-Adressen aus dem Kopf der M3U übernehmen (url-tvg). Eine, die der Nutzer wieder
     * entfernt hat, kommt beim Neuladen nicht zurück.
     */
    private suspend fun addPlaylistEpg(playlistUrl: String, urls: List<String>) {
        if (urls.isEmpty()) return
        val known = repository.autoEpgSources(playlistUrl)
        // Xtream-Anbieter nennen dort oft dieselbe xmltv.php, die schon als Quelle eingetragen ist.
        val ownEpg = xtream?.epgUrl()
        val added = urls.filter { source ->
            source !in epgSources.value && source !in known &&
                !(ownEpg != null && "/xmltv.php" in source && providerHost(source) == providerHost(ownEpg))
        }
        if (added.isEmpty()) return
        added.forEach { addAutoEpgSource(playlistUrl, it) }
        showMessage("Programmführer aus der Playlist übernommen.")
    }

    // ---------- M3U -> Xtream ----------

    /**
     * Prüft, ob die Streams einer normalen M3U-Playlist von einem Xtream-Server stammen, und
     * bestätigt den Zugang beim Anbieter. Nur dann wird die Umwandlung angeboten.
     */
    private fun checkXtreamSuggestion(playlistUrl: String, channels: List<Channel>, showDialog: Boolean = true) {
        suggestionJob?.cancel()
        xtreamSuggestion.value = null
        if (detectXtream(playlistUrl) != null || playlistUrl in xtreamLinks.value ||
            playlistUrl in xtreamDismissed.value
        ) return
        suggestionJob = viewModelScope.launch {
            val candidate = withContext(Dispatchers.Default) { detectXtreamFromChannels(channels) } ?: return@launch
            val info = runCatching {
                withContext(Dispatchers.IO) { XtreamApi(candidate).getAccountInfo() }
            }.getOrNull() ?: return@launch // kein Xtream-Server oder offline — nichts anbieten
            if (!info.authenticated) return@launch
            xtreamSuggestion.value = XtreamSuggestion(playlistUrl, candidate, info, preferredXtreamOutput(channels))
            xtreamSuggestionDialog.value = showDialog
        }
    }

    /** Erkannten Zugang mit der M3U verknüpfen: Senderliste bleibt, Filme/Serien/Catch-up kommen dazu. */
    fun linkXtreamSuggestion() {
        val suggestion = xtreamSuggestion.value ?: return
        xtreamSuggestion.value = null
        xtreamSuggestionDialog.value = false
        xtreamLinks.value = xtreamLinks.value + (suggestion.playlistUrl to suggestion.account)
        viewModelScope.launch { repository.saveXtreamLink(suggestion.playlistUrl, suggestion.account) }
        if (url.value == suggestion.playlistUrl) {
            setupXtream(suggestion.playlistUrl, autoAddEpg = true)
            refreshEpg()
        }
    }

    /** Playlist komplett auf die get.php-URL des Anbieters umstellen (volle Senderliste + EPG). */
    fun convertXtreamSuggestion() {
        val suggestion = xtreamSuggestion.value ?: return
        xtreamSuggestion.value = null
        xtreamSuggestionDialog.value = false
        val newUrl = xtreamPlaylistUrl(suggestion.account, suggestion.output)
        val old = playlists.value.firstOrNull { it.url == suggestion.playlistUrl }
        val entry = PlaylistEntry(old?.name ?: "Xtream", newUrl)
        val updated = playlists.value.map { if (it.url == suggestion.playlistUrl) entry else it }
            .let { if (old == null) it + entry else it }
            .distinctBy { it.url }
        playlists.value = updated
        viewModelScope.launch {
            repository.savePlaylists(updated)
            repository.addAutoEpgSources(newUrl, repository.takeAutoEpgSources(suggestion.playlistUrl))
        }
        selectPlaylist(entry)
    }

    /** Hinweis ablehnen — für diese Playlist nicht erneut anbieten. */
    fun dismissXtreamSuggestion() {
        val suggestion = xtreamSuggestion.value ?: return
        xtreamSuggestion.value = null
        xtreamSuggestionDialog.value = false
        xtreamDismissed.value = xtreamDismissed.value + suggestion.playlistUrl
        viewModelScope.launch { repository.dismissXtream(suggestion.playlistUrl) }
    }

    /** Verknüpfung eines erkannten Zugangs wieder lösen (Einstellungen). */
    fun unlinkXtream() {
        val playlistUrl = url.value
        if (playlistUrl !in xtreamLinks.value) return
        xtreamLinks.value = xtreamLinks.value - playlistUrl
        viewModelScope.launch { repository.saveXtreamLink(playlistUrl, null) }
        clearCatalogs()
        setupXtream(playlistUrl, autoAddEpg = false)
        // Umwandlung wieder anbieten (in den Einstellungen, ohne Dialog).
        checkXtreamSuggestion(playlistUrl, allChannels.value, showDialog = false)
    }

    /** Neue Playlist aus Xtream-Zugangsdaten (Server, Benutzer, Passwort). */
    fun addXtreamLogin(name: String, server: String, username: String, password: String) {
        if (server.isBlank() || username.isBlank() || password.isBlank()) return
        val account = XtreamAccount(normalizeXtreamServer(server), username.trim(), password.trim())
        addPlaylist(name.ifBlank { "Xtream" }, xtreamPlaylistUrl(account))
    }

    // ---------- App-Update ----------

    /** Sucht nach einer neueren Version; [manual] = vom Nutzer ausgelöst (dann immer Rückmeldung). */
    fun checkForUpdates(manual: Boolean) {
        if (updateJob?.isActive == true) return
        if (manual) showMessage("Suche nach Updates…")
        updateJob = viewModelScope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { UpdateChecker.fetchLatest() } }
            repository.saveLastUpdateCheck(System.currentTimeMillis())
            val release = result.getOrNull()
            when {
                result.isFailure -> if (manual) showMessage("Update-Prüfung fehlgeschlagen: ${result.exceptionOrNull()?.message}")
                release != null && UpdateChecker.isNewer(release.version, BuildConfig.VERSION_NAME) -> {
                    availableUpdate.value = release
                    updateStatus.value = ""
                    // Automatischer Hinweis nur einmal pro Version.
                    if (manual || repository.dismissedUpdateFlow.first() != release.version) updateDialog.value = true
                }
                else -> {
                    availableUpdate.value = null
                    if (manual) showMessage("ZekIPTV ist auf dem neuesten Stand (${BuildConfig.VERSION_NAME}).")
                }
            }
        }
    }

    fun dismissUpdateDialog() {
        updateDialog.value = false
        // Ein laufender Download geht im Hintergrund weiter; der Fortschritt steht in den Einstellungen.
        if (updateInProgress.value) return
        val version = availableUpdate.value?.version ?: return
        viewModelScope.launch { repository.saveDismissedUpdate(version) }
    }

    /** Lädt das Update und übergibt es an den System-Installer. */
    fun installUpdate() {
        val release = availableUpdate.value ?: return
        val context = getApplication<Application>()
        if (!UpdateChecker.canInstall(context)) {
            updateStatus.value = "Bitte „Unbekannte Apps installieren“ für ZekIPTV erlauben, dann erneut installieren."
            runCatching { UpdateChecker.openInstallPermissionSettings(context) }
            return
        }
        if (updateInProgress.value) return
        updateInProgress.value = true
        updateStatus.value = "Update wird geladen…"
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    UpdateChecker.download(context, release) { progress ->
                        updateStatus.value = "Update wird geladen… ${(progress * 100).toInt()} %"
                    }
                }
            }.fold(
                onSuccess = { apk ->
                    updateStatus.value = ""
                    updateDialog.value = false
                    runCatching { UpdateChecker.install(context, apk) }
                        .onFailure { showMessage("Installation fehlgeschlagen: ${it.message}") }
                },
                onFailure = {
                    updateStatus.value = ""
                    showMessage("Download fehlgeschlagen: ${loadErrorMessage(it)}")
                }
            )
            updateInProgress.value = false
        }
    }

    // ---------- Heimnetz-Berechtigung (Android 17+) ----------

    /** Einige Stream-URLs der Playlist (je Host eine) für die Heimnetz-Prüfung. */
    private fun streamSample(channels: List<Channel>): List<String> =
        channels.asSequence().map { it.url }.distinctBy { it.substringAfter("://").substringBefore('/') }
            .take(10).toList()

    private fun needsLocalNetworkPermission(): Boolean =
        Build.VERSION.SDK_INT >= 37 &&
            ContextCompat.checkSelfPermission(getApplication(), LOCAL_NETWORK_PERMISSION) !=
            PackageManager.PERMISSION_GRANTED

    /**
     * Führt [action] aus — zeigt eine der [urls] ins Heimnetz und fehlt die Berechtigung, wird
     * sie vorher angefragt ([action] läuft dann nach der Zustimmung).
     */
    private fun requestLocalNetworkIfNeeded(urls: Collection<String>, action: (() -> Unit)? = null) {
        if (!needsLocalNetworkPermission()) {
            action?.invoke()
            return
        }
        viewModelScope.launch {
            val local = withContext(Dispatchers.IO) { urls.any(Http::isLocalNetworkUrl) }
            if (local) {
                afterLocalNetworkPermission = action
                localNetworkPermissionRequest.value = true
            } else {
                action?.invoke()
            }
        }
    }

    fun onLocalNetworkPermissionResult(granted: Boolean) {
        localNetworkPermissionRequest.value = false
        val action = afterLocalNetworkPermission
        afterLocalNetworkPermission = null
        localNetworkDenied.value = !granted
        if (granted) {
            action?.invoke()
        } else if (action != null) {
            uiState.value = PlaylistUiState.Error(
                "Kein Zugriff aufs Heimnetz: Bitte die Berechtigung „Geräte in der Nähe“ für ZekIPTV erlauben."
            )
        }
    }

    /** Konto-Status beim Anbieter neu abfragen (Einstellungen). */
    fun refreshAccountInfo() {
        val api = xtream ?: return
        accountJob?.cancel()
        accountJob = viewModelScope.launch {
            onIo { api.getAccountInfo() }.fold(
                onSuccess = {
                    accountInfo.value = it
                    accountInfoError.value = ""
                },
                onFailure = { accountInfoError.value = "Konto-Info nicht verfügbar: ${loadErrorMessage(it)}" }
            )
        }
    }

    private fun loadArchiveInfo() {
        val api = xtream ?: return
        if (archiveJob != null) return // einmal pro Playlist
        archiveJob = viewModelScope.launch {
            onIo { api.getLiveArchiveDays() }
                .onSuccess { archiveDays.value = it }
                .onFailure { archiveJob = null } // beim nächsten Öffnen erneut versuchen
        }
    }

    /** Früheste abspielbare Startzeit für Catch-up bei diesem Sender; null = kein Archiv. */
    fun catchupFrom(channel: Channel): Long? {
        if (xtream == null) return null
        val id = xtreamStreamIdOf(channel.url) ?: return null
        val days = archiveDays.value[id] ?: return null
        return System.currentTimeMillis() - days * 24L * 60 * 60 * 1000
    }

    /** Spielt eine vergangene Sendung aus dem Anbieter-Archiv ab. */
    fun playCatchup(channel: Channel, programme: EpgProgramme) {
        val api = xtream ?: return
        val id = xtreamStreamIdOf(channel.url) ?: return
        val url = api.timeshiftUrl(id, programme.startMs, programme.stopMs, accountInfo.value?.serverTimezone)
        epgChannel.value = null
        playingMedia.value = PlayingMedia(
            url = url,
            title = "${channel.name}: ${programme.title}",
            isLive = false,
            userAgent = channel.userAgent,
            referrer = channel.referrer
        )
    }

    /** Kennung des gespeicherten Katalogs: Anbieter und Benutzer (Pakete unterscheiden sich je Konto). */
    private fun catalogKey(): String? = xtreamAccount.value?.let { "${providerHost(it.baseUrl)}|${it.username}" }

    private fun clearCatalogs() {
        vodItems.value = emptyList()
        seriesItems.value = emptyList()
        vodCatalog = emptyList()
        seriesCatalog = emptyList()
        vodState.value = ContentState.Idle
        seriesState.value = ContentState.Idle
    }

    /** Film-Katalog laden, falls er fehlt oder älter als 12 h ist. */
    private fun ensureVod() {
        if (vodItems.value.isEmpty() || System.currentTimeMillis() - vodLoadedAt > REFRESH_AFTER_MS) loadVod()
    }

    private suspend fun showVod(categories: Map<String, String>, items: List<VodItem>, loadedAt: Long) {
        val sorted = sortedVod(items)
        vodCatalog = items
        vodLoadedAt = loadedAt
        vodCategories.value = categories
        vodItems.value = sorted
        vodState.value = ContentState.Ready
    }

    /**
     * Lädt den Film-Katalog: zuerst den gespeicherten Stand (sofort sichtbar), dann — wenn er
     * veraltet ist oder [force] gesetzt ist — neu vom Anbieter.
     */
    private fun loadVod(force: Boolean = false) {
        val api = xtream ?: return
        if (vodJob?.isActive == true) return
        val catalogKey = catalogKey() ?: return
        if (force || vodItems.value.isEmpty()) vodState.value = ContentState.Loading
        vodJob = viewModelScope.launch {
            if (!force && vodItems.value.isEmpty()) {
                val cached = repository.loadVodCatalog(catalogKey)
                if (cached != null && cached.items.isNotEmpty()) {
                    showVod(cached.categories, cached.items, cached.savedAt)
                    if (System.currentTimeMillis() - cached.savedAt <= REFRESH_AFTER_MS) return@launch
                }
            }
            onIo { api.getVodCategories() to api.getVodStreams() }.fold(
                onSuccess = { (categories, items) ->
                    showVod(categories, items, System.currentTimeMillis())
                    repository.saveVodCatalog(catalogKey, categories, items)
                    fillWatchCategories()
                },
                onFailure = {
                    val message = "Filme konnten nicht geladen werden: ${loadErrorMessage(it)}"
                    if (vodItems.value.isEmpty()) {
                        vodState.value = ContentState.Error(message)
                    } else {
                        // Der bisherige Katalog bleibt sichtbar — nur auf eigenen Wunsch melden.
                        vodState.value = ContentState.Ready
                        if (force) showMessage(message)
                    }
                }
            )
        }
    }

    /** Serien-Katalog laden, falls er fehlt oder älter als 12 h ist. */
    private fun ensureSeries() {
        if (seriesItems.value.isEmpty() || System.currentTimeMillis() - seriesLoadedAt > REFRESH_AFTER_MS) loadSeries()
    }

    private suspend fun showSeries(categories: Map<String, String>, items: List<SeriesItem>, loadedAt: Long) {
        val sorted = sortedSeries(items)
        seriesCatalog = items
        seriesLoadedAt = loadedAt
        seriesCategories.value = categories
        seriesItems.value = sorted
        seriesState.value = ContentState.Ready
    }

    /**
     * Lädt den Serien-Katalog: zuerst den gespeicherten Stand (sofort sichtbar), dann — wenn er
     * veraltet ist oder [force] gesetzt ist — neu vom Anbieter.
     */
    private fun loadSeries(force: Boolean = false) {
        val api = xtream ?: return
        if (seriesJob?.isActive == true) return
        val catalogKey = catalogKey() ?: return
        if (force || seriesItems.value.isEmpty()) seriesState.value = ContentState.Loading
        seriesJob = viewModelScope.launch {
            if (!force && seriesItems.value.isEmpty()) {
                val cached = repository.loadSeriesCatalog(catalogKey)
                if (cached != null && cached.items.isNotEmpty()) {
                    showSeries(cached.categories, cached.items, cached.savedAt)
                    if (System.currentTimeMillis() - cached.savedAt <= REFRESH_AFTER_MS) return@launch
                }
            }
            onIo { api.getSeriesCategories() to api.getSeries() }.fold(
                onSuccess = { (categories, items) ->
                    showSeries(categories, items, System.currentTimeMillis())
                    repository.saveSeriesCatalog(catalogKey, categories, items)
                    fillWatchCategories()
                },
                onFailure = {
                    val message = "Serien konnten nicht geladen werden: ${loadErrorMessage(it)}"
                    if (seriesItems.value.isEmpty()) {
                        seriesState.value = ContentState.Error(message)
                    } else {
                        // Der bisherige Katalog bleibt sichtbar — nur auf eigenen Wunsch melden.
                        seriesState.value = ContentState.Ready
                        if (force) showMessage(message)
                    }
                }
            )
        }
    }

    /** Pull-to-Refresh (Handy): Playlist + EPG neu laden. */
    fun refreshLive() {
        loadPlaylist()
        refreshEpg()
    }

    /** Pull-to-Refresh (Handy): Film-Katalog neu vom Anbieter laden. */
    fun refreshMovies() = loadVod(force = true)

    /** Pull-to-Refresh (Handy): Serien-Katalog neu vom Anbieter laden. */
    fun refreshSeries() = loadSeries(force = true)

    fun selectVodCategory(categoryId: String?) {
        selectedVodCategory.value = categoryId
    }

    fun selectSeriesCategory(categoryId: String?) {
        selectedSeriesCategory.value = categoryId
    }

    fun openVod(item: VodItem) {
        selectedVod.value = item
        vodInfo.value = null
        val api = xtream ?: return
        vodInfoState.value = ContentState.Loading
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { api.getVodInfo(item.id) } }
                .fold(
                    onSuccess = {
                        // Inzwischen ein anderer Film geöffnet? Dann das Ergebnis verwerfen.
                        if (selectedVod.value?.id != item.id) return@fold
                        vodInfo.value = it
                        vodInfoState.value = ContentState.Ready
                    },
                    onFailure = {
                        if (selectedVod.value?.id != item.id) return@fold
                        vodInfoState.value = ContentState.Error("Keine Beschreibung verfügbar.")
                    }
                )
        }
    }

    fun closeVod() {
        selectedVod.value = null
        // Zurück im Grid bzw. in der Suche: zuletzt geöffneten Titel wieder fokussieren.
        restoreContentFocus()
    }

    /** Fokus nach Detailseite/Player in den Bereich zurückgeben, aus dem gestartet wurde. */
    private fun restoreContentFocus() {
        when (currentDestination.value) {
            NavDestination.HOME -> pendingHomeFocus.value = true
            NavDestination.MOVIES -> pendingVodFocus.value = true
            NavDestination.SERIES -> pendingSeriesFocus.value = true
            NavDestination.GUIDE -> pendingGuideFocus.value = true
            NavDestination.SEARCH -> pendingSearchFocus.value = true
            else -> pendingListFocus.value = true
        }
    }

    fun openSeries(series: SeriesItem) {
        selectedSeries.value = series
        seriesEpisodes.value = emptyList()
        val api = xtream ?: return
        episodesState.value = ContentState.Loading
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { api.getSeriesEpisodes(series.id) } }
                .fold(
                    onSuccess = {
                        // Inzwischen eine andere Serie geöffnet? Dann das Ergebnis verwerfen.
                        if (selectedSeries.value?.id != series.id) return@fold
                        seriesEpisodes.value = it
                        episodesState.value = ContentState.Ready
                    },
                    onFailure = {
                        if (selectedSeries.value?.id != series.id) return@fold
                        episodesState.value = ContentState.Error("Episoden konnten nicht geladen werden: ${loadErrorMessage(it)}")
                    }
                )
        }
    }

    /** Episodenliste nach einem Fehler erneut laden. */
    fun retryEpisodes() {
        selectedSeries.value?.let(::openSeries)
    }

    fun closeSeries() {
        selectedSeries.value = null
        restoreContentFocus()
    }

    // ---------- Wiedergabe ----------

    fun playVod(item: VodItem) {
        val api = xtream ?: return
        val streamUrl = api.vodStreamUrl(item)
        val key = api.vodKey(item.id)
        playingMedia.value = PlayingMedia(streamUrl, item.name, isLive = false, key = key)
        // Titel/Poster für die "Weiter schauen"-Reihe merken.
        viewModelScope.launch { repository.saveWatchMeta(key, streamUrl, item.name, item.icon, category = scopedCategory(item.categoryId)) }
    }

    fun playEpisode(episode: SeriesEpisode) {
        val series = selectedSeries.value ?: return
        episodeQueue.value = seriesEpisodes.value
        startEpisode(SeriesRef(series.id, series.name, series.cover, scopedCategory(series.categoryId)), episode)
    }

    private fun startEpisode(series: SeriesRef, episode: SeriesEpisode) {
        val api = xtream ?: return
        queueSeries = series
        val title = episodeTitle(series, episode)
        val streamUrl = api.episodeStreamUrl(episode)
        val key = api.episodeKey(episode.id)
        playingMedia.value = PlayingMedia(streamUrl, title, isLive = false, key = key)
        viewModelScope.launch { repository.saveWatchMeta(key, streamUrl, title, series.cover, series.id, series.category) }
    }

    fun stopPlayback() {
        // Sleep-Timer gilt nur für die laufende Wiedergabe — sonst beendet er später eine neue.
        cancelSleepTimer()
        selectedChannel.value = null
        playingMedia.value = null
        // Fokus dorthin zurückgeben, wo die Wiedergabe gestartet wurde (eine offene Detailseite
        // setzt ihren Fokus selbst).
        if (selectedVod.value == null && selectedSeries.value == null) restoreContentFocus()
    }

    /** Position merken; am Ende angekommen gilt der Titel stattdessen als gesehen. */
    fun saveResume(key: String, positionMs: Long, durationMs: Long = 0L) {
        val finished = isFinished(positionMs, durationMs)
        val position = if (finished) 0L else positionMs
        resumePositions.value = resumePositions.value.toMutableMap().apply {
            if (position > 0) put(key, position) else remove(key)
        }
        // Gesamtdauer wird mit nachgetragen — erst der Player kennt sie (für den Fortschrittsbalken).
        // Catch-up-Sendungen (Schlüssel = Adresse) bekommen keinen Gesehen-Haken.
        // Folge zu Ende: die nächste rückt in „Weiter schauen“ nach.
        val api = xtream
        val series = queueSeries
        val next = if (finished) episodeAfter(key) else null
        viewModelScope.launch {
            repository.saveProgress(key, position, durationMs, finished && "://" !in key)
            if (api != null && series != null && next != null) offerEpisode(api, series, next)
        }
    }

    fun resumeFor(key: String): Long = resumePositions.value[key] ?: 0L

    fun vodKey(item: VodItem): String? = xtream?.vodKey(item.id)

    fun episodeKey(episode: SeriesEpisode): String? = xtream?.episodeKey(episode.id)

    /** Gesehen-Haken eines Films bzw. einer Episode setzen/entfernen. */
    fun toggleWatched(key: String) {
        val nowWatched = key !in watched.value
        viewModelScope.launch { repository.setWatched(key, nowWatched) }
        if (nowWatched && resumeFor(key) > 0) saveResume(key, 0)
        showMessage(if (nowWatched) "Als gesehen markiert" else "Markierung „gesehen“ entfernt")
    }

    /** Sleep-Timer durchschalten: Aus -> 30 -> 60 -> 90 -> Aus. */
    fun cycleSleepTimer() {
        startSleepTimer(
            when (sleepTimerMinutes.value) {
                null -> 30
                30 -> 60
                60 -> 90
                else -> null
            }
        )
    }

    /** Aus der Vorwarnung heraus: weitere 30 Minuten. */
    fun extendSleepTimer() = startSleepTimer(30)

    private fun startSleepTimer(minutes: Int?) {
        cancelSleepTimer()
        sleepTimerMinutes.value = minutes ?: return
        sleepJob = viewModelScope.launch {
            delay(minutes * 60_000L - SLEEP_WARNING_SECONDS * 1000L)
            // Letzte Minute: im Player herunterzählen, mit der Möglichkeit zu verlängern.
            for (seconds in SLEEP_WARNING_SECONDS downTo 1) {
                sleepWarningSeconds.value = seconds
                delay(1_000)
            }
            sleepJob = null
            stopPlayback()
        }
    }

    private fun cancelSleepTimer() {
        sleepJob?.cancel()
        sleepJob = null
        sleepTimerMinutes.value = null
        sleepWarningSeconds.value = null
    }

    // ---------- Playlist-Manager ----------

    fun addPlaylist(name: String, playlistUrl: String) {
        val trimmedUrl = playlistUrl.trim()
        if (trimmedUrl.isEmpty()) return
        val trimmedName = name.trim().ifEmpty { "Playlist ${playlists.value.size + 1}" }
        val updated = playlists.value.filter { it.url != trimmedUrl } + PlaylistEntry(trimmedName, trimmedUrl)
        playlists.value = updated
        viewModelScope.launch { repository.savePlaylists(updated) }
        // Erste hinzugefügte Playlist direkt aktivieren und in Live-TV den Ladefortschritt zeigen.
        if (url.value.isBlank()) {
            selectPlaylist(updated.last())
            navigate(NavDestination.LIVE)
        }
    }

    fun removePlaylist(entry: PlaylistEntry) {
        val updated = playlists.value - entry
        playlists.value = updated
        val account = accountOf(entry.url)
        xtreamLinks.value = xtreamLinks.value - entry.url
        viewModelScope.launch {
            repository.savePlaylists(updated)
            repository.saveXtreamLink(entry.url, null)
            // Die mit der Playlist gekommenen EPG-Quellen (samt Zugangsdaten) ebenfalls entfernen,
            // sofern keine andere Playlist sie braucht.
            val stillUsed = updated.mapNotNull { other -> accountOf(other.url)?.let { XtreamApi(it).epgUrl() } }.toSet()
            val orphans = repository.takeAutoEpgSources(entry.url) + setOfNotNull(account?.let { XtreamApi(it).epgUrl() })
            (orphans - stillUsed).filter { it in epgSources.value }.forEach(::removeEpgSource)
        }
        // Aktive Playlist entfernt: auf die nächste umschalten bzw. die Senderliste leeren —
        // sonst blieben ihre Sender stehen und die URL zeigte auf eine gelöschte Playlist.
        if (entry.url == url.value) {
            val next = updated.firstOrNull()
            if (next != null) {
                selectPlaylist(next)
            } else {
                stopPlayback()
                playlistJob?.cancel()
                epgJob?.cancel()
                url.value = ""
                loadedUrl = null
                clearCatalogs()
                allChannels.value = emptyList()
                selectedGroup.value = null
                uiState.value = PlaylistUiState.Idle
                setupXtream("", autoAddEpg = false)
                xtreamSuggestion.value = null
                viewModelScope.launch {
                    repository.saveUrl("")
                    repository.saveChannels(emptyList())
                }
            }
        }
        showMessage("Playlist „${entry.name}“ entfernt.")
    }

    fun selectPlaylist(entry: PlaylistEntry) {
        url.value = entry.url
        loadPlaylist()
    }

    // ---------- EPG ----------

    fun addEpgSource(source: String, refresh: Boolean = true) {
        val trimmed = source.trim()
        if (trimmed.isEmpty() || trimmed in epgSources.value) return
        val updated = epgSources.value + trimmed
        epgSources.value = updated
        viewModelScope.launch { repository.saveEpgSources(updated) }
        if (refresh) refreshEpg(notify = true)
    }

    fun removeEpgSource(source: String) {
        val updated = epgSources.value - source
        epgSources.value = updated
        viewModelScope.launch { repository.saveEpgSources(updated) }
    }

    /** EPG neu laden; [notify] = vom Nutzer ausgelöst (Ergebnis dann als Snackbar). */
    fun refreshEpg(notify: Boolean = false) {
        val sources = epgSources.value
        if (sources.isEmpty()) {
            if (notify) showMessage("Keine EPG-Quellen konfiguriert.")
            return
        }
        val channels = allChannels.value
        if (channels.isEmpty()) {
            if (notify) showMessage("Zuerst eine Playlist laden.")
            return
        }
        epgLoading.value = true
        epgAttemptAt = System.currentTimeMillis()
        // Nur ein EPG-Abruf gleichzeitig: ein neuerer ersetzt den laufenden (dessen Ergebnis
        // wird nach dem Abbruch verworfen und kann den neueren Stand nicht überschreiben).
        epgJob?.cancel()
        val job = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { EpgFetcher.fetch(channels, sources) }
            val oldProgrammes = epgData
            val oldNames = epgNameToId
            val merged = withContext(Dispatchers.Default) {
                EpgFetcher.merge(channels, oldProgrammes, oldNames, result)
            }
            if (merged == null) {
                // Keine Quelle erreichbar: den bisherigen Stand (samt Zeitstempel) behalten.
                if (notify) {
                    showMessage(
                        "Programm konnte nicht aktualisiert werden (${result.failedSources} Quelle(n) ohne Ergebnis)" +
                            if (oldProgrammes.isNotEmpty()) " – der bisherige Stand bleibt." else "."
                    )
                }
                return@launch
            }
            // Beschreibungen nicht im Speicher halten — sie werden bei Bedarf aus der Datenbank gelesen.
            val slim = withContext(Dispatchers.Default) {
                merged.programmes.mapValues { (_, list) ->
                    if (list.none { it.description != null }) list else list.map { it.copy(description = null) }
                }
            }
            setEpg(slim, merged.nameToId)
            epgTick.value = System.currentTimeMillis()
            epgUpdatedAt.value = System.currentTimeMillis()

            val programmeCount = slim.values.sumOf { it.size }
            // Statistik: Wie viele Kanäle der Playlist haben jetzt EPG-Daten?
            val matchedCount = withContext(Dispatchers.Default) {
                channels.count { channel ->
                    channel.tvgId?.lowercase() in slim ||
                        merged.nameToId.containsKey(normalizeChannelName(channel.name))
                }
            }

            epgInfo.value = buildString {
                append("$programmeCount Sendungen für $matchedCount von ${channels.size} Sendern")
                if (result.failedSources > 0) append(" · ${result.failedSources} Quelle(n) fehlgeschlagen")
            }
            if (notify) showMessage("EPG geladen: ${epgInfo.value}.")
            repository.saveEpgCache(merged.programmes, merged.nameToId, merged.keptIds)
            // Zeitpunkt aus der Datenbank: sonst hielte refreshStale den eigenen Stand für einen neueren.
            repository.epgSavedAt()?.let { if (it > (epgUpdatedAt.value ?: 0L)) epgUpdatedAt.value = it }
        }
        epgJob = job
        // Ladeanzeige endet mit dem jüngsten Abruf (ein abgebrochener älterer setzt sie nicht zurück).
        job.invokeOnCompletion { if (epgJob === job) epgLoading.value = false }
    }

    private fun showStoredEpg(cached: EpgCache) {
        setEpg(cached.programmes, cached.nameToId)
        epgTick.value = System.currentTimeMillis()
        epgUpdatedAt.value = cached.savedAt
        epgInfo.value = "${cached.programmes.values.sumOf { it.size }} Sendungen gespeichert"
    }

    /**
     * Hält eine lange geöffnete App aktuell: übernimmt Sender und Programm, die der [RefreshWorker]
     * inzwischen gespeichert hat, und lädt ein veraltetes Programm selbst neu. Läuft jede Minute
     * und beim Zurückkehren, solange die App sichtbar ist.
     */
    fun refreshStale() {
        if (!initialLoadDone || !ReminderWorker.appVisible || staleJob?.isActive == true) return
        staleJob = viewModelScope.launch {
            adoptStoredChannels()
            if (epgJob?.isActive == true) return@launch
            val savedAt = repository.epgSavedAt()
            if (savedAt != null && savedAt > (epgUpdatedAt.value ?: 0L)) {
                val cached = repository.loadEpgCache()
                if (cached != null && epgJob?.isActive != true) showStoredEpg(cached)
            }
            val now = System.currentTimeMillis()
            if (now - (epgUpdatedAt.value ?: 0L) > REFRESH_AFTER_MS && now - epgAttemptAt > EPG_RETRY_MS &&
                epgSources.value.isNotEmpty() && allChannels.value.isNotEmpty()
            ) refreshEpg()
        }
    }

    private suspend fun adoptStoredChannels() {
        val target = url.value
        fun settled() = target.isNotBlank() && target == loadedUrl && target == url.value &&
            playlistJob?.isActive != true && uiState.value is PlaylistUiState.Success
        if (!settled()) return
        val savedAt = repository.channelsSavedAt() ?: return
        if (savedAt <= channelsSavedAt || repository.channelsSource() != target) return
        val stored = repository.loadChannels()
        val channels = withContext(Dispatchers.Default) { withStableKeys(stored, accountOf(target)) }
        if (channels.isEmpty() || !settled()) return
        channelsSavedAt = savedAt
        if (channels != allChannels.value) {
            allChannels.value = channels
            dropMissingGroups(channels)
        }
    }

    /** Löst gewählte Kategorien, die es in der neu geladenen Playlist nicht mehr gibt. */
    private fun dropMissingGroups(channels: List<Channel>) {
        val groups = channels.mapNotNullTo(HashSet()) { it.group } + FAVORITES_GROUP
        if (selectedGroup.value.let { it != null && it !in groups }) selectedGroup.value = null
        if (playerOverlayGroup.value.let { it != null && it !in groups }) playerOverlayGroup.value = null
    }

    fun clearEpgCache() {
        epgAttemptAt = System.currentTimeMillis() // nicht sofort von selbst neu laden
        viewModelScope.launch {
            repository.clearEpgCache()
            setEpg(emptyMap(), emptyMap())
            epgTick.value = System.currentTimeMillis()
            epgUpdatedAt.value = null
            epgInfo.value = ""
            showMessage("EPG-Cache wurde gelöscht.")
        }
    }

    private fun setEpg(programmes: Map<String, List<EpgProgramme>>, nameToId: Map<String, String>) {
        epgData = programmes
        epgNameToId = nameToId
        epgIdCache.clear()
        epgVersion.value++
        epgAvailable.value = programmes.isNotEmpty()
    }

    /** EPG-ID eines Kanals (per tvg-id, sonst per normalisiertem Sendernamen), gecacht. */
    private fun epgIdFor(channel: Channel): String? = epgIdCache.getOrPut(channel) {
        channel.tvgId?.lowercase()?.takeIf { it in epgData }
            ?: epgNameToId[normalizeChannelName(channel.name)]
    }

    /** Jetzt/Gleich + Fortschritt für einen Kanal (per tvg-id, sonst per Sendername). */
    fun epgFor(channel: Channel): EpgNowNext {
        val now = epgTick.value // State-Read: Recomposition bei jedem Ticker-Update
        if (now == 0L || epgData.isEmpty()) return EMPTY_EPG
        val id = epgIdFor(channel) ?: return EMPTY_EPG
        val programmes = epgData[id] ?: return EMPTY_EPG
        // Sendungen sind nach Start sortiert: letzte Sendung mit Start <= jetzt per Binärsuche.
        val index = lastStartingAtOrBefore(programmes, now)
        val next = programmes.getOrNull(index + 1)
        val current = programmes.getOrNull(index)?.takeIf { now < it.stopMs }
            ?: return EpgNowNext(null, next?.title, null, nextStartMs = next?.startMs)
        val progress = ((now - current.startMs).toFloat() / (current.stopMs - current.startMs))
            .coerceIn(0f, 1f)
        return EpgNowNext(current.title, next?.title, progress, current.startMs, current.stopMs, next?.startMs)
    }

    /** Index der letzten Sendung mit startMs <= [now]; -1, wenn alle später beginnen. */
    private fun lastStartingAtOrBefore(programmes: List<EpgProgramme>, now: Long): Int {
        var low = 0
        var high = programmes.lastIndex
        var result = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (programmes[mid].startMs <= now) {
                result = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return result
    }

    // ---------- Playlist laden ----------

    fun loadPlaylist() {
        val target = url.value.trim()
        if (target.isEmpty()) {
            uiState.value = PlaylistUiState.Error("Bitte zuerst eine M3U-URL eingeben.")
            return
        }
        // Ein noch laufender Abruf (evtl. einer anderen Playlist) darf diesen nicht überschreiben.
        playlistJob?.cancel()
        uiState.value = PlaylistUiState.Loading
        // Lokale Playlist (Tvheadend, NAS …): ab Android 17 erst nach Heimnetz-Berechtigung laden.
        requestLocalNetworkIfNeeded(listOf(target)) { fetchPlaylist(target) }
    }

    // Zuletzt erfolgreich geladene Playlist — beim Neuladen derselben bleiben Filter & Kataloge.
    private var loadedUrl: String? = null

    private fun fetchPlaylist(target: String) {
        // Während der Berechtigungsabfrage könnte schon eine andere Playlist gewählt worden sein.
        if (target != url.value.trim()) return
        playlistJob?.cancel()
        playlistJob = viewModelScope.launch {
            val account = accountOf(target)
            val result = onIo {
                // GZIP-Playlists transparent entpacken (erkannt an den Magic-Bytes).
                val playlist = Http.maybeGunzip(Http.openStream(target)).use { M3uParser().parsePlaylist(it) }
                playlist.copy(channels = withStableKeys(playlist.channels, account))
            }
            result.fold(
                onSuccess = { playlist ->
                    val channels = playlist.channels
                    if (channels.isEmpty()) {
                        playlistFailed(target, "Keine Kanäle in der Playlist gefunden.")
                    } else {
                        val samePlaylist = target == loadedUrl
                        loadedUrl = target
                        allChannels.value = channels
                        uiState.value = PlaylistUiState.Success
                        if (samePlaylist) {
                            // Neu laden (Pull-to-Refresh, „Neu laden“): Kategorie, Position und
                            // Kataloge bleiben — nur eine verschwundene Kategorie wird gelöst.
                            dropMissingGroups(channels)
                            refreshAccountInfo()
                        } else {
                            selectedGroup.value = null
                            searchQuery.value = ""
                            playerOverlayGroup.value = null
                            lastFocusedIndex = 0
                            vodFocusIndex = 0
                            seriesFocusIndex = 0
                            vodScroll = 0 to 0
                            seriesScroll = 0 to 0
                            pendingListFocus.value = true
                            // Filme/Serien der alten Playlist verwerfen; Xtream neu erkennen.
                            clearCatalogs()
                            selectedVodCategory.value = null
                            selectedSeriesCategory.value = null
                            setupXtream(target, autoAddEpg = true)
                        }
                        repository.saveUrl(target)
                        repository.saveChannels(channels, target)
                        channelsSavedAt = repository.channelsSavedAt() ?: 0L
                        migrateKeys(channels)
                        addPlaylistEpg(target, playlist.epgUrls)
                        refreshEpg()
                        checkXtreamSuggestion(target, channels)
                        // Streams/EPG im Heimnetz (Playlist selbst evtl. aus dem Internet).
                        requestLocalNetworkIfNeeded(streamSample(channels) + epgSources.value)
                    }
                },
                onFailure = { e ->
                    playlistFailed(target, "Laden fehlgeschlagen: ${loadErrorMessage(e)}")
                }
            )
        }
    }

    /** Neuladen gescheitert: Die bisherigen Sender bleiben stehen, sonst erscheint die Fehleransicht. */
    private fun playlistFailed(target: String, reason: String) {
        if (target == loadedUrl && allChannels.value.isNotEmpty()) {
            uiState.value = PlaylistUiState.Success
            showMessage("$reason Die bisherige Senderliste bleibt.")
        } else {
            uiState.value = PlaylistUiState.Error(reason)
        }
    }

    /**
     * Startet einen Sender. [zapContext] = Liste, in der danach gezappt wird (Standard: die
     * aktuelle Live-Liste); Zappen, Direktwahl und Rücksprung behalten die bisherige Liste.
     */
    fun selectChannel(channel: Channel, zapContext: List<Channel>? = null) {
        zapList = zapContext ?: visibleChannels.value
        startChannel(channel)
    }

    private fun startChannel(channel: Channel) {
        visibleChannels.value.indexOf(channel).takeIf { it >= 0 }?.let { lastFocusedIndex = it }
        // Für den Sender-Rücksprung den bisher laufenden Sender merken.
        selectedChannel.value?.takeIf { it.url != channel.url }?.let { previousChannel = it }
        selectedChannel.value = channel
        viewModelScope.launch {
            repository.saveLastChannel(channel.key)
            repository.addRecentChannel(channel.key)
        }
    }

    /** Sender zu einer festen Nummer (siehe [channelNumberIndex]); null = gibt es nicht. */
    fun channelForNumber(number: Int): Channel? = channelsByNumber.value[number]

    /** Direktwahl per Zifferntasten. */
    fun jumpToChannelNumber(number: Int): Boolean {
        val channel = channelForNumber(number) ?: return false
        startChannel(channel)
        return true
    }

    /** Springt zum zuvor gesehenen Sender zurück (klassische "letzter Sender"-Taste). */
    fun swapToPreviousChannel() {
        previousChannel?.takeUnless(::hiddenByParental)?.let(::startChannel)
    }

    /** Zappt vom aktuellen Sender aus um [delta] weiter (+1 = nächster, -1 = vorheriger). */
    fun zapChannel(delta: Int) {
        if (playingMedia.value != null) return // kein Zapping in VOD/Serien
        val list = zapList.ifEmpty { visibleChannels.value }
        val next = zapTarget(list, selectedChannel.value?.url, lastFocusedIndex, delta) ?: return
        startChannel(next)
    }

    fun toggleFavorite(channel: Channel) = toggleFavoriteKey(channel.key, channel.name)

    /** Favorit umschalten und mit "Rückgängig" bestätigen (Langdruck gibt sonst keine Rückmeldung). */
    private fun toggleFavoriteKey(key: String, title: String) {
        val wasFavorite = key in favorites.value
        viewModelScope.launch { repository.toggleFavorite(key) }
        showMessage(
            text = if (wasFavorite) "„$title“ aus den Favoriten entfernt" else "„$title“ zu den Favoriten hinzugefügt",
            actionLabel = "Rückgängig",
            action = { viewModelScope.launch { repository.toggleFavorite(key) } }
        )
    }

    fun showMessage(text: String, actionLabel: String? = null, action: (() -> Unit)? = null) {
        message.value = UiMessage(text, actionLabel, action)
    }

    // ---------- Favoriten für Filme/Serien (gleicher Favoriten-Speicher, eigene Keys) ----------

    fun vodFavKey(item: VodItem): String = xtream?.vodKey(item.id) ?: "vod:${item.id}"

    fun seriesFavKey(item: SeriesItem): String = xtream?.seriesKey(item.id) ?: "series:${item.id}"

    fun toggleVodFavorite(item: VodItem) = toggleFavoriteKey(vodFavKey(item), item.name)

    fun toggleSeriesFavorite(item: SeriesItem) = toggleFavoriteKey(seriesFavKey(item), item.name)

    // ---------- Programmführer ----------

    fun openEpgFor(channel: Channel) {
        epgChannel.value = channel
        loadArchiveInfo()
    }

    fun closeEpg() {
        epgChannel.value = null
    }

    /** Alle geladenen Sendungen eines Senders (für die Tagesprogramm-Ansicht). */
    fun programmesFor(channel: Channel): List<EpgProgramme> {
        val id = epgIdFor(channel) ?: return emptyList()
        return epgData[id] ?: emptyList()
    }

    /** Beschreibung einer Sendung (aus der Datenbank nachgeladen); null = keine vorhanden. */
    suspend fun descriptionOf(programme: EpgProgramme): String? = repository.programmeDescription(programme)

    // ---------- Erinnerungen ----------

    fun hasReminder(channel: Channel, programme: EpgProgramme): Boolean =
        reminders.value.any { it.channelKey == channel.key && it.startMs == programme.startMs }

    /** Erinnerung an eine kommende Sendung setzen bzw. wieder löschen. */
    fun toggleReminder(channel: Channel, programme: EpgProgramme, isTv: Boolean) {
        val reminder = Reminder(channel.key, channel.name, programme.title, programme.startMs)
        val context = getApplication<Application>()
        if (hasReminder(channel, programme)) {
            viewModelScope.launch { repository.updateReminders { list -> list.filter { it.id != reminder.id } } }
            ReminderWorker.cancel(context, reminder)
            showMessage("Erinnerung an „${programme.title}“ gelöscht")
            return
        }
        viewModelScope.launch {
            repository.updateReminders { list -> list.filter { it.id != reminder.id } + reminder }
            ReminderWorker.schedule(context, reminder)
        }
        if (isTv) {
            // Android TV und Fire TV blenden Benachrichtigungen nicht ein — dort nur in der App.
            showMessage("Erinnerung gesetzt – erscheint um ${clockLabel(programme.startMs)}, wenn ZekIPTV geöffnet ist")
        } else {
            notificationPermissionRequest.value = ReminderWorker.needsPermission(context)
            showMessage("Erinnerung an „${programme.title}“ gesetzt")
        }
    }

    /** Fällige Erinnerung in der App anzeigen (im Hintergrund übernimmt der [ReminderWorker]). */
    fun checkReminders() {
        if (!ReminderWorker.appVisible || dueReminder.value != null) return
        val now = System.currentTimeMillis()
        val due = reminders.value.filter { it.startMs - ReminderWorker.LEAD_MS <= now }.sortedBy { it.startMs }
        if (due.isEmpty()) return
        val current = due.lastOrNull { now < it.startMs + ReminderWorker.EXPIRY_MS }
        dueReminder.value = current
        // Angezeigte und abgelaufene austragen; weitere fällige folgen beim nächsten Durchlauf.
        val done = due.filter { it == current || now >= it.startMs + ReminderWorker.EXPIRY_MS }
        done.forEach { ReminderWorker.cancel(getApplication(), it) }
        val ids = done.map { it.id }.toSet()
        viewModelScope.launch { repository.updateReminders { list -> list.filter { it.id !in ids } } }
    }

    /** Schaltet auf den Sender einer Erinnerung um (Dialog oder Benachrichtigung). */
    fun openChannelByKey(key: String) {
        pendingChannelKey = key
        if (startupDone.value) openPendingChannel()
    }

    private fun openPendingChannel(): Boolean {
        val key = pendingChannelKey ?: return false
        pendingChannelKey = null
        val channel = allChannels.value.firstOrNull { it.key == key }
        if (channel == null || hiddenByParental(channel)) {
            showMessage("Der Sender ist in der aktuellen Playlist nicht vorhanden.")
            return false
        }
        playingMedia.value = null
        selectChannel(channel, channelsForGroup(null))
        return true
    }

    // ---------- Backup ----------

    fun exportBackup(target: Uri? = null) {
        viewModelScope.launch {
            runCatching { repository.exportBackup(target) }.fold(
                onSuccess = { showMessage("Backup gespeichert: $it") },
                onFailure = { showMessage("Backup fehlgeschlagen: ${it.message}") }
            )
        }
    }

    fun importBackup(source: Uri? = null) {
        // Import würde ausgeblendete Kategorien überschreiben — nur ohne aktive Sperre.
        if (parentalLocked) {
            showMessage("Import gesperrt — zuerst die Jugendschutz-PIN eingeben.")
            return
        }
        viewModelScope.launch {
            runCatching { repository.importBackup(source) }.fold(
                onSuccess = {
                    // Zustände neu einlesen und Playlist mit den importierten Daten laden.
                    url.value = repository.urlFlow.first()
                    themeMode.value = repository.themeFlow.first()
                    uiModeOverride.value = repository.uiModeFlow.first()
                    resizeMode.value = repository.resizeModeFlow.first()
                    autoFrameRate.value = repository.autoFrameRateFlow.first()
                    timeshift.value = repository.timeshiftFlow.first()
                    epgSources.value = repository.epgSourcesFlow.first()
                    autoplayLast.value = repository.autoplayFlow.first()
                    dpadZap.value = repository.dpadZapFlow.first()
                    vodSort.value = CatalogSort.of(repository.vodSortFlow.first())
                    seriesSort.value = CatalogSort.of(repository.seriesSortFlow.first())
                    playlists.value = repository.playlistsFlow.first()
                    xtreamLinks.value = repository.xtreamLinksFlow.first()
                    xtreamDismissed.value = repository.xtreamDismissedFlow.first()
                    // Sicherungen älterer Versionen enthalten noch Schlüssel mit Zugangsdaten.
                    repository.migrateStreamKeys(knownAccounts())
                    accountOf(url.value)?.let { repository.migrateProviderScope(providerHost(it.baseUrl)) }
                    resumePositions.value = repository.resumePositionsFlow.first()
                    loadedUrl = null // importierte Playlist komplett neu aufbauen
                    showMessage("Backup „$it“ importiert — Playlist wird geladen…")
                    if (url.value.isNotBlank()) loadPlaylist()
                },
                onFailure = { showMessage("Import fehlgeschlagen: ${it.message}") }
            )
        }
    }

    companion object {
        const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val UPDATE_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000
        const val FAVORITES_GROUP = "★ Favoriten"
        const val FAV_CATEGORY = "__favoriten__" // Pseudo-Kategorie für Filme/Serien
        private const val REFRESH_AFTER_MS = 12L * 60 * 60 * 1000 // EPG und Kataloge neu laden nach 12 h
        private const val EPG_RETRY_MS = 60L * 60 * 1000 // veraltetes EPG: nach einem Fehlschlag frühestens so
        private const val RETRY_DELAY_MS = 1_500L
        private const val UNLOCK_DURATION_MS = 10L * 60 * 1000
        private const val SEARCH_DEBOUNCE_MS = 250L
        private const val SLEEP_WARNING_SECONDS = 60
        private val EPISODE_SUFFIX = Regex(" S\\d+E\\d+ – .*$")
        private val EMPTY_EPG = EpgNowNext(null, null, null)
    }
}
