package ru.homescreen.tv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.homescreen.tv.data.Showy
import ru.homescreen.tv.data.Tmdb

class NextPartTest {
    /** TMDB gives the parts in no particular order; the last two are announced, one without a date. */
    private val series = JSONObject(
        """{"parts":[{"id":3,"title":"Третья","release_date":"2003-12-01"},{"id":1,"title":"Первая","release_date":"2001-12-18","media_type":"movie"},
        {"id":2,"title":"Вторая","release_date":"2002-12-18"},{"id":5,"title":"Пятая","release_date":""},{"id":4,"title":"Четвёртая","release_date":"2027-12-17"}]}""",
    )

    @Test
    fun nextPartIsTheNextOneOut() {
        assertEquals("Вторая", Tmdb.nextPart(series, 1, "2027-01-02")?.name)
        assertEquals("movie_3", Tmdb.nextPart(series, 2, "2027-01-02")?.key)
        assertEquals("2003", Tmdb.nextPart(series, 2, "2027-01-02")?.year)
    }

    @Test
    fun partsNotOutYetAreNotOffered() {
        assertNull(Tmdb.nextPart(series, 3, "2027-01-02"))
        assertEquals("Четвёртая", Tmdb.nextPart(series, 3, "2027-12-17")?.name)
        assertNull(Tmdb.nextPart(series, 99, "2027-01-02"))
        assertNull(Tmdb.nextPart(JSONObject("{}"), 1, "2027-01-02"))
    }

    private fun voice(text: String) = Showy.Item("play", text, text, 0, 0, false, false, JSONObject())
    private fun torrent(facts: String, unsure: Boolean = false) =
        Showy.Item("play", facts, facts, 0, 0, false, false, JSONObject().put("voice_name", facts), unsure)

    @Test
    fun sameVoiceStartsElseTheBestFile() {
        val files = listOf(voice("Оригинал"), voice("Дублированный"))
        assertEquals(1, WatchSession.alike(files, voice("Дублированный")))
        assertEquals(0, WatchSession.alike(files, voice("LostFilm")))
        assertNull(WatchSession.alike(emptyList(), voice("LostFilm")))
    }

    @Test
    fun torrentOfTheSameKindStarts() {
        val files = listOf(torrent("2160p / 107.84 GB / HDR10"), torrent("2160p / 62 GB / HDR10"), torrent("1080p / 57 GB"), torrent("2160p / 58 GB", unsure = true))
        assertEquals(1, WatchSession.alike(files, torrent("2160p / 58 GB / HDR10")))
        assertEquals(2, WatchSession.alike(files, torrent("1080p / 12 GB")))
        assertEquals(2, WatchSession.alike(files, torrent("720p / 4 GB")))
        assertNull(WatchSession.alike(files.takeLast(1), torrent("2160p / 58 GB")))
    }
}
