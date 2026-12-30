package de.abilas.gxtube

import de.abilas.gxtube.data.HistoryEntry
import de.abilas.gxtube.data.VideoItem
import de.abilas.gxtube.ui.screens.matching
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryListTest {
    private fun video(id: String, title: String, channel: String) =
        VideoItem(id = id, title = title, channelName = channel)

    private val list = listOf(
        video("aaaaaaaaaaa", "Käsekuchen backen", "Omas Küche"),
        video("bbbbbbbbbbb", "Fahrrad reparieren", "Werkstatt"),
        video("ccccccccccc", "Kuchen ohne Backen", "Werkstatt"),
    )

    @Test
    fun searchNeedsAllWordsInTitleOrChannel() {
        assertEquals(list, list.matching("  "))
        assertEquals(listOf(list[0], list[2]), list.matching("BACKEN"))
        assertEquals(listOf(list[2]), list.matching("werkstatt  kuchen"))
        assertEquals(emptyList<VideoItem>(), list.matching("gitarre"))
    }

    @Test
    fun finishedFromNinetyPercent() {
        assertFalse(HistoryEntry(list[0], 0).finished) // Dauer unbekannt
        assertFalse(HistoryEntry(list[0], 0, positionMs = 89_000, durationMs = 100_000).finished)
        assertTrue(HistoryEntry(list[0], 0, positionMs = 90_000, durationMs = 100_000).finished)
    }

    @Test
    fun searchFindsTheTitleShown() {
        // Gemerkt wurde die englische Übersetzung, angezeigt wird das Original
        val translated = listOf(video("ddddddddddd", "I was ATTACKED", "Kanal"))
        val titles = mapOf("ddddddddddd" to "Ich wurde ANGEGRIFFEN", "eeeeeeeeeee" to null)
        assertEquals(translated, translated.matching("angegriffen", titles))
        assertEquals(translated, translated.matching("attacked", titles))
        assertEquals(emptyList<VideoItem>(), translated.matching("null", titles))
    }
}
