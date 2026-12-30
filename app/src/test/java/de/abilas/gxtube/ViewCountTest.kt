package de.abilas.gxtube

import com.grack.nanojson.JsonParser
import de.abilas.gxtube.data.Account
import de.abilas.gxtube.data.ViewCounts
import de.abilas.gxtube.util.Fmt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Aufrufzahlen aus Listen mit Google-Konto – die kommen in der eingestellten Sprache, nicht auf Englisch. */
class ViewCountTest {
    /** Kachel der Startseite, gekürzt. */
    private fun lockup(id: String, views: String, date: String = "vor 3 Tagen") = """
        {"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"$id","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",
          "contentImage":{"thumbnailViewModel":{"image":{"sources":[{"url":"https://i.ytimg.com/vi/$id/hq720.jpg","width":720,"height":404}]},
            "overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"13:15"}}]}}]}},
          "metadata":{"lockupMetadataViewModel":{"title":{"content":"Video $id"},
            "metadata":{"contentMetadataViewModel":{"metadataRows":[
              {"metadataParts":[{"text":{"content":"Scammer Payback"}}]},
              {"metadataParts":[{"text":{"content":"$views"}},{"text":{"content":"$date"}}]}]}}}}}}}}
    """

    private fun views(items: String, language: String = "de") =
        Account.parseVideos(JsonParser.`object`().from("""{"contents":[$items]}"""), language, "DE").first.map { it.viewCount }

    @Test
    fun homeFeedInGerman() {
        val list = views(
            listOf(
                lockup("aaaaaaaaaaa", "1,3\u00A0Mio. Aufrufe"),
                lockup("bbbbbbbbbbb", "631.469 Aufrufe"),
                lockup("ccccccccccc", "4017 Aufrufe", "vor 14 Minuten gestreamt"),
                lockup("ddddddddddd", "1 Aufruf"),
                lockup("eeeeeeeeeee", "Keine Aufrufe"),
            ).joinToString(","),
        )
        assertEquals(listOf(1_300_000L, 631_469L, 4017L, 1L, -1L), list)
        assertEquals("1,3 Mio. Aufrufe", Fmt.views(list[0]))
    }

    @Test
    fun playlistsAndOlderRenderers() {
        val base = """"title":{"runs":[{"text":"Titel"}]},"lengthSeconds":"795","shortBylineText":{"runs":[{"text":"Kanal"}]},
            "thumbnail":{"thumbnails":[{"url":"https://i.ytimg.com/x.jpg","width":320,"height":180}]}"""
        val list = views(
            """{"playlistVideoRenderer":{"videoId":"aaaaaaaaaaa",$base,"videoInfo":{"runs":[{"text":"2,5 Mrd. Aufrufe"},{"text":" • "},{"text":"vor 16 Jahren"}]}}},
               {"videoRenderer":{"videoId":"bbbbbbbbbbb",$base,"viewCountText":{"simpleText":"1.234.567 Aufrufe"},"shortViewCountText":{"simpleText":"1,2 Mio. Aufrufe"}}},
               {"videoRenderer":{"videoId":"ccccccccccc",$base,"shortViewCountText":{"simpleText":"1,2 Mio. Aufrufe"}}},
               {"videoRenderer":{"videoId":"ddddddddddd",$base}}""",
        )
        assertEquals(listOf(2_500_000_000L, 1_234_567L, 1_200_000L, -1L), list)
    }

    @Test
    fun everyLanguageOfTheSettings() {
        assertEquals(23_000_000L, ViewCounts.parse("23 Mio. Aufrufe", "de"))
        assertEquals(1_300_000L, ViewCounts.parse("1.3M views", "en"))
        assertEquals(631_469L, ViewCounts.parse("631,469 views", "en"))
        // "B" (bin) ist auf Türkisch Tausend, nicht "billion"
        assertEquals(12_000L, ViewCounts.parse("12 B görüntüleme", "tr"))
        assertEquals(1_300_000L, ViewCounts.parse("1,3 Mn görüntüleme", "tr"))
        assertEquals(1_300_000L, ViewCounts.parse("1.3மி பார்வைகள்", "ta"))
        assertEquals(4017L, ViewCounts.parse("4,017 பார்வைகள்", "ta"))
        assertNull(ViewCounts.parse("Keine Aufrufe", "de"))
        assertNull(ViewCounts.parse(null, "de"))
        assertNull(ViewCounts.parse("1,3 M de vues", "fr"))
    }
}
