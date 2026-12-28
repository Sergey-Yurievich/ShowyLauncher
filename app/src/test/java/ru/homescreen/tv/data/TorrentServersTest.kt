package ru.homescreen.tv.data

import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class TorrentServersTest {
    private val open = CopyOnWriteArrayList<ServerSocket>()
    private val client = OkHttpClient()

    /** A tiny HTTP server: [answer] gets the Range header and returns the head's lines and the body. */
    private fun serve(answer: (String?) -> Pair<String, ByteArray>): String {
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { open += it }
        thread(isDaemon = true) {
            while (true) {
                val c = try { s.accept() } catch (e: Exception) { return@thread }
                thread(isDaemon = true) {
                    runCatching {
                        c.use {
                            val lines = generateSequence(it.getInputStream().bufferedReader()::readLine).takeWhile(String::isNotEmpty).toList()
                            val range = lines.firstOrNull { l -> l.startsWith("Range:", true) }?.substringAfter(':')?.trim()
                            val (head, body) = answer(range)
                            it.getOutputStream().write("HTTP/1.1 $head\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray() + body)
                        }
                    }
                }
            }
        }
        return "http://127.0.0.1:${s.localPort}"
    }

    private fun film(waitMs: Long = 0, size: Long = 1_000_000) = serve { range ->
        Thread.sleep(waitMs)
        val (a, b) = Regex("bytes=(\\d+)-(\\d+)").find(range!!)!!.destructured.let { (x, y) -> x.toLong() to minOf(y.toLong(), size - 1) }
        "206 Partial Content\r\nContent-Range: bytes $a-$b/$size" to ByteArray((b - a + 1).toInt())
    }

    private fun refusing() = serve { "401 Unauthorized" to ByteArray(0) }

    /** The link: each request goes to the next of [servers]. */
    private fun pool(vararg servers: String): String {
        val n = AtomicInteger()
        return serve { "302 Found\r\nLocation: ${servers[n.getAndIncrement() % servers.size]}/stream" to ByteArray(0) } + "/lite/pidtor/sabc"
    }

    private fun pick(url: String, from: Long = 0, size: Long = -1, giveUpMs: Long = 8_000, alive: () -> Boolean = { true }) =
        TorrentServers.pick(url, emptyMap(), from, size, client, giveUpMs, alive)

    @After
    fun stop() = open.forEach { it.close() }

    @Test
    fun theFirstReadyServerWins() {
        val ready = film()
        val t = System.nanoTime()
        assertEquals(TorrentServers.Picked("$ready/stream", 1_000_000), pick(pool(film(5_000), film(5_000), ready)))
        assertTrue((System.nanoTime() - t) / 1_000_000 < 3_000)
    }

    @Test
    fun aRefusalMovesOnToAnotherServer() {
        val ready = film()
        assertEquals("$ready/stream", pick(pool(refusing(), refusing(), refusing(), ready))?.url)
    }

    @Test
    fun aServerWithAnotherFileIsPassedOver() {
        val right = film(300)
        assertEquals("$right/stream", pick(pool(film(size = 5_000), right), size = 1_000_000)?.url)
    }

    @Test
    fun nearTheEndLessThanAProbeIsEnough() {
        val s = film()
        assertEquals("$s/stream", pick(pool(s), from = 999_990)?.url)
    }

    @Test
    fun givesUpWhenNoServerAnswersOrNobodyWaits() {
        assertNull(pick(pool(refusing())))
        val t = System.nanoTime()
        assertNull(pick(pool(film(5_000)), giveUpMs = 500))
        assertNull(pick(pool(film(5_000)), alive = { false }))
        assertTrue((System.nanoTime() - t) / 1_000_000 < 3_000)
    }

    @Test
    fun onlyShowyTorLinksCount() {
        assertTrue(TorrentServers.isTorrent("http://showypro.com/lite/pidtor/s0a1b?tr=x&tsid=1"))
        assertFalse(TorrentServers.isTorrent("http://showypro.com/lite/filmix/movie.mp4?from=/lite/pidtor/"))
    }
}
