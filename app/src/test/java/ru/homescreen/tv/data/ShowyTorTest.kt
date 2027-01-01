package ru.homescreen.tv.data

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShowyTorTest {
    private val film = Showy.Query(121, false, "Властелин колец: Две крепости", "The Lord of the Rings: The Two Towers", "en", "2002")
    private val tor = "http://showypro.com/lite/pidtor"

    private fun item(url: String, text: String = "") = Showy.Item("play", url, text, 0, 0, false, false, JSONObject())

    @Test
    fun filmIsAskedForAgainByItsRussianTitle() {
        assertEquals(film.copy(originalTitle = film.title), Showy.secondQuery(tor, film))
        assertEquals(film.copy(originalTitle = film.title), Showy.secondQuery("$tor?a=1", film))
    }

    @Test
    fun nothingElseIsAskedForTwice() {
        assertNull(Showy.secondQuery("http://showypro.com/lite/filmix", film))
        assertNull(Showy.secondQuery(tor, film.copy(serial = true)))
        assertNull(Showy.secondQuery(tor, film.copy(originalTitle = film.title)))
        assertNull(Showy.secondQuery(tor, film.copy(title = "")))
    }

    @Test
    fun listsAreJoinedWithoutRepeats() {
        val a = Showy.Page(listOf(item("$tor/s1?tr=x", "a"), item("$tor/s2")), emptyList())
        val b = Showy.Page(listOf(item("$tor/s1?tr=y", "b"), item("$tor/s3")), emptyList())
        val all = (a + b).items
        assertEquals(listOf("$tor/s1?tr=x", "$tor/s2", "$tor/s3"), all.map { it.url })
        assertEquals("a", all[0].text)
    }

    @Test
    fun partOfASeriesIsAskedForByTheSeriesName() {
        val q = film.copy(imdbId = "tt0167261", kinopoiskId = "312")
        assertEquals(film.copy(title = "Властелин колец", originalTitle = "The Lord of the Rings"), Showy.wideQuery(tor, q))
    }

    @Test
    fun seriesNameIsNotAskedForWithoutOne() {
        assertNull(Showy.wideQuery("http://showypro.com/lite/filmix", film))
        assertNull(Showy.wideQuery(tor, film.copy(serial = true)))
        assertNull(Showy.wideQuery(tor, film.copy(year = "")))
        assertNull(Showy.wideQuery(tor, film.copy(title = "Две крепости")))
        assertNull(Showy.wideQuery(tor, film.copy(originalTitle = "The Two Towers")))
        assertNull(Showy.wideQuery(tor, film.copy(title = "Поезд на 3:10", originalTitle = "3:10 to Yuma")))
    }

    @Test
    fun onlyWhatTheSeriesNameAloneFoundIsMarked() {
        val exact = Showy.Page(listOf(item("$tor/s1?tr=x")), emptyList())
        val wide = Showy.Page(listOf(item("$tor/s1?tr=y"), item("$tor/s2"), item("$tor/x").copy(method = "link")), emptyList())
        assertEquals(listOf(false, false), (exact + wide.found(unsure = false)).items.map { it.unsure })
        assertEquals(listOf("$tor/s1?tr=x" to false, "$tor/s2" to true), (exact + wide.found(unsure = true)).items.map { it.url to it.unsure })
    }

    @Test
    fun joinedListIsIncompleteWhenOneOfThemIs() {
        val a = Showy.Page(listOf(item("$tor/s1")), emptyList())
        assertFalse((a + a).incomplete)
        assertTrue((a + a.copy(incomplete = true)).incomplete)
        assertTrue((a.copy(incomplete = true) + a).incomplete)
    }

    @Test
    fun busyServerIsAskedOnceMore() = runBlocking {
        var asked = 0
        assertEquals("ok", Showy.againIfBusy(1) { if (++asked == 1) throw Showy.HttpError(503) else "ok" })
        assertEquals(2, asked)
        asked = 0
        assertEquals(503, codeOf { Showy.againIfBusy(1) { asked++; throw Showy.HttpError(503) } })
        assertEquals(2, asked)
        asked = 0
        assertEquals(404, codeOf { Showy.againIfBusy(1) { asked++; throw Showy.HttpError(404) } })
        assertEquals(1, asked)
    }

    private suspend fun codeOf(ask: suspend () -> Unit): Int? = try {
        ask()
        null
    } catch (e: Showy.HttpError) {
        e.code
    }

    @Test
    fun onlyAnotherFilmOfTheSameYearIsATwin() {
        val matrix = JSONObject("""{"parts":[{"id":603,"release_date":"1999-03-31"},{"id":604,"release_date":"2003-05-15"},{"id":605,"release_date":"2003-11-05"},{"id":9,"release_date":""}]}""")
        assertTrue(Tmdb.sameYearPart(matrix, 604, "2003"))
        assertFalse(Tmdb.sameYearPart(matrix, 603, "1999"))
        assertFalse(Tmdb.sameYearPart(matrix, 603, ""))
        assertFalse(Tmdb.sameYearPart(JSONObject("{}"), 604, "2003"))
    }
}
