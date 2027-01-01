package ru.homescreen.tv

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.homescreen.tv.data.Media
import ru.homescreen.tv.data.Segments
import ru.homescreen.tv.data.Title

class PlayerControlsTest {
    private class FakeHost : PlayerControls.Host {
        override var position = 600_000L
        override var duration = 2_400_000L
        override val buffered get() = position
        override val loadedTo: Long? = null
        override val speed = 0L
        override val collecting = false
        var on = true
        override val playing get() = on
        val seeks = ArrayList<Long>()
        val episodes = ArrayList<Int>()
        var parts = 0
        var exited = false
        override fun seekTo(ms: Long) { seeks += ms; position = ms }
        override fun setPlaying(on: Boolean) { this.on = on }
        override fun chooseAudio(i: Int) {}
        override fun chooseText(line: Int, key: String) {}
        override fun playEpisode(i: Int) { episodes += i }
        override fun playPart() { parts++ }
        override fun exit() { exited = true }
    }

    private fun session(host: FakeHost) = PlayerControls(
        host,
        Playback(
            "tv_1", "Сериал", 1, true, List(3) { Playback.Item(1, it + 1, null, null, 40) }, 0,
            open = { null }, report = { _, _, _, _ -> }, progress = { 0f },
        ),
    ).also { it.tick(1) }

    private fun film(host: FakeHost, part: Title?) = PlayerControls(
        host,
        Playback(
            "movie_120", "Фильм", 120, false, listOf(Playback.Item(0, 0, null, null, 0)), 0,
            open = { null }, report = { _, _, _, _ -> }, progress = { 0f },
        ),
    ).also { it.part = part; it.tick(1) }

    private val part = Title(121, Media.MOVIE, "Две крепости", "2002", 0.0, "", null, null, emptyList())

    /** Right held down for [ms], with the key repeats a remote sends; what each of them moved the target by, seconds. */
    private fun hold(c: PlayerControls, ms: Long): List<Long> {
        val steps = ArrayList<Long>()
        var at = c.position
        fun press(repeat: Int, now: Long) {
            c.key(KeyEvent.KEYCODE_DPAD_RIGHT, repeat, now)
            c.seekTarget?.let { if (it != at) steps += (it - at) / 1000; at = it }
        }
        press(0, 1_000)
        var repeat = 1
        for (t in 400L..ms step 50) press(repeat++, 1_000 + t)
        return steps
    }

    @Test
    fun heldSeekGrowsFromTenSecondsToFifteenMinutes() {
        val h = FakeHost().apply { position = 0; duration = 100 * 3600_000L }
        val steps = hold(session(h), 12_000)
        assertEquals(listOf(10L, 30L, 60L, 120L, 300L, 600L, 900L), steps.distinct())
        assertEquals(listOf(10L, 10L, 10L, 10L, 30L), steps.take(5))
        assertEquals(steps.sorted(), steps)
    }

    @Test
    fun nextPressStartsFromTenSecondsAgain() {
        val h = FakeHost().apply { position = 0; duration = 100 * 3600_000L }
        val c = session(h)
        hold(c, 6_000)
        val at = c.seekTarget!!
        c.key(KeyEvent.KEYCODE_DPAD_LEFT, 0, 7_100)
        assertEquals(at - 10_000, c.seekTarget)
    }

    @Test
    fun heldSeekStopsAtTheEnd() {
        val h = FakeHost()
        val c = session(h)
        hold(c, 12_000)
        assertEquals(h.duration - 3_000, c.seekTarget)
    }

    @Test
    fun filmOffersItsNextPartAndWaits() {
        val h = FakeHost().apply { duration = 7_200_000; position = 7_200_000 - 121_000 }
        val c = film(h, part)
        assertFalse(c.nextShown)
        h.position = 7_200_000 - 119_000
        var now = 1_000L
        repeat(100) { now += 250; c.tick(now) }
        assertTrue(c.nextShown)
        assertEquals(0, h.parts)
        assertTrue(h.position >= c.watchedAt)
        c.key(KeyEvent.KEYCODE_DPAD_CENTER, 0, now + 10)
        assertEquals(1, h.parts)
        assertTrue(h.episodes.isEmpty())
    }

