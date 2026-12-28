package com.zekikoese

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Logik aus 1.12.0: EPG aus mehreren Quellen, Programmsuche, „Weiter schauen“, Fehlermeldungen. */
class Release112Test {

    private fun programme(start: Long, stop: Long, title: String = "T", id: String = "ard") = EpgProgramme(id, start, stop, title)

    // ---------- EPG ----------

    @Test
    fun `second source only fills gaps`() {
        val first = listOf(programme(0, 60, "A"), programme(60, 120, "B"), programme(180, 240, "D"))
        val second = listOf(
            programme(0, 60, "A2"), programme(65, 120, "B2"), programme(120, 180, "C"),
            programme(170, 200, "D2"), programme(240, 300, "E")
        )
        assertEquals(listOf("A", "B", "C", "D", "E"), EpgFetcher.fillGaps(first, second).map { it.title })
        assertEquals(second, EpgFetcher.fillGaps(emptyList(), second))
    }

    @Test
    fun `fetch merges sources and treats empty answers as failure`() {
        val format = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
        val base = System.currentTimeMillis() / 3_600_000 * 3_600_000
        fun item(from: Int, to: Int, title: String, channel: String = "ARD.de") =
            "<programme channel=\"$channel\" start=\"${format.format(Date(base + from * 60_000L))}\" " +
                "stop=\"${format.format(Date(base + to * 60_000L))}\"><title>$title</title></programme>"
        fun xml(vararg items: String) =
            "<tv><channel id=\"ARD.de\"><display-name>ARD</display-name></channel>${items.joinToString("")}</tv>"
        val bodies = mapOf(
            "/a" to xml(item(0, 60, "Tagesschau"), item(0, 60, "Tagesschau"), item(60, 120, "Tatort")),
            "/b" to xml(item(0, 60, "Tagesschau"), item(65, 120, "Tatort (Krimi)"), item(120, 180, "Nachtmagazin")),
            "/fremd" to xml(item(0, 60, "X", "anderer")),
            "/leer" to "<tv></tv>", "/wartung" to "<html><body>Wartung</body></html>", "/nichts" to ""
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = bodies.getValue(exchange.requestURI.path).toByteArray()
            exchange.sendResponseHeaders(200, if (body.isEmpty()) -1 else body.size.toLong())
            exchange.responseBody.write(body)
            exchange.close()
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val channels = listOf(Channel("ARD", "x", tvgId = "ARD.de"))
            val both = EpgFetcher.fetch(channels, linkedSetOf("$url/a", "$url/b"))
            assertEquals(listOf("Tagesschau", "Tatort", "Nachtmagazin"), both.programmes.getValue("ard.de").map { it.title })
            assertEquals(0, both.failedSources)

            val old = mapOf("ard.de" to listOf(programme(0, 1)))
            for (path in listOf("leer", "wartung", "nichts")) {
                val result = EpgFetcher.fetch(channels, setOf("$url/$path"))
                assertEquals(path, 1, result.failedSources)
                assertNull(path, EpgFetcher.merge(channels, old, emptyMap(), result))
            }
            // Gültiges Programm, nur ohne unsere Sender: kein Fehler.
            assertEquals(0, EpgFetcher.fetch(channels, setOf("$url/fremd")).failedSources)
        } finally {
            server.stop(0)
        }
    }

    // ---------- Suche ----------

