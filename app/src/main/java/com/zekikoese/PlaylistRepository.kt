package com.zekikoese

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "iptv_prefs")

// Prozessweit: ViewModel und RefreshWorker nutzen eigene Repository-Instanzen.
private val channelsLock = Mutex()

/** Eine gespeicherte Playlist (Name + M3U-URL) im Playlist-Manager. */
data class PlaylistEntry(val name: String, val url: String)

/**
 * Anzeige-Metadaten eines gestarteten VOD/Episoden-Streams für die "Weiter schauen"-Reihe.
 * Nötig, weil [PlaylistRepository]s Resume-Positionen nur URL→Position speichern und die
 * Xtream-Kataloge (Titel/Poster) erst lazy geladen werden.
 */
data class WatchMeta(
    val title: String,
    val poster: String?,
    val ts: Long,
    val durationMs: Long = 0L,
    /** Adresse beim letzten Start (der Schlüssel der Map enthält keine Zugangsdaten mehr). */
    val url: String = "",
    /** Serie der Episode — damit nach „Weiter schauen“ die nächste Folge bekannt ist. */
    val seriesId: Int? = null,
    /** Nächste Folge einer Serie: steht in der Reihe, obwohl sie noch nicht angefangen ist. */
    val upNext: Boolean = false,
    /** Kategorie als "Anbieter|ID" für den Jugendschutz ("Anbieter|" = ohne); null = unbekannt. */
    val category: String? = null
)

/** Erinnerung an eine kommende Sendung (TV-Guide). */
data class Reminder(val channelKey: String, val channelName: String, val title: String, val startMs: Long) {
    val id: String get() = "$startMs|$channelKey"
}

/** Gespeicherter EPG-Stand; [savedAt] = Zeitpunkt des Abrufs. */
data class EpgCache(
    val programmes: Map<String, List<EpgProgramme>>,
    val nameToId: Map<String, String>,
    val savedAt: Long
)

/**
 * Persistiert App-Daten: aktive M3U-URL, geparste Kanäle (als JSON), Favoriten,
 * gespeicherte Playlists, Theme-Modus und EPG-Quellen — damit die App nach einem
 * Neustart ohne erneute Eingabe / erneuten Netzabruf startet.
 */
class PlaylistRepository(private val context: Context) {

    private object Keys {
        val URL = stringPreferencesKey("m3u_url")
        // Nur noch für die Migration: Kanäle liegen jetzt in [channelsFile].
        val LEGACY_CHANNELS = stringPreferencesKey("channels_json")
        val FAVORITES = stringSetPreferencesKey("favorite_urls")
        val PLAYLISTS = stringPreferencesKey("playlists_json")
        val THEME = stringPreferencesKey("theme_mode") // dark | light | system
        val EPG_SOURCES = stringSetPreferencesKey("epg_sources")
        val AUTOPLAY = stringPreferencesKey("autoplay_last") // "true"/"false"
        val LAST_CHANNEL = stringPreferencesKey("last_channel_url")
        val RESUME = stringPreferencesKey("resume_positions_json") // {url: positionMs}
        val RECENT_CHANNELS = stringPreferencesKey("recent_channels_json") // ["url", ...] neueste zuerst
        val WATCH_META = stringPreferencesKey("watch_meta_json") // {url: {title, poster, ts, duration}}
        val HIDDEN_GROUPS = stringSetPreferencesKey("hidden_groups") // ausgeblendete Live-Kategorien
        val HIDDEN_VOD = stringSetPreferencesKey("hidden_vod_categories") // ausgeblendete Film-Kategorien (IDs)
        val HIDDEN_SERIES = stringSetPreferencesKey("hidden_series_categories") // ausgeblendete Serien-Kategorien (IDs)
        val SEARCH_HISTORY = stringPreferencesKey("search_history_json") // ["query", ...] neueste zuerst
        val UI_MODE = stringPreferencesKey("ui_mode") // auto | tv | phone
        val RESIZE_MODE = stringPreferencesKey("resize_mode") // fit | zoom | fill
        val AUTO_FRAME_RATE = stringPreferencesKey("auto_frame_rate") // "true"/"false" (nur TV)
        val TIMESHIFT = stringPreferencesKey("timeshift") // "true"/"false"
        val LAST_UPDATE_CHECK = stringPreferencesKey("last_update_check") // ms
        val DISMISSED_UPDATE = stringPreferencesKey("dismissed_update") // Version, deren Hinweis weggeklickt wurde
        val PARENTAL_PIN = stringPreferencesKey("parental_pin") // leer/fehlend = kein Jugendschutz
        // M3U-Playlist-URL -> aus den Streams erkannter Xtream-Zugang {base, user, pass}
        val XTREAM_LINKS = stringPreferencesKey("xtream_links_json")
        // Playlists, für die der Nutzer die Xtream-Erkennung abgelehnt hat
        val XTREAM_DISMISSED = stringSetPreferencesKey("xtream_dismissed")
        val WATCHED = stringPreferencesKey("watched_json") // ["key", ...] älteste zuerst
        val VOD_SORT = stringPreferencesKey("vod_sort")
        val SERIES_SORT = stringPreferencesKey("series_sort")
        val DPAD_ZAP = stringPreferencesKey("dpad_zap") // "true"/"false": HOCH/RUNTER zappt (TV)
        val REMINDERS = stringPreferencesKey("reminders_json")
        // Playlist-URL -> automatisch ergänzte EPG-Quellen (werden mit der Playlist entfernt)
        val AUTO_EPG = stringPreferencesKey("auto_epg_json")
    }

