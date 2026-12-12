package de.abilas.gxtube.data

import android.util.Log
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Request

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
 * Werbung kommt dadurch nicht dazu: Wie sonst liest GX Tube aus der Antwort nur die Streams.
 */
object PlayerFallback {
    private const val TAG = "PlayerFallback"
    private const val PLAYER_URL = "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false"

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

    /** Ausweich-Clients in dieser Reihenfolge. */
    val clients = listOf(IOS_PRODUCER)

    /** User-Agent für eine Stream-Adresse eines Ausweich-Clients – oder null. */
    fun userAgentFor(streamUrl: String): String? = clients.firstOrNull { it.owns(streamUrl) }?.userAgent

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
     * darf – oder null (dann bleibt es bei der Sperre und ihrer Meldung).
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
        return null
    }

    /** Anfrage wie die App des Clients – Sprache, Land, Besucher-ID und CPN aus der visionOS-Anfrage. */
    internal fun body(client: Client, visionOs: JsonObject): String {
        val original = visionOs.getObject("context").getObject("client")
        val c = JsonObject()
        c["clientName"] = client.clientName
        c["clientVersion"] = client.clientVersion
        client.device.forEach { (k, v) -> c[k] = v }
        original.getString("hl")?.let { c["hl"] = it }
        original.getString("gl")?.let { c["gl"] = it }
        original.getString("visitorData")?.let { c["visitorData"] = it }

        val context = JsonObject()
        context["client"] = c
        context["request"] = JsonObject().also { it["useSsl"] = true }
        context["user"] = JsonObject().also { it["lockedSafetyMode"] = false }

        val body = JsonObject()
        body["context"] = context
        body["videoId"] = visionOs.getString("videoId")
        // Dieselbe CPN wie in der visionOS-Anfrage: NewPipe hängt sie an die Stream-Adressen
        visionOs.getString("cpn")?.let { body["cpn"] = it }
        body["contentCheckOk"] = true
        body["racyCheckOk"] = true
        return JsonWriter.string(body)
    }

    private fun headers(client: Client, visionOs: JsonObject): Map<String, List<String>> {
        val h = linkedMapOf(
            "User-Agent" to client.userAgent,
            "X-YouTube-Client-Name" to client.clientNameId.toString(),
            "X-YouTube-Client-Version" to client.clientVersion,
            "X-Goog-Api-Format-Version" to "2",
            "Content-Type" to "application/json",
        )
        visionOs.getObject("context").getObject("client").getString("visitorData")?.let { h["X-Goog-Visitor-Id"] = it }
        return h.mapValues { listOf(it.value) }
    }

    private fun status(responseText: String): String = runCatching {
        val s = parse(responseText).getObject("playabilityStatus")
        listOfNotNull(s.getString("status"), s.getString("reason")).joinToString(": ")
    }.getOrDefault("keine gültige Antwort")

    private fun parse(text: String): JsonObject = JsonParser.`object`().from(text)
}
