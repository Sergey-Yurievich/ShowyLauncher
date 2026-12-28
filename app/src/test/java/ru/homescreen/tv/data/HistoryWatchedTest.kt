package ru.homescreen.tv.data

import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HistoryWatchedTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun history(dir: File = tmp.root) = History(object : ContextWrapper(null) {
        override fun getFilesDir() = dir
    })

    private fun movie(id: Int) = Title(id, Media.MOVIE, "Film $id", "2020", 7.0, "", null, null, emptyList())

    private fun tick() = Thread.sleep(3)

    @Test fun keepsFinishedAndRemovedTitlesLatestFirst() {
        val h = history()
        h.played(movie(1), 0, 0, "", 100, 1000, false); tick()
        h.played(movie(2), 0, 0, "", 1000, 1000, true); tick()
        h.played(movie(3), 0, 0, "", 100, 1000, false); tick()
        h.remove(movie(1).key)
        assertEquals(listOf(3), h.entries().map { it.title.id })
        assertEquals(listOf(3, 2, 1), h.watched().map { it.id })
        assertEquals(listOf(3, 2), h.watched(2).map { it.id })
    }

    @Test fun firstStartThatFailedIsNotShown() {
        val h = history()
        h.played(movie(1), 0, 0, "", 0, 0, false)
        assertEquals(listOf(1), h.watched().map { it.id })
        tick()
        h.restore(movie(1).key, null)
        assertEquals(emptyList<Int>(), h.watched().map { it.id })
        tick()
        h.played(movie(1), 0, 0, "", 50, 1000, false)
        assertEquals(listOf(1), h.watched().map { it.id })
    }

    @Test fun linkedTvsTitlesJoin() {
        val a = history(tmp.newFolder("a"))
        val b = history(tmp.newFolder("b"))
        a.played(movie(1), 0, 0, "", 1000, 1000, true); tick()
        b.played(movie(2), 0, 0, "", 10, 1000, false)
        a.merge(b.export())
        assertEquals(listOf(2, 1), a.watched().map { it.id })
    }
}
