package com.zekikoese

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppDatabaseTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = AppDatabase.inMemory(InstrumentationRegistry.getInstrumentation().targetContext)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun channelsRoundTripKeepsOrderAndNulls() {
        assertFalse(db.hasChannels())
        val channels = listOf(
            Channel("B", "http://h/2", logo = "http://l/2.png", group = "Sport", tvgId = "b", userAgent = "ua", referrer = "ref"),
            Channel("A", "http://h/1"),
            Channel("C", "http://h/3", group = "Sport")
        )
        db.replaceChannels(channels)
        assertTrue(db.hasChannels())
        val read = db.readChannels()
        assertEquals(channels, read)
        // Gleiche Gruppennamen teilen sich eine String-Instanz (Speicher bei großen Listen).
        assertSame(read[0].group, read[2].group)
    }

    @Test
    fun remembersPlaylistOfChannelsAndCategoryOfTitles() {
        assertNull(db.channelsSource())
        db.replaceChannels(listOf(Channel("A", "http://h/1")), "http://liste")
        assertEquals("http://liste", db.channelsSource())
        assertTrue(db.channelsSavedAt()!! > 0)
        db.replaceVod("host|u", emptyMap(), listOf(VodItem(2, "B", null, "7", "mkv"), VodItem(1, "A", null, null, "mp4")))
        assertEquals("7", db.categoryOf("vod", "host|u", 2))
        assertEquals("", db.categoryOf("vod", "host|u", 1))
        assertNull(db.categoryOf("vod", "host|u", 3))
        assertNull(db.categoryOf("vod", "andere|u", 2))
        assertNull(db.categoryOf("series", "host|u", 2))
    }

    @Test
    fun replaceChannelsOverwritesAndRemembersEmptyList() {
        db.replaceChannels(listOf(Channel("A", "http://h/1")))
        db.replaceChannels(emptyList())
        assertTrue(db.hasChannels())
        assertEquals(emptyList<Channel>(), db.readChannels())
    }

    @Test
    fun catalogsAreKeptPerProvider() {
        val vod = listOf(VodItem(2, "B", "i", "7", "mkv", 99L, "7.1"), VodItem(1, "A", null, null, "mp4"))
        val series = listOf(SeriesItem(5, "S", "c", "3", "p", "g", "2020", "8", 12L), SeriesItem(6, "T", null, null))
        db.replaceVod("host|u", mapOf("7" to "Action", "1" to "Kinder"), vod)
        db.replaceSeries("host|u", mapOf("3" to "Drama"), series)
        assertEquals(vod, db.readVod("host|u")!!.items)
        assertEquals(listOf("7", "1"), db.readVod("host|u")!!.categories.keys.toList())
        assertEquals(series, db.readSeries("host|u")!!.items)
        assertNull(db.readVod("anderer|u"))
    }

    @Test
    fun largePlaylistIsStoredCompletely() {
        val channels = List(60_000) { Channel("Sender $it", "http://h/live/u/p/$it.ts", group = "G${it % 50}") }
        db.replaceChannels(channels)
        assertEquals(channels, db.readChannels())
    }

    @Test
    fun epgRoundTripAndExpiry() {
        assertNull(db.readEpg(Long.MAX_VALUE))
        val programmes = mapOf(
            "das.erste" to listOf(EpgProgramme("das.erste", 1_000, 2_000, "Tagesschau"), EpgProgramme("das.erste", 2_000, 3_000, "Film")),
            "zdf" to listOf(EpgProgramme("zdf", 1_500, 2_500, "heute"))
        )
        db.replaceEpg(programmes, mapOf("daserste" to "das.erste"))
        val read = db.readEpg(60_000)!!
        assertEquals(programmes, read.first)
        assertEquals(mapOf("daserste" to "das.erste"), read.second)
        // maxAge < 0: jeder Cache gilt als veraltet
        assertNull(db.readEpg(-1))
        // Kanäle nicht erreichbarer Quellen bleiben samt Beschreibung erhalten.
        db.replaceEpg(mapOf("zdf" to listOf(EpgProgramme("zdf", 1_500, 2_500, "heute", "Nachrichten"))), emptyMap())
        db.replaceEpg(
            mapOf("zdf" to read.first["zdf"]!!, "das.erste" to read.first["das.erste"]!!), emptyMap(), keepIds = setOf("zdf")
        )
        assertEquals(programmes, db.readEpg(60_000)!!.first)
        assertEquals("Nachrichten", db.programmeDescription("zdf", 1_500))
        assertNull(db.programmeDescription("das.erste", 1_000))
        db.clearEpg()
        assertNull(db.readEpg(Long.MAX_VALUE))
    }
}
