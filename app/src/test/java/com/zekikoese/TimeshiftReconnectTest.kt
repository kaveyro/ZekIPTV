package com.zekikoese

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class TimeshiftReconnectTest {

    @Test
    fun `reconnects at once after a stable stream and waits longer after short ones`() {
        assertEquals(
            listOf(0L, 0L, 1_000L, 2_000L, 5_000L, 5_000L),
            listOf(0, 1, 2, 3, 6, 100).map(TimeshiftRecorder::reconnectPauseMs)
        )
    }

    /** Anbieter, der jeden Stream sofort wieder beendet: nicht mit Verbindungen überhäufen. */
    @Test
    fun `pauses between reconnects when the server ends the stream immediately`() {
        val connections = AtomicInteger()
        val dir = Files.createTempDirectory("timeshift").toFile()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    while (true) server.accept().use { socket ->
                        val request = socket.getInputStream().bufferedReader()
                        while (!request.readLine().isNullOrEmpty()) Unit
                        connections.incrementAndGet()
                        socket.getOutputStream().write(
                            "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()
                        )
                    }
                }
            }
            val recorder = TimeshiftRecorder(
                url = "http://127.0.0.1:${server.localPort}/live/1.ts",
                userAgent = "Test",
                referrer = null,
                dir = dir,
                maxBytes = 1L shl 20
            )
            recorder.start()
            Thread.sleep(2_500)
            recorder.stop()
            val count = connections.get()
            // Erwartet: sofort, sofort, nach 1 s, nach weiteren 2 s …
            assertTrue("$count Verbindungen in 2,5 s", count in 2..4)

            Thread.sleep(1_500)
            assertTrue("Verbindung nach stop()", connections.get() <= count + 1)
        }
    }
}
