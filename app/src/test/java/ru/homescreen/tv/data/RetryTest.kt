package ru.homescreen.tv.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import ru.homescreen.tv.data.Showy.HttpError
import ru.homescreen.tv.data.Showy.Retry
import java.io.IOException
import java.net.SocketTimeoutException

class RetryTest {
    /** The pauses made before giving up on a request that always fails with [e]; the error must come out as it was. */
    private fun pauses(retry: Retry, e: Exception): List<Long> = runBlocking {
        val made = ArrayList<Long>()
        var asked = 0
        try {
            Showy.again(retry, { made += it }) { asked++; throw e }
        } catch (out: Exception) {
            assertSame(e, out)
        }
        assertEquals(made.size + 1, asked)
        made
    }

    @Test
    fun droppedConnectionsAndServerErrorsAreAskedFourTimesMore() {
        val all = listOf(500L, 1100L, 2000L, 3200L)
        assertEquals(all, pauses(Retry.FULL, IOException("reset")))
        assertEquals(all, pauses(Retry.FULL, HttpError(500)))
        assertEquals(all, pauses(Retry.FULL, HttpError(502)))
    }

    @Test
    fun busyServerAndTimeoutsAreAskedOnceMore() {
        assertEquals(listOf(2000L), pauses(Retry.FULL, HttpError(503)))
        assertEquals(listOf(500L), pauses(Retry.FULL, SocketTimeoutException()))
        assertEquals(listOf(500L), pauses(Retry.FULL, HttpError(504)))
    }

    @Test
    fun refusalsAndRememberedErrorsAreFinal() {
        for (code in listOf(401, 403, 404, 429)) assertEquals(emptyList<Long>(), pauses(Retry.FULL, HttpError(code)))
        assertEquals(emptyList<Long>(), pauses(Retry.FULL, HttpError(503, cached = true)))
        assertEquals(emptyList<Long>(), pauses(Retry.FULL, HttpError(500, cached = true)))
        assertEquals(emptyList<Long>(), pauses(Retry.FULL, CancellationException()))
    }

    @Test
    fun sourcePickedForTheViewerIsNotWaitedForTwice() {
        assertEquals(emptyList<Long>(), pauses(Retry.ONCE, SocketTimeoutException()))
        assertEquals(listOf(2000L), pauses(Retry.ONCE, HttpError(503)))
        assertEquals(listOf(500L), pauses(Retry.ONCE, HttpError(500)))
        assertEquals(listOf(500L), pauses(Retry.ONCE, IOException("reset")))
    }

    @Test
    fun checksInTheBackgroundAreNotRepeated() {
        for (e in listOf(HttpError(503), HttpError(500), IOException("reset"), SocketTimeoutException())) assertEquals(emptyList<Long>(), pauses(Retry.NO, e))
    }

    @Test
    fun answerAfterARepeatIsTheAnswer() = runBlocking {
        var asked = 0
        assertEquals("ok", Showy.again(Retry.FULL, {}) { if (++asked < 3) throw HttpError(500) else "ok" })
        assertEquals(3, asked)
    }
}
