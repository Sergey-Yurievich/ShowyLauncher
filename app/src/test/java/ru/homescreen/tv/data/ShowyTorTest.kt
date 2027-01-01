package ru.homescreen.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
