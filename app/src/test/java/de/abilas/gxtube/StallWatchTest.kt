package de.abilas.gxtube

import de.abilas.gxtube.twitch.StallWatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Wächter über Twitch-Livestreams: Hänger erkennen und den Stream neu laden. */
class StallWatchTest {
    private val watch = StallWatch().apply { restart(0) }

    /** Von [from] bis [until] (s) alle halbe Sekunde nachsehen; was dabei herauskam, mit Zeitpunkt */
    private fun run(from: Double, until: Double, waiting: Boolean, at: (Double) -> Long, buffered: (Double) -> Long): List<Pair<Double, StallWatch.Result>> =
        generateSequence(from) { it + 0.5 }.takeWhile { it < until }
            .mapNotNull { t -> watch.check((t * 1000).toLong(), waiting, at(t), buffered(t))?.let { t to it } }.toList()

    private val playing: (Double) -> Long = { (it * 1000).toLong() }

    @Test
    fun nothingWhilePlaying() {
        assertEquals(emptyList<Any>(), run(0.0, 60.0, false, playing) { playing(it) + 4000 })
    }

    @Test
    fun shortStallIsOnlyLogged() {
        run(0.0, 10.0, false, playing) { 14_000 }
        val r = run(10.0, 16.0, true, { 10_000 }) { 14_000 }
        assertEquals(listOf(StallWatch.Result.Stalled), r.map { it.second })
        assertEquals(StallWatch.Result.Resumed(6500), watch.check(16_000, false, 10_100, 20_000))
        assertNull(watch.check(16_500, false, 10_600, 20_000))
    }

    @Test
    fun reloadsWhenNothingHelpsAndNotTooOften() {
        run(0.0, 10.0, false, playing) { 14_000 }
        val r = run(10.0, 100.0, true, { 10_000 }) { 14_000 }.filter { it.second is StallWatch.Result.Reload }.map { it.first }
        assertEquals("nach 10 s, dann erst wieder nach 20, 40 …", listOf(19.5, 39.5, 79.5), r)
    }

    @Test
    fun slowConnectionGetsMoreTime() {
        run(0.0, 10.0, false, playing) { 10_000 }
        // es kommt noch etwas an, aber zu wenig zum Weiterspielen
        val r = run(10.0, 40.0, true, { 10_000 }) { 10_000 + ((it - 10) * 50).toLong() }.filter { it.second is StallWatch.Result.Reload }
        assertEquals(29.5, r.first().first, 0.01)
    }

    @Test
    fun aNewStreamStartsFromZero() {
        run(0.0, 10.0, true, { 0 }) { 0 }
        watch.restart(10_000)
        assertNull(watch.check(10_500, true, 0, 0))
        assertEquals(listOf(StallWatch.Result.Stalled), run(11.0, 15.5, true, { 0 }) { 0 }.map { it.second })
    }
}
