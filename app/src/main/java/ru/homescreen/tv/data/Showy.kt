package ru.homescreen.tv.data

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import okhttp3.CacheControl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Showy, the online source behind the user's Lampa plugin m.js: a Lampac server. The launcher talks to it directly, so
 * «Смотреть» needs no Lampa: sources → season / voice → files → stream URL for ViMu.
 * The device token comes from the @showybot Telegram bot (a code shown on screen, see [newCode]).
 */
object Showy {
    /**
     * The servers the plugin's links pick (`<host>/m.js`): one Lampac protocol, own hosts and code endpoints. The two
     * PRO ones share a device token (the free client tries both with it); the free one binds its own.
     */
    enum class Server(val label: String, val host: String, private val auth: String, private val check: String, val pro: Boolean) {
        FREE("Бесплатный", "http://showy.online", "http://87.120.126.125:8001", "check_code", false),
        RU("РФ и соседи", "http://showypro.com", "http://showypro.com/api", "check_pro_code", true),
        WORLD("Остальной мир", "http://showy.pro", "http://87.120.126.125:8001", "check_pro_code", true);

        val codeUrl get() = "$auth/get_code/"
        val checkUrl get() = "$auth/$check/"
    }

    private const val UA = "Mozilla/5.0 (Linux; Android 12; Smart TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.getSharedPreferences("showy", Context.MODE_PRIVATE)
        if (uid.isEmpty()) prefs.edit().putString("uid", randomId(8)).apply()
        if (nwsId.isEmpty()) prefs.edit().putString("nws_id", randomId(32)).apply()
    }

    val uid: String get() = prefs.getString("uid", "") ?: ""
    val nwsId: String get() = prefs.getString("nws_id", "") ?: ""

    /** Where films are looked for, picked in the launcher's settings. A new one starts the RCH link afresh. */
    var server: Server
        get() = prefs.getString("server", null)?.let { n -> Server.entries.firstOrNull { it.name == n } } ?: Server.RU
        set(v) {
            prefs.edit().putString("server", v.name).apply()
            Rch.reset()
        }
    val host: String get() = server.host

    /**
     * One token per server, as each binds its own. A server without one borrows another's first (the Lampa plugin
     * keeps a single `showy_token` for all of them, and the PRO ones share theirs): only when the server refuses it is
     * a code shown, and switching back finds the server's own token still there. An empty one stored for a server
     * means "refused, do not borrow".
     */
    var token: String
        get() = own(server) ?: (if (server.pro) listOf(Server.RU, Server.WORLD, Server.FREE) else listOf(Server.FREE, Server.RU, Server.WORLD))
            .filter { it != server }.firstNotNullOfOrNull { own(it)?.takeIf(String::isNotEmpty) } ?: ""
        set(v) = prefs.edit().putString(tokenKey(server), v).apply()

    /** Whether this server has a token of its own (not one borrowed for a try). */
    val bound: Boolean get() = !own(server).isNullOrEmpty()

    /** The PRO server to go to from the free one: the one with its own token, else «РФ и соседи». */
    val preferredPro: Server get() = if (!own(Server.RU).isNullOrEmpty() || own(Server.WORLD).isNullOrEmpty()) Server.RU else Server.WORLD

    private fun tokenKey(s: Server) = "token_" + s.name

    /** The server's own token; before 1.11 the PRO servers shared "token" and the free one had "token_free". */
    private fun own(s: Server): String? {
        val key = tokenKey(s)
        if (prefs.contains(key)) return prefs.getString(key, "")
        return prefs.getString(if (s.pro) "token" else "token_free", null)?.takeIf { it.isNotEmpty() }
    }

    /** The server refused: no token, inactive device or no PRO. [msg] is its own wording. */
    class Denied(val msg: String) : Exception(msg)
    /** The server answered with an HTTP error instead of a page; [cached]: one it remembers and will repeat. */
    class HttpError(val code: Int, val body: String = "", val cached: Boolean = false) : IOException("HTTP $code")

    /**
     * How a failed request is repeated: not at all (checks in the background), once and never after a timeout (where
     * something else can be tried instead of waiting), or in full (what the viewer asked for and waits for).
     */
    enum class Retry { NO, ONCE, FULL }

    // ---------- Device code ----------

    /** The claim proves the polling device is the one the code was shown on: the free server hands one out (as in its
     * online.js) and wants it back with the code. */
    private val claims = java.util.concurrent.ConcurrentHashMap<Int, String>()

    suspend fun newCode(): Int? {
        val j = post(server.codeUrl + if (server.pro) "" else "?claim=1", null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        val code = j.optInt("code").takeIf { it > 0 } ?: return null
        j.optString("claim").takeIf { it.isNotEmpty() && it != "null" }?.let { claims[code] = it }
        return code
    }

    enum class CodeState { PENDING, OK, EXPIRED }

    /** Polled while the code is on screen; stores the token once the bot has bound it. */
    suspend fun checkCode(code: Int): CodeState {
        val body = JSONObject().put("code", code).apply { claims[code]?.let { put("claim", it) } }
        val r = post(server.checkUrl, body.toString()) ?: return CodeState.PENDING
        val j = runCatching { JSONObject(r) }.getOrNull() ?: return CodeState.PENDING
        val t = j.optString("token").takeIf { it.isNotEmpty() && it != "null" }
        return when (j.optString("status")) {
            "success" -> { t?.let { token = it }; CodeState.OK }
            "expired" -> { t?.let { token = it }; CodeState.EXPIRED }
            else -> CodeState.PENDING
        }
    }

    // ---------- Sources ----------

    data class Query(
        val id: Int,
        val serial: Boolean,
        val title: String,
        val originalTitle: String,
        val originalLanguage: String,
        val year: String,
        val imdbId: String = "",
        val kinopoiskId: String = "",
    )

    data class Source(val key: String, val name: String, val url: String, val show: Boolean)

    /** Fills IMDb / Kinopoisk ids the way the plugin does before asking for sources. */
    suspend fun externalIds(q: Query): Query {
        if (q.imdbId.isNotEmpty() && q.kinopoiskId.isNotEmpty()) return q
        val p = buildList {
            add("id=${q.id}")
            add("serial=${if (q.serial) 1 else 0}")
            if (q.imdbId.isNotEmpty()) add("imdb_id=${q.imdbId}")
            if (q.kinopoiskId.isNotEmpty()) add("kinopoisk_id=${q.kinopoiskId}")
        }.joinToString("&")
        val j = get(account("$host/externalids?$p"), 10)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return q
        return q.copy(
            imdbId = j.optString("imdb_id").takeIf { it.isNotEmpty() && it != "null" } ?: q.imdbId,
            kinopoiskId = j.optString("kinopoisk_id").takeIf { it.isNotEmpty() && it != "0" && it != "null" } ?: q.kinopoiskId,
        )
    }

    fun params(q: Query): String = buildList {
        add("id=${q.id}")
        if (q.imdbId.isNotEmpty()) add("imdb_id=${q.imdbId}")
        if (q.kinopoiskId.isNotEmpty()) add("kinopoisk_id=${q.kinopoiskId}")
        add("title=" + enc(q.title))
        add("original_title=" + enc(q.originalTitle))
        add("serial=${if (q.serial) 1 else 0}")
        add("original_language=" + q.originalLanguage)
        add("year=" + q.year.ifEmpty { "0000" })
        add("source=tmdb")
        add("external_ids=true")
        add("clarification=0")
        add("similar=false")
        add("rchtype=apk")
    }.joinToString("&")

    /**
     * The list of sources. The server may answer "life": sources then arrive over ~15 s, and [update] gets each
     * growing list with `ready` true on the last one. Throws [Denied] or [IOException].
     */
    suspend fun sources(q: Query, retry: Retry = Retry.NO, update: (List<Source>, Boolean) -> Unit) {
        val text = get(account("$host/lite/events?life=true&" + params(q)), retry = retry) ?: throw IOException("events")
        val t = text.trim()
        if (t.startsWith("[")) { update(parseSources(JSONArray(t)), true); return }
        val j = JSONObject(t)
        deny(j)
        if (!j.optBoolean("life")) { update(parseSources(j.optJSONArray("online")), true); return }
        val memkey = j.optString("memkey")
        var last = emptyList<Source>()
        repeat(16) {
            val o = get(account("$host/lifeevents?memkey=$memkey&" + params(q)), 8)?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (o != null) {
                deny(o)
                last = parseSources(o.optJSONArray("online"))
                if (o.optBoolean("ready")) { update(last, true); return }
                update(last, false)
            }
            delay(1000)
        }
        update(last, true)
    }

    /** The query for a title: names and ids from TMDB details when there are any. */
    fun query(t: Title, d: Details?) = Query(
        id = t.id,
        serial = t.media == Media.TV,
        title = t.name,
        originalTitle = d?.originalTitle?.ifEmpty { null } ?: t.originalTitle.ifEmpty { t.name },
        originalLanguage = d?.originalLanguage?.ifEmpty { null } ?: t.originalLanguage,
        year = t.year,
        imdbId = d?.imdbId ?: "",
    )

    /**
     * Whether some source really has the title. The sources list is the same for every title, so the first [probe]
     * sources are asked for their page in turn: files or seasons mean yes. No if all of them answered with nothing,
     * null if none answered (or no access).
     */
    suspend fun playable(q: Query, probe: Int = 4): Boolean? {
        var list = emptyList<Source>()
        try {
            sources(q) { l, _ -> list = l }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return null
        }
        val shown = list.filter { it.show }
        if (shown.isEmpty()) return if (list.isEmpty()) null else false
        var answered = false
        for (s in shown.take(probe)) {
            val p = try {
                page(s.url + (if ('?' in s.url) "&" else "?") + params(q), 10)
            } catch (e: Denied) {
                return null
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                continue
            }
            answered = true
            if (p.files.isNotEmpty() || p.seasons.isNotEmpty() || p.sameYear(q.year).isNotEmpty()) return true
        }
        return if (answered) false else null
    }

    /**
     * Whether source [sourceKey] has an episode of [season] past [after] in [voice] (the page's own when blank or gone),
     * walking its pages the way the «Смотреть» screen does. Null when it could not be asked.
     */
    suspend fun hasEpisode(q: Query, sourceKey: String, season: Int, after: Int, voice: String): Boolean? {
        var list = emptyList<Source>()
        try {
            sources(q) { l, _ -> list = l }
            val src = list.firstOrNull { it.key == sourceKey } ?: return null
            var page = page(src.url + (if ('?' in src.url) "&" else "?") + params(q), 10)
            var seasonOpened = false
            var voiceOpened = false
            for (step in 0 until 5) {
                if (page.files.isEmpty() && page.similar.isNotEmpty()) {
                    val same = page.sameYear(q.year).singleOrNull() ?: return false
                    page = page(same.url, 10)
                    continue
                }
                if (page.files.isEmpty() && page.seasons.isNotEmpty() && !seasonOpened) {
                    // No such season at the source yet: nothing new there.
                    val s = page.seasons.firstOrNull { Regex("\\d+").find(it.text)?.value?.toIntOrNull() == season } ?: return false
                    seasonOpened = true
                    page = page(s.url, 10)
                    continue
                }
                val want = page.voices.firstOrNull { it.text == voice }
                if (want != null && !want.active && !voiceOpened) {
                    voiceOpened = true
                    page = page(want.url, 10)
                    continue
                }
                return page.files.any { (it.season <= 0 || it.season == season) && it.episode > after }
            }
            return false
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return null
        }
    }

    private fun parseSources(a: JSONArray?): List<Source> {
        val out = ArrayList<Source>()
        a.forEachObj { o ->
            val name = o.optString("name")
            val key = (o.optString("balanser").takeIf { it.isNotEmpty() } ?: name.substringBefore(' ')).lowercase()
            out += Source(key, name, o.optString("url"), !o.has("show") || o.optBoolean("show"))
        }
        return out.distinctBy { it.key }
    }

    // ---------- A source's pages ----------

    /** One clickable element of a page: a season or a similar title (`link`), a file (`play` / `call`), a voice. */
    data class Item(
        val method: String,
        val url: String,
        val text: String,
        val season: Int,
        val episode: Int,
        val active: Boolean,
        val similar: Boolean,
        val json: JSONObject,
        /** Found by the name of a series only, and another film of it came out the same year: may be that one. */
        val unsure: Boolean = false,
    ) {
        val details: String get() = json.optString("details")

        /**
         * ShowyTor puts the torrent's facts in voice_name: "2160p / 107.84 GB / HDR10 / H.265 / 68"; a series' torrents
         * (offered to pick from, like search results) carry them in details.
         */
        private val facts: List<String>
            get() = json.optString("voice_name").ifEmpty { details }.split('/').map { it.trim() }.filter { it.isNotEmpty() }

        /** File size in GB when the source tells it (torrents), else null. */
        val sizeGb: Double?
            get() = facts.firstNotNullOfOrNull { f ->
                SIZE.matchEntire(f)?.let { m ->
                    val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return@let null
                    when (m.groupValues[2].uppercase()) { "TB", "ТБ" -> n * 1024; "MB", "МБ" -> n / 1024; else -> n }
                }
            }

        /** HDR10 / HDR / Dolby Vision from the same facts; plain SDR is not worth a word. */
        val hdr: String? get() = facts.firstOrNull { it.contains("HDR", true) || it.contains("DV", true) || it.contains("Dolby", true) }
        /** "1080p" from the same facts. */
        val resolution: String? get() = facts.firstOrNull { RESOLUTION.matches(it) }
        val year: String get() = json.optString("year").ifEmpty { json.optString("start_date").take(4) }
    }

    /** [incomplete]: one of the lists it is joined from did not come, there may be more. */
    data class Page(val items: List<Item>, val voices: List<Item>, val incomplete: Boolean = false) {
        val files get() = items.filter { it.method == "play" || it.method == "call" }
        val similar get() = items.filter { it.similar }
        /** Seasons: `link` items that are not search results. */
        val seasons get() = items.filter { it.method == "link" && !it.similar }

        /** Search results from the same year (±1): when the source could not match by id, the title is usually here. */
        fun sameYear(year: String): List<Item> {
            val y = year.toIntOrNull() ?: return emptyList()
            return similar.filter { s -> s.year.toIntOrNull()?.let { kotlin.math.abs(it - y) <= 1 } == true }
        }

        /** The files alone, as the name of a series finds them: each marked when it may be [unsure]. */
        fun found(unsure: Boolean) = Page(files.map { it.copy(unsure = unsure) }, emptyList())

        /** This page and what only [other] has: the same torrent has the same link path, its trackers may differ. */
        operator fun plus(other: Page) =
            Page((items + other.items).distinctBy<Item, Any> { it.url.substringBefore('?').ifEmpty { it } }, voices.ifEmpty { other.voices },
                incomplete || other.incomplete)
    }

    /**
     * ShowyTor looks a film up by its original title alone when there is one, and misses the torrents named in Russian
     * («Две крепости»: 1 instead of 7). So a film is asked for once more, with its Russian title in both places. Null
     * when there is nothing more to ask.
     */
    fun secondQuery(sourceUrl: String, q: Query): Query? =
        if (sourceUrl.substringBefore('?').trimEnd('/').endsWith("/lite/pidtor") && !q.serial && q.title.isNotBlank() && q.title != q.originalTitle)
            q.copy(originalTitle = q.title) else null

    /**
     * Even by its Russian title a part of a series of films may be missed («Возвращение короля»: 1 torrent), while the
     * name before the colon finds it («Властелин колец», 2003: 13). The server tells the parts apart by year: two of one
     * year ([Tmdb.sameYearPart]) it cannot, and then what only this query finds is marked [Item.unsure]. Without the
     * ids, as it was tried. Null when the titles have no such name.
     */
    fun wideQuery(sourceUrl: String, q: Query): Query? {
        if (secondQuery(sourceUrl, q) == null || q.year.isBlank()) return null
        fun name(t: String) = t.substringBefore(": ", "").trim().ifEmpty { null }
        return q.copy(title = name(q.title) ?: return null, originalTitle = name(q.originalTitle) ?: return null, imdbId = "", kinopoiskId = "")
    }

    private val PAUSES = longArrayOf(500, 1100, 2000, 3200)
    private const val BUSY_PAUSE = 2000L

    /**
     * How long to wait before asking again after [e], the request having been repeated [n] times already; null to give
     * up. After the rules of Showy's own Lampa plugin: a refusal (4xx) and an error the server remembers are final, a
     * busy server (503) and a timeout get one more try, a dropped connection and the other server errors up to four.
     */
    internal fun pauseBefore(retry: Retry, n: Int, e: IOException): Long? {
        val code = (e as? HttpError)?.code ?: 0
        val timeout = e is java.io.InterruptedIOException || code == 408 || code == 504
        val times = when {
            retry == Retry.NO || (e as? HttpError)?.cached == true -> 0
            timeout -> if (retry == Retry.FULL) 1 else 0
            code in 1 until 500 -> 0
            code == 503 || retry == Retry.ONCE -> 1
            else -> PAUSES.size
        }
        return if (n >= times) null else if (code == 503) BUSY_PAUSE else PAUSES[n]
    }

    /** [ask], repeated while it fails and [pauseBefore] allows; a screen that is left cancels it with the pause. */
    internal suspend fun <T> again(retry: Retry, pause: suspend (Long) -> Unit = { delay(it) }, ask: suspend () -> T): T {
        var n = 0
        while (true) {
            try {
                return ask()
            } catch (e: IOException) {
                pause(pauseBefore(retry, n++, e) ?: throw e)
            }
        }
    }

    /**
     * The first page of a source for a title. Any one of the lists of a film's torrents is enough if the others fail;
     * without the list by the series' name, which has the most, the page is [Page.incomplete].
     */
    suspend fun firstPage(sourceUrl: String, q: Query, timeoutSec: Long = 15, retry: Retry = Retry.FULL): Page {
        suspend fun ask(q: Query, strict: Boolean = false) =
            page(sourceUrl + (if ('?' in sourceUrl) "&" else "?") + params(q), timeoutSec, strict, retry)
        val second = secondQuery(sourceUrl, q) ?: return ask(q)
        val series = wideQuery(sourceUrl, q)
        suspend fun orNull(ask: suspend () -> Page): Page? = try {
            ask()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
        return coroutineScope {
            val more = async { orNull { ask(second) } }
            val wide = async { series?.let { orNull { ask(it, strict = true) } } }
            val twin = async { series != null && Tmdb.sameYearPart(q.id, q.year) == true }
            var error: Exception? = null
            val main = try {
                ask(q)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                error = e
                null
            }
            // TMDB was asked along with Showy; slower than that, it does not hold the list for long.
            val found = wide.await()?.let { it.found(unsure = withTimeoutOrNull(3000) { twin.await() } ?: false) }
            twin.cancel()
            val all = listOfNotNull(main, more.await(), found).reduceOrNull { a, b -> a + b } ?: throw error!!
            if (series != null && found == null) {
                android.util.Log.w("homescreen", "showy tor: no list by the series' name")
                all.copy(incomplete = true)
            } else all
        }
    }

    /** A page of a source. Answers that ask for the remote client hub go through [Rch] and are asked again once.
     * An HTTP error left after the repeats reads as an empty page, or throws [HttpError] when [strict]. */
    suspend fun page(url: String, timeoutSec: Long = 15, strict: Boolean = false, retry: Retry = Retry.NO): Page {
        val text = getHandlingRch(url, timeoutSec, strict, retry) ?: throw IOException("page")
        val t = text.trim()
        if (t.startsWith("{")) runCatching { JSONObject(t) }.getOrNull()?.let { deny(it) }
        return Page(Html.elements(t, "videos__item").map(::item), Html.elements(t, "videos__button").map(::item))
    }

    private suspend fun getHandlingRch(url: String, timeoutSec: Long = 15, strict: Boolean = false, retry: Retry = Retry.NO): String? {
        val u = account(abs(url))
        // The path only: the query carries the account token.
        val path = Uri.parse(u).path
        val text = get(u, timeoutSec, strict, retry) ?: return null
        val j = text.trim().takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (j != null && j.optBoolean("rch")) {
            if (!Rch.ensure(j)) { android.util.Log.w("homescreen", "showy page $path: rch not ready"); return null }
            return get(u, timeoutSec, strict, retry).also { android.util.Log.i("homescreen", "showy page $path via rch: ${it?.length}") }
        }
        return text
    }

    private fun item(e: Html.Element): Item {
        val j = runCatching { JSONObject(e.attrs["data-json"] ?: "{}") }.getOrElse { JSONObject() }
        return Item(
            method = j.optString("method"),
            url = j.optString("url"),
            text = e.text,
            // Not every source sets the s / e attributes: then the JSON, then the "3 серия" text.
            season = e.attrs["s"]?.toIntOrNull() ?: j.optInt("s").takeIf { it > 0 } ?: 0,
            episode = e.attrs["e"]?.toIntOrNull() ?: j.optInt("e").takeIf { it > 0 }
                ?: EPISODE.find(e.text)?.groupValues?.get(1)?.toIntOrNull() ?: 0,
            active = e.classes.contains("active"),
            similar = j.optBoolean("similar"),
            json = j,
        )
    }

    private val SIZE = Regex("(\\d+(?:[.,]\\d+)?)\\s*(GB|TB|MB|ГБ|ТБ|МБ)", RegexOption.IGNORE_CASE)
    private val RESOLUTION = Regex("\\d{3,4}p", RegexOption.IGNORE_CASE)
    private val EPISODE = Regex("^(\\d+)\\s*(серия|эпизод)", RegexOption.IGNORE_CASE)

    data class Stream(val url: String, val quality: String, val headers: Map<String, String>, val subtitles: List<Subs.Track>)

    /**
     * The playable URL of a file, in its best quality, with its subtitle tracks. `call` files ask the server first;
     * a few sources hand the subtitles out by a link of their own (`subtitles_call`).
     */
    suspend fun stream(item: Item, retry: Retry = Retry.NO): Stream? {
        val j = if (item.method == "play") item.json else {
            val t = getHandlingRch(item.url, retry = retry) ?: return null
            runCatching { JSONObject(t.trim()) }.getOrNull()?.also { deny(it) } ?: return null
        }
        val s = fromJson(j) ?: return null
        val call = j.optString("subtitles_call").takeIf { it.isNotEmpty() && it != "null" }
        if (s.subtitles.isNotEmpty() || call == null) return s
        val list = get(account(abs(call)))?.let { t -> runCatching { Subs.tracks(JSONArray(t.trim())) }.getOrNull() }
        return if (list.isNullOrEmpty()) s else s.copy(subtitles = list)
    }

    /**
     * A URL without asking the server, for the rest of a playlist: `play` files carry it, `call` files have a `stream`
     * link the server redirects to the video. Null when there is neither.
     */
    fun direct(item: Item): String? =
        if (item.method == "play") fromJson(item.json)?.url
        else first(item.json.optString("stream")).takeIf { it.isNotEmpty() }?.let(::playback)

    private fun fromJson(j: JSONObject): Stream? {
        val qualities = LinkedHashMap<String, String>()
        (j.optJSONObject("quality") ?: j.optJSONObject("qualitys"))?.let { q ->
            q.keys().forEach { k -> q.optString(k).takeIf { it.isNotEmpty() }?.let { qualities[k] = first(it) } }
        }
        val best = qualities.entries.maxByOrNull { qualityRank(it.key) }
        val url = best?.value ?: first(j.optString("url")).ifEmpty { first(j.optString("stream")) }
        if (url.isEmpty()) return null
        val headers = HashMap<String, String>()
        j.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> headers[k] = h.optString(k) } }
        return Stream(playback(url), best?.key ?: "", headers, Subs.tracks(j))
    }

    private fun first(url: String) = url.substringBefore(" or ").trim()

    fun qualityRank(q: String): Int {
        val s = q.lowercase()
        if ("4k" in s || "uhd" in s) return 2160
        return Regex("\\d+").find(s)?.value?.toIntOrNull() ?: 0
    }

    /** Server-side control links need the current session, like the plugin's playbackAccount. */
    private fun playback(url: String): String {
        val u = Uri.parse(url)
        return if (u.host == Uri.parse(host).host && (u.path ?: "").startsWith("/lite/")) account(url) else url
    }

    // ---------- HTTP ----------

    private fun deny(j: JSONObject) {
        if (j.optBoolean("accsdb")) throw Denied(j.optString("msg").ifEmpty { "Нет доступа" })
    }

    fun account(url: String): String {
        var u = url
        fun add(k: String, v: String) {
            if (v.isNotEmpty() && !u.contains("$k=")) u += (if ('?' in u) "&" else "?") + k + "=" + enc(v)
        }
        add("uid", uid)
        add("nws_id", nwsId)
        add("showy_token", token)
        return u
    }

    private fun abs(url: String) = if (url.startsWith("/")) host + url else url

    private fun enc(s: String) = Uri.encode(s)

    private fun randomId(n: Int) = (1..n).map { "abcdefghijklmnopqrstuvwxyz0123456789".random() }.joinToString("")

    /** Net's client with a longer read timeout, one per timeout: they share its pool and cache. */
    private val clients = java.util.concurrent.ConcurrentHashMap<Long, okhttp3.OkHttpClient>()

    /** An error code does not make these an error: a refusal to this device, a request for the remote client hub. */
    private fun isAnswer(text: String?) = text != null && text.trimStart().startsWith("{") && ("\"accsdb\"" in text || "\"rch\"" in text)

    internal suspend fun get(url: String, timeoutSec: Long = 15, strict: Boolean = false, retry: Retry = Retry.NO): String? = try {
        val c = clients.getOrPut(timeoutSec) { Net.client.newBuilder().readTimeout(timeoutSec, java.util.concurrent.TimeUnit.SECONDS).build() }
        val request = Request.Builder().url(url).header("User-Agent", UA).cacheControl(CacheControl.FORCE_NETWORK).build()
        again(retry) {
            c.newCall(request).await { r ->
                val text = r.body?.string()
                if (!r.isSuccessful && !isAnswer(text)) {
                    android.util.Log.w("homescreen", "showy get: HTTP ${r.code}")
                    throw HttpError(r.code, text.orEmpty(), r.header("X-RCache").equals("true", ignoreCase = true))
                }
                text
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: HttpError) {
        if (strict) throw e
        e.body
    } catch (e: Exception) {
        android.util.Log.w("homescreen", "showy get: $e")
        null
    }

    internal suspend fun post(url: String, json: String?): String? = try {
        val body = (json ?: "").toRequestBody("application/json".toMediaType())
        Net.client.newCall(Request.Builder().url(url).header("User-Agent", UA).post(body).build())
            .await { r -> r.body?.string() }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("homescreen", "showy post: $e")
        null
    }
}
