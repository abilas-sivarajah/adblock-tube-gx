package de.abilas.gxtube

import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import de.abilas.gxtube.data.PlayerFallback
import de.abilas.gxtube.data.PlayerScript
import de.abilas.gxtube.data.Solved
import de.abilas.gxtube.data.YouTubeRepo
import de.abilas.gxtube.player.WebViewChallengeSolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException

/**
 * Ausweg bei der Bot-Sperre: wann er greift, wie die Anfrage an den Ausweich-Client aussieht, welcher User-Agent –
 * und wie aus den verschlüsselten Adressen des TV-Clients (Weg mit Konto) fertige werden.
 */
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

    @Test
    fun signedInRequestCarriesTimestampButNoVisitor() {
        val body = JsonParser.`object`().from(
            PlayerFallback.body(PlayerFallback.TV, JsonParser.`object`().from(visionOsBody), 20795001),
        )
        val client = body.getObject("context").getObject("client")
        assertEquals("TVHTML5", client.getString("clientName"))
        assertEquals(PlayerFallback.TV.clientVersion, client.getString("clientVersion"))
        assertEquals(PlayerFallback.TV.userAgent, client.getString("userAgent"))
        assertEquals("de", client.getString("hl"))
        // Mit Konto zählt das Konto, nicht die Besucher-ID der Sitzung ohne Anmeldung
        assertNull(client.getString("visitorData"))
        assertEquals(20795001, body.getObject("playbackContext").getObject("contentPlaybackContext").getInt("signatureTimestamp"))
        assertTrue(body.getObject("playbackContext").getObject("contentPlaybackContext").getBoolean("isInlinePlaybackNoAd"))
        assertEquals("abcdefghijklmnop", body.getString("cpn"))
        val headers = PlayerFallback.headers(PlayerFallback.TV, null)
        assertEquals(listOf("7"), headers["X-YouTube-Client-Name"])
        assertNull(headers["X-Goog-Visitor-Id"])
        // Ohne Konto keine signatureTimestamp (der Client braucht kein Player-Skript)
        val anonymous = PlayerFallback.body(PlayerFallback.IOS_PRODUCER, JsonParser.`object`().from(visionOsBody))
        assertFalse(JsonParser.`object`().from(anonymous).has("playbackContext"))
    }

    /** Antwort des TV-Clients (gekürzt): verschlüsselte Signatur, n-Parameter in Adressen und im HLS-Pfad. */
    private fun tvResponse(): JsonObject = JsonParser.`object`().from(
        """
        {"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"dQw4w9WgXcQ"},
        "streamingData":{
          "formats":[{"itag":18,"signatureCipher":"s=ENC%3D%3D&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fexpire%3D1%26c%3DTVHTML5%26n%3DNCHAL1%26itag%3D18"}],
          "adaptiveFormats":[
            {"itag":137,"url":"https://rr1.googlevideo.com/videoplayback?expire=1&c=TVHTML5&n=NCHAL2&itag=137"},
            {"itag":140,"signatureCipher":"s=UNSOLVED&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fc%3DTVHTML5%26n%3DNCHAL1%26itag%3D140"},
            {"itag":251,"signatureCipher":"s=ENC%3D%3D&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fc%3DTVHTML5%26n%3DNCHAL4%26itag%3D251"}
          ],
          "hlsManifestUrl":"https://manifest.googlevideo.com/api/manifest/hls_variant/expire/1/n/NCHAL3/file/index.m3u8"}}
        """.trimIndent(),
    )

    private val fakeSolutions = Solved(
        n = mapOf("NCHAL1" to "R1", "NCHAL2" to "R2", "NCHAL3" to "R3"),
        sig = mapOf("ENC==" to "DEC+/="),
    )

    @Test
    fun decipheredStreamsGetFinishedUrls() {
        val response = tvResponse()
        var asked: Pair<Set<String>, Set<String>>? = null
        val count = PlayerFallback.decipher(response) { n, sig -> asked = n to sig; fakeSolutions }

        // Alle Aufgaben auf einmal an den Löser, Adressen und Chiffren dekodiert
        assertEquals(setOf("NCHAL1", "NCHAL2", "NCHAL3", "NCHAL4"), asked!!.first)
        assertEquals(setOf("ENC==", "UNSOLVED"), asked!!.second)

        val data = response.getObject("streamingData")
        val muxed = data.getArray("formats").getObject(0)
        assertEquals("https://rr1.googlevideo.com/videoplayback?expire=1&c=TVHTML5&n=R1&itag=18&sig=DEC%2B%2F%3D", muxed.getString("url"))
        assertFalse(muxed.has("signatureCipher"))
        val adaptive = data.getArray("adaptiveFormats")
        // 140: Signatur nicht gelöst, 251: n nicht gelöst – beide würde der Server mit 403 abweisen
        assertEquals(1, adaptive.size)
        assertEquals("https://rr1.googlevideo.com/videoplayback?expire=1&c=TVHTML5&n=R2&itag=137", adaptive.getObject(0).getString("url"))
        assertEquals("https://manifest.googlevideo.com/api/manifest/hls_variant/expire/1/n/R3/file/index.m3u8", data.getString("hlsManifestUrl"))
        assertEquals(3, count)
    }

    @Test
    fun newPipeKeepsSolvedAddressesAsTheyAre() {
        val response = tvResponse()
        PlayerFallback.decipher(response) { _, _ -> fakeSolutions }
        val url = response.getObject("streamingData").getArray("adaptiveFormats").getObject(0).getString("url")
        // Ohne den Eintrag würde NewPipe hier das Player-Skript laden und mit seiner veralteten Entschlüsselung scheitern
        assertEquals(url, YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated("dQw4w9WgXcQ", url))
    }

    @Test
    fun hlsWithoutSolvedNIsDropped() {
        val response = tvResponse()
        val count = PlayerFallback.decipher(response) { _, _ -> Solved(mapOf("NCHAL2" to "R2"), emptyMap()) }
        assertNull(response.getObject("streamingData").getString("hlsManifestUrl"))
        assertEquals(1, count)
    }

    @Test
    fun tvStreamsGetTheTvUserAgent() {
        val url = "https://rr1.googlevideo.com/videoplayback?expire=1&c=TVHTML5&cver=5.20260707&n=R2&itag=137"
        assertEquals(PlayerFallback.TV.userAgent, PlayerFallback.userAgentFor(url))
        assertNull(PlayerFallback.userAgentFor(url.replace("c=TVHTML5", "c=TVHTML5_SIMPLY")))
    }

    @Test
    fun playerVersionAndTimestamp() {
        val iframeApi = "var scriptUrl = 'https:\\/\\/www.youtube.com\\/s\\/player\\/b6fad11a\\/www-widgetapi.vflset\\/www-widgetapi.js';"
        assertEquals("b6fad11a", PlayerScript.idFrom(iframeApi))
        assertEquals("b6fad11a", PlayerScript.idFrom("https://www.youtube.com/s/player/b6fad11a/www-widgetapi.vflset/www-widgetapi.js"))
        assertNull(PlayerScript.idFrom("<html></html>"))
        assertEquals(
            "https://www.youtube.com/s/player/b6fad11a/player_ias_tcl.vflset/en_US/base.js",
            PlayerScript.url("b6fad11a"),
        )
        // TV-Variante: 8 Stellen, normale Variante: 5
        assertEquals(20795001, PlayerScript.stsFrom("a,signatureTimestamp:20795001,b"))
        assertEquals(20795, PlayerScript.stsFrom("{sts:20795}"))
        assertNull(PlayerScript.stsFrom("signatureTimestamp:12"))
    }

    @Test
    fun solverScriptAndAnswer() {
        val script = WebViewChallengeSolver.script("b6fad11a", listOf("a\"b"), emptyList())
        assertTrue(script, script.contains(""""challenges":["a\"b"]"""))
        assertTrue(script, script.contains(""""type":"n""""))
        assertFalse(script, script.contains("\"sig\""))
        assertTrue(script, script.contains("GXBridge.player()"))

        val answer = JsonParser.`object`().from(
            """{"type":"result","responses":[
                {"type":"result","data":{"n1":"r1","n2":"n2","n3":"enhanced_except_x"}},
                {"type":"error","error":"Failed to extract sig function"}]}""",
        )
        val solved = WebViewChallengeSolver.parse(answer, listOf("n1", "n2", "n3"), listOf("s1"))
        // Unverändert zurück oder enhanced_except_… heißt: nicht gelöst
        assertEquals(mapOf("n1" to "r1"), solved.n)
        assertTrue(solved.sig.isEmpty())

        val setup = WebViewChallengeSolver.setupScript("var lib={};", "var jsc={};")
        assertTrue(setup, setup.startsWith("var lib={};") && setup.contains("var jsc={};") && setup.endsWith("\"ok\""))
        assertTrue(setup, setup.contains("throw `Missing library: \${name}`"))

        val failed = runCatching {
            WebViewChallengeSolver.parse(JsonParser.`object`().from("""{"type":"error","error":"kaputt"}"""), listOf("n1"), emptyList())
        }.exceptionOrNull()
        assertTrue(failed?.message.orEmpty(), failed?.message.orEmpty().contains("kaputt"))
    }
}
