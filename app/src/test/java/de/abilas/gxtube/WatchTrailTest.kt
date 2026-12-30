package de.abilas.gxtube

import de.abilas.gxtube.data.VideoItem
import de.abilas.gxtube.player.WatchTrail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** „Zurück“ im Player: zum vorher gesehenen Video, auch ohne Playlist. */
class WatchTrailTest {
    private fun video(id: String) = VideoItem(id = id, title = id)

    @Test
    fun goesBackStepByStep() {
        val t = WatchTrail()
        // A → Vorschlag B → Vorschlag C
        t.push(video("A"))
        t.push(video("B"))
        assertEquals("B", t.back("C")?.video?.id)
        assertEquals("A", t.back("B")?.video?.id)
        assertNull(t.back("A"))
    }

    @Test
    fun branchesAfterGoingBack() {
        val t = WatchTrail()
        t.push(video("A"))
        assertEquals("A", t.back("B")?.video?.id)
        // Wieder bei A, jetzt ein anderer Vorschlag
        t.push(video("A"))
        assertEquals("A", t.back("C")?.video?.id)
        assertNull(t.back("A"))
    }

    @Test
    fun keepsThePlaylist() {
        val t = WatchTrail()
        val list = listOf(video("1"), video("2"), video("3"))
        t.push(list[1], list)
        assertEquals(WatchTrail.Entry(list[1], list), t.back("X"))
    }

    @Test
    fun skipsTheRunningVideo() {
        val t = WatchTrail()
        t.push(video("A"))
        t.push(video("B"))
        // Der PC ist schon selbst zu B zurückgegangen
        assertEquals("A", t.back("B")?.video?.id)
    }

    @Test
    fun forgetsTheOldestAndClears() {
        val t = WatchTrail(max = 2)
        listOf("A", "B", "C").forEach { t.push(video(it)) }
        assertEquals("C", t.back("D")?.video?.id)
        assertEquals("B", t.back("C")?.video?.id)
        assertNull(t.back("B"))
        t.push(video("A"))
        t.clear()
        assertNull(t.back("B"))
    }
}