    private companion object {
        const val MAX_RECENT_CHANNELS = 15
        const val MAX_WATCH_META = 30
        const val MAX_SEARCH_HISTORY = 8
        const val MAX_RESUME_POSITIONS = 100
        const val MAX_WATCHED = 3000
    }

    val urlFlow: Flow<String> = context.dataStore.data.map { it[Keys.URL] ?: "" }

    val favoritesFlow: Flow<Set<String>> = context.dataStore.data.map { it[Keys.FAVORITES] ?: emptySet() }

    val playlistsFlow: Flow<List<PlaylistEntry>> = context.dataStore.data.map { prefs ->
        prefs[Keys.PLAYLISTS]?.let(::decodePlaylists) ?: emptyList()
    }

    val themeFlow: Flow<String> = context.dataStore.data.map { it[Keys.THEME] ?: "dark" }

    val epgSourcesFlow: Flow<Set<String>> = context.dataStore.data.map { it[Keys.EPG_SOURCES] ?: emptySet() }

    val autoplayFlow: Flow<Boolean> = context.dataStore.data.map { it[Keys.AUTOPLAY] == "true" }

    val lastChannelFlow: Flow<String> = context.dataStore.data.map { it[Keys.LAST_CHANNEL] ?: "" }

    val resumePositionsFlow: Flow<Map<String, Long>> = context.dataStore.data.map { prefs ->
        prefs[Keys.RESUME]?.let(::decodeResume) ?: emptyMap()
    }

