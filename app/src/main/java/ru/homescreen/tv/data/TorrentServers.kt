package ru.homescreen.tv.data

import android.util.Log
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * ShowyTor's link (`/lite/pidtor/s…`) sends every request to a random torrent server of a dozen or so. One that has the
 * torrent answers at once, one that doesn't collects it first, for 10–40 s. So the link itself is asked only here:
 * several servers are tried at a time, and the film then stays with the first that really gives its bytes.
 */
object TorrentServers {
    /** The server's own link to the file, and the file's size. */
    data class Picked(val url: String, val size: Long)

    private const val LANES = 3
    private const val PROBE = 64 * 1024
    private const val GIVE_UP_MS = 90_000L
    /** Failures in a row after which a lane stops: the pool, or the torrent, is not there at all. */
    private const val TRIES = 6

    /** Reads wait longer than usual: a torrent's far places are slow to come. */
    val client: OkHttpClient by lazy { Net.client.newBuilder().cache(null).readTimeout(60, TimeUnit.SECONDS).build() }

    /** A server and how fast it really sends, bytes a second. */
    data class Rated(val url: String, val rate: Long)

    private const val SCOUTS = 2
    private const val SCOUT_BYTES = 128L shl 20
    private const val SCOUT_WAIT_MS = 45_000L
    private const val SCOUT_MS = 8_000L

    /**
     * How fast other servers than [current] send the file from [from] on: the fastest of a couple tried, or null. Each is
     * timed from its first bytes, since collecting the torrent is waited for only once. Blocking.
     */
    fun scout(
        url: String, headers: Map<String, String>, current: String, from: Long, size: Long,
        client: OkHttpClient = this.client, measureMs: Long = SCOUT_MS, alive: () -> Boolean = { true },
    ): Rated? {
        val race = Race(url, headers, from, size, client)
        val began = System.nanoTime()
        val best = race.scout(host(current), measureMs) { alive() && (System.nanoTime() - began) / 1_000_000 < SCOUT_WAIT_MS }
        Log.i("homescreen", "torrent: scouted ${best?.let { "${host(it.url)} ${it.rate / 125_000} Mbit/s" } ?: "nobody"}")
        return best
    }

    fun isTorrent(url: String): Boolean = "/lite/pidtor/" in url.substringBefore('?')

    /**
     * The first server to give the bytes at [from]; null when none did, or once [alive] says nobody waits any more.
     * With a known [size], a server with another file is passed over. Blocking.
     */
    fun pick(
        url: String, headers: Map<String, String>, from: Long = 0, size: Long = -1,
        client: OkHttpClient = this.client, giveUpMs: Long = GIVE_UP_MS, alive: () -> Boolean = { true },
    ): Picked? {
        val race = Race(url, headers, from, size, client)
        val began = System.nanoTime()
        val picked = race.run { alive() && (System.nanoTime() - began) / 1_000_000 < giveUpMs }
        Log.i("homescreen", "torrent: ${picked?.let { host(it.url) } ?: "no server"} for $from in ${(System.nanoTime() - began) / 1_000_000} ms")
        return picked
    }

    private fun host(url: String) = url.substringAfter("://").substringBefore('/')

