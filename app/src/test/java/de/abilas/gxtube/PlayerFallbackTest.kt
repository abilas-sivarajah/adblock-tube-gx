package de.abilas.gxtube

import com.grack.nanojson.JsonParser
import de.abilas.gxtube.data.PlayerFallback
import de.abilas.gxtube.data.YouTubeRepo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException

/** Ausweg bei der Bot-Sperre: wann er greift, wie die Anfrage an den Ausweich-Client aussieht, welcher User-Agent. */
class PlayerFallbackTest {

    /** So schickt NewPipe die Player-Anfrage des visionOS-Clients (gekürzt). */
    private val visionOsBody = """
        {"context":{"client":{"clientName":"VISIONOS","clientVersion":"1.04","hl":"de","gl":"DE",
        "visitorData":"CgtWaXNpdG9yRGF0YQ%3D%3D","platform":"MOBILE"},"request":{"useSsl":true}},
        "videoId":"dQw4w9WgXcQ","cpn":"abcdefghijklmnop","contentCheckOk":true,"racyCheckOk":true}
    """.trimIndent()

    private val botBlocked = """
        {"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Sign in to confirm you’re not a bot"},
        "videoDetails":{"videoId":"dQw4w9WgXcQ"}}
    """.trimIndent()

    private fun playable(videoId: String) = """
        {"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"$videoId"},
        "streamingData":{"adaptiveFormats":[{"itag":251,"signatureCipher":"s=abc&sp=sig&url=https%3A%2F%2Fexample"}]}}
    """.trimIndent()

    @Test
    fun recognizesVisionOsPlayerRequests() {
        val url = "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false&t=abc&id=dQw4w9WgXcQ"
        assertTrue(PlayerFallback.isVisionOsPlayerRequest(url, visionOsBody.toByteArray()))
        // Der Ausweg selbst darf nicht wieder ausweichen
        val fallback = PlayerFallback.body(PlayerFallback.IOS_PRODUCER, JsonParser.`object`().from(visionOsBody))
        assertFalse(PlayerFallback.isVisionOsPlayerRequest(url, fallback.toByteArray()))
        // Andere Anfragen des visionOS-Clients (Besucher-ID) auch nicht
        assertFalse(PlayerFallback.isVisionOsPlayerRequest("https://www.youtube.com/youtubei/v1/visitor_id", visionOsBody.toByteArray()))
        assertFalse(PlayerFallback.isVisionOsPlayerRequest(url, null))
    }

    @Test
    fun loginRequiredInAnyLanguage() {
        assertTrue(PlayerFallback.isLoginRequired(botBlocked))
        assertTrue(PlayerFallback.isLoginRequired(botBlocked.replace("Sign in to confirm you’re not a bot", "Melde dich an, um zu bestätigen, dass du kein Bot bist")))
        assertFalse(PlayerFallback.isLoginRequired(playable("dQw4w9WgXcQ")))
        assertFalse(PlayerFallback.isLoginRequired("""{"playabilityStatus":{"status":"UNPLAYABLE","reason":"Nicht in deinem Land"}}"""))
        assertFalse(PlayerFallback.isLoginRequired("<html>kein JSON</html>"))
    }

    @Test
    fun onlyPlayableAnswersOfTheSameVideoCount() {
        assertTrue(PlayerFallback.isPlayable(playable("dQw4w9WgXcQ"), "dQw4w9WgXcQ"))
        // YouTube schiebt manchmal ein anderes Video unter ("nicht verfügbar in dieser App")
        assertFalse(PlayerFallback.isPlayable(playable("aqz-KE-bpKQ"), "dQw4w9WgXcQ"))
        assertFalse(PlayerFallback.isPlayable(botBlocked, "dQw4w9WgXcQ"))
        assertFalse(PlayerFallback.isPlayable("""{"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"dQw4w9WgXcQ"}}""", "dQw4w9WgXcQ"))
        assertFalse(PlayerFallback.isPlayable("Fehler", "dQw4w9WgXcQ"))
    }

    @Test
    fun fallbackRequestKeepsLanguageVisitorAndCpn() {
        val body = JsonParser.`object`().from(PlayerFallback.body(PlayerFallback.IOS_PRODUCER, JsonParser.`object`().from(visionOsBody)))
        val client = body.getObject("context").getObject("client")
        assertEquals("IOS_PRODUCER", client.getString("clientName"))
        assertEquals("iPhone16,2", client.getString("deviceModel"))
        assertEquals("de", client.getString("hl"))
        assertEquals("DE", client.getString("gl"))
        assertEquals("CgtWaXNpdG9yRGF0YQ%3D%3D", client.getString("visitorData"))
        assertEquals("dQw4w9WgXcQ", body.getString("videoId"))
        assertEquals("abcdefghijklmnop", body.getString("cpn"))
        assertTrue(body.getBoolean("contentCheckOk"))
    }

    @Test
    fun streamsOfTheFallbackGetItsUserAgent() {
        val url = "https://rr4---sn-4g5e6nzz.googlevideo.com/videoplayback?expire=1&itag=137&source=youtube&c=IOS_PRODUCER&cver=0.147.945&mime=video%2Fmp4"
        assertEquals(PlayerFallback.IOS_PRODUCER.userAgent, PlayerFallback.userAgentFor(url))
        assertEquals(PlayerFallback.IOS_PRODUCER.userAgent, PlayerFallback.userAgentFor("https://x.googlevideo.com/videoplayback?itag=140&c=IOS_PRODUCER"))
        assertNull(PlayerFallback.userAgentFor(url.replace("c=IOS_PRODUCER", "c=VISIONOS")))
        assertNull(PlayerFallback.userAgentFor(url.replace("c=IOS_PRODUCER", "c=IOS")))
    }

    @Test
    fun localizedBotBlockGetsTheSameMessage() {
        val english = YouTubeRepo.errorText(SignInConfirmNotBotException("YouTube probably temporarily blocked anonymous watch access"))
        assertTrue(english, english.startsWith("YouTube blockiert gerade"))
        // Mit übersetztem Grund erkennt NewPipe die Sperre nicht – GX Tube schon
        val german = YouTubeRepo.errorText(ContentNotAvailableException("Got error LOGIN_REQUIRED: \"Melde dich an, um zu bestätigen, dass du kein Bot bist\""))
        assertEquals(english, german)
        val other = YouTubeRepo.errorText(ContentNotAvailableException("Got error UNPLAYABLE: \"Video nicht verfügbar\""))
        assertTrue(other, other.startsWith("Video nicht verfügbar"))
    }
}
