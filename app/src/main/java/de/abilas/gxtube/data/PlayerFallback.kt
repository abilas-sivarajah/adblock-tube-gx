package de.abilas.gxtube.data

import android.util.Log
import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Ausweg, wenn YouTube ein Video mit „Sign in to confirm you're not a bot“ sperrt.
 *
 * NewPipe Extractor holt die Streams nur über einen einzigen YouTube-Client (visionOS). Hält YouTube das Netz für einen
 * Bot – oft Mobilfunk oder WLAN hinter einer geteilten IP, VPN –, antwortet es dort mit `LOGIN_REQUIRED`, und das Video
 * lädt gar nicht. Dann stellt GX Tube dieselbe Player-Anfrage noch einmal als andere YouTube-App und gibt NewPipe deren
 * Antwort, als käme sie vom visionOS-Client.
 *
 * Infrage kommen nur Clients, die wie visionOS ohne JavaScript-Player auskommen (die Signatur- und n-Entschlüsselung
 * des Extractors passt nicht mehr zum aktuellen YouTube-Player) und keine PoTokens brauchen. Stand 12/2026 ist das
 * `IOS_PRODUCER` (die App „YouTube Create“; auch yt-dlp weicht auf ihn aus): direkte Stream-Adressen, H.264 bis 1080p,
 * dazu HLS – nur ohne Untertitel.
 *
 * Sperrt YouTube gleich das ganze Netz (dann kommt auch kein anderer Client ohne Anmeldung durch) und ist ein
 * Google-Konto angemeldet, fragt GX Tube zuletzt als TV-App mit dem Konto ([TV], wie yt-dlp mit Cookies). Deren
 * Stream-Adressen sind verschlüsselt (Signatur, n-Parameter); die löst [solver] mit dem aktuellen Player-Skript
 * ([PlayerScript]), und NewPipe bekommt fertige Adressen.
 *
 * Werbung kommt dadurch nicht dazu: Wie sonst liest GX Tube aus der Antwort nur die Streams.
 */
object PlayerFallback {
    private const val TAG = "PlayerFallback"
    private const val PLAYER_URL = "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false"
    /** Mit Konto wie die Apps über www.youtube.com – die Cookies gehören zu dieser Adresse. */
    private const val SIGNED_IN_PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"

    data class Client(
        val clientName: String,
        val clientNameId: Int,
        val clientVersion: String,
        val userAgent: String,
        /** Gerät und System für context.client */
        val device: Map<String, String>,
    ) {
        /** Stream-Adressen dieses Clients – beim Abspielen braucht es denselben User-Agent wie bei der Anfrage. */
        fun owns(streamUrl: String): Boolean = "&c=$clientName&" in streamUrl || streamUrl.endsWith("&c=$clientName")
    }

    /** Wie `ios_producer` bei yt-dlp. */
    val IOS_PRODUCER = Client(
        clientName = "IOS_PRODUCER",
        clientNameId = 92,
        clientVersion = "0.147.945",
        userAgent = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        device = mapOf(
            "deviceMake" to "Apple",
            "deviceModel" to "iPhone16,2",
            "osName" to "iPhone",
            "osVersion" to "18.3.2.22D82",
        ),
    )

    /**
     * YouTube auf dem Fernseher, wie `tv_downgraded` bei yt-dlp: spielt mit Konto-Cookies, braucht keine PoTokens,
     * aber die Entschlüsselung der Stream-Adressen.
     */
    val TV = Client(
        clientName = "TVHTML5",
        clientNameId = 7,
        clientVersion = "5.20260707",
        userAgent = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version",
        device = emptyMap(),
    )

    /** Ausweich-Clients ohne Konto in dieser Reihenfolge. */
    val clients = listOf(IOS_PRODUCER)

    /** Löst Signatur und n-Parameter für den Weg mit Konto (in der App: [de.abilas.gxtube.player.WebViewChallengeSolver]). */
    @Volatile
    var solver: ChallengeSolver? = null

