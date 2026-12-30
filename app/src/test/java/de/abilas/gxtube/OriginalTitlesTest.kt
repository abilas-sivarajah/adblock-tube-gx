package de.abilas.gxtube

import de.abilas.gxtube.data.OriginalTitles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Originaltitel aus YouTubes oEmbed-Auskunft – ohne Netz (mit Netz: OnlineSmokeTest). */
class OriginalTitlesTest {
    @Test
    fun readsTheTitle() {
        assertEquals(
            "Ich wurde ANGEGRIFFEN...💀 (kein Clickbait)",
            OriginalTitles.parse("""{"title":"Ich wurde ANGEGRIFFEN...💀 (kein Clickbait)","author_name":"marcant","type":"video"}"""),
        )
        assertEquals("A & B \"C\"", OriginalTitles.parse("""{"title":" A \u0026 B \u0022C\u0022 "}"""))
    }

    @Test
    fun keepsTheListTitleWithoutOne() {
        // Manche Livestreams: Auskunft ohne Titel
        assertNull(OriginalTitles.parse("""{"type":"video","version":"1.0","provider_name":"YouTube"}"""))
        assertNull(OriginalTitles.parse("""{"title":""}"""))
        assertNull(OriginalTitles.parse("""{"title":null}"""))
    }
}