    @Test
    fun filmOffersItsNextPartAtTheCredits() {
        val h = FakeHost().apply { duration = 7_200_000; position = 6_700_000 }
        val c = film(h, part)
        c.segments = Segments.Marks(null, null, 6_690_000)
        c.tick(1_000)
        assertTrue(c.nextShown)
        c.key(KeyEvent.KEYCODE_BACK, 0, 1_100)
        c.tick(1_300)
        assertFalse(c.nextShown)
        assertFalse(h.exited)
    }

    @Test
    fun nextPartStaysOnOfferAfterTheEnd() {
        val h = FakeHost().apply { duration = 7_200_000; position = 7_199_000 }
        val c = film(h, part)
        c.key(KeyEvent.KEYCODE_DPAD_UP, 0, 1_000)
        h.position = h.duration
        h.on = false
        assertTrue(c.offerAtEnd())
        c.tick(1_200)
        assertTrue(c.nextShown)
        assertEquals(PlayerControls.Mode.NONE, c.mode)
        c.key(KeyEvent.KEYCODE_BACK, 0, 1_300)
        assertTrue(h.exited)
    }

    @Test
    fun nothingIsOfferedAfterTheEndWhenTurnedDownOrAbsent() {
        val h = FakeHost().apply { duration = 7_200_000; position = 7_190_000 }
        val c = film(h, part)
        c.key(KeyEvent.KEYCODE_BACK, 0, 1_000)
        assertFalse(h.exited)
        assertFalse(c.offerAtEnd())
        assertFalse(film(h, null).offerAtEnd())
    }

    @Test
    fun filmWithoutANextPartOffersNothing() {
        val h = FakeHost().apply { duration = 7_200_000; position = 7_190_000 }
        val c = film(h, null)
        c.tick(1_000)
        assertFalse(c.nextShown)
        assertFalse(PlayerControls.Button.NEXT in c.buttons)
        c.part = part
        assertTrue(PlayerControls.Button.NEXT in c.buttons)
    }

    @Test
    fun rightSeeksByTenSecondsOnceThePressesStop() {
        val h = FakeHost()
        val c = session(h)
        c.key(KeyEvent.KEYCODE_DPAD_RIGHT, 0, 1_000)
        c.key(KeyEvent.KEYCODE_DPAD_RIGHT, 0, 1_300)
        c.key(KeyEvent.KEYCODE_DPAD_RIGHT, 0, 1_600)
        assertEquals(PlayerControls.Mode.SEEK, c.mode)
        assertEquals(630_000L, c.seekTarget)
        c.tick(2_000)
        assertTrue(h.seeks.isEmpty())
        c.tick(2_500)
        assertEquals(listOf(630_000L), h.seeks)
        assertNull(c.seekTarget)
    }

    @Test
    fun introButtonSkipsToItsEnd() {
        val h = FakeHost().apply { position = 65_000 }
        val c = session(h)
        c.segments = Segments.Marks(60_000L..120_000L, null, null)
        c.tick(1_000)
        assertEquals(PlayerControls.Kind.INTRO, c.skip?.kind)
        c.key(KeyEvent.KEYCODE_DPAD_CENTER, 0, 1_100)
        assertEquals(listOf(120_000L), h.seeks)
        assertEquals(PlayerControls.Mode.NONE, c.mode)
    }

    @Test
    fun nextEpisodeStartsWhenTheCountdownEnds() {
        val h = FakeHost().apply { position = 2_380_000 }
        val c = session(h)
        var now = 1_000L
        c.tick(now)
        assertTrue(c.nextShown)
        repeat(41) { now += 250; c.tick(now) }
        assertEquals(listOf(1), h.episodes)
    }

    @Test
    fun okPausesAndBackLeaves() {
        val h = FakeHost()
        val c = session(h)
        c.key(KeyEvent.KEYCODE_DPAD_CENTER, 0, 1_000)
        assertEquals(PlayerControls.Mode.PANEL, c.mode)
        assertEquals(false, h.on)
        c.key(KeyEvent.KEYCODE_BACK, 0, 1_100)
        assertEquals(PlayerControls.Mode.NONE, c.mode)
        c.key(KeyEvent.KEYCODE_BACK, 0, 1_200)
        assertTrue(h.exited)
    }
}