    val recentChannelsFlow: Flow<List<String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.RECENT_CHANNELS]?.let(::decodeStringList) ?: emptyList()
    }

    val watchMetaFlow: Flow<Map<String, WatchMeta>> = context.dataStore.data.map { prefs ->
        prefs[Keys.WATCH_META]?.let(::decodeWatchMeta) ?: emptyMap()
    }

    val hiddenGroupsFlow: Flow<Set<String>> = context.dataStore.data.map { it[Keys.HIDDEN_GROUPS] ?: emptySet() }

    val hiddenVodCategoriesFlow: Flow<Set<String>> = context.dataStore.data.map { it[Keys.HIDDEN_VOD] ?: emptySet() }

    val hiddenSeriesCategoriesFlow: Flow<Set<String>> = context.dataStore.data.map { it[Keys.HIDDEN_SERIES] ?: emptySet() }

    val searchHistoryFlow: Flow<List<String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.SEARCH_HISTORY]?.let(::decodeStringList) ?: emptyList()
    }

    val uiModeFlow: Flow<String> = context.dataStore.data.map { it[Keys.UI_MODE] ?: "auto" }

    val resizeModeFlow: Flow<String> = context.dataStore.data.map { it[Keys.RESIZE_MODE] ?: "fit" }

    val autoFrameRateFlow: Flow<Boolean> = context.dataStore.data.map { it[Keys.AUTO_FRAME_RATE] == "true" }

    val timeshiftFlow: Flow<Boolean> = context.dataStore.data.map { it[Keys.TIMESHIFT] == "true" }

    val lastUpdateCheckFlow: Flow<Long> = context.dataStore.data.map { it[Keys.LAST_UPDATE_CHECK]?.toLongOrNull() ?: 0L }

    val dismissedUpdateFlow: Flow<String> = context.dataStore.data.map { it[Keys.DISMISSED_UPDATE] ?: "" }

    suspend fun saveLastUpdateCheck(timeMs: Long) {
        context.dataStore.edit { it[Keys.LAST_UPDATE_CHECK] = timeMs.toString() }
    }

    suspend fun saveDismissedUpdate(version: String) {
        context.dataStore.edit { it[Keys.DISMISSED_UPDATE] = version }
    }

    val parentalPinFlow: Flow<String> = context.dataStore.data.map { it[Keys.PARENTAL_PIN] ?: "" }

    val xtreamLinksFlow: Flow<Map<String, XtreamAccount>> = context.dataStore.data.map { prefs ->
        prefs[Keys.XTREAM_LINKS]?.let(::decodeXtreamLinks) ?: emptyMap()
    }

    val xtreamDismissedFlow: Flow<Set<String>> =
        context.dataStore.data.map { it[Keys.XTREAM_DISMISSED] ?: emptySet() }

    val watchedFlow: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.WATCHED]?.let(::decodeStringList)?.toSet() ?: emptySet()
    }

    val vodSortFlow: Flow<String> = context.dataStore.data.map { it[Keys.VOD_SORT] ?: "" }

    val seriesSortFlow: Flow<String> = context.dataStore.data.map { it[Keys.SERIES_SORT] ?: "" }

    val dpadZapFlow: Flow<Boolean> = context.dataStore.data.map { it[Keys.DPAD_ZAP] == "true" }

    val remindersFlow: Flow<List<Reminder>> = context.dataStore.data.map { prefs ->
        prefs[Keys.REMINDERS]?.let(::decodeReminders) ?: emptyList()
    }

    suspend fun saveVodSort(sort: String) {
        context.dataStore.edit { it[Keys.VOD_SORT] = sort }
    }

    suspend fun saveSeriesSort(sort: String) {
        context.dataStore.edit { it[Keys.SERIES_SORT] = sort }
    }

    suspend fun saveDpadZap(enabled: Boolean) {
        context.dataStore.edit { it[Keys.DPAD_ZAP] = enabled.toString() }
    }

    /** Ändert die Erinnerungen in einem Schritt (Worker und App greifen beide darauf zu). */
    suspend fun updateReminders(change: (List<Reminder>) -> List<Reminder>) {
        context.dataStore.edit { prefs ->
            val updated = change(prefs[Keys.REMINDERS]?.let(::decodeReminders) ?: emptyList())
            prefs[Keys.REMINDERS] = JSONArray().apply {
                updated.forEach {
                    put(
                        JSONObject().put("key", it.channelKey).put("channel", it.channelName)
                            .put("title", it.title).put("start", it.startMs)
                    )
                }
            }.toString()
        }
    }

    private fun decodeReminders(json: String): List<Reminder> = try {
        val array = JSONArray(json)
        List(array.length()) { i ->
            val o = array.getJSONObject(i)
            Reminder(o.getString("key"), o.optString("channel"), o.optString("title"), o.getLong("start"))
        }
    } catch (e: Exception) {
        emptyList()
    }

    /** Titel als gesehen markieren bzw. die Markierung entfernen. */
    suspend fun setWatched(key: String, watched: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.WATCHED] = updatedWatched(prefs[Keys.WATCHED], key, watched)
            if (watched) updateWatchMeta(prefs, key) { it.copy(upNext = false) }
        }
    }

    private fun updateWatchMeta(prefs: MutablePreferences, key: String, change: (WatchMeta) -> WatchMeta) {
        val meta = prefs[Keys.WATCH_META]?.let(::decodeWatchMeta) ?: return
        val existing = meta[key] ?: return
        val updated = change(existing)
        if (updated != existing) prefs[Keys.WATCH_META] = encodeWatchMeta(meta + (key to updated))
    }

    /** Entfernt Titel aus „Weiter schauen“ — samt Wiedergabeposition. */
    suspend fun removeWatching(keys: Set<String>) {
        context.dataStore.edit { prefs ->
            prefs[Keys.WATCH_META]?.let { prefs[Keys.WATCH_META] = encodeWatchMeta(decodeWatchMeta(it) - keys) }
            prefs[Keys.RESUME]?.let { prefs[Keys.RESUME] = JSONObject((decodeResume(it) - keys) as Map<*, *>).toString() }
        }
    }

    /**
     * Trägt fehlende Kategorien in „Weiter schauen“ nach (Einträge älterer Versionen), damit der
     * Jugendschutz sie beurteilen kann. [catalog] = Kennung des gespeicherten Katalogs.
     */
    suspend fun fillWatchCategories(catalog: String, host: String) = withContext(Dispatchers.IO) {
        val found = watchMetaFlow.first().filterValues { it.category == null }.mapNotNull { (key, meta) ->
            val category = when {
                key.startsWith("xt:$host/movie/") -> key.substringAfterLast('/').toIntOrNull()?.let {
                    runCatching { database.categoryOf("vod", catalog, it) }.getOrNull()
                }
                key.startsWith("xt:$host/series/") -> meta.seriesId?.let {
                    runCatching { database.categoryOf("series", catalog, it) }.getOrNull()
                }
                else -> null
            }
            category?.let { key to "$host|$it" }
        }
        if (found.isEmpty()) return@withContext
        context.dataStore.edit { prefs ->
            found.forEach { (key, category) -> updateWatchMeta(prefs, key) { it.copy(category = category) } }
        }
    }

    private fun updatedWatched(json: String?, key: String, watched: Boolean): String {
        val others = (json?.let(::decodeStringList) ?: emptyList()).filter { it != key }
        return JSONArray((if (watched) others + key else others).takeLast(MAX_WATCHED)).toString()
    }

    /** Automatisch ergänzte EPG-Quellen einer Playlist — auch solche, die der Nutzer wieder entfernt hat. */
    suspend fun autoEpgSources(playlistUrl: String): Set<String> =
        context.dataStore.data.first()[Keys.AUTO_EPG]?.let(::decodeStringSets)?.get(playlistUrl).orEmpty()

    /** Merkt, welche EPG-Quellen automatisch zu einer Playlist gehören. */
    suspend fun addAutoEpgSources(playlistUrl: String, sources: Collection<String>) {
        if (sources.isEmpty()) return
        context.dataStore.edit { prefs ->
            val map = prefs[Keys.AUTO_EPG]?.let(::decodeStringSets) ?: emptyMap()
            prefs[Keys.AUTO_EPG] = encodeStringSets(map + (playlistUrl to (map[playlistUrl].orEmpty() + sources)))
        }
    }

    /**
     * Vergisst eine Playlist und liefert ihre automatisch ergänzten EPG-Quellen, die keine andere
     * Playlist mehr braucht.
     */
    suspend fun takeAutoEpgSources(playlistUrl: String): Set<String> {
        var orphans = emptySet<String>()
        context.dataStore.edit { prefs ->
            val map = prefs[Keys.AUTO_EPG]?.let(::decodeStringSets) ?: emptyMap()
            val rest = map - playlistUrl
            orphans = map[playlistUrl].orEmpty() - rest.values.flatten().toSet()
            prefs[Keys.AUTO_EPG] = encodeStringSets(rest)
        }
        return orphans
    }

    private fun encodeStringSets(map: Map<String, Set<String>>): String =
        JSONObject().apply { map.forEach { (key, values) -> put(key, JSONArray(values.toList())) } }.toString()

    private fun decodeStringSets(json: String): Map<String, Set<String>> = try {
        val root = JSONObject(json)
        buildMap { root.keys().forEach { put(it, decodeStringList(root.getJSONArray(it).toString()).toSet()) } }
    } catch (e: Exception) {
        emptyMap()
    }

    /**
     * Stellt ältere Einträge auf Schlüssel ohne Zugangsdaten um (siehe StreamKeys.kt) — Favoriten,
     * Verlauf, Positionen, „Weiter schauen“ und letzter Sender. Schreibt nur, wenn sich etwas ändert.
     */
    suspend fun migrateStreamKeys(accounts: Collection<XtreamAccount>) {
        if (accounts.isEmpty()) return
        fun convert(key: String): String {
            if ("://" !in key) return key
            for (account in accounts) streamKey(key, account).let { if (it != key) return it }
            return key
        }
        val prefs = context.dataStore.data.first()
        val stored = prefs[Keys.FAVORITES].orEmpty() +
            prefs[Keys.RECENT_CHANNELS]?.let(::decodeStringList).orEmpty() +
            prefs[Keys.RESUME]?.let(::decodeResume)?.keys.orEmpty() +
            prefs[Keys.WATCH_META]?.let(::decodeWatchMeta)?.keys.orEmpty() +
            listOfNotNull(prefs[Keys.LAST_CHANNEL])
        if (stored.none { convert(it) != it }) return
        context.dataStore.edit { p ->
            p[Keys.FAVORITES]?.let { p[Keys.FAVORITES] = it.mapTo(HashSet(), ::convert) }
            p[Keys.RECENT_CHANNELS]?.let { json ->
                p[Keys.RECENT_CHANNELS] = JSONArray(decodeStringList(json).map(::convert).distinct()).toString()
            }
            p[Keys.LAST_CHANNEL]?.let { p[Keys.LAST_CHANNEL] = convert(it) }
            p[Keys.RESUME]?.let { json ->
                p[Keys.RESUME] = JSONObject(decodeResume(json).mapKeys { convert(it.key) } as Map<*, *>).toString()
            }
            p[Keys.WATCH_META]?.let { json ->
                p[Keys.WATCH_META] = encodeWatchMeta(
                    decodeWatchMeta(json).entries.associate { (key, meta) ->
                        convert(key) to if (meta.url.isEmpty()) meta.copy(url = key) else meta
                    }
                )
            }
        }
    }

    /**
     * Ältere Versionen speicherten ausgeblendete Kategorien und Serien-Favoriten nur mit ihrer
     * Nummer — die beim nächsten Anbieter etwas anderes bedeutet. Sie werden einmalig dem
     * Anbieter [host] zugeordnet.
     */
    suspend fun migrateProviderScope(host: String) {
        fun scopedCategory(id: String) = if ('|' in id) id else "$host|$id"
        fun scopedFavorite(key: String) =
            if (key.startsWith("series:")) "xt:$host/show/${key.removePrefix("series:")}" else key
        val prefs = context.dataStore.data.first()
        val categories = prefs[Keys.HIDDEN_VOD].orEmpty() + prefs[Keys.HIDDEN_SERIES].orEmpty()
        if (categories.none { '|' !in it } && prefs[Keys.FAVORITES].orEmpty().none { it.startsWith("series:") }) return
        context.dataStore.edit { p ->
            p[Keys.HIDDEN_VOD]?.let { p[Keys.HIDDEN_VOD] = it.mapTo(HashSet(), ::scopedCategory) }
            p[Keys.HIDDEN_SERIES]?.let { p[Keys.HIDDEN_SERIES] = it.mapTo(HashSet(), ::scopedCategory) }
            p[Keys.FAVORITES]?.let { p[Keys.FAVORITES] = it.mapTo(HashSet(), ::scopedFavorite) }
        }
    }

    suspend fun saveUrl(url: String) {
        context.dataStore.edit { it[Keys.URL] = url }
    }

    // ---------- Kanäle (SQLite, siehe AppDatabase) ----------
    // Nicht in DataStore: dort würde jeder Favoriten-Toggle / jede Resume-Sicherung die komplette
    // Liste neu schreiben. Frühere Versionen nutzten channels.json bzw. einen DataStore-Eintrag —
    // beides wird beim ersten Laden übernommen und entfernt.

    private val database: AppDatabase get() = AppDatabase.get(context)
    private val legacyChannelsFile: File get() = File(context.filesDir, "channels.json")

    /** [source] = Adresse der Playlist, aus der die Sender stammen. */
    suspend fun saveChannels(channels: List<Channel>, source: String = "") {
        withContext(Dispatchers.IO) {
            channelsLock.withLock { database.replaceChannels(channels, source) }
        }
    }

    suspend fun channelsSavedAt(): Long? = withContext(Dispatchers.IO) {
        runCatching { database.channelsSavedAt() }.getOrNull()
    }

    suspend fun channelsSource(): String? = withContext(Dispatchers.IO) {
        runCatching { database.channelsSource() }.getOrNull()
    }

    /** Lädt die gespeicherten Kanäle; übernimmt einmalig ältere Speicherformate. */
    suspend fun loadChannels(): List<Channel> = withContext(Dispatchers.IO) {
        channelsLock.withLock {
            if (database.hasChannels()) {
                cleanUpLegacyChannels()
                return@withContext database.readChannels()
            }
            val migrated = legacyChannelsFile.takeIf { it.exists() }
                ?.let { runCatching { decodeChannels(it.readText()) }.getOrNull() }
                ?: context.dataStore.data.first()[Keys.LEGACY_CHANNELS]?.let(::decodeChannels)
                ?: emptyList()
            if (migrated.isNotEmpty()) database.replaceChannels(migrated)
            cleanUpLegacyChannels()
            migrated
        }
    }

    private suspend fun cleanUpLegacyChannels() {
        if (legacyChannelsFile.exists()) legacyChannelsFile.delete()
        if (context.dataStore.data.first()[Keys.LEGACY_CHANNELS] != null) {
            context.dataStore.edit { it.remove(Keys.LEGACY_CHANNELS) }
        }
    }

    suspend fun toggleFavorite(url: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.FAVORITES] ?: emptySet()
            prefs[Keys.FAVORITES] = if (url in current) current - url else current + url
        }
    }

    suspend fun savePlaylists(playlists: List<PlaylistEntry>) {
        context.dataStore.edit { it[Keys.PLAYLISTS] = encodePlaylists(playlists) }
    }

    suspend fun saveTheme(mode: String) {
        context.dataStore.edit { it[Keys.THEME] = mode }
    }

    suspend fun saveEpgSources(sources: Set<String>) {
        context.dataStore.edit { it[Keys.EPG_SOURCES] = sources }
    }

    suspend fun saveAutoplay(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTOPLAY] = enabled.toString() }
    }

    suspend fun saveUiMode(mode: String) {
        context.dataStore.edit { it[Keys.UI_MODE] = mode }
    }

    suspend fun saveResizeMode(mode: String) {
        context.dataStore.edit { it[Keys.RESIZE_MODE] = mode }
    }

    suspend fun saveAutoFrameRate(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_FRAME_RATE] = enabled.toString() }
    }

    suspend fun saveTimeshift(enabled: Boolean) {
        context.dataStore.edit { it[Keys.TIMESHIFT] = enabled.toString() }
    }

    /** Verknüpft (oder mit null: löst) einen erkannten Xtream-Zugang mit einer M3U-Playlist. */
    suspend fun saveXtreamLink(playlistUrl: String, account: XtreamAccount?) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.XTREAM_LINKS]?.let(::decodeXtreamLinks) ?: emptyMap()
            val updated = if (account != null) current + (playlistUrl to account) else current - playlistUrl
            prefs[Keys.XTREAM_LINKS] = encodeXtreamLinks(updated)
        }
    }

    suspend fun dismissXtream(playlistUrl: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.XTREAM_DISMISSED] = (prefs[Keys.XTREAM_DISMISSED] ?: emptySet()) + playlistUrl
        }
    }

    private fun encodeXtreamLinks(links: Map<String, XtreamAccount>): String {
        val root = JSONObject()
        links.forEach { (url, a) ->
            root.put(url, JSONObject().put("base", a.baseUrl).put("user", a.username).put("pass", a.password))
        }
        return root.toString()
    }

    private fun decodeXtreamLinks(json: String): Map<String, XtreamAccount> = try {
        val root = JSONObject(json)
        buildMap {
            root.keys().forEach { url ->
                val o = root.getJSONObject(url)
                put(url, XtreamAccount(o.getString("base"), o.getString("user"), o.getString("pass")))
            }
        }
    } catch (e: Exception) {
        emptyMap()
    }

    suspend fun saveParentalPin(pin: String?) {
        context.dataStore.edit { prefs ->
            if (pin.isNullOrEmpty()) prefs.remove(Keys.PARENTAL_PIN) else prefs[Keys.PARENTAL_PIN] = pin
        }
    }

    suspend fun saveLastChannel(url: String) {
        context.dataStore.edit { it[Keys.LAST_CHANNEL] = url }
    }

    /** Ersetzt die ausgeblendeten Live-Kategorien (z. B. „Alle ausblenden“). */
    suspend fun saveHiddenGroups(groups: Set<String>) {
        context.dataStore.edit { it[Keys.HIDDEN_GROUPS] = groups }
    }

    suspend fun saveHiddenVodCategories(ids: Set<String>) {
        context.dataStore.edit { it[Keys.HIDDEN_VOD] = ids }
    }

    suspend fun saveHiddenSeriesCategories(ids: Set<String>) {
        context.dataStore.edit { it[Keys.HIDDEN_SERIES] = ids }
    }

    /** Merkt einen Suchbegriff für den Suchverlauf (Dedupe, neueste zuerst, begrenzt). */
    suspend fun addSearchQuery(query: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.SEARCH_HISTORY]?.let(::decodeStringList) ?: emptyList()
            val updated = (listOf(query) + current.filter { !it.equals(query, ignoreCase = true) })
                .take(MAX_SEARCH_HISTORY)
            prefs[Keys.SEARCH_HISTORY] = JSONArray(updated).toString()
        }
    }

    /** Merkt einen Sender als zuletzt gesehen (Dedupe, neueste zuerst, begrenzt). */
    suspend fun addRecentChannel(url: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.RECENT_CHANNELS]?.let(::decodeStringList) ?: emptyList()
            val updated = (listOf(url) + current.filter { it != url }).take(MAX_RECENT_CHANNELS)
            prefs[Keys.RECENT_CHANNELS] = JSONArray(updated).toString()
        }
    }

    /** Speichert Titel/Poster eines gestarteten VOD/Episoden-Streams für "Weiter schauen". */
    suspend fun saveWatchMeta(
        key: String, url: String, title: String, poster: String?,
        seriesId: Int? = null, category: String? = null, upNext: Boolean = false
    ) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.WATCH_META]?.let(::decodeWatchMeta)?.toMutableMap() ?: mutableMapOf()
            val existing = current[key]
            current[key] = WatchMeta(
                title, poster, System.currentTimeMillis(), existing?.durationMs ?: 0L, url, seriesId,
                // Bleibt gesetzt, bis die Folge zu Ende ist — sonst verschwände sie nach kurzem Hineinsehen.
                upNext = upNext || existing?.upNext == true,
                category = category ?: existing?.category
            )
            val trimmed = current.entries
                .sortedByDescending { it.value.ts }
                .take(MAX_WATCH_META)
                .associate { it.key to it.value }
            prefs[Keys.WATCH_META] = encodeWatchMeta(trimmed)
        }
    }

    /**
     * Speichert die Wiedergabeposition eines VOD-Titels (0 = zurücksetzen/fertig gesehen) und
     * ergänzt die Gesamtdauer in den Watch-Metadaten (erst der Player kennt sie) — in einem
     * einzigen Schreibvorgang. [finished] setzt zusätzlich den Gesehen-Haken.
     */
    suspend fun saveProgress(url: String, positionMs: Long, durationMs: Long, finished: Boolean = false) {
        context.dataStore.edit { prefs ->
            val resumes = prefs[Keys.RESUME]?.let(::decodeResume) ?: emptyMap()
            prefs[Keys.RESUME] = JSONObject(
                updatedResumePositions(resumes, url, positionMs, MAX_RESUME_POSITIONS) as Map<*, *>
            ).toString()
            if (finished) prefs[Keys.WATCHED] = updatedWatched(prefs[Keys.WATCHED], url, true)
            updateWatchMeta(prefs, url) {
                it.copy(
                    durationMs = if (durationMs > 0) durationMs else it.durationMs,
                    upNext = it.upNext && !finished
                )
            }
        }
    }

    // ---------- EPG-Cache (SQLite, damit kein Download bei jedem Start nötig ist) ----------

    suspend fun saveEpgCache(
        programmes: Map<String, List<EpgProgramme>>,
        nameToId: Map<String, String>,
        keepIds: Set<String> = emptySet()
    ) = withContext(Dispatchers.IO) {
        runCatching { database.replaceEpg(programmes, nameToId, keepIds) }
    }

    /** Beschreibung einer Sendung (nicht im Speicher gehalten). */
    suspend fun programmeDescription(programme: EpgProgramme): String? = withContext(Dispatchers.IO) {
        runCatching { database.programmeDescription(programme.channelId, programme.startMs) }.getOrNull()
    }

    // ---------- Film-/Serien-Katalog ----------

    suspend fun loadVodCatalog(host: String) = withContext(Dispatchers.IO) {
        runCatching { database.readVod(host) }.getOrNull()
    }

    suspend fun loadSeriesCatalog(host: String) = withContext(Dispatchers.IO) {
        runCatching { database.readSeries(host) }.getOrNull()
    }

    suspend fun saveVodCatalog(host: String, categories: Map<String, String>, items: List<VodItem>) =
        withContext(Dispatchers.IO) { runCatching { database.replaceVod(host, categories, items) } }

    suspend fun saveSeriesCatalog(host: String, categories: Map<String, String>, items: List<SeriesItem>) =
        withContext(Dispatchers.IO) { runCatching { database.replaceSeries(host, categories, items) } }

    suspend fun clearEpgCache() = withContext(Dispatchers.IO) {
        runCatching { database.clearEpg() }
    }

    /**
     * Lädt den gespeicherten EPG-Stand — auch einen älteren: Die Daten reichen 36 h voraus und
     * sind besser als ein leerer Programmführer. Ob neu geladen werden muss, zeigt savedAt.
     */
    suspend fun loadEpgCache(): EpgCache? = withContext(Dispatchers.IO) {
        // Alter JSON-Cache früherer Versionen: nicht migrieren (ist ohnehin nach 12 h veraltet).
        File(context.filesDir, "epg_cache.json").takeIf { it.exists() }?.delete()
        runCatching {
            val savedAt = database.epgSavedAt() ?: return@runCatching null
            database.readEpg(Long.MAX_VALUE)?.let { (programmes, names) -> EpgCache(programmes, names, savedAt) }
        }.getOrNull()
    }

    private fun decodeResume(json: String): Map<String, Long> = try {
        val obj = JSONObject(json)
        buildMap { obj.keys().forEach { put(it, obj.getLong(it)) } }
    } catch (e: Exception) {
        emptyMap()
    }

    private fun decodeStringList(json: String): List<String> = try {
        val array = JSONArray(json)
        buildList { for (i in 0 until array.length()) add(array.getString(i)) }
    } catch (e: Exception) {
        emptyList()
    }

    private fun encodeWatchMeta(meta: Map<String, WatchMeta>): String {
        val root = JSONObject()
        meta.forEach { (url, m) ->
            root.put(url, JSONObject().apply {
                put("title", m.title)
                put("poster", m.poster ?: JSONObject.NULL)
                put("ts", m.ts)
                put("duration", m.durationMs)
                put("url", m.url)
                m.seriesId?.let { put("series", it) }
                if (m.upNext) put("next", true)
                m.category?.let { put("category", it) }
            })
        }
        return root.toString()
    }

    private fun decodeWatchMeta(json: String): Map<String, WatchMeta> = try {
        val root = JSONObject(json)
        buildMap {
            root.keys().forEach { url ->
                val obj = root.getJSONObject(url)
                put(
                    url,
                    WatchMeta(
                        title = obj.optString("title"),
                        poster = obj.optString("poster").ifEmpty { null }?.takeIf { it != "null" },
                        ts = obj.optLong("ts"),
                        durationMs = obj.optLong("duration"),
                        // Ältere Einträge: dort war der Schlüssel zugleich die Adresse.
                        url = obj.optString("url").ifEmpty { if ("://" in url) url else "" },
                        seriesId = if (obj.has("series")) obj.optInt("series") else null,
                        upNext = obj.optBoolean("next"),
                        category = if (obj.has("category")) obj.optString("category") else null
                    )
                )
            }
        }
    } catch (e: Exception) {
        emptyMap()
    }

    // ---------- Backup (Playlists, Favoriten, EPG-Quellen, Einstellungen) ----------

    // Fallback ohne Dateiauswahl (Fire TV hat meist keinen System-Dateidialog).
    private val backupFile: File
        get() = File(context.getExternalFilesDir(null), "zekiptv-backup.json")

    /**
     * Schreibt alle Einstellungen als JSON — in die gewählte Datei ([target]) oder in den
     * App-Ordner. Gibt eine Ortsbeschreibung für die Statusmeldung zurück.
     */
    suspend fun exportBackup(target: Uri? = null): String = withContext(Dispatchers.IO) {
        val prefs = context.dataStore.data.first()
        val root = JSONObject().apply {
            put("url", prefs[Keys.URL] ?: "")
            put("playlists", prefs[Keys.PLAYLISTS] ?: "[]")
            put("favorites", JSONArray((prefs[Keys.FAVORITES] ?: emptySet()).toList()))
            put("epgSources", JSONArray((prefs[Keys.EPG_SOURCES] ?: emptySet()).toList()))
            put("theme", prefs[Keys.THEME] ?: "dark")
            put("autoplay", prefs[Keys.AUTOPLAY] ?: "false")
            put("recentChannels", prefs[Keys.RECENT_CHANNELS] ?: "[]")
            put("watchMeta", prefs[Keys.WATCH_META] ?: "{}")
            put("hiddenGroups", JSONArray((prefs[Keys.HIDDEN_GROUPS] ?: emptySet()).toList()))
            put("hiddenVodCategories", JSONArray((prefs[Keys.HIDDEN_VOD] ?: emptySet()).toList()))
            put("hiddenSeriesCategories", JSONArray((prefs[Keys.HIDDEN_SERIES] ?: emptySet()).toList()))
            put("uiMode", prefs[Keys.UI_MODE] ?: "auto")
            put("resizeMode", prefs[Keys.RESIZE_MODE] ?: "fit")
            put("autoFrameRate", prefs[Keys.AUTO_FRAME_RATE] ?: "false")
            put("timeshift", prefs[Keys.TIMESHIFT] ?: "false")
            put("resumePositions", prefs[Keys.RESUME] ?: "{}")
            put("watched", prefs[Keys.WATCHED] ?: "[]")
            put("vodSort", prefs[Keys.VOD_SORT] ?: "")
            put("seriesSort", prefs[Keys.SERIES_SORT] ?: "")
            put("dpadZap", prefs[Keys.DPAD_ZAP] ?: "false")
            put("autoEpg", prefs[Keys.AUTO_EPG] ?: "{}")
            put("xtreamLinks", prefs[Keys.XTREAM_LINKS] ?: "{}")
            put("xtreamDismissed", JSONArray((prefs[Keys.XTREAM_DISMISSED] ?: emptySet()).toList()))
        }
        val json = root.toString(2)
        if (target != null) {
            val out = context.contentResolver.openOutputStream(target, "wt")
                ?: throw java.io.IOException("Datei kann nicht geschrieben werden")
            out.bufferedWriter().use { it.write(json) }
            displayName(target)
        } else {
            backupFile.writeText(json)
            backupFile.absolutePath
        }
    }

    /** Liest ein Backup ([source] oder App-Ordner) und übernimmt alle Einstellungen. */
    suspend fun importBackup(source: Uri? = null): String = withContext(Dispatchers.IO) {
        val text = if (source != null) {
            val input = context.contentResolver.openInputStream(source)
                ?: throw java.io.IOException("Datei kann nicht gelesen werden")
            input.bufferedReader().use { it.readText() }
        } else {
            backupFile.readText()
        }
        val root = parseBackup(text)
        fun jsonToSet(name: String): Set<String> {
            val array = root.optJSONArray(name) ?: JSONArray()
            return buildSet { for (i in 0 until array.length()) add(array.getString(i)) }
        }
        context.dataStore.edit { prefs ->
            prefs[Keys.URL] = root.optString("url")
            prefs[Keys.PLAYLISTS] = root.optString("playlists", "[]")
            prefs[Keys.FAVORITES] = jsonToSet("favorites")
            prefs[Keys.EPG_SOURCES] = jsonToSet("epgSources")
            prefs[Keys.THEME] = root.optString("theme", "dark")
            prefs[Keys.AUTOPLAY] = root.optString("autoplay", "false")
            prefs[Keys.RECENT_CHANNELS] = root.optString("recentChannels", "[]")
            prefs[Keys.WATCH_META] = root.optString("watchMeta", "{}")
            prefs[Keys.HIDDEN_GROUPS] = jsonToSet("hiddenGroups")
            prefs[Keys.HIDDEN_VOD] = jsonToSet("hiddenVodCategories")
            prefs[Keys.HIDDEN_SERIES] = jsonToSet("hiddenSeriesCategories")
            prefs[Keys.UI_MODE] = root.optString("uiMode", "auto")
            prefs[Keys.RESIZE_MODE] = root.optString("resizeMode", "fit")
            prefs[Keys.AUTO_FRAME_RATE] = root.optString("autoFrameRate", "false")
            prefs[Keys.TIMESHIFT] = root.optString("timeshift", "false")
            // Fehlen in Sicherungen älterer Versionen — dann den vorhandenen Stand behalten.
            if (root.has("resumePositions")) prefs[Keys.RESUME] = root.getString("resumePositions")
            if (root.has("watched")) prefs[Keys.WATCHED] = root.getString("watched")
            prefs[Keys.VOD_SORT] = root.optString("vodSort")
            prefs[Keys.SERIES_SORT] = root.optString("seriesSort")
            prefs[Keys.DPAD_ZAP] = root.optString("dpadZap", "false")
            prefs[Keys.AUTO_EPG] = root.optString("autoEpg", "{}")
            prefs[Keys.XTREAM_LINKS] = root.optString("xtreamLinks", "{}")
            prefs[Keys.XTREAM_DISMISSED] = jsonToSet("xtreamDismissed")
        }
        source?.let(::displayName) ?: backupFile.absolutePath
    }

    /** Lesbarer Dateiname einer gewählten Datei (statt „primary:Download/…“ aus der URI). */
    private fun displayName(uri: Uri): String =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "gewählte Datei"

    /** Zeitpunkt des gespeicherten EPG-Stands (für „Stand: heute 06:12“); null = kein Cache. */
    suspend fun epgSavedAt(): Long? = withContext(Dispatchers.IO) {
        runCatching { database.epgSavedAt() }.getOrNull()
    }

    private fun encodePlaylists(playlists: List<PlaylistEntry>): String {
        val array = JSONArray()
        playlists.forEach { entry ->
            array.put(JSONObject().apply {
                put("name", entry.name)
                put("url", entry.url)
            })
        }
        return array.toString()
    }

    private fun decodePlaylists(json: String): List<PlaylistEntry> = try {
        val array = JSONArray(json)
        buildList {
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                add(PlaylistEntry(name = obj.optString("name"), url = obj.optString("url")))
            }
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun decodeChannels(json: String): List<Channel> = try {
        val array = JSONArray(json)
        buildList {
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                add(
                    Channel(
                        name = obj.optString("name"),
                        url = obj.optString("url"),
                        logo = obj.optString("logo").ifEmpty { null }?.takeIf { it != "null" },
                        group = obj.optString("group").ifEmpty { null }?.takeIf { it != "null" },
                        tvgId = obj.optString("tvgId").ifEmpty { null }?.takeIf { it != "null" },
                        userAgent = obj.optString("ua").ifEmpty { null },
                        referrer = obj.optString("ref").ifEmpty { null }
                    )
                )
            }
        }
    } catch (e: Exception) {
        emptyList()
    }
}

/**
 * Neue Resume-Map: aktualisierter Eintrag wandert ans Ende (Einfügereihenfolge = Alter),
 * die ältesten Einträge über [limit] fallen weg — sonst wächst die Map mit jedem Titel.
 */
internal fun updatedResumePositions(
    current: Map<String, Long>,
    url: String,
    positionMs: Long,
    limit: Int = 100
): Map<String, Long> {
    val updated = LinkedHashMap(current)
    updated.remove(url)
    if (positionMs > 0) updated[url] = positionMs
    while (updated.size > limit) updated.remove(updated.keys.first())
    return updated
}

/**
 * Prüft, ob eine Datei wirklich eine ZekIPTV-Sicherung ist — jede andere JSON-Datei würde sonst
 * Playlists und Favoriten mit Leerwerten überschreiben.
 */
internal fun parseBackup(text: String): JSONObject {
    val root = runCatching { JSONObject(text) }.getOrNull()
    val valid = root != null && root.has("url") && root.optJSONArray("favorites") != null &&
        runCatching { JSONArray(root.getString("playlists")) }.isSuccess
    if (!valid) throw java.io.IOException("Diese Datei ist keine ZekIPTV-Sicherung.")
    return root
}