    @Test
    fun `finds running and coming programmes once per guide`() {
        val channels = listOf(
            Channel("Das Erste HD", "u1", tvgId = "ARD"), Channel("Das Erste SD", "u2", tvgId = "ARD"),
            Channel("ZDF HD", "u3"), Channel("Ohne", "u4")
        )
        val programmes = mapOf(
            "ard" to listOf(programme(0, 100, "Tatort: alt"), programme(100, 200, "Tatort: läuft"), programme(300, 400, "tatort spät")),
            "zdf.de" to listOf(programme(200, 300, "Der Tatortreiniger", "zdf.de"), programme(300, 400, "Heute", "zdf.de"))
        )
        val guide = channelsWithGuide(channels, programmes, mapOf("zdf" to "zdf.de"))
        assertEquals(listOf("u1" to "ard", "u3" to "zdf.de"), guide.map { it.first.url to it.second })
        val hits = searchProgrammes("tatort", guide, programmes, now = 150)
        assertEquals(listOf("Tatort: läuft", "Der Tatortreiniger", "tatort spät"), hits.map { it.programme.title })
        assertTrue(searchProgrammes("t", guide, programmes, now = 150).isEmpty())
        assertTrue(channelsWithGuide(channels, emptyMap(), emptyMap()).isEmpty())
    }

    // ---------- Weiter schauen ----------

    private fun meta(ts: Long, series: Int? = null, next: Boolean = false, category: String? = null) =
        WatchMeta("t$ts", null, ts, 100_000, "http://h/$ts", series, next, category)

    @Test
    fun `one entry per series and the next episode without progress`() {
        val meta = mapOf(
            "xt:h/movie/1" to meta(1), "xt:h/movie/2" to meta(2), "xt:h/movie/9" to meta(9),
            "xt:h/series/11" to meta(3, series = 5), "xt:h/series/12" to meta(4, series = 5, next = true),
            "xt:andere/series/12" to meta(5, series = 5)
        )
        val positions = mapOf("xt:h/movie/1" to 50_000L, "xt:h/movie/2" to 5_000L, "xt:h/series/11" to 60_000L, "xt:andere/series/12" to 20_000L)
        val items = continueWatchingItems(meta, positions) { key, _ -> key == "xt:h/movie/9" }
        assertEquals(listOf("xt:andere/series/12", "xt:h/series/12", "xt:h/movie/1"), items.map { it.key })
        assertEquals(listOf(false, true, false), items.map { it.isUpNext })
    }

    @Test
    fun `hidden categories stay out of continue watching`() {
        val vod = setOf("h|7")
        val series = setOf("h|3")
        fun hidden(key: String, m: WatchMeta) = isWatchHidden(key, m, vod, series)
        assertTrue(hidden("xt:h/movie/1", meta(1, category = "h|7")))
        assertFalse(hidden("xt:h/movie/1", meta(1, category = "h|3")))
        assertTrue(hidden("xt:h/series/1", meta(1, series = 2, category = "h|3")))
        assertFalse(hidden("xt:h/movie/1", meta(1, category = "h|")))
        // Dieselbe Nummer bei einem anderen Anbieter ist eine andere Kategorie.
        assertFalse(hidden("xt:x/movie/1", meta(1, category = "x|7")))
        // Unbekannte Kategorie: vorsichtshalber verborgen, wenn dort etwas gesperrt ist.
        assertTrue(hidden("xt:h/movie/1", meta(1)))
        assertFalse(hidden("xt:x/movie/1", meta(1)))
        assertFalse(isWatchHidden("xt:h/movie/1", meta(1), emptySet(), series))
    }

    // ---------- Fehlermeldungen ----------

    @Test
    fun `load errors are readable and only short drops are retried`() {
        assertEquals("Zugriff verweigert (HTTP 403) – Zugang abgelaufen oder gesperrt.", loadErrorMessage(HttpStatusException(403)))
        assertEquals("Der Server antwortet nicht.", loadErrorMessage(SocketTimeoutException("timeout")))
        assertEquals("Die Verbindung wurde unterbrochen.", loadErrorMessage(IOException("unexpected end of stream on x")))
        assertEquals("Eigener Text", loadErrorMessage(IOException("Eigener Text")))
        assertEquals("HTTP 404", HttpStatusException(404).message) // UpdateChecker prüft darauf
        assertTrue(listOf(UnknownHostException(), ConnectException(), IOException("unexpected end of stream"), HttpStatusException(503)).all(::isTransientError))
        assertFalse(listOf(SocketTimeoutException(), HttpStatusException(403), HttpStatusException(500), IOException("x")).any(::isTransientError))
    }
}