    /** User-Agent für eine Stream-Adresse eines Ausweich-Clients – oder null. */
    fun userAgentFor(streamUrl: String): String? = (clients + TV).firstOrNull { it.owns(streamUrl) }?.userAgent

    /** Nur für Tests: tut so, als sperre YouTube den visionOS-Client – dann läuft jedes Video über den Ausweg. */
    @Volatile
    internal var simulateBlock = false

    /** Player-Anfrage von NewPipe über den visionOS-Client? */
    fun isVisionOsPlayerRequest(url: String, body: ByteArray?): Boolean =
        body != null && url.contains("/youtubei/v1/player") &&
            String(body, Charsets.UTF_8).contains("\"VISIONOS\"")

    /**
     * Hat YouTube die Wiedergabe verweigert, weil es eine Anmeldung will? Das ist vor allem die Bot-Sperre – YouTube
     * übersetzt den Grund aber je nach Sprache, darum zählt nur der Status. Altersbeschränkte und private Videos
     * melden denselben Status; dort bleibt es nach dem Versuch bei der Meldung von NewPipe.
     */
    fun isLoginRequired(responseText: String): Boolean = simulateBlock || runCatching {
        parse(responseText).getObject("playabilityStatus").getString("status") == "LOGIN_REQUIRED"
    }.getOrDefault(false)

    /** Eine Antwort, mit der sich das Video abspielen lässt: Status OK, Streams da, und auch wirklich dieses Video. */
    fun isPlayable(responseText: String, videoId: String): Boolean = runCatching {
        val json = parse(responseText)
        json.getObject("playabilityStatus").getString("status") == "OK" &&
            json.getObject("videoDetails").getString("videoId") == videoId &&
            json.getObject("streamingData").let { sd ->
                !sd.getArray("adaptiveFormats").isEmpty() || !sd.getArray("formats").isEmpty() ||
                    !sd.getString("hlsManifestUrl").isNullOrEmpty()
            }
    }.getOrDefault(false)

    /**
     * Ersatz für die gesperrte visionOS-Antwort: die Antwort des ersten Ausweich-Clients, der das Video abspielen
     * darf, zuletzt mit Konto – oder null (dann bleibt es bei der Sperre und ihrer Meldung).
     */
    fun replacement(visionOsBody: ByteArray): String? {
        val request = runCatching { parse(String(visionOsBody, Charsets.UTF_8)) }.getOrNull() ?: return null
        val videoId = request.getString("videoId")?.takeIf { it.isNotEmpty() } ?: return null
        for (client in clients) {
            val text = runCatching {
                NewPipe.getDownloader().execute(
                    Request.Builder()
                        .post(PLAYER_URL, body(client, request).toByteArray(Charsets.UTF_8))
                        .headers(headers(client, request))
                        .build(),
                ).responseBody()
            }.onFailure { Log.w(TAG, "${client.clientName}: Anfrage für $videoId fehlgeschlagen", it) }.getOrNull() ?: continue
            if (isPlayable(text, videoId)) {
                Log.i(TAG, "YouTube sperrt visionOS für $videoId – spiele über ${client.clientName}")
                return text
            }
            Log.w(TAG, "${client.clientName}: $videoId nicht abspielbar (${status(text)})")
        }
        return signedIn(request, videoId)
    }

