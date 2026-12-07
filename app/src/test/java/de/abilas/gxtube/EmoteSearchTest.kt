package de.abilas.gxtube

import de.abilas.gxtube.ui.twitch.searchEmotes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmoteSearchTest {

    private val all = listOf("monkaS", "PepeHands", "pepeD", "Sadge", "peepoHappy", "PEPE", "catJAM", "xdpepe").associateWith { "https://x/$it" }

    @Test
    fun exactThenPrefixThenShorterFirst() {
        assertEquals(listOf("PEPE", "pepeD", "PepeHands", "xdpepe"), searchEmotes(all, "pepe").map { it.first })
    }

    @Test
    fun ignoresCaseAndSpacesAndEmpty() {
        assertEquals(listOf("catJAM"), searchEmotes(all, "  CATjam ").map { it.first })
        assertTrue(searchEmotes(all, "   ").isEmpty())
        assertTrue(searchEmotes(all, "gibtsnicht").isEmpty())
    }

    @Test
    fun keepsUrlsAndLimit() {
        assertEquals("https://x/Sadge", searchEmotes(all, "sad").single().second)
        assertEquals(2, searchEmotes(all, "e", limit = 2).size)
    }
}
