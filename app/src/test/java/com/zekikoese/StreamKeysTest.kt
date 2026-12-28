package com.zekikoese

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class StreamKeysTest {

    private val account = XtreamAccount("http://Host.tv:8080", "us er", "p1")

    @Test
    fun `key survives new credentials`() {
        val old = streamKey("http://host.tv:8080/live/us%20er/p1/42.ts", account)
        val new = streamKey("http://host.tv/live/neu/geheim/42.m3u8", XtreamAccount("http://host.tv", "neu", "geheim"))
        assertEquals("xt:host.tv/live/42", old)
        assertEquals(old, new)
    }

    @Test
    fun `movies series and short live urls`() {
        assertEquals("xt:host.tv/movie/7", streamKey("http://host.tv:8080/movie/us%20er/p1/7.mkv", account))
        assertEquals("xt:host.tv/series/8", streamKey("http://host.tv:8080/series/us%20er/p1/8.mp4", account))
        assertEquals("xt:host.tv/live/9", streamKey("http://host.tv:8080/us%20er/p1/9", account))
    }

    @Test
    fun `foreign urls stay their own key`() {
        listOf(
            "http://host.tv:8080/live/anderer/p1/42.ts",
            "http://host.tv/hls/stream.m3u8",
            "http://host.tv:8080/live/us%20er/p1/abc.ts",
            "udp://239.0.0.1:1234",
            "kein url"
        ).forEach { assertEquals(it, streamKey(it, account)) }
        assertEquals("http://h/live/u/p/1.ts", streamKey("http://h/live/u/p/1.ts", null))
    }

    @Test
    fun `derived account only counts for the majority of channels`() {
        val xtream = List(3) { Channel("S$it", "http://h.tv/live/u/p/$it.ts") }
        val other = Channel("X", "http://cdn/x.m3u8")
        assertEquals("xt:h.tv/live/1", withStableKeys(xtream + other)[1].key)
        assertEquals(other.url, withStableKeys(xtream + other).last().key)
        val mixed = listOf(xtream[0]) + List(4) { Channel("Y$it", "http://cdn/$it.m3u8") }
        assertEquals(xtream[0].url, withStableKeys(mixed).first().key)
    }

    @Test
    fun `saved movie is played with current credentials`() {
        val api = XtreamApi(XtreamAccount("http://h.tv", "neu", "pw")) { "" }
        assertEquals("http://h.tv/movie/neu/pw/7.mkv", api.currentUrl("xt:h.tv/movie/7", "http://h.tv/movie/alt/x/7.mkv"))
        assertEquals("http://b.tv/movie/a/b/7.mkv", api.currentUrl("xt:b.tv/movie/7", "http://b.tv/movie/a/b/7.mkv"))
        assertNotEquals(api.vodKey(7), api.episodeKey("7"))
    }
}