    /** Als TV-App mit dem angemeldeten Konto – oder null (nicht angemeldet, gesperrt, nicht entschlüsselbar). */
    private fun signedIn(visionOs: JsonObject, videoId: String): String? {
        val auth = Account.authHeaders() ?: return null
        val solver = solver ?: return null
        return runCatching {
            val script = PlayerScript.current()
            val request = okhttp3.Request.Builder()
                .url(SIGNED_IN_PLAYER_URL)
                .post(body(TV, visionOs, script.sts).toRequestBody("application/json".toMediaType()))
                .also { r -> (headers(TV, null) + auth).forEach { (k, v) -> r.header(k, v.first()) } }
                .build()
            val text = Http.client.newCall(request).execute().use { r ->
                if (r.code == 401 || r.code == 403) throw IOException("Anmeldung abgelehnt (HTTP ${r.code})")
                r.body.string()
            }
            if (!isPlayable(text, videoId)) {
                Log.w(TAG, "TV mit Konto: $videoId nicht abspielbar (${status(text)})")
                return null
            }
            val response = parse(text)
            val count = decipher(response) { n, sig ->
                solver.solve(script.id, { PlayerScript.code(script.id) }, n, sig).also { PlayerScript.release() }
            }
            if (count == 0) throw IOException("keine Stream-Adresse entschlüsselt")
            Log.i(TAG, "YouTube sperrt $videoId ohne Konto – spiele als TV-App mit Konto ($count Streams)")
            JsonWriter.string(response)
        }.onFailure { Log.w(TAG, "TV mit Konto: $videoId fehlgeschlagen", it) }.getOrNull()
    }

    /**
     * Macht aus den verschlüsselten Stream-Adressen von [response] fertige: Signatur angehängt, n-Parameter ersetzt
     * (auch im Pfad der HLS-Adresse). Streams, die sich nicht lösen ließen, fliegen raus – mit falschem n antwortet
     * der Server mit 403. Gibt die Zahl der übrigen Streams zurück.
     */
    internal fun decipher(response: JsonObject, solve: (n: Set<String>, sig: Set<String>) -> Solved): Int {
        class Format(val json: JsonObject, val url: String, val s: String?, val sp: String)

        val data = response.getObject("streamingData")
        val formats = listOf("formats", "adaptiveFormats").associateWith { key ->
            data.getArray(key).filterIsInstance<JsonObject>().mapNotNull { f ->
                val url = f.getString("url")
                if (url != null) return@mapNotNull Format(f, url, null, "")
                val cipher = query(f.getString("signatureCipher") ?: f.getString("cipher") ?: return@mapNotNull null)
                Format(f, cipher["url"] ?: return@mapNotNull null, cipher["s"], cipher["sp"] ?: "signature")
            }
        }
        val hls = data.getString("hlsManifestUrl")
        val hlsN = hls?.let { Regex("/n/([^/]+)/").find(it)?.groupValues?.get(1) }

        val n = formats.values.flatten().mapNotNull { nParam(it.url) }.toMutableSet().apply { hlsN?.let(::add) }
        val sig = formats.values.flatten().mapNotNull { it.s }.toSet()
        val solved = solve(n, sig)

        var count = 0
        for ((key, list) in formats) {
            val kept = JsonArray()
            for (f in list) {
                var url = f.url
                val challenge = nParam(url)
                if (challenge != null) {
                    val result = solved.n[challenge] ?: continue
                    url = url.replace(N_PARAM) { it.groupValues[1] + encode(result) }
                }
                if (f.s != null) {
                    val result = solved.sig[f.s] ?: continue
                    url += "&${f.sp}=${encode(result)}"
                }
                f.json.remove("signatureCipher")
                f.json.remove("cipher")
                f.json["url"] = url
                kept.add(f.json)
            }
            data[key] = kept
            count += kept.size
        }
        if (hls != null && hlsN != null) {
            val result = solved.n[hlsN]
            if (result != null) data["hlsManifestUrl"] = hls.replace("/n/$hlsN/", "/n/${encode(result)}/")
            else data.remove("hlsManifestUrl")
        }
        if (data.getString("hlsManifestUrl") != null) count++
        keepForNewPipe(solved.n.values.map(::encode))
        return count
    }

