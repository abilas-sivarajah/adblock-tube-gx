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
        Account.parseVideos(JsonParser.`object`().from("""{"contents":[$items]}"""), language).first.map { it.viewCount }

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
        assertEquals(listOf(1_300_000L, 631_469L, 4017L, 1L, 0L), list)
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
        // Lakh und Crore
        assertEquals(230_000L, ViewCounts.parse("2.3\u00A0லட்சம்", "ta"))
        assertEquals(12_000_000L, ViewCounts.parse("1.2 கோடி", "ta"))
        assertEquals(1_300_000_000L, ViewCounts.parse("1.3bn views", "en"))
        assertEquals(0L, ViewCounts.parse("Keine Aufrufe", "de"))
        assertNull(ViewCounts.parse("Mitglieder", "de"))
        assertNull(ViewCounts.parse(null, "de"))
        assertNull(ViewCounts.parse("1,3 M de vues", "fr"))
    }

    private fun parse(items: String, language: String = "de") =
        Account.parseVideos(JsonParser.`object`().from("""{"contents":[$items]}"""), language).first

    /** Kachel mit beliebigen Zeilen unter dem Titel. */
    private fun tile(rows: List<List<String>>, badge: String = "13:15", title: String = "Video") = """
        {"lockupViewModel":{"contentId":"aaaaaaaaaaa","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",
          "contentImage":{"thumbnailViewModel":{"image":{"sources":[{"url":"https://i.ytimg.com/x.jpg","width":720,"height":404}]},
            "overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"$badge"}}]}}]}},
          "metadata":{"lockupMetadataViewModel":{"title":{"content":"$title"},"metadata":{"contentMetadataViewModel":{"metadataRows":[
            ${rows.joinToString(",") { r -> """{"metadataParts":[${r.joinToString(",") { """{"text":{"content":"$it"}}""" }}]}""" }}]}}}}}}
    """

    @Test
    fun uploadDatesInGerman() {
        val list = parse(lockup("aaaaaaaaaaa", "1 Aufruf", "vor 3 Tagen") + "," + lockup("bbbbbbbbbbb", "1 Aufruf", "vor 9 Std. gestreamt"))
        // Mit dem Land zusammen ("de_DE") kannte NewPipe das Datum nicht – es fehlte in allen Listen aus dem Konto
        assertEquals("vor 3 Tagen", Fmt.ago(list[0].uploadedAt, "?"))
        assertEquals("vor 9 Stunden", Fmt.ago(list[1].uploadedAt, "?"))
    }

    @Test
    fun scheduledStreamsAreNoViews() {
        fun check(language: String, vararg row: String) = parse(tile(listOf(listOf("tagesschau"), row.toList()), "Anstehend"), language).single().let {
            assertEquals(language, -1L, it.viewCount)
            assertEquals(language, true, it.isUpcoming)
            assertEquals(language, false, it.isLive)
            it
        }
        // Früher: "8 Aufrufe" bzw. "30.127 Aufrufe"
        assertEquals("Geplant für 30.12.99, 20:00", Fmt.ago(check("de", "8\u00A0warten", "Geplant für: 30.12.99, 20:00").uploadedAt))
        assertEquals("Geplant für 03.01.99, 08:00", Fmt.ago(check("de", "Geplant für: 03.01.99, 08:00").uploadedAt))
        // Auf Englisch steht der Monat vorn
        assertEquals("Geplant für 04.01.99, 20:00", Fmt.ago(check("en", "4 waiting", "Scheduled for 1/4/99, 8:00\u202FPM").uploadedAt))
        assertEquals("Geplant für 04.01.99, 00:30", Fmt.ago(check("en", "Scheduled for 1/4/99, 12:30\u202FAM").uploadedAt))
        assertEquals("Geplant für 30.12.99, 20:00", Fmt.ago(check("tr", "4 kullanıcı bekliyor", "30.12.2099 20:00 tarihi için planlandı").uploadedAt))
        assertEquals("Geplant für 04.01.99, 08:00", Fmt.ago(check("ta", "வெளியிடத் திட்டமிடப்பட்டுள்ளது: 4/1/99, 8:00").uploadedAt))
        assertEquals(true, check("de", "8\u00A0warten").notStarted)
    }

    @Test
    fun officialCardWithOneRow() {
        val v = parse(tile(listOf(listOf("Rammstein Official", "55\u00A0Mio. Aufrufe", "vor 6 Jahren")))).single()
        assertEquals(55_000_000L, v.viewCount)
        assertEquals("vor 6 Jahren", Fmt.ago(v.uploadedAt, v.uploadedText))
    }

    @Test
    fun shortFormWithoutTheWord() {
        // Neue Kurzform unter ähnlichen Videos; Mitglieder-Videos nennen gar keine Aufrufe
        assertEquals(1_300_000L, parse(tile(listOf(listOf("Kanal"), listOf("1,3\u00A0Mio.", "vor 2 Wochen")))).single().viewCount)
        assertEquals(-1L, parse(tile(listOf(listOf("Kanal 7"), listOf("vor 2 Wochen")))).single().viewCount)
    }

    @Test
    fun skipsPrivateVideos() {
        val base = """"thumbnail":{"thumbnails":[{"url":"https://i.ytimg.com/x.jpg","width":320,"height":180}]}"""
        assertEquals(
            listOf("bbbbbbbbbbb"),
            parse(
                """{"playlistVideoRenderer":{"videoId":"aaaaaaaaaaa",$base,"title":{"runs":[{"text":"[Privates Video]"}]}}},
                   {"playlistVideoRenderer":{"videoId":"bbbbbbbbbbb",$base,"title":{"runs":[{"text":"[MV] Lied [4K]"}]},"lengthSeconds":"200",
                     "shortBylineText":{"runs":[{"text":"Kanal"}]}}}""",
            ).map { it.id },
        )
    }
}