    private class Race(
        private val url: String, private val headers: Map<String, String>, private val from: Long, private val size: Long,
        private val client: OkHttpClient,
    ) {
        private val lock = Object()
        private val asker = client.newBuilder().followRedirects(false).followSslRedirects(false).readTimeout(10, TimeUnit.SECONDS).build()
        private val calls = HashSet<Call>()
        /** Servers a lane waits for now, and all that have been tried. */
        private val busy = HashSet<String>()
        private val tried = HashSet<String>()
        private var lanes = 0
        private val rated = ArrayList<Rated>()
        private var over = false
        private var won: Picked? = null

        fun run(goOn: () -> Boolean): Picked? {
            lanes = LANES
            repeat(LANES) { Thread(::lane, "torrent-$it").apply { isDaemon = true }.start() }
            try {
                synchronized(lock) {
                    while (won == null && lanes > 0 && goOn()) lock.wait(200)
                    return won
                }
            } finally {
                val left = synchronized(lock) { over = true; lock.notifyAll(); calls.toList() }
                left.forEach { it.cancel() }
            }
        }

        fun scout(current: String, measureMs: Long, goOn: () -> Boolean): Rated? {
            lanes = SCOUTS
            tried += current
            busy += current
            repeat(SCOUTS) { Thread({ measure(measureMs) }, "scout-$it").apply { isDaemon = true }.start() }
            try {
                synchronized(lock) {
                    while (lanes > 0 && goOn()) lock.wait(200)
                    return rated.maxByOrNull { it.rate }
                }
            } finally {
                val left = synchronized(lock) { over = true; calls.toList() }
                left.forEach { it.cancel() }
            }
        }

        private fun measure(ms: Long) {
            try {
                val direct = locate()
                val rate = call(client, direct, "bytes=$from-${minOf(from + SCOUT_BYTES, size) - 1}") { r ->
                    if (r.code != 206 || Prefetch.contentRange(r.header("Content-Range")) != from to size) throw IOException("HTTP ${r.code}")
                    val src = r.body?.source() ?: throw IOException("no body")
                    val buf = ByteArray(64 * 1024)
                    // The first bytes end the wait for the torrent and are not counted.
                    src.require(1)
                    val began = System.nanoTime()
                    var got = 0L
                    while ((System.nanoTime() - began) / 1_000_000 < ms) {
                        val n = src.read(buf)
                        if (n < 0) break
                        got += n
                    }
                    got * 1_000_000_000 / maxOf(1, System.nanoTime() - began)
                }
                synchronized(lock) { if (!over) rated += Rated(direct, rate) }
            } catch (e: IOException) {
                if (!synchronized(lock) { over }) Log.w("homescreen", "torrent: scout: $e")
            } finally {
                synchronized(lock) { lanes--; lock.notifyAll() }
            }
        }

        private fun lane() {
            var fails = 0
            try {
                while (fails < TRIES && !synchronized(lock) { over }) {
                    var server: String? = null
                    try {
                        val direct = locate()
                        server = host(direct)
                        val p = probe(direct)
                        synchronized(lock) { if (won == null) won = p; over = true; lock.notifyAll() }
                        return
                    } catch (e: IOException) {
                        fails++
                        synchronized(lock) {
                            if (over) return
                            Log.w("homescreen", "torrent: ${server ?: "link"}: $e")
                            lock.wait(fails * 300L)
                        }
                    } finally {
                        synchronized(lock) { server?.let(busy::remove) }
                    }
                }
            } finally {
                synchronized(lock) { lanes--; lock.notifyAll() }
            }
        }

        /** Where the link leads this time: a server not tried yet, if a few asks find one. */
        private fun locate(): String {
            var spare: String? = null
            repeat(5) {
                val to = call(asker, url) { r ->
                    when {
                        r.isRedirect -> r.header("Location")?.let { l -> r.request.url.resolve(l)?.toString() }
                        r.isSuccessful -> url
                        else -> throw IOException("HTTP ${r.code}")
                    }
                } ?: throw IOException("no Location")
                val h = host(to)
                synchronized(lock) {
                    if (tried.add(h)) { busy += h; return to }
                    if (h !in busy) spare = to
                }
            }
            return spare?.also { synchronized(lock) { busy += host(it) } } ?: throw IOException("every server is being asked")
        }

        /** Waits until the server gives real bytes: its headers alone come before the torrent has any. */
        private fun probe(direct: String): Picked = call(client, direct, "bytes=$from-${from + PROBE - 1}") { r ->
            if (r.code != 206) throw IOException("HTTP ${r.code}")
            val (start, total) = Prefetch.contentRange(r.header("Content-Range")) ?: throw IOException("no Content-Range")
            if (start != from || total <= 0 || size > 0 && total != size) throw IOException("got $start of $total")
            val src = r.body?.source() ?: throw IOException("no body")
            src.require(minOf(PROBE.toLong(), total - from))
            Picked(direct, total)
        }

        private fun <T> call(with: OkHttpClient, to: String, range: String? = null, read: (okhttp3.Response) -> T): T {
            val b = Request.Builder().url(to)
            headers.forEach { (k, v) -> b.header(k, v) }
            range?.let { b.header("Range", it) }
            val c = with.newCall(b.build())
            synchronized(lock) { if (over) throw IOException("over"); calls += c }
            try {
                return c.execute().use(read)
            } finally {
                synchronized(lock) { calls -= c }
            }
        }
    }
}