    /**
     * NewPipe geht den n-Parameter jeder Stream-Adresse noch einmal mit seiner eigenen (veralteten) Entschlüsselung an
     * und verwirft den Stream, wenn die scheitert. Ein Eintrag „Lösung → Lösung“ in seinem Zwischenspeicher lässt die
     * schon gelöste Adresse, wie sie ist.
     */
    internal fun keepForNewPipe(solvedN: Collection<String>) {
        if (solvedN.isEmpty()) return
        val field = YoutubeJavaScriptPlayerManager::class.java.getDeclaredField("CACHED_THROTTLING_PARAMETERS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val cache = field.get(null) as MutableMap<String, String>
        synchronized(cache) { solvedN.forEach { cache[it] = it } }
    }

    private val N_PARAM = Regex("([?&]n=)([^&]*)")

    private fun nParam(url: String): String? =
        N_PARAM.find(url)?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.let { URLDecoder.decode(it, "UTF-8") }

    private fun query(text: String): Map<String, String> = text.split('&').mapNotNull { part ->
        val i = part.indexOf('=')
        if (i <= 0) null else part.substring(0, i) to URLDecoder.decode(part.substring(i + 1), "UTF-8")
    }.toMap()

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")

    /**
     * Anfrage wie die App des Clients – Sprache, Land, Besucher-ID und CPN aus der visionOS-Anfrage. Mit [sts] (nur
     * für [TV] mit Konto) kommt die `signatureTimestamp` des Player-Skripts dazu und keine Besucher-ID: Wer angemeldet
     * ist, ist das Konto.
     */
    internal fun body(client: Client, visionOs: JsonObject, sts: Int? = null): String {
        val original = visionOs.getObject("context").getObject("client")
        val c = JsonObject()
        c["clientName"] = client.clientName
        c["clientVersion"] = client.clientVersion
        client.device.forEach { (k, v) -> c[k] = v }
        original.getString("hl")?.let { c["hl"] = it }
        original.getString("gl")?.let { c["gl"] = it }
        if (sts == null) original.getString("visitorData")?.let { c["visitorData"] = it }
        if (client == TV) c["userAgent"] = client.userAgent

        val context = JsonObject()
        context["client"] = c
        context["request"] = JsonObject().also { it["useSsl"] = true }
        context["user"] = JsonObject().also { it["lockedSafetyMode"] = false }

        val body = JsonObject()
        body["context"] = context
        body["videoId"] = visionOs.getString("videoId")
        // Dieselbe CPN wie in der visionOS-Anfrage: NewPipe hängt sie an die Stream-Adressen
        visionOs.getString("cpn")?.let { body["cpn"] = it }
        if (sts != null) {
            body["playbackContext"] = JsonObject().also { p ->
                p["contentPlaybackContext"] = JsonObject().also {
                    it["html5Preference"] = "HTML5_PREF_WANTS"
                    it["signatureTimestamp"] = sts
                    // Soll die Sperre vor dem Start vermeiden (so lange, wie die Werbung gedauert hätte; https://iter.ca/post/yt-adblock/).
                    // Selbst nicht nachgemessen: Die Antwort nennt auch damit noch Werbeplätze
                    it["isInlinePlaybackNoAd"] = true
                }
            }
        }
        body["contentCheckOk"] = true
        body["racyCheckOk"] = true
        return JsonWriter.string(body)
    }

    /** Header wie die App des Clients; mit [visionOs] auch dessen Besucher-ID. */
    internal fun headers(client: Client, visionOs: JsonObject?): Map<String, List<String>> {
        val h = linkedMapOf(
            "User-Agent" to client.userAgent,
            "X-YouTube-Client-Name" to client.clientNameId.toString(),
            "X-YouTube-Client-Version" to client.clientVersion,
            "X-Goog-Api-Format-Version" to "2",
            "Content-Type" to "application/json",
        )
        visionOs?.getObject("context")?.getObject("client")?.getString("visitorData")?.let { h["X-Goog-Visitor-Id"] = it }
        return h.mapValues { listOf(it.value) }
    }

    private fun status(responseText: String): String = runCatching {
        val s = parse(responseText).getObject("playabilityStatus")
        listOfNotNull(s.getString("status"), s.getString("reason")).joinToString(": ")
    }.getOrDefault("keine gültige Antwort")

    private fun parse(text: String): JsonObject = JsonParser.`object`().from(text)
}
