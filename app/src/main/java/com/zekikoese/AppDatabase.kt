package com.zekikoese

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement

/**
 * SQLite-Speicher für die großen Datenmengen: Senderliste und EPG-Cache.
 *
 * Große Anbieter-Playlists haben 50.000+ Sender; als JSON wären das 15+ MB, die beim Start
 * komplett eingelesen und als Objektbaum im Speicher aufgebaut werden müssten. Hier werden die
 * Zeilen stattdessen per Cursor gestreamt, Schreiben läuft in einer Transaktion mit
 * vorkompiliertem Statement. Bewusst ohne Room: kein Annotation-Processing im Build.
 */
class AppDatabase private constructor(context: Context, name: String?) :
    SQLiteOpenHelper(context.applicationContext, name, null, VERSION) {

    init {
        // WAL: UI liest, während der RefreshWorker schreibt.
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE channels (pos INTEGER PRIMARY KEY, name TEXT NOT NULL, url TEXT NOT NULL, " +
                "logo TEXT, grp TEXT, tvg_id TEXT, ua TEXT, ref TEXT, chno INTEGER)"
        )
        db.execSQL("CREATE TABLE epg_programme (channel_id TEXT NOT NULL, start INTEGER NOT NULL, stop INTEGER NOT NULL, title TEXT NOT NULL, descr TEXT)")
        db.execSQL("CREATE TABLE epg_name (name TEXT PRIMARY KEY, channel_id TEXT NOT NULL)")
        db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT)")
        createCatalogTables(db)
    }

    private fun createCatalogTables(db: SQLiteDatabase) {
        // Film-/Serien-Katalog des aktiven Anbieters (kind = "vod" | "series").
        db.execSQL(
            "CREATE TABLE catalog_item (kind TEXT NOT NULL, pos INTEGER NOT NULL, id INTEGER NOT NULL, name TEXT NOT NULL, " +
                "image TEXT, category TEXT, ext TEXT, plot TEXT, genre TEXT, released TEXT, rating TEXT, added INTEGER, " +
                "PRIMARY KEY (kind, pos))"
        )
        db.execSQL(
            "CREATE TABLE catalog_category (kind TEXT NOT NULL, pos INTEGER NOT NULL, id TEXT NOT NULL, name TEXT NOT NULL, " +
                "PRIMARY KEY (kind, pos))"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Senderliste und EPG beim App-Update behalten — sonst wäre die App bis zum Neuladen leer.
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE channels ADD COLUMN chno INTEGER")
            db.execSQL("ALTER TABLE epg_programme ADD COLUMN descr TEXT")
            createCatalogTables(db)
        }
    }

    // ---------- Kanäle ----------

    /** True, sobald je eine Senderliste gespeichert wurde (auch eine leere). */
    fun hasChannels(): Boolean = meta(KEY_CHANNELS_SAVED) != null

    fun channelsSavedAt(): Long? = meta(KEY_CHANNELS_SAVED)?.toLongOrNull()

    /** Adresse der Playlist, aus der die gespeicherten Sender stammen. */
    fun channelsSource(): String? = meta(KEY_CHANNELS_SOURCE)

    fun replaceChannels(channels: List<Channel>, source: String = "") {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("channels", null, null)
            val insert = db.compileStatement(
                "INSERT INTO channels (pos, name, url, logo, grp, tvg_id, ua, ref, chno) VALUES (?,?,?,?,?,?,?,?,?)"
            )
            channels.forEachIndexed { index, c ->
                insert.clearBindings()
                insert.bindLong(1, index.toLong())
                insert.bindString(2, c.name)
                insert.bindString(3, c.url)
                c.logo?.let { insert.bindString(4, it) }
                c.group?.let { insert.bindString(5, it) }
                c.tvgId?.let { insert.bindString(6, it) }
                c.userAgent?.let { insert.bindString(7, it) }
                c.referrer?.let { insert.bindString(8, it) }
                c.number?.let { insert.bindLong(9, it.toLong()) }
                insert.executeInsert()
            }
            putMeta(db, KEY_CHANNELS_SAVED, System.currentTimeMillis().toString())
            putMeta(db, KEY_CHANNELS_SOURCE, source)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun readChannels(): List<Channel> {
        // Gruppen/User-Agents wiederholen sich tausendfach — nur eine String-Instanz behalten.
        val pool = HashMap<String, String>()
        fun String?.pooled(): String? = this?.let { pool.getOrPut(it) { it } }
        return readableDatabase.rawQuery(
            "SELECT name, url, logo, grp, tvg_id, ua, ref, chno FROM channels ORDER BY pos", null
        ).use { c ->
            ArrayList<Channel>(c.count).apply {
                while (c.moveToNext()) {
                    add(
                        Channel(
                            name = c.getString(0),
                            url = c.getString(1),
                            logo = c.getStringOrNull(2),
                            group = c.getStringOrNull(3).pooled(),
                            tvgId = c.getStringOrNull(4),
                            userAgent = c.getStringOrNull(5).pooled(),
                            referrer = c.getStringOrNull(6).pooled(),
                            number = if (c.isNull(7)) null else c.getInt(7)
                        )
                    )
                }
            }
        }
    }

    // ---------- EPG-Cache ----------

    /**
     * Ersetzt den EPG-Stand. Die Zeilen der Kanäle [keepIds] bleiben unangetastet (Quelle war
     * nicht erreichbar) — samt Beschreibungen, die im Speicher nicht mehr vorliegen.
     */
    fun replaceEpg(
        programmes: Map<String, List<EpgProgramme>>,
        nameToId: Map<String, String>,
        keepIds: Set<String> = emptySet()
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (keepIds.isEmpty()) {
                db.delete("epg_programme", null, null)
            } else {
                val stored = db.rawQuery("SELECT DISTINCT channel_id FROM epg_programme", null).use { c ->
                    buildList { while (c.moveToNext()) add(c.getString(0)) }
                }
                stored.filter { it !in keepIds }.forEach { db.delete("epg_programme", "channel_id = ?", arrayOf(it)) }
            }
            db.delete("epg_name", null, null)
            val insert = db.compileStatement("INSERT INTO epg_programme (channel_id, start, stop, title, descr) VALUES (?,?,?,?,?)")
            programmes.forEach { (id, list) ->
                if (id in keepIds) return@forEach
                list.forEach { p ->
                    insert.clearBindings()
                    insert.bindString(1, id)
                    insert.bindLong(2, p.startMs)
                    insert.bindLong(3, p.stopMs)
                    insert.bindString(4, p.title)
                    p.description?.let { insert.bindString(5, it) }
                    insert.executeInsert()
                }
            }
            val insertName = db.compileStatement("INSERT OR REPLACE INTO epg_name (name, channel_id) VALUES (?,?)")
            nameToId.forEach { (name, id) ->
                insertName.bindString(1, name)
                insertName.bindString(2, id)
                insertName.executeInsert()
            }
            putMeta(db, KEY_EPG_SAVED, System.currentTimeMillis().toString())
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Zeitpunkt des letzten gespeicherten EPG-Stands; null = kein Cache. */
    fun epgSavedAt(): Long? = meta(KEY_EPG_SAVED)?.toLongOrNull()

    /** EPG-Cache, falls vorhanden und jünger als [maxAgeMs]; sonst null. */
    fun readEpg(maxAgeMs: Long): Pair<Map<String, List<EpgProgramme>>, Map<String, String>>? {
        val savedAt = meta(KEY_EPG_SAVED)?.toLongOrNull() ?: return null
        if (System.currentTimeMillis() - savedAt > maxAgeMs) return null
        val db = readableDatabase
        val programmes = HashMap<String, MutableList<EpgProgramme>>()
        db.rawQuery("SELECT channel_id, start, stop, title FROM epg_programme ORDER BY channel_id, start", null).use { c ->
            var currentId: String? = null
            var currentList: MutableList<EpgProgramme>? = null
            while (c.moveToNext()) {
                val id = c.getString(0)
                if (id != currentId) {
                    currentId = id
                    currentList = programmes.getOrPut(id) { ArrayList() }
                }
                currentList!!.add(EpgProgramme(id, c.getLong(1), c.getLong(2), c.getString(3)))
            }
        }
        val names = HashMap<String, String>()
        db.rawQuery("SELECT name, channel_id FROM epg_name", null).use { c ->
            while (c.moveToNext()) names[c.getString(0)] = c.getString(1)
        }
        return programmes to names
    }

    /** Beschreibung einer Sendung — bewusst nicht im Speicher gehalten, sondern bei Bedarf gelesen. */
    fun programmeDescription(channelId: String, startMs: Long): String? =
        readableDatabase.rawQuery(
            "SELECT descr FROM epg_programme WHERE channel_id = ? AND start = ? LIMIT 1",
            arrayOf(channelId, startMs.toString())
        ).use { c -> if (c.moveToFirst()) c.getStringOrNull(0) else null }

    // ---------- Film-/Serien-Katalog ----------

    /** Gespeicherter Katalog mit Anbieter und Zeitpunkt des Abrufs. */
    class Catalog<T>(val categories: Map<String, String>, val items: List<T>, val savedAt: Long)

    fun replaceVod(host: String, categories: Map<String, String>, items: List<VodItem>) =
        replaceCatalog("vod", host, categories, items) { insert, item ->
            insert.bindLong(3, item.id.toLong())
            insert.bindString(4, item.name)
            item.icon?.let { insert.bindString(5, it) }
            item.categoryId?.let { insert.bindString(6, it) }
            insert.bindString(7, item.ext)
            item.rating?.let { insert.bindString(11, it) }
            item.added?.let { insert.bindLong(12, it) }
        }

    fun replaceSeries(host: String, categories: Map<String, String>, items: List<SeriesItem>) =
        replaceCatalog("series", host, categories, items) { insert, item ->
            insert.bindLong(3, item.id.toLong())
            insert.bindString(4, item.name)
            item.cover?.let { insert.bindString(5, it) }
            item.categoryId?.let { insert.bindString(6, it) }
            item.plot?.let { insert.bindString(8, it) }
            item.genre?.let { insert.bindString(9, it) }
            item.releaseDate?.let { insert.bindString(10, it) }
            item.rating?.let { insert.bindString(11, it) }
            item.added?.let { insert.bindLong(12, it) }
        }

    /** Film-Katalog dieses Anbieters; null, wenn keiner (oder der eines anderen) gespeichert ist. */
    fun readVod(host: String): Catalog<VodItem>? = readCatalog("vod", host) { c ->
        VodItem(
            id = c.getInt(0), name = c.getString(1), icon = c.getStringOrNull(2), categoryId = c.getStringOrNull(3),
            ext = c.getStringOrNull(4) ?: "mp4", rating = c.getStringOrNull(8),
            added = if (c.isNull(9)) null else c.getLong(9)
        )
    }

    fun readSeries(host: String): Catalog<SeriesItem>? = readCatalog("series", host) { c ->
        SeriesItem(
            id = c.getInt(0), name = c.getString(1), cover = c.getStringOrNull(2), categoryId = c.getStringOrNull(3),
            plot = c.getStringOrNull(5), genre = c.getStringOrNull(6), releaseDate = c.getStringOrNull(7),
            rating = c.getStringOrNull(8), added = if (c.isNull(9)) null else c.getLong(9)
        )
    }

    private fun <T> replaceCatalog(
        kind: String, host: String, categories: Map<String, String>, items: List<T>,
        bind: (SQLiteStatement, T) -> Unit
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("catalog_item", "kind = ?", arrayOf(kind))
            db.delete("catalog_category", "kind = ?", arrayOf(kind))
            val insert = db.compileStatement(
                "INSERT INTO catalog_item (kind, pos, id, name, image, category, ext, plot, genre, released, rating, added) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)"
            )
            items.forEachIndexed { index, item ->
                insert.clearBindings()
                insert.bindString(1, kind)
                insert.bindLong(2, index.toLong())
                bind(insert, item)
                insert.executeInsert()
            }
            val insertCategory = db.compileStatement("INSERT INTO catalog_category (kind, pos, id, name) VALUES (?,?,?,?)")
            categories.entries.forEachIndexed { index, (id, name) ->
                insertCategory.bindString(1, kind)
                insertCategory.bindLong(2, index.toLong())
                insertCategory.bindString(3, id)
                insertCategory.bindString(4, name)
                insertCategory.executeInsert()
            }
            putMeta(db, "catalog_${kind}_host", host)
            putMeta(db, "catalog_${kind}_saved", System.currentTimeMillis().toString())
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun <T> readCatalog(kind: String, host: String, read: (android.database.Cursor) -> T): Catalog<T>? {
        if (meta("catalog_${kind}_host") != host) return null
        val savedAt = meta("catalog_${kind}_saved")?.toLongOrNull() ?: return null
        val categories = LinkedHashMap<String, String>()
        readableDatabase.rawQuery("SELECT id, name FROM catalog_category WHERE kind = ? ORDER BY pos", arrayOf(kind)).use { c ->
            while (c.moveToNext()) categories[c.getString(0)] = c.getString(1)
        }
        val items = readableDatabase.rawQuery(
            "SELECT id, name, image, category, ext, plot, genre, released, rating, added " +
                "FROM catalog_item WHERE kind = ? ORDER BY pos", arrayOf(kind)
        ).use { c -> ArrayList<T>(c.count).apply { while (c.moveToNext()) add(read(c)) } }
        return Catalog(categories, items, savedAt)
    }

    /**
     * Kategorie eines Titels im gespeicherten Katalog ([kind] = "vod" | "series"); leer = ohne
     * Kategorie, null = Titel unbekannt oder Katalog eines anderen Anbieters.
     */
    fun categoryOf(kind: String, host: String, id: Int): String? {
        if (meta("catalog_${kind}_host") != host) return null
        return readableDatabase.rawQuery(
            "SELECT category FROM catalog_item WHERE kind = ? AND id = ? LIMIT 1", arrayOf(kind, id.toString())
        ).use { c -> if (c.moveToFirst()) c.getStringOrNull(0).orEmpty() else null }
    }

    fun clearEpg() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("epg_programme", null, null)
            db.delete("epg_name", null, null)
            db.delete("meta", "key = ?", arrayOf(KEY_EPG_SAVED))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---------- Hilfen ----------

    private fun meta(key: String): String? =
        readableDatabase.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private fun putMeta(db: SQLiteDatabase, key: String, value: String) {
        db.insertWithOnConflict(
            "meta", null,
            ContentValues().apply { put("key", key); put("value", value) },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    private fun android.database.Cursor.getStringOrNull(index: Int): String? =
        if (isNull(index)) null else getString(index)

    companion object {
        private const val VERSION = 2
        private const val KEY_CHANNELS_SAVED = "channels_saved"
        private const val KEY_CHANNELS_SOURCE = "channels_source"
        private const val KEY_EPG_SAVED = "epg_saved"

        @Volatile
        private var instance: AppDatabase? = null

        /** Eine Instanz pro Prozess — ViewModel und RefreshWorker teilen sich die Verbindung. */
        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) { instance ?: AppDatabase(context, "zekiptv.db").also { instance = it } }

        /** Nur für Tests: flüchtige In-Memory-Datenbank. */
        internal fun inMemory(context: Context): AppDatabase = AppDatabase(context, null)
    }
}
