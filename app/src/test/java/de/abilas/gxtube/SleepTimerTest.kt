package de.abilas.gxtube

import de.abilas.gxtube.player.SleepTimer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepTimerTest {
    private val now = 1_000_000L

    @Test
    fun countsDownAndWarnsOneMinuteBefore() {
        val t = SleepTimer.minutes(30, now)
        assertTrue(t.active)
        assertEquals("noch 30 Min.", t.label(now))
        assertEquals(29 * 60_000L, t.untilWarning(now))
        // Angebrochene Minuten zählen voll – "noch 0 Min." gibt es nicht
        assertEquals("noch 2 Min.", t.label(now + 28 * 60_000L + 30_000))
        assertEquals("noch 1 Min.", t.label(now + 29 * 60_000L + 59_000))
        assertNull(t.untilWarning(now + 29 * 60_000L))
        assertEquals(0, t.leftMs(now + 40 * 60_000L))
        assertEquals("noch 1 Min.", t.label(now + 40 * 60_000L))
    }

    @Test
    fun endOfVideoAndOff() {
        assertEquals("Ende des Videos", SleepTimer(atEnd = true).label(now))
        assertTrue(SleepTimer(atEnd = true).active)
        assertFalse(SleepTimer().active)
        assertEquals("Aus", SleepTimer().label(now))
        assertNull(SleepTimer().untilWarning(now))
    }
}
