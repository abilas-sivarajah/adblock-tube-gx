package de.abilas.gxtube

import androidx.media3.common.Format
import de.abilas.gxtube.player.HlsAudio
import de.abilas.gxtube.player.StreamResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import java.util.Locale

/**
 * Tonspur: Wich die App auf das HLS-Manifest von YouTube aus, wurde aus dem englischen Original mitten im Video die
 * deutsche Synchronfassung – im Menü stand weiter Englisch, und zurückstellen ging nicht.
 */
class AudioTrackTest {

    private fun media(group: Int, lang: String, name: String, id: String, default: String = "NO") =
        """#EXT-X-MEDIA:URI="https://x/$group/$id/index.m3u8",TYPE=AUDIO,GROUP-ID="$group",LANGUAGE="$lang",NAME="$name",""" +
            """YT-EXT-XTAGS="Cg8KBWFjb250",YT-EXT-AUDIO-CONTENT-ID="$id",YT-EXT-ABSOLUTE-LOUDNESS=-14.040,DEFAULT=$default,AUTOSELECT=YES"""

    private val subtitles = """#EXT-X-MEDIA:URI="https://x/s",TYPE=SUBTITLES,GROUP-ID="vtt",LANGUAGE="de",NAME="Deutsch",DEFAULT=NO,AUTOSELECT=YES"""
    private val variant = """#EXT-X-STREAM-INF:BANDWIDTH=398254,CODECS="avc1.4D4015,mp4a.40.2",RESOLUTION=426x240,AUDIO="234",SUBTITLES="vtt""""

    private fun playlist(vararg audio: String) = (listOf("#EXTM3U") + audio + subtitles + variant + "https://x/v").joinToString("\n")

    private fun defaults(playlist: String) = playlist.lines().filter { it.contains("TYPE=AUDIO") && it.contains("DEFAULT=YES") }
        .map { Regex("NAME=\"([^\"]*)\"").find(it)!!.groupValues[1] }

    @Test
    fun originalBecomesTheDefault() {
        val out = HlsAudio.mark(
            playlist(
                media(233, "de", "Deutsch - dubbed", "de.3"), media(233, "en-US", "American English - original", "en-US.4"),
                media(234, "de", "Deutsch - dubbed", "de.3"), media(234, "en-US", "American English - original", "en-US.4"),
            ),
        )
        assertEquals(List(2) { "en-US.4|American English - original" }, defaults(out))
        assertTrue("die anderen Zeilen bleiben", out.contains(subtitles) && out.contains(variant) && out.endsWith("\nhttps://x/v"))
        assertTrue("jede Spur trägt ihre Nummer", out.contains("NAME=\"de.3|Deutsch - dubbed\""))
    }

    @Test
    fun germanMarkedAsDefaultByYouTubeLosesToTheOriginal() {
        val out = HlsAudio.mark(playlist(media(234, "de-DE", "Deutsch - dubbed-auto", "de-DE.10", "YES"), media(234, "en", "English - original", "en.4")))
        assertEquals(listOf("en.4|English - original"), defaults(out))
    }

    @Test
    fun playlistsWithoutTrackNumbersStayUntouched() {
        val single = playlist("""#EXT-X-MEDIA:URI="https://x/a",TYPE=AUDIO,GROUP-ID="234",NAME="Default",DEFAULT=YES,AUTOSELECT=YES""")
        assertEquals(single, HlsAudio.mark(single))
        val media = "#EXTM3U\r\n#EXTINF:5.0,\r\nhttps://x/1.ts\r\n"
        assertEquals(media, HlsAudio.mark(media))
        // Kein Original dabei: YouTubes Vorgabe gilt weiter
        val dubs = HlsAudio.mark(playlist(media(234, "de", "Deutsch - dubbed", "de.3", "YES"), media(234, "fr", "Français - dubbed", "fr.3")))
        assertEquals(listOf("de.3|Deutsch - dubbed"), defaults(dubs))
    }

    @Test
    fun trackIsFoundAgainInThePlayer() {
        val t = HlsAudio.trackOf(Format.Builder().setId("0:234:x").setLabel("en-US.4|American English - original").build())!!
        assertEquals("en-US.4", t.id)
        assertTrue(t.original)
        assertFalse(HlsAudio.Track("de-DE.10", "Deutsch (Deutschland) - dubbed-auto").original)
        assertNull("DASH und Livestreams mit einer Spur", HlsAudio.trackOf(Format.Builder().setLabel("Default").build()))
        assertNull(HlsAudio.trackOf(Format.Builder().build()))
    }

    @Test
    fun menuFromTheManifestLooksLikeTheUsualOne() {
        val options = StreamResolver.manifestAudioTracks(
            listOf(
                HlsAudio.Track("de.3", "Deutsch - dubbed"), HlsAudio.Track("en-US.4", "American English - original"),
                HlsAudio.Track("en-US.4", "American English - original"), HlsAudio.Track("fr.3", "Français - dubbed"),
            ),
        )
        assertEquals(listOf("en-US.4" to "Englisch (Original)", "de.3" to "Deutsch", "fr.3" to "Französisch"), options.map { it.id to it.label })
        assertEquals(listOf(true, false, false), options.map { it.original })
        assertTrue("eine Spur: kein Menü", StreamResolver.manifestAudioTracks(listOf(HlsAudio.Track("en.4", "English - original"))).isEmpty())
    }

    private fun audio(id: String?, name: String?, type: AudioTrackType?) = AudioStream.Builder()
        .setId("140").setContent("https://x/$id", true).setMediaFormat(MediaFormat.M4A).setAverageBitrate(128)
        .setAudioTrackId(id).setAudioTrackName(name).setAudioTrackType(type).setAudioLocale(id?.let { Locale.forLanguageTag(it.substringBefore('.')) })
        .build()

    @Test
    fun originalIsRecognizedWithoutItsMark() {
        val de = audio("de.3", "German", AudioTrackType.DUBBED)
        assertEquals("en.4", StreamResolver.originalAudioId(listOf(de, audio("en.4", "English", AudioTrackType.ORIGINAL))))
        assertEquals("en.4", StreamResolver.originalAudioId(listOf(audio("de.3", "German", null), audio("en.4", "English original", null))))
        assertEquals("en.4", StreamResolver.originalAudioId(listOf(audio("de.3", "German", null), audio("en.4", "English", null))))
        assertEquals("en.0", StreamResolver.originalAudioId(listOf(de, audio("en.0", "English", null))))
        assertNull("nicht raten", StreamResolver.originalAudioId(listOf(de, audio("fr.3", "French", AudioTrackType.DUBBED))))
        assertNull("nur eine Spur", StreamResolver.originalAudioId(listOf(audio(null, null, null))))
    }
}
