package com.zekikoese

import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.StringReader
import java.util.Calendar

/** Logik aus 1.11.0: EPG-Zusammenführung, Backup-Prüfung, Suche, Sortierung, Serien, Spulen. */
class Release111Test {

    private fun programme(id: String, title: String = "T") = EpgProgramme(id, 0, 1, title)

    // ---------- EPG ----------

    private val channels = listOf(Channel("Das Erste", "u1", tvgId = "ard"), Channel("ZDF", "u2"))
    private val old = mapOf("ard" to listOf(programme("ard", "alt")), "zdf.de" to listOf(programme("zdf.de")), "weg" to listOf(programme("weg")))
    private val oldNames = mapOf(normalizeChannelName("ZDF") to "zdf.de")

    @Test
    fun `failed fetch keeps the old guide`() {
        assertNull(EpgFetcher.merge(channels, old, oldNames, EpgFetcher.Result(emptyMap(), emptyMap(), 1)))
    }

    @Test
    fun `partly failed fetch keeps missing channels only`() {
        val fresh = mapOf("ard" to listOf(programme("ard", "neu")))
        val merged = EpgFetcher.merge(channels, old, oldNames, EpgFetcher.Result(fresh, emptyMap(), 1))!!
        assertEquals("neu", merged.programmes["ard"]!!.single().title)
        assertEquals(setOf("zdf.de"), merged.keptIds)
        assertEquals("zdf.de", merged.nameToId[normalizeChannelName("ZDF")])
        assertFalse("weg" in merged.programmes)
    }

    @Test
    fun `complete fetch replaces everything`() {
        val merged = EpgFetcher.merge(channels, old, oldNames, EpgFetcher.Result(emptyMap(), emptyMap(), 0))!!
        assertTrue(merged.programmes.isEmpty())
    }

    // ---------- Playlist ----------

    @Test
    fun `reads guide address and channel numbers from the playlist`() {
        val text = """
            #EXTM3U url-tvg="http://a/epg.xml.gz,http://b/epg.xml" x-tvg-url="ftp://nein"
            #EXTINF:-1 tvg-chno="7" group-title="G",Sieben
            http://h/7
            #EXTINF:-1,Ohne
            http://h/8
        """.trimIndent()
        val playlist = M3uParser().parsePlaylist(text.byteInputStream())
        assertEquals(listOf("http://a/epg.xml.gz", "http://b/epg.xml"), playlist.epgUrls)
        assertEquals(listOf(7, null), playlist.channels.map { it.number })
        assertEquals(mapOf("http://h/7" to 7, "http://h/8" to 8), channelNumberIndex(playlist.channels))
    }

    // ---------- Backup ----------

    @Test
    fun `rejects files that are no backup`() {
        listOf("", "{}", "[]", "kein json", """{"url":"x","favorites":"y"}""").forEach {
            assertThrows(IOException::class.java) { parseBackup(it) }
        }
        assertEquals("u", parseBackup("""{"url":"u","favorites":[],"playlists":"[]"}""").getString("url"))
    }

    // ---------- Update-Hinweis ----------

    @Test
    fun `release notes without markdown`() {
        assertEquals(
            "Neu\n\n• Fett und Code\n  • Unterpunkt\n• Siehe Link",
            plainReleaseNotes("## Neu\n\n\n- **Fett** und `Code`\n  - Unterpunkt\n* Siehe [Link](https://x/y)\n")
        )
    }

    // ---------- Suche und Sortierung ----------

    @Test
    fun `search ranks beginning before word start before middle`() {
        val names = listOf("Superstar", "Der Star", "Star Wars", "Nichts")
        assertEquals(listOf("Star Wars", "Der Star", "Superstar"), rankedMatches(names, "star") { it })
    }

    @Test
    fun `sorts catalogs`() {
        val a = VodItem(1, "Zebra", null, null, "mp4", added = 5, rating = "7.5")
        val b = VodItem(2, "Ärger", null, null, "mp4", added = null, rating = "8,1")
        val c = VodItem(3, "Bär", null, null, "mp4", added = 9, rating = null)
        fun ids(sort: CatalogSort) = sortedCatalog(listOf(a, b, c), sort, { it.name }, { it.added }, { it.rating }).map { it.id }
        assertEquals(listOf(1, 2, 3), ids(CatalogSort.PROVIDER))
        assertEquals(listOf(3, 1, 2), ids(CatalogSort.NEWEST))
        assertEquals(listOf(2, 3, 1), ids(CatalogSort.NAME))
        assertEquals(listOf(2, 1, 3), ids(CatalogSort.RATING))
        assertEquals(CatalogSort.PROVIDER, CatalogSort.of("unbekannt"))
    }

    // ---------- Serien ----------

    @Test
    fun `finds the episode to continue with`() {
        val e = List(4) { SeriesEpisode("$it", "E$it", 1 + it / 2, 1 + it % 2, "mp4") }
        fun next(started: Set<String>, seen: Set<String>) = nextEpisodeToWatch(e, { it.id in started }, { it.id in seen })?.id
        assertNull(next(emptySet(), emptySet()))
        assertEquals("2", next(emptySet(), setOf("0", "1")))
        assertEquals("1", next(setOf("1"), setOf("0")))
        assertNull(next(emptySet(), setOf("3")))
        assertEquals("S02E01", episodeCode(e[2]))
    }

    @Test
    fun `credits count as finished`() {
        assertTrue(isFinished(3_550_000, 3_600_000))
        assertFalse(isFinished(3_500_000, 3_600_000))
        assertFalse(isFinished(80_000, 120_000)) // kurzer Clip: nur das letzte Zehntel
        assertFalse(isFinished(5_000, 0)) // Dauer unbekannt
    }

    // ---------- Player und Guide ----------

    @Test
    fun `seek steps grow while the key is held`() {
        assertEquals(30_000L, seekStepMs(true, 0))
        assertEquals(-10_000L, seekStepMs(false, 0))
        assertEquals(60_000L, seekStepMs(true, 16))
        assertEquals(-120_000L, seekStepMs(false, 40))
        assertEquals("0:05", positionLabel(5_000))
        assertEquals("1:02:03", positionLabel(3_723_000))
    }

    @Test
    fun `prime time is today or late at night tomorrow`() {
        fun at(day: Int, hour: Int, minute: Int) = Calendar.getInstance().apply {
            clear(); set(2026, Calendar.MARCH, day, hour, minute)
        }.timeInMillis
        assertEquals(at(10, 20, 15), primeTimeFor(at(10, 9, 0)))
        assertEquals(at(10, 20, 15), primeTimeFor(at(10, 22, 0)))
        assertEquals(at(11, 20, 15), primeTimeFor(at(10, 23, 30)))
    }

    // ---------- JSON-Strom ----------

    @Test
    fun `splits a json array without loading it whole`() {
        val objects = JsonObjects(StringReader(""" [{"a":"}{\"]"}, 3, {"b":{"c":[{}]}}] """)).toList()
        assertEquals(listOf("""{"a":"}{\"]"}""", """{"b":{"c":[{}]}}"""), objects)
        assertTrue(JsonObjects(StringReader("[]")).toList().isEmpty())
        listOf("", "<html>", """{"user_info":{}}""", """[{"a":1""").forEach {
            assertThrows(JSONException::class.java) { JsonObjects(StringReader(it)).toList() }
        }
    }
}
