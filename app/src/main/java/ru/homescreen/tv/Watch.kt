package ru.homescreen.tv

import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.homescreen.tv.data.Details
import ru.homescreen.tv.data.Episode
import ru.homescreen.tv.data.History
import ru.homescreen.tv.data.Media
import ru.homescreen.tv.data.Person
import ru.homescreen.tv.data.Showy
import ru.homescreen.tv.data.Subs
import ru.homescreen.tv.data.Title
import ru.homescreen.tv.data.Tmdb
import ru.homescreen.tv.data.Vimu

/**
 * «Смотреть» without Lampa: the title's Showy sources, then season and voice, then the files; OK plays in ViMu.
 * The picked source / season / voice and the positions ViMu reports are kept in [History].
 */
class WatchSession(
    val title: Title,
    private val scope: CoroutineScope,
    private val history: History,
    private val detailsOf: suspend (Title) -> Details?,
    /** The details as loaded so far (for the trailer pill); reading it follows them as they arrive. */
    private val details: () -> Details?,
    /** Moves the launcher to another Showy server (the free one sends a PRO device to its PRO server). */
    private val onServer: (Showy.Server) -> Unit = { Showy.server = it },
    /** Opened from the player as the next film of a series: what was playing there, for a file like it to start by itself. */
    private var like: Like? = null,
    /** The next film of the series was picked in the player. */
    private val onPart: (Title, Like) -> Unit = { _, _ -> },
    private val onPlayed: () -> Unit,
) {
    /** The file a film was played from, its source, and how a player is started. */
    class Like(val source: String, val file: Showy.Item, val launch: (Intent, (Int, Intent?) -> Unit) -> Boolean)

    enum class Phase { LOADING, AUTH, DENIED, READY, ERROR }
    enum class Chip { SOURCE, SEASON, VOICE, TRAILER, BOOKMARK }
    /** Top to bottom, as on screen. */
    enum class Zone { CHIPS, LIST, CAST, RELATED }

    var phase by mutableStateOf(Phase.LOADING)
        private set
    var message by mutableStateOf("")
        private set
    var code by mutableIntStateOf(0)
        private set

    var sources by mutableStateOf<List<Showy.Source>>(emptyList())
        private set
    var sourcesDone by mutableStateOf(false)
        private set
    var source by mutableStateOf<Showy.Source?>(null)
        private set
    var seasons by mutableStateOf<List<Showy.Item>>(emptyList())
        private set
    var season by mutableIntStateOf(-1)
        private set
    var voices by mutableStateOf<List<Showy.Item>>(emptyList())
        private set
    var voice by mutableIntStateOf(-1)
        private set
    var files by mutableStateOf<List<Showy.Item>>(emptyList())
        private set
    var similar by mutableStateOf<List<Showy.Item>>(emptyList())
        private set
    var busy by mutableStateOf(false)
        private set
    /** Why the list is empty, or what went wrong with the last OK. */
    var note by mutableStateOf("")
        private set
    /** The list may lack some files (see [Showy.Page.incomplete]): picking the same source again asks once more. */
    var incomplete = false
        private set

    var zone by mutableStateOf(Zone.LIST)
    var chip by mutableIntStateOf(0)
    var idx by mutableIntStateOf(0)
    var picker by mutableStateOf<Chip?>(null)
    var pickIdx by mutableIntStateOf(0)

    /** «Похожее» under the list: TMDB's recommendations for the title. */
    var related by mutableStateOf<List<Title>>(emptyList())
        private set
    var relIdx by mutableIntStateOf(0)
    /** «В ролях» between the list and «Похожее»: OK on an actor opens their films. */
    var cast by mutableStateOf<List<Person>>(emptyList())
        private set
    var castIdx by mutableIntStateOf(0)
    /**
     * Back from a title opened from «В ролях» or «Похожее»: the focus returns to the actor or poster it was opened from
     * (that row and its index). Set before [start].
     */
    var resume: Pair<Zone, Int>? = null

    /** TMDB episodes by season number, for names, length and rating. */
    val episodes = mutableStateMapOf<Int, Map<Int, Episode>>()
    /** Quality of `call` files, known only after asking the server; by file URL. */
    val qualities = mutableStateMapOf<String, String>()
    /** The subtitle tracks a probe saw: Alloha leaves them out of some answers, the one for OK included. */
    private val probedSubs = HashMap<String, List<Subs.Track>>()
    private val seasonsAsked = HashSet<Int>()
    private var probeJob: Job? = null

    /** Bumped on every result from ViMu, so the list redraws its progress bars. */
    var marks by mutableIntStateOf(0)
        private set

    val serial = title.media == Media.TV
    private var query: Showy.Query? = null
    private var choice = history.choice(title.key) ?: History.Choice("", "")
    private val jobs = ArrayList<Job>()
    private var pageJob: Job? = null
    /** The source was picked for the user, not by them: an empty one gives way to the next. */
    private var auto = false

    val chips: List<Chip>
        get() = buildList {
            if (sources.isNotEmpty()) add(Chip.SOURCE)
            if (seasons.isNotEmpty()) add(Chip.SEASON)
            if (voices.isNotEmpty()) add(Chip.VOICE)
            if (trailer() != null) add(Chip.TRAILER)
            add(Chip.BOOKMARK)
        }

    fun trailer(): String? = details()?.trailer

    /** What the list shows: the files, or the titles to choose from when the source was not sure. */
    val list: List<Showy.Item> get() = if (files.isEmpty()) similar else files

    fun start() {
        jobs += scope.launch { if (Showy.token.isEmpty()) auth() else load() }
        jobs += scope.launch {
            val list = Tmdb.cast(title) ?: return@launch
            cast = list
            resume?.takeIf { it.first == Zone.CAST && list.isNotEmpty() }?.let { castIdx = it.second.coerceAtMost(list.lastIndex); zone = Zone.CAST }
        }
        jobs += scope.launch {
            val list = Tmdb.related(title) ?: return@launch
            related = list
            resume?.takeIf { it.first == Zone.RELATED && list.isNotEmpty() }?.let { relIdx = it.second.coerceAtMost(list.lastIndex); zone = Zone.RELATED }
        }
    }

    /** The rows are there once loaded, except over the Showy code (its QR code fills the space). */
    val castShown: Boolean get() = cast.isNotEmpty() && phase != Phase.AUTH
    val relatedShown: Boolean get() = related.isNotEmpty() && phase != Phase.AUTH

    /** The first row under the list, where Down goes from its end; null when neither is there. */
    fun below(): Zone? = if (castShown) Zone.CAST else if (relatedShown) Zone.RELATED else null

    fun close() {
        jobs.forEach { it.cancel() }
        pageJob?.cancel()
        probeJob?.cancel()
    }

    fun retry() {
        if (phase == Phase.ERROR || phase == Phase.DENIED) {
            close()
            sources = emptyList(); source = null; sourcesDone = false
            start()
        }
    }

    // ---------- Loading ----------

    private suspend fun auth() {
        phase = Phase.AUTH
        code = Showy.newCode() ?: run { fail("Сервер Showy не отвечает"); return }
        repeat(200) {
            delay(3000)
            when (Showy.checkCode(code)) {
                Showy.CodeState.OK -> { load(); return }
                Showy.CodeState.EXPIRED -> { phase = Phase.DENIED; message = "PRO-подписка Showy закончилась. Продлить её можно в @showybot."; return }
                Showy.CodeState.PENDING -> {}
            }
        }
        fail("Код устарел. Нажмите OK, чтобы получить новый.")
    }

    private suspend fun load() {
        phase = Phase.LOADING
        val d = detailsOf(title)
        val q = Showy.externalIds(Showy.query(title, d))
        query = q
        try {
            Showy.sources(q, Showy.Retry.FULL) { list, done ->
                sources = list
                sourcesDone = done
                if (list.isNotEmpty()) {
                    phase = Phase.READY
                    // A token borrowed from another server worked: it is this server's own from now on.
                    if (!Showy.bound) Showy.token = Showy.token
                }
                // Filmix first, always (but the next film of a series goes on in the source of the one before); an empty
                // one gives way to the next source (see [auto]).
                if (source == null) {
                    val pick = list.firstOrNull { it.key == (like?.source ?: DEFAULT_SOURCE) && it.show }
                        ?: if (done) usual(list) ?: list.firstOrNull() else null
                    pick?.let { selectSource(it, auto = true) }
                }
            }
            if (sources.isEmpty()) fail("Источники не нашли этот фильм")
        } catch (e: Showy.Denied) {
            denied(e.msg)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            fail("Нет связи с Showy")
        }
    }

    private suspend fun denied(msg: String) {
        // The free server, given a PRO token, answers "У вас есть PRO": the PRO server is the right one, so it is picked.
        if (!Showy.server.pro && msg.contains("PRO", ignoreCase = true) && msg.contains("есть", ignoreCase = true)) {
            android.util.Log.i("homescreen", "showy: free server says PRO, switching to ${Showy.preferredPro}")
            onServer(Showy.preferredPro)
            sources = emptyList(); source = null; sourcesDone = false
            load()
            return
        }
        if (msg.contains("авториз", ignoreCase = true)) {
            Showy.token = ""
            auth()
        } else {
            phase = Phase.DENIED
            message = msg
        }
    }

    private fun fail(msg: String) {
        phase = Phase.ERROR
        message = msg
    }

    private fun usual(list: List<Showy.Source>) = list.firstOrNull { it.key == DEFAULT_SOURCE && it.show } ?: list.firstOrNull { it.show }

    fun selectSource(s: Showy.Source, auto: Boolean = false) {
        this.auto = auto
        if (!auto) like = null
        source = s
        seasons = emptyList(); season = -1
        voices = emptyList(); voice = -1
        files = emptyList(); similar = emptyList()
        val q = query ?: return
        // One picked for the viewer and too slow to answer is not waited for twice: the next one may be quicker.
        val retry = if (auto) Showy.Retry.ONCE else Showy.Retry.FULL
        open(retry) { Showy.firstPage(s.url, q, retry = retry) }
    }

    fun selectSeason(i: Int) {
        val s = seasons.getOrNull(i) ?: return
        season = i
        choice = choice.copy(season = s.text)
        files = emptyList()
        open(s.url)
    }

    fun selectVoice(i: Int) {
        val v = voices.getOrNull(i) ?: return
        voice = i
        choice = choice.copy(voice = v.text)
        files = emptyList()
        open(v.url)
    }

    fun selectSimilar(item: Showy.Item) {
        val from = similar
        similar = emptyList()
        // A series' torrent: the first time its server may need a while for the file list; none, and the list is back.
        if (item.sizeGb != null) open(item.url, 45, from to from.indexOf(item)) else open(item.url)
    }

    /**
     * Loads a page and follows it down to files: the remembered (or first) season, then the remembered voice. [back]
     * is the list to return to (and the row to focus) when the page brings nothing.
     */
    private fun open(url: String, timeoutSec: Long = 15, back: Pair<List<Showy.Item>, Int>? = null) {
        like = null
        // A torrent's file list has been waited for long enough the first time.
        val retry = if (timeoutSec > 15) Showy.Retry.ONCE else Showy.Retry.FULL
        open(retry, back) { Showy.page(url, timeoutSec, retry = retry) }
    }

    private fun open(retry: Showy.Retry, back: Pair<List<Showy.Item>, Int>? = null, first: suspend () -> Showy.Page) {
        pageJob?.cancel()
        pageJob = scope.launch {
            busy = true
            note = ""
            incomplete = false
            val answered = try {
                var page = first()
                val partial = page.incomplete
                var followedVoice = false
                for (step in 0 until 4) {
                    if (page.files.isEmpty() && page.similar.isNotEmpty()) {
                        // One search result from the title's year is the title: open it instead of asking.
                        val same = page.sameYear(title.year)
                        if (same.size == 1) {
                            page = Showy.page(same[0].url, retry = retry)
                            continue
                        }
                        // A series' torrents (ShowyTor) come as a list to pick from: biggest first, as a film's. Search
                        // results have no size and keep the source's order.
                        similar = page.similar.let { l -> if (l.any { it.sizeGb != null }) l.sortedByDescending { it.sizeGb ?: 0.0 } else l }
                        break
                    }
                    if (page.files.isEmpty() && page.seasons.isNotEmpty()) {
                        seasons = page.seasons
                        if (page.voices.isNotEmpty()) takeVoices(page.voices)
                        val i = seasons.indexOfFirst { it.text == choice.season }.takeIf { it >= 0 } ?: 0
                        season = i
                        page = Showy.page(seasons[i].url, retry = retry)
                        continue
                    }
                    if (page.voices.isNotEmpty()) {
                        takeVoices(page.voices)
                        val want = voices.indexOfFirst { it.text == choice.voice }
                        if (!followedVoice && want >= 0 && !voices[want].active) {
                            followedVoice = true
                            voice = want
                            page = Showy.page(voices[want].url, retry = retry)
                            continue
                        }
                    }
                    files = arrange(page.files)
                    break
                }
                files.firstOrNull()?.let { requestSeason(seasonOf(it)) }
                incomplete = partial
                true
            } catch (e: Showy.Denied) {
                busy = false
                denied(e.msg)
                return@launch
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                false
            } finally {
                busy = false
            }
            if (list.isEmpty() && back != null) {
                similar = back.first
                idx = back.second.coerceAtLeast(0)
                note = "Раздача не открылась. Попробуйте ещё раз или выберите другую."
                return@launch
            }
            if (list.isEmpty() && auto) {
                // The source of the film before has nothing: back to the usual order, and nothing starts by itself.
                val next = if (like != null) usual(sources.filter { it != source }) else sources.drop(sources.indexOf(source) + 1).firstOrNull { it.show }
                like = null
                next?.let { selectSource(it, auto = true); return@launch }
            }
            if (incomplete) note = "Showy ответил не полностью, откройте источник ещё раз"
            else if (list.isEmpty()) note = if (answered) "Источник ничего не нашёл. Выберите другой." else "Источник не ответил. Выберите другой."
            idx = startIndex()
            // The focus may already be down in «В ролях» or «Похожее» (back from one of their titles): the files do not take it.
            if (zone != Zone.CAST && zone != Zone.RELATED) { if (list.isEmpty()) zone = Zone.CHIPS else if (picker == null) zone = Zone.LIST }
            val l = like.also { like = null }
            if (l != null && source?.key == l.source && !incomplete) alike(files, l.file)?.let { i -> idx = i; play(i, l.launch) }
        }
    }

    /**
     * Variants of a film (not episodes, those keep their order): torrents with a size biggest first, everything else by
     * quality, best first. Sorting is stable, so the source's own order stays among equals.
     */
    private fun arrange(list: List<Showy.Item>): List<Showy.Item> = when {
        list.isNotEmpty() && list.all { it.episode > 0 } -> list
        list.any { it.sizeGb != null } -> list.sortedByDescending { it.sizeGb ?: 0.0 }
        else -> list.sortedByDescending { Showy.qualityRank(quality(it)) }
    }

    private fun takeVoices(list: List<Showy.Item>) {
        voices = list
        voice = list.indexOfFirst { it.active }.takeIf { it >= 0 } ?: voice.coerceIn(0, list.lastIndex)
    }

    /** The file to put the focus on: for a series the episode after the last one finished, for a film the last voice. */
    private fun startIndex(): Int {
        val l = files
        if (l.isEmpty()) return 0
        // Torrents may share a name: the one the focus is on already stays.
        if (!serial) return if (l.getOrNull(idx)?.text == choice.voice) idx else l.indexOfFirst { it.text == choice.voice }.coerceAtLeast(0)
        var last = -1
        l.forEachIndexed { i, f -> if (history.mark(title.key, f.season, f.episode) != null) last = i }
        if (last < 0) return 0
        val m = history.mark(title.key, l[last].season, l[last].episode)
        return if (m?.done == true) (last + 1).coerceAtMost(l.lastIndex) else last
    }

    fun mark(item: Showy.Item): History.Mark? = history.mark(title.key, item.season, item.episode)

    /**
     * The progress bar of a file's row. A film's files are its voices and share one mark: it goes on the voice last played only, not
     * on every row (on all of them if that voice is gone from the list).
     */
    fun rowMark(item: Showy.Item): History.Mark? =
        if (!serial && item.text != choice.voice && files.any { it.text == choice.voice }) null else mark(item)

    /** The file's season number: its own `s`, else the picked season's "2 сезон". */
    fun seasonOf(item: Showy.Item): Int =
        item.season.takeIf { it > 0 } ?: seasons.getOrNull(season)?.text?.let { Regex("\\d+").find(it)?.value?.toIntOrNull() } ?: 1

    fun episode(item: Showy.Item): Episode? =
        if (!serial || item.episode <= 0) null else episodes[seasonOf(item)]?.get(item.episode)

    private fun requestSeason(n: Int) {
        if (!serial || !seasonsAsked.add(n)) return
        jobs += scope.launch { Tmdb.season(title.id, n)?.let { episodes[n] = it } ?: seasonsAsked.remove(n) }
    }

    /** What the source says about the file's quality, without asking it. */
    fun quality(item: Showy.Item): String {
        // ShowyTor writes "2160" without the p.
        item.json.optString("maxquality").takeIf { it.isNotEmpty() }?.let { return if (it.all(Char::isDigit)) "${it}p" else it }
        item.json.optJSONObject("quality")?.keys()?.asSequence()?.maxByOrNull { Showy.qualityRank(it) }?.let { return it }
        item.resolution?.let { return it }
        return qualities[item.url] ?: ""
    }

    /** For `call` files the quality and subtitles come with the stream link: asked once the focus rests on the row. */
    fun probe(item: Showy.Item) {
        if (item.method != "call" || (quality(item).isNotEmpty() && item.url in probedSubs) || busy) return
        probeJob?.cancel()
        probeJob = scope.launch {
            delay(450)
            val s = runCatching { Showy.stream(item) }.getOrNull() ?: return@launch
            if (s.quality.isNotEmpty()) qualities[item.url] = s.quality
            probedSubs[item.url] = s.subtitles
        }
    }

    // ---------- Playing ----------

    /**
     * Plays [i] in the built-in player ([PlayerActivity]); a series goes on there from episode to episode (see
     * [playOwn]). A file Media3 cannot read at all goes to ViMu.
     */
    fun play(i: Int, launch: (Intent, (Int, Intent?) -> Unit) -> Boolean) {
        val f = files.getOrNull(i) ?: return
        if (busy) return
        pageJob?.cancel()
        pageJob = scope.launch {
            busy = true
            note = ""
            val got = try { Showy.stream(f, Showy.Retry.FULL) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
            busy = false
            if (got == null) { note = "Нет ссылки на видео. Попробуйте другой источник."; return@launch }
            playOwn(i, got.withSubtitles(f), launch)
        }
    }

    /** Alloha leaves the subtitles out of some answers: the ones a probe saw stand in. */
    private fun Showy.Stream.withSubtitles(f: Showy.Item) = if (subtitles.isEmpty()) copy(subtitles = probedSubs[f.url] ?: emptyList()) else this

    /** Where a file starts: a few seconds before where it was left, unless it was finished. */
    private fun startOf(f: Showy.Item): Long {
        val m = mark(f)
        return if (m != null && !m.done && m.positionMs > 10_000) m.positionMs - 5_000 else 0L
    }

    /**
     * Remembers the source and voice and writes the file into «Продолжить» before a player starts: if the launcher is
     * killed during playback, the title is still there. Returns the entry as it was, for when the file did not open.
     */
    private fun beforePlaying(f: Showy.Item): org.json.JSONObject? {
        // A series keeps the voice it played in even when it was the page's default, for the new-episode check.
        val played = if (serial) choice.copy(voice = voices.getOrNull(voice)?.text ?: choice.voice) else choice.copy(voice = f.text).also { choice = it }
        history.saveChoice(title.key, played.copy(source = source?.key ?: ""))
        val before = history.entry(title.key)
        val m = mark(f)
        history.played(title, f.season, f.episode, label(f), m?.positionMs ?: 0, m?.durationMs ?: 0, false)
        onPlayed()
        return before
    }

    /**
     * The built-in player: a series' episodes are switched inside it, each link asked for when the episode starts,
     * each position written here as it goes.
     */
    private fun playOwn(i: Int, first: Showy.Stream, launch: (Intent, (Int, Intent?) -> Unit) -> Boolean) {
        val list = if (serial) files else listOf(files[i])
        val at = if (serial) i else 0
        var before: org.json.JSONObject? = null
        var last = first
        var part: Title? = null
        val items = list.map { f ->
            val ep = episode(f)
            Playback.Item(
                season = seasonOf(f), episode = f.episode,
                name = ep?.name?.trim()?.takeIf { !Tmdb.genericEpisode(it) },
                still = Tmdb.img(ep?.still, "w300"), runtimeMin = ep?.runtime ?: 0,
            )
        }
        Playback.current = Playback(
            key = title.key, title = title.name, tmdbId = title.id, serial = serial, items = items, start = at,
            open = open@{ k ->
                val f = list[k]
                // Cancelled when another episode is picked: that must not read as «Серия не открылась».
                val s = if (k == at && last === first) first
                    else (try { Showy.stream(f, Showy.Retry.FULL) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null })
                        ?.withSubtitles(f) ?: return@open null
                last = s
                val start = startOf(f)
                before = beforePlaying(f)
                Playback.Opened(s.url, s.headers, start, s.subtitles)
            },
            report = { k, pos, dur, ended ->
                val f = list[k]
                history.played(title, f.season, f.episode, label(f), pos, dur, ended)
                marks++
                onPlayed()
            },
            progress = { k ->
                val m = mark(list[k])
                when {
                    m == null -> 0f
                    m.done -> 1f
                    m.durationMs > 0 -> m.positionMs.toFloat() / m.durationMs
                    else -> 0f
                }
            },
            nextPart = { if (serial) null else Tmdb.nextPart(title.id).also { part = it } },
        )
        val ok = launch(PlayerActivity.intent()) { code, data ->
            Playback.current = null
            val k = data?.getIntExtra("item", at) ?: at
            if (code == 4 && data?.getBooleanExtra("collected", true) == false) {
                history.restore(title.key, before)
                note = "Серверы не собрали эту раздачу. Попробуйте ещё раз или другую."
                marks++
                onPlayed()
                return@launch
            }
            // Media3 has no reader for some containers ViMu opens (Blu-ray's M2TS, say): the file goes there, with one subtitle track.
            if (code == 4 && data?.getBooleanExtra("opened", true) == false) {
                history.restore(title.key, before)
                note = "Встроенный плеер не открыл файл, играет ViMu"
                val f = list[k]
                val urls = arrayListOf(last.url)
                val start = startOf(f)
                val b = beforePlaying(f)
                if (!launch(Vimu.intent(urls, listOf(label(f)), start, last.headers)) { c, d -> note = ""; result(listOf(f), urls, Vimu.result(c, d), b) }) {
                    // No ViMu on this TV: nothing was played.
                    history.restore(title.key, b)
                    note = "Встроенный плеер не открывает этот файл. Выберите другой или установите ViMu."
                    marks++
                    onPlayed()
                }
                return@launch
            }
            if (code == 4) note = if (data?.getBooleanExtra("opened", false) == true) "Видео прервалось. Попробуйте ещё раз или другой источник."
                else "Видео не открылось. Попробуйте другой источник или озвучку."
            marks++
            idx = startIndex()
            onPlayed()
            if (data?.getBooleanExtra("part", false) == true) part?.let { onPart(it, Like(source?.key ?: "", list[at], launch)) }
        }
        if (!ok) { Playback.current = null; note = "Плеер не запустился" }
    }

    /**
     * The long-press menu on a file: marks it (or, with [upTo], every file down to it) watched or not, without playing.
     * The focus stays where it is.
     */
    fun setWatched(i: Int, watched: Boolean, upTo: Boolean = false) {
        val f = files.getOrNull(i) ?: return
        val list = if (upTo) files.take(i + 1) else listOf(f)
        history.setWatched(title, list.map { Triple(it.season, it.episode, label(it)) }, watched)
        marks++
        onPlayed()
    }

    /** A linked TV's marks arrived: the progress bars redraw. */
    fun refresh() {
        marks++
    }

    private fun label(f: Showy.Item): String =
        if (serial) listOfNotNull(seasons.getOrNull(season)?.text ?: f.season.takeIf { it > 0 }?.let { "$it сезон" }, episodeName(f.text, f.episode)).joinToString(" · ")
        else title.name

    private fun result(items: List<Showy.Item>, urls: List<String>, r: Vimu.Result, before: org.json.JSONObject?) {
        android.util.Log.i("homescreen", "vimu: ended=${r.ended} failed=${r.failed} pos=${r.positionMs} dur=${r.durationMs} item=${r.url?.let(urls::indexOf)}")
        if (r.failed) note = "Видео не открылось. Попробуйте другой источник или озвучку."
        val at = r.url?.let { u -> urls.indexOf(u).takeIf { it >= 0 } } ?: if (r.ended) items.lastIndex else 0
        for (k in 0 until at) {
            val f = items[k]
            history.played(title, f.season, f.episode, label(f), 0, 0, true)
        }
        val f = items[at]
        // A file ViMu could not open was not watched: «Продолжить» goes back to what it was.
        if (r.failed && at == 0) history.restore(title.key, before)
        else if (!r.failed) history.played(title, f.season, f.episode, label(f), r.positionMs, r.durationMs, r.ended)
        marks++
        idx = startIndex()
        onPlayed()
    }

    companion object {
        const val DEFAULT_SOURCE = "fxapi"

        /** A torrent's file name ("Slow.Horses.S01E05.HDR.Master5.mkv") reads as «5 серия» in «Продолжить». */
        fun episodeName(text: String, episode: Int): String =
            if (episode > 0 && FILE_NAME.containsMatchIn(text)) "$episode серия" else text

        /**
         * Which of the next film's [files] to start after [played]: of torrents the same resolution and the nearest size
         * (it played well), but never one that may be another part; else the same voice, or the first, the best one.
         */
        internal fun alike(files: List<Showy.Item>, played: Showy.Item): Int? {
            val size = played.sizeGb ?: return files.indexOfFirst { it.text == played.text }.takeIf { it >= 0 } ?: files.indices.firstOrNull()
            val sure = files.indices.filter { !files[it].unsure && files[it].sizeGb != null }
            return sure.filter { files[it].resolution == played.resolution }.ifEmpty { sure }
                .minByOrNull { kotlin.math.abs((files[it].sizeGb ?: 0.0) - size) }
        }

        private val FILE_NAME = Regex("\\.(mkv|mp4|avi|m2ts|ts|mov|webm|m4v)$|\\bS\\d{1,2}E\\d{1,3}\\b", RegexOption.IGNORE_CASE)
    }
}
