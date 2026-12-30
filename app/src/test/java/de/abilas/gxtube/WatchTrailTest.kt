package de.abilas.gxtube

import de.abilas.gxtube.player.extendQueue
import de.abilas.gxtube.data.VideoItem
import de.abilas.gxtube.player.WatchTrail
import de.abilas.gxtube.player.pickRelated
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

    @Test
    fun pcWentBackByItself() {
        val t = WatchTrail()
        t.push(video("A"))
        t.push(video("B"))
        // Am PC „Zurück“: B läuft wieder – sonst käme danach von A aus wieder B
        t.arrived("B")
        assertEquals("A", t.back("B")?.video?.id)
        t.push(video("A"))
        t.arrived("X")
        assertEquals(true, t.contains("A"))
        assertEquals(false, t.contains("B"))
    }

    @Test
    fun nextSuggestion() {
        val a = video("A")
        val live = VideoItem(id = "L", title = "Live", isLive = true)
        val planned = VideoItem(id = "P", title = "Premiere", isUpcoming = true)
        val short = VideoItem(id = "S", title = "Short", isShort = true)
        val b = video("B")
        val list = listOf(live, planned, a, short, b)
        // A lief gerade: nicht zwischen zwei Videos hin und her springen
        assertEquals("B", pickRelated(list, true, emptySet()) { it == "A" }?.id)
        // Geplante Streams ließen sich nicht abspielen, „Kein Interesse“ gilt auch hier
        assertEquals("A", pickRelated(list, true, emptySet()) { false }?.id)
        assertEquals("B", pickRelated(list, true, setOf("A")) { false }?.id)
        // Alles schon gesehen: lieber etwas Bekanntes als gar nichts
        assertEquals("A", pickRelated(list, false, emptySet()) { true }?.id)
        assertNull(pickRelated(listOf(live, planned), true, emptySet()) { false })
    }

    @Test
    fun longPlaylists() {
        val first = (1..3).map { video("$it") }
        val more = listOf(video("3"), video("4"), video("5"))
        // „Alle abspielen“ hörte nach der ersten Seite auf
        assertEquals(listOf("1", "2", "3", "4", "5"), extendQueue(first, 0, more, shuffle = false).map { it.id })
        // Zufallsmix: das laufende bleibt an seiner Stelle, danach alles gemischt – nichts doppelt, nichts weg
        val mixed = extendQueue(first, 1, more, shuffle = true).map { it.id }
        assertEquals(listOf("1", "2"), mixed.take(2))
        assertEquals(setOf("3", "4", "5"), mixed.drop(2).toSet())
        assertEquals(5, mixed.size)
        // Nichts Neues: dieselbe Liste
        assertEquals(true, extendQueue(first, 0, first, shuffle = true) === first)
    }
}
