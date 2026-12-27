package de.abilas.gxtube

import de.abilas.gxtube.twitch.TwitchAdBlock
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Werbepause gegen ein nachgebautes Twitch (ohne Netz): Der Player soll statt Werbung oder schwarzem
 * Bild gleich eine werbefreie Sitzung bekommen.
 */
class TwitchAdSkipTest {

    /**
     * Laufende Aufzeichnung: [lag] ms hinter dem Live-Ende · [fmp4], [pdt]: Format, mit Zeitstempeln (Vorgabe wie bei
     * Twitch: Format des Streams, Zeitstempel nur bei MPEG-TS) · [none]: Kanal zeichnet nicht auf · [ended]: beendet ·
     * [hidden]: Twitch verlinkt sie nicht, sie liegt nur auf dem CDN ([cdnOffset]: s Versatz ihres Startzeitpunkts,
     * [cdnMissing]: Qualitäten, die ihr fehlen)
     */
    private class FakeArchive(
        val lag: Long = 3000,
        val fmp4: Boolean? = null,
        val pdt: Boolean? = null,
        val none: Boolean = false,
        val ended: Boolean = false,
        val hidden: Boolean = false,
        val cdnOffset: Int = 0,
        val cdnMissing: List<String> = emptyList(),
    )

    /** Nachgebautes Twitch: jede Sitzung (playerType) hat ihre eigene Playlist, mit oder ohne Werbung. */
    private class FakeTwitch {
        /** Live-Kante in Stücken (2 s) – für alle Sitzungen gleich */
        var head = 50
        /** Sitzungen mit Werbung */
        val ads: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** Sitzungen, bei denen oben im HLS-Fenster noch alte Werbung steht, am Ende aber schon wieder Live-Stücke */
        val tailLive: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** ... so viele Live-Stücke am Ende */
        var liveTail = 2
        /** Sitzungen, bei denen nur noch die Markierung der Werbung im Fenster steht (alle Stücke live) */
        val tagsOnly: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** Dauer der Werbung laut Markierung (sie beginnt lange vor den Stücken im Fenster) */
        var adSeconds = 30.0
        /** fMP4-Stream (Bild und Ton in MP4-Stücken) statt MPEG-TS */
        var fmp4 = false
        /** Nur die Werbestücke in fMP4 (wie bei Twitch in MPEG-TS-Kanälen) */
        var adFmp4 = false
        /** Werbung in dieser Sitzung erst ab diesem Stück (davor noch Live-Stücke im Fenster) */
        val adFrom = HashMap<String, Int>()
        /** Sitzungen, deren Playlist so viele Millisekunden auf sich warten lässt */
        val slow = ConcurrentHashMap<String, Long>()
        /** Wie oft die Playlist einer Sitzung geholt wurde */
        val fetched = ConcurrentHashMap<String, Int>()
        /** So lange lässt Twitch auf die Antwort zu RecordAdEvent warten */
        var slowSpoofMs = 0L
        /** Ob Ad-Spoofing (RecordAdEvent) die Werbung auf der Hauptsitzung sofort beendet */
        var spoofClearsNativeAds = false
        var spoofTailLiveNative = false
        /** Twitch lehnt RecordAdEvent ab */
        var spoofFails = false
        var spoofCalls = 0
        /** Stücke, die eine Sitzung hinter der Live-Kante liegt */
        val lag = HashMap<String, Int>()
        val tokenRequests = ArrayList<String>()
        /** Token-Anfragen: Sitzung, Abfrage (operationName) und Kopfzeilen */
        val tokenCalls = ArrayList<Triple<String, String, Map<String, String>>>()
        val adEvents = ArrayList<String>()
        /** Kopfzeilen und Inhalt der RecordAdEvent-Anfragen */
        val spoofHeaders = ArrayList<Map<String, String>>()
        val spoofBodies = ArrayList<String>()
        /** HTTP-Proxy (httpproxy://): beantwortet die Anfragen, die über ihn laufen – Adresse, Kopfzeilen -> Status, Antwort */
        var viaProxy: ((String, Map<String, String>) -> Pair<Int, String>)? = null
        /** Anfragen über den HTTP-Proxy: Proxy, Adresse, Kopfzeilen */
        val viaProxyCalls = ArrayList<Triple<String, String, Map<String, String>>>()
        /** Twitch nimmt nur die gespeicherte Abfrage (persistedQuery), nicht den Abfragetext */
        var rejectTemplate = false
        /** Ad-Spoofing beendet die Werbung erst nach so vielen Millisekunden */
        var clearAfterSpoofMs = 0L
        /** Beginn der Werbung laut Markierung */
        var adStart = T0
        /** Playlist-Proxys: Adresse -> "ok" | "ok:<Sitzung>" | "ads" | "fail" | "evil" (Playlist mit fremden Adressen) */
        val proxies = ConcurrentHashMap<String, String>()
        /** Anfragen an Proxys: Adresse und Kopfzeilen */
        val proxyCalls = ArrayList<Pair<String, Map<String, String>>>()
        /** Wann die Proxys gefragt wurden */
        val proxyCallTimes = ArrayList<Long>()
        var usherCalls = 0

        /** Laufende Aufzeichnung des Kanals (10-s-Stücke ab [T0]) – null: Er zeichnet nicht auf */
        var archive: FakeArchive? = null
        var archiveCalls = 0
        var archiveHeaders: Map<String, String> = emptyMap()
        val vodTokenCalls = ArrayList<Pair<String, Map<String, String>>>()
        var vodUsherCalls = 0
        val cdnFetches: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
        /** Sitzungen, deren Playlist gerade nicht kommt (HTTP 503) */
        val failing: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** Zweite Qualität (480p) in der Master-Playlist */
        var twoQualities = false

        fun archivePlaylist(): String {
            val a = archive!!
            val mp4 = a.fmp4 ?: fmp4
            val count = kotlin.math.max(0, ((head * 2000L - a.lag) / 10_000).toInt())
            val b = StringBuilder(
                "#EXTM3U\n#EXT-X-VERSION:${if (mp4) 6 else 3}\n#EXT-X-TARGETDURATION:10\n#ID3-EQUIV-TDTG:${Instant.ofEpochMilli(T0 + count * 10_000L).toString().take(19)}\n" +
                    "#EXT-X-PLAYLIST-TYPE:EVENT\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-TWITCH-ELAPSED-SECS:0.000\n#EXT-X-TWITCH-TOTAL-SECS:${count * 10}.000\n",
            )
            if (mp4) b.append("#EXT-X-MAP:URI=\"init-0.mp4\"\n")
            for (k in 0 until count) {
                if (a.pdt ?: !mp4) b.append("#EXT-X-PROGRAM-DATE-TIME:${Instant.ofEpochMilli(T0 + k * 10_000L)}\n")
                b.append("#EXTINF:10.000,\n$k.${if (mp4) "mp4" else "ts"}\n")
            }
            if (a.ended) b.append("#EXT-X-ENDLIST\n")
            return b.toString()
        }

        fun playlist(session: String): String {
            val end = head - (lag[session] ?: 0)
            val offset = session.hashCode().mod(1000) * 10L // jede Sitzung nummeriert anders
            val b = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:${end - 5 + offset}\n")
            // wie bei Twitch: die Stelle des ersten Stücks in der Sendung (Sekunde 0 = T0)
            if (archive != null) b.append("#EXT-X-TWITCH-ELAPSED-SECS:${(end - 5) * 2}.000\n")
            val ad = session in ads
            val tl = session in tailLive
            if (ad || tl || session in tagsOnly) {
                b.append(
                    "#EXT-X-DATERANGE:ID=\"stitched-ad-$head\",CLASS=\"twitch-stitched-ad\",START-DATE=\"${Instant.ofEpochMilli(adStart)}\",DURATION=$adSeconds," +
                        "X-TV-TWITCH-AD-RADS-TOKEN=\"rads-token-$session\",X-TV-TWITCH-AD-COMMERCIAL-ID=\"comm-$head\"," +
                        "X-TV-TWITCH-AD-CREATIVE-ID=\"creative-1\",X-TV-TWITCH-AD-LINE-ITEM-ID=\"line-1\",X-TV-TWITCH-AD-ORDER-ID=\"order-1\",X-TV-TWITCH-AD-ROLL-TYPE=\"MIDROLL\"\n",
                )
            }
            if (fmp4) b.append("#EXT-X-MAP:URI=\"https://video-edge.example/$session/init.mp4\"\n")
            var prevAd: Boolean? = null
            for (n in end - 5 until end) {
                val segAd = (ad && n >= (adFrom[session] ?: Int.MIN_VALUE)) || (tl && n < end - liveTail)
                val adMp4 = adFmp4 && segAd
                if (!fmp4 && adFmp4 && prevAd != null && prevAd != segAd) b.append("#EXT-X-DISCONTINUITY\n")
                if (adMp4 && prevAd != true) b.append("#EXT-X-MAP:URI=\"https://video-edge.example/ad/init.mp4\"\n")
                prevAd = segAd
                b.append("#EXT-X-PROGRAM-DATE-TIME:${Instant.ofEpochMilli(T0 + n * 2000L)}\n")
                b.append(if (segAd) "#EXTINF:2.000,Amazon|1\n" else "#EXTINF:2.000,live\n")
                b.append("https://video-edge.example/$session/$n.${if (fmp4 || adMp4) "mp4" else "ts"}\n")
            }
            return b.toString()
        }

        fun master(session: String) = "#EXTM3U\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=3422999,RESOLUTION=1280x720,CODECS=\"avc1.4D401F,mp4a.40.2\",VIDEO=\"720p60\",FRAME-RATE=60.000\n" +
            "https://video-weaver.example.hls.ttvnw.net/v1/playlist/$session-720.m3u8\n" +
            if (!twoQualities) "" else "#EXT-X-STREAM-INF:BANDWIDTH=1427999,RESOLUTION=852x480,CODECS=\"avc1.4D401F,mp4a.40.2\",VIDEO=\"480p30\",FRAME-RATE=30.000\n" +
                "https://video-weaver.example.hls.ttvnw.net/v1/playlist/$session-480.m3u8\n"

        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            val headers = req.headers.toMap()
            fun answer(code: Int, text: String) = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("OK")
                .body(text.toResponseBody("application/vnd.apple.mpegurl".toMediaType())).build()
            req.tag(TwitchAdBlock.ViaProxy::class.java)?.let { via ->
                synchronized(viaProxyCalls) { viaProxyCalls += Triple(via.proxy, url, headers) }
                val (code, text) = viaProxy?.invoke(url, headers) ?: (502 to "")
                return@Interceptor answer(code, text)
            }
            proxies.keys.firstOrNull { url.startsWith(it) }?.let { base ->
                synchronized(proxyCalls) {
                    proxyCalls += url to headers
                    proxyCallTimes += System.currentTimeMillis()
                }
                val how = proxies[base].orEmpty()
                if (how.startsWith("ok:")) return@Interceptor answer(200, master(how.removePrefix("ok:"))) // eigene Sitzung je Proxy
                return@Interceptor when (how) {
                    "fail" -> answer(502, "nope")
                    "evil" -> answer(200, master("proxy").replace("https://video-weaver.example.hls.ttvnw.net", "https://evil.example"))
                    "ads" -> answer(200, master("proxyads"))
                    else -> answer(200, master("proxy"))
                }
            }
            val body = when {
                url.startsWith("https://gql.twitch.tv/") -> {
                    val sent = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
                    if (sent.contains("ClientSideAdEventHandling_RecordAdEvent")) {
                        synchronized(adEvents) {
                            spoofCalls++
                            spoofHeaders += headers
                            spoofBodies += sent
                        }
                        if (slowSpoofMs > 0) Thread.sleep(slowSpoofMs)
                        if (spoofFails) return@Interceptor Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("[{\"errors\":[{\"message\":\"service error\"}]}]".toResponseBody("application/json".toMediaType())).build()
                        synchronized(adEvents) {
                            Regex("\"eventName\":\"([^\"]+)\"").findAll(sent).forEach { adEvents += it.groupValues[1] }
                        }
                        if (spoofClearsNativeAds) ads.remove("native")
                        if (clearAfterSpoofMs > 0) Thread { Thread.sleep(clearAfterSpoofMs); ads.remove("native") }.start()
                        if (spoofTailLiveNative) {
                            ads.remove("native")
                            tailLive += "native"
                        }
                        "[{\"data\":{\"recordAdEvent\":{\"__typename\":\"RecordAdEventPayload\"}}}]"
                    } else if (sent.contains("archiveVideo")) {
                        archiveCalls++
                        archiveHeaders = headers
                        val a = archive
                        val video = if (a == null || a.none || a.hidden) "null" else "{\"id\":\"777\"}"
                        val edges = if (a?.hidden != true) "" else "{\"node\":{\"seekPreviewsURL\":\"https://$CDN_HOST/0123456789abcdef0123_streamer_0_1792000000/storyboards/5-info.json\"}}"
                        "{\"data\":{\"user\":{\"stream\":{\"id\":\"1\",\"createdAt\":\"${Instant.ofEpochMilli(T0)}\",\"archiveVideo\":$video},\"videos\":{\"edges\":[$edges]}}}}"
                    } else if (sent.contains("\"isVod\":true")) {
                        vodTokenCalls += Regex("\"vodID\":\"([^\"]*)\"").find(sent)!!.groupValues[1] to headers
                        "{\"data\":{\"videoPlaybackAccessToken\":{\"value\":\"vod\",\"signature\":\"sig\"}}}"
                    } else {
                        val playerType = Regex("\"playerType\":\"([^\"]+)\"").find(sent)!!.groupValues[1]
                        val type = if (headers["Client-ID"] == TwitchAdBlock.TV_CLIENT) "tv" else playerType
                        val platform = Regex("\"platform\":\"([^\"]+)\"").find(sent)!!.groupValues[1]
                        val op = Regex("\"operationName\":\"([^\"]+)\"").find(sent)!!.groupValues[1]
                        synchronized(tokenRequests) { tokenCalls += Triple(type, op, headers) }
                        if (rejectTemplate && sent.contains("\"query\"")) {
                            return@Interceptor answer(200, "{\"errors\":[{\"message\":\"PersistedQueryNotFound\"}]}")
                        }
                        synchronized(tokenRequests) { tokenRequests += "$type/$platform" }
                        "{\"data\":{\"streamPlaybackAccessToken\":{\"value\":\"$type\",\"signature\":\"sig\",\"authorization\":{\"isForbidden\":false}}}}"
                    }
                }
                url.startsWith("https://usher.ttvnw.net/vod/777.m3u8") -> {
                    vodUsherCalls++
                    "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=3100000,CODECS=\"avc1.4D4020,mp4a.40.2\",RESOLUTION=1280x720,VIDEO=\"720p60\",FRAME-RATE=60.000\n${ARCHIVE_BASE}720p60/index-dvr.m3u8\n" +
                        "#EXT-X-STREAM-INF:BANDWIDTH=1200000,CODECS=\"avc1.4D401F,mp4a.40.2\",RESOLUTION=852x480,VIDEO=\"480p30\",FRAME-RATE=30.000\n${ARCHIVE_BASE}480p30/index-dvr.m3u8\n"
                }
                url.startsWith(ARCHIVE_BASE) -> archivePlaylist()
                req.url.host.endsWith(".cloudfront.net") -> {
                    // der VOD-CDN: nur unter dem richtigen Pfad, sonst 403 wie bei Twitch
                    cdnFetches += url
                    val a = archive
                    val (dir, quality) = req.url.pathSegments
                    if (a?.hidden != true || req.url.host != CDN_HOST || dir != cdnDir(a.cdnOffset) || quality in a.cdnMissing) {
                        return@Interceptor answer(403, "<Error>AccessDenied</Error>")
                    }
                    archivePlaylist()
                }
                url.contains("usher.ttvnw.net/") -> {
                    synchronized(proxyCalls) { usherCalls++ }
                    master(req.url.queryParameter("token")!!)
                }
                url.contains("/v1/playlist/") -> {
                    val session = url.substringAfterLast('/').substringBefore("-720").substringBefore("-480")
                    if (session == "proxyads") ads += session
                    fetched.merge(session, 1, Int::plus)
                    slow[session]?.let { Thread.sleep(it) }
                    if (session in failing) return@Interceptor answer(503, "")
                    playlist(session)
                }
                else -> error("unerwartet: $url")
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/vnd.apple.mpegurl".toMediaType())).build()
        }).build()
    }

    private val usher = "https://usher.ttvnw.net/api/channel/hls/streamer.m3u8?token=native&sig=x&supported_codecs=avc1"
    private val media = "https://video-weaver.example.hls.ttvnw.net/v1/playlist/native-720.m3u8"

    /**
     * Die Techniken einzeln (wie die Desktop-Tests ohne die Einstellungen der App): die bisherigen Player-Typen, ohne
     * Vorwärmen, Wachhalten, gehaltene Ersatz-Sitzungen, eigene Geräte-IDs, frühes Melden und Warten auf eine Quelle, die
     * zurückliegt.
     */
    private val classic = TwitchAdBlock.Config(
        archive = false, hqDwell = 8000, spoofSettle = 0, lagWait = 0, prewarm = false, earlySpoof = false, freshIdentity = false, keepalive = false, holdBackups = false,
        backupTypes = listOf("popout", "frontpage", "mobile_web", "site", "autoplay", "picture-by-picture"),
    )

    private fun player(
        tw: FakeTwitch,
        events: MutableList<String>,
        spoofing: () -> Boolean = { true },
        config: TwitchAdBlock.Config = classic,
        proxy: () -> TwitchAdBlock.Proxy = { TwitchAdBlock.Proxy() },
        archive: () -> Boolean = { true },
    ): TwitchAdBlock {
        val ab = TwitchAdBlock(tw.client, { ByteArray(188) }, spoofing, proxy, config, archive) { e -> synchronized(events) { events += e.toString() } }
        ab.handle(usher)
        return ab
    }

    private fun refresh(ab: TwitchAdBlock) = TwitchAdBlock.parseMedia(String(ab.handle(media)!!), media)

    private fun hold(p: TwitchAdBlock.Media) = p.segs.count { it.uri.startsWith(TwitchAdBlock.HOLD_URL) }

    @Test
    fun secondBridgeWhenTheFirstHasAds() {
        val tw = FakeTwitch()
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events)
        refresh(ab)
        // Werbepause: die eigene Sitzung, alle vollen Qualitäten und "autoplay" mit Werbung
        tw.ads += listOf("native", "popout", "frontpage", "mobile_web", "site", "autoplay")
        tw.head++
        val p = refresh(ab)
        assertEquals("kein schwarzes Bild", 0, hold(p))
        assertTrue("Stücke aus picture-by-picture: ${p.segs.map { it.uri }}", p.segs.last().uri.contains("/picture-by-picture/"))
        assertFalse(p.segs.any { it.ad })
        assertTrue(events.toString(), events.any { it.contains("Bridge(on=true)") })
        assertTrue(tw.adEvents.toString(), "video_ad_pod_complete" in tw.adEvents)
        assertTrue(tw.tokenRequests.toString(), "picture-by-picture/ios" in tw.tokenRequests && "autoplay/android" in tw.tokenRequests)
    }

    @Test
    fun adSpoofingClearsNativeAdsBeforeBridgeFallback() {
        val tw = FakeTwitch()
        tw.spoofClearsNativeAds = true
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events)
        refresh(ab)
        tw.ads += "native"
        tw.head++
        val p = refresh(ab)
        assertEquals("kein schwarzes Bild", 0, hold(p))
        assertTrue("bleibt auf der Hauptsitzung: ${p.segs.map { it.uri }}", p.segs.last().uri.contains("/native/"))
        assertFalse(p.segs.any { it.ad })
        assertTrue("Ad-Spoofing wurde gesendet: ${tw.adEvents}", "video_ad_impression" in tw.adEvents && "video_ad_pod_complete" in tw.adEvents)
        assertTrue("Keine Ersatz-Sitzung nötig, wenn Ad-Spoofing klappt", tw.tokenRequests.isEmpty())
        assertTrue(events.toString(), events.any { it.contains("AdSpoofed") })
        assertFalse(events.toString(), events.any { it.contains("Bridge(on=true)") })
    }

    @Test
    fun failedAdSpoofingIsNotRetriedOnEveryRefresh() {
        val tw = FakeTwitch()
        tw.spoofFails = true
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events)
        refresh(ab)
        tw.ads += "native"
        tw.head++
        val p = refresh(ab)
        val calls = tw.spoofCalls
        assertTrue("einmal versucht (anonym)", calls >= 1)
        assertFalse("Werbung trotzdem weg (Ersatz-Sitzung)", p.segs.any { it.ad })
        assertFalse(events.toString(), events.any { it.contains("AdSpoofed") })
        refresh(ab)
        refresh(ab)
        assertEquals("gleiche Werbung nicht sofort wieder gemeldet", calls, tw.spoofCalls)
    }

    @Test
    fun adSpoofingSwitchedOffSendsNothing() {
        val tw = FakeTwitch()
        tw.spoofClearsNativeAds = true
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, spoofing = { false })
        refresh(ab)
        tw.ads += "native"
        tw.head++
        val p = refresh(ab)
        assertEquals(0, tw.spoofCalls)
        assertFalse(p.segs.any { it.ad })
    }

    @Test
    fun adSpoofingStripsRemainingWindowAdsWhenTailIsLive() {
        val tw = FakeTwitch()
        tw.spoofTailLiveNative = true
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events)
        val first = refresh(ab)
        val prevLastSeq = first.segs.last().seq
        tw.ads += "native"
        tw.head += 2
        val p = refresh(ab)
        assertEquals("kein schwarzes Bild", 0, hold(p))
        assertTrue("bleibt auf der Hauptsitzung", p.segs.last().uri.contains("/native/"))
        assertFalse("alte Werbung im Fenster wurde herausgeschnitten", p.segs.any { it.ad })
        assertTrue("Keine Ersatz-Sitzung nötig", tw.tokenRequests.isEmpty())
        assertTrue("Nummern steigen weiter", p.segs.last().seq > prevLastSeq)
        for (i in 1 until p.segs.size) {
            assertEquals("lückenlose Nummerierung", p.segs[i - 1].seq + 1, p.segs[i].seq)
        }
    }

    @Test
    fun laggingBridgeRightAwayInsteadOfBlack() {
        val tw = FakeTwitch()
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events)
        refresh(ab)
        tw.ads += listOf("native", "popout", "frontpage", "mobile_web", "site", "picture-by-picture")
        tw.lag["autoplay"] = 3 // 6 s hinter dem, was der Player schon hat
        tw.head++
        val p = refresh(ab)
        assertEquals("kein schwarzes Bild", 0, hold(p))
        assertTrue(p.segs.map { it.uri }.toString(), p.segs.last().uri.contains("/autoplay/"))
        // Danach geht es auf der Brücke lückenlos weiter, die Nummern steigen nur
        var last = p.segs.last().seq
        repeat(5) {
            tw.head++
            val q = refresh(ab)
            assertEquals(0, hold(q))
            assertTrue(q.segs.last().seq > last)
            last = q.segs.last().seq
        }
        // Werbung vorbei: zurück zur eigenen Sitzung
        tw.ads.clear()
        repeat(4) {
            tw.head++
            refresh(ab)
        }
        val back = refresh(ab)
        assertTrue(back.segs.last().uri.contains("/native/"))
        assertTrue(events.toString(), events.contains("AdEnd"))
    }

    @Test
    fun everythingWithAdsIsHeldBlack() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList())
        refresh(ab)
        tw.ads += listOf("native", "popout", "frontpage", "mobile_web", "site", "autoplay", "picture-by-picture")
        tw.head++
        val p = refresh(ab)
        assertTrue("Werbung kommt nie beim Player an", p.segs.none { it.ad && !it.uri.startsWith(TwitchAdBlock.HOLD_URL) })
        assertTrue(hold(p) > 0)
    }

    // ---- Nach der Werbung gleich zurück zur eigenen Sitzung (auch wenn die Werbung noch im Fenster steht)

    private val hq = listOf("popout", "frontpage", "mobile_web", "site")

    private fun isBridge(p: TwitchAdBlock.Media) = p.segs.last().uri.let { it.contains("/autoplay/") || it.contains("/picture-by-picture/") }

    /** Werbepause in der eigenen Sitzung und allen vollen Qualitäten: Der Player ist auf einer 360p-Brücke. */
    private fun onBridge(tw: FakeTwitch, events: MutableList<String>): Pair<TwitchAdBlock, Long> {
        val ab = player(tw, events)
        refresh(ab)
        tw.ads += listOf("native") + hq
        tw.head++
        val p = refresh(ab)
        assertTrue(p.segs.map { it.uri }.toString(), isBridge(p))
        return ab to p.segs.last().seq
    }

    @Test
    fun backToOwnSessionWhileTheAdIsStillInTheWindow() {
        val tw = FakeTwitch()
        val events = CopyOnWriteArrayList<String>()
        val (ab, seq) = onBridge(tw, events)
        tw.ads -= "native"
        tw.tailLive += "native" // am Ende wieder Live-Stücke, davor noch die Werbung
        tw.head++
        val p = refresh(ab)
        assertTrue("eigene Sitzung statt weiter 360p: ${p.segs.map { it.uri }}", p.segs.last().uri.contains("/native/"))
        assertFalse("ohne die Werbestücke", p.segs.any { it.ad })
        assertFalse("und ohne die Werbe-Markierung", p.text.contains("stitched-ad"))
        assertEquals(0, hold(p))
        assertTrue("Nummern steigen weiter", p.segs.last().seq > seq)
        assertTrue(events.toString(), events.contains("AdEnd"))
        assertTrue("Brücken-Hinweis verschwindet: $events", events.any { it.contains("Bridge(on=false)") })
        // danach läuft es auf der eigenen Sitzung weiter
        tw.tailLive.clear()
        tw.ads.clear()
        var before = p.segs.last().seq
        repeat(3) {
            tw.head++
            val q = refresh(ab)
            assertTrue(q.segs.last().uri.contains("/native/"))
            assertTrue("Nummern steigen nur", q.segs.last().seq > before)
            before = q.segs.last().seq
        }
    }

    @Test
    fun staysOnTheBridgeUntilEnoughLiveSegmentsFollowTheAd() {
        val tw = FakeTwitch()
        val (ab, _) = onBridge(tw, ArrayList())
        tw.ads -= "native"
        tw.tailLive += "native"
        tw.liveTail = 1 // erst ein Live-Stück hinter der Werbung
        tw.head++
        val p = refresh(ab)
        assertTrue("bleibt vorerst auf der Brücke: ${p.segs.map { it.uri }}", isBridge(p))
        assertFalse(p.segs.any { it.ad })
        tw.liveTail = 2
        tw.head++
        val q = refresh(ab)
        assertTrue("mit zwei Live-Stücken zurück: ${q.segs.map { it.uri }}", q.segs.last().uri.contains("/native/"))
        assertFalse(q.segs.any { it.ad })
    }

    @Test
    fun onlyTheAdMarkerLeftAndTheAdTimeIsOver() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList())
        refresh(ab)
        tw.tagsOnly += "native"
        tw.head++
        val p = refresh(ab)
        assertTrue(p.segs.last().uri.contains("/native/"))
        assertFalse("Markierung herausgefiltert", p.text.contains("stitched-ad"))
        assertTrue("keine Ersatz-Sitzung nötig: ${tw.tokenRequests}", tw.tokenRequests.isEmpty())
        assertEquals("alte Werbung wird nicht noch einmal gemeldet", 0, tw.spoofCalls)
    }

    @Test
    fun adMarkerWhoseTimeIsStillRunning() {
        val tw = FakeTwitch()
        tw.adSeconds = 100_000.0 // Werbung läuft laut Markierung noch – auch wenn kein Stück markiert ist
        val ab = player(tw, ArrayList())
        refresh(ab)
        tw.tagsOnly += "native"
        tw.head++
        val p = refresh(ab)
        assertFalse("vorsichtshalber nicht die eigene Sitzung", p.segs.last().uri.contains("/native/"))
        assertTrue(tw.tokenRequests.isNotEmpty())
    }

    @Test
    fun oldAdFurtherUpInTheWindowIsNotReportedAgain() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList())
        refresh(ab)
        tw.tailLive += "native"
        tw.head++
        val p = refresh(ab)
        assertEquals(0, tw.spoofCalls)
        assertTrue(p.segs.last().uri.contains("/native/"))
        assertFalse(p.segs.any { it.ad })
    }

    @Test
    fun formatIsKnownWhileAnOldAdIsStillInTheWindow() {
        // fMP4-Stream, der mit einer Start-Werbung beginnt, die noch im Fenster steht: Kommt gleich die nächste
        // Werbung und ist nichts werbefrei, passen die schwarzen MPEG-TS-Ersatzstücke nicht – also abdecken
        val tw = FakeTwitch()
        tw.fmp4 = true
        tw.tailLive += "native"
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events)
        assertTrue(refresh(ab).segs.last().uri.contains("/native/"))
        tw.tailLive.clear()
        tw.ads += listOf("native", "autoplay", "picture-by-picture") + hq
        tw.head++
        val p = refresh(ab)
        assertEquals("keine MPEG-TS-Ersatzstücke im fMP4-Stream", 0, hold(p))
        assertTrue(events.toString(), events.any { it.contains("Masked(hold=false,") })
    }

    // ---- Der Player darf nicht auf langsame Anfragen warten (sonst läuft sein Puffer leer und das Bild steht)

    @Test
    fun hangingBridgeDoesNotHoldUpThePlayer() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList())
        refresh(ab)
        tw.ads += listOf("native") + hq
        tw.slow["autoplay"] = 3000
        tw.head++
        val t0 = System.nanoTime()
        val p = refresh(ab)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("Antwort nach $ms ms", ms < 2000)
        assertTrue("die andere Brücke übernimmt: ${p.segs.map { it.uri }}", p.segs.last().uri.contains("/picture-by-picture/"))
        assertEquals("kein schwarzes Bild", 0, hold(p))
        assertFalse(p.segs.any { it.ad })
        // Solange die hängende Anfrage läuft, wird diese Brücke nicht noch einmal gefragt
        tw.ads += "picture-by-picture"
        tw.head++
        refresh(ab)
        // Die hängende Anfrage läuft im Hintergrund – unter Last kommt sie erst jetzt beim Server an (sonst ein
        // wackliger Test: "expected 1 but was null")
        val until = System.nanoTime() + 2_000_000_000L
        while (tw.fetched["autoplay"] == null && System.nanoTime() < until) Thread.sleep(10)
        Thread.sleep(100)
        assertEquals(1, tw.fetched["autoplay"])
    }

    @Test
    fun slowAdReportDoesNotHoldUpThePlayer() {
        val tw = FakeTwitch()
        tw.slowSpoofMs = 3000
        val ab = player(tw, ArrayList())
        refresh(ab)
        tw.ads += listOf("native") + hq
        tw.head++
        val t0 = System.nanoTime()
        val p = refresh(ab)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("Antwort nach $ms ms", ms < 2700)
        assertEquals("gemeldet wird trotzdem (im Hintergrund)", 1, tw.spoofCalls)
        assertFalse("Werbung weg (Brücke)", p.segs.any { it.ad })
        assertEquals(0, hold(p))
        refresh(ab)
        assertEquals("dieselbe Werbung nicht doppelt gemeldet", 1, tw.spoofCalls)
    }

    // ---- Start-Werbung: noch kein Live-Stück gesehen, das Format ist offen. Das schwarze Ersatz-Stück ist
    // MPEG-TS – in einem fMP4-Stream bricht es den Decoder (Absturz).

    private val everyone = listOf("native", "popout", "frontpage", "mobile_web", "site", "autoplay", "picture-by-picture")

    @Test
    fun preRollOnAnFmp4ChannelIsNeverHeldWithMpegTs() {
        val tw = FakeTwitch()
        tw.fmp4 = true
        tw.ads += everyone
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events)
        val p = refresh(ab)
        assertEquals("kein MPEG-TS-Stück im fMP4-Stream", 0, hold(p))
        assertTrue(events.toString(), events.any { it.contains("Masked(hold=false,") })
        tw.head++
        assertEquals(0, hold(refresh(ab)))
    }

    @Test
    fun preRollOnAnMpegTsChannelIsHeldBlack() {
        val tw = FakeTwitch()
        tw.ads += everyone
        val p = refresh(player(tw, ArrayList()))
        assertTrue(hold(p) > 0)
        assertTrue(p.segs.all { !it.ad || it.uri.startsWith(TwitchAdBlock.HOLD_URL) })
    }

    @Test
    fun aBackupTellsTheFormatWhenTheOwnPlaylistIsAllAds() {
        val tw = FakeTwitch()
        tw.adFmp4 = true // die Werbung kommt als fMP4, der Kanal ist MPEG-TS
        tw.ads += everyone
        everyone.drop(1).forEach { tw.adFrom[it] = tw.head - 2 } // die Ersatz-Sitzungen haben noch Live-Stücke
        val p = refresh(player(tw, ArrayList()))
        assertTrue("MPEG-TS erkannt: schwarzes Ersatzbild statt verdeckter Werbung", hold(p) > 0)
    }

    // ---- Kanalwechsel: ExoPlayer bricht das Laden per Unterbrechung ab

    @Test
    fun anInterruptedLoadStopsAtOnceInsteadOfHanging() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList())
        refresh(ab)
        tw.ads += listOf("native", "popout", "frontpage", "mobile_web", "site")
        tw.slow["autoplay"] = 3000
        tw.slow["picture-by-picture"] = 3000
        tw.head++
        var error: Throwable? = null
        val loader = Thread {
            try {
                ab.handle(media)
            } catch (e: Throwable) {
                error = e
            }
        }
        loader.start()
        Thread.sleep(150)
        val t0 = System.nanoTime()
        loader.interrupt()
        loader.join(5000)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertFalse("Laden hängt noch", loader.isAlive)
        assertTrue("schnell abgebrochen ($ms ms)", ms < 1000)
        assertTrue("Abbruch weitergegeben: $error", error is java.io.InterruptedIOException)
    }

    // ---- Speicher: Aufräumen darf die laufende Variante nicht erwischen

    @Test
    fun manyChannelsStayBoundedAndTheCurrentStreamKeepsWorking() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList())
        refresh(ab)
        repeat(500) { i ->
            ab.handle("https://usher.ttvnw.net/api/channel/hls/kanal$i.m3u8?token=kanal$i&sig=x")
            if (i % 50 == 0) refresh(ab) // der laufende Stream holt weiter seine Playlist
        }
        repeat(100) { ab.handle(usher) } // und verbindet sich oft neu
        val (channels, urls, tokens) = ab.cacheSizes()
        assertTrue("Kanäle: $channels", channels <= 4)
        assertTrue("Adressen: $urls", urls <= 20)
        assertTrue("Tokens: $tokens", tokens <= 30)
        tw.ads += listOf("native", "popout", "frontpage", "mobile_web", "site", "autoplay")
        tw.head++
        val p = refresh(ab)
        assertFalse("die Werbung wird weiter gefiltert", p.segs.any { it.ad })
    }

    // ---- Zeitstempel: laufen auf einer Zeitleiste ohne Sprung (ExoPlayer rechnet die Live-Kante danach)

    private fun assertSmoothTime(p: TwitchAdBlock.Media, seen: HashMap<Long, Pair<Long, Double>>, what: String) {
        for (s in p.segs) {
            assertTrue("$what: Stück ${s.seq} ohne Zeitstempel", s.tags.any { it.startsWith("#EXT-X-PROGRAM-DATE-TIME:") })
            seen[s.seq - 1]?.let { (pdt, dur) ->
                val jump = s.pdt!! - (pdt + (dur * 1000).toLong())
                assertTrue("$what: Zeitsprung von $jump ms vor Stück ${s.seq}", kotlin.math.abs(jump) <= 2)
            }
            seen[s.seq]?.let { assertEquals("$what: Stück ${s.seq} hat jetzt einen anderen Zeitstempel", it.first, s.pdt) }
            seen[s.seq] = s.pdt!! to s.dur
        }
    }

    @Test
    fun laggingBridgeKeepsTheTimeWithoutAJump() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList())
        val seen = HashMap<Long, Pair<Long, Double>>()
        assertSmoothTime(refresh(ab), seen, "vorher")
        tw.ads += listOf("native") + hq + "picture-by-picture"
        tw.lag["autoplay"] = 3 // 6 s hinter dem, was der Player hat: diese Sekunden kommen doppelt
        tw.head++
        val p = refresh(ab)
        assertTrue(p.segs.last().uri.contains("/autoplay/"))
        assertSmoothTime(p, seen, "Wechsel auf die Brücke")
        repeat(3) {
            tw.head++
            assertSmoothTime(refresh(ab), seen, "auf der Brücke")
        }
        tw.ads.clear()
        repeat(5) {
            tw.head++
            assertSmoothTime(refresh(ab), seen, "zurück zur eigenen Sitzung")
        }
        assertTrue(refresh(ab).segs.last().uri.contains("/native/"))
    }

    @Test
    fun blackHoldKeepsTheTimeAndLiveContinuesWithoutAJump() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList())
        val seen = HashMap<Long, Pair<Long, Double>>()
        assertSmoothTime(refresh(ab), seen, "vorher")
        tw.ads += everyone
        repeat(4) {
            tw.head++
            val p = refresh(ab)
            assertTrue(hold(p) > 0)
            assertSmoothTime(p, seen, "Ersatzbild")
        }
        tw.ads.clear()
        repeat(4) {
            tw.head++
            assertSmoothTime(refresh(ab), seen, "nach der Werbung")
        }
        assertTrue(refresh(ab).segs.last().uri.contains("/native/"))
    }

    @Test
    fun laggingBridgeWaitsOnceThenSwitches() {
        val tw = FakeTwitch()
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, config = classic.copy(lagWait = 60))
        val before = refresh(ab)
        tw.ads += listOf("native") + hq + "picture-by-picture"
        tw.lag["autoplay"] = 3
        tw.head++
        val w = refresh(ab)
        assertEquals("erst einmal nichts Neues (der Player hat noch Vorlauf)", before.segs.map { it.uri }, w.segs.map { it.uri })
        Thread.sleep(80)
        val p = refresh(ab)
        assertEquals(0, hold(p))
        assertTrue(p.segs.last().uri.contains("/autoplay/"))
    }

    // ---- Playlist-Proxy (Notlösung): erst wenn keine eigene Sitzung werbefrei ist

    private val px1 = "https://px1.example"
    private val px2 = "https://px2.example"

    private fun withLogin(clientId: String, block: () -> Unit) {
        val before = de.abilas.gxtube.twitch.TwitchApi.auth
        de.abilas.gxtube.twitch.TwitchApi.auth = { "geheim" to clientId }
        try {
            block()
        } finally {
            de.abilas.gxtube.twitch.TwitchApi.auth = before
        }
    }

    @Test
    fun proxyOnlyWhenTheBridgesFailAndWithoutLogin() = withLogin(TwitchAdBlock.WEB_CLIENT) {
        val tw = FakeTwitch()
        tw.proxies[px1] = "ok"
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, proxy = { TwitchAdBlock.Proxy("fallback", px1) })
        refresh(ab)
        tw.ads += listOf("native", "picture-by-picture")
        tw.head++
        refresh(ab)
        assertTrue("eine Brücke ist werbefrei: der Proxy erfährt nichts", tw.proxyCalls.isEmpty())
        tw.ads += everyone
        tw.head += 3
        val p = refresh(ab)
        assertEquals("kein schwarzes Bild", 0, hold(p))
        assertTrue(p.segs.map { it.uri }.toString(), p.segs.last().uri.contains("/proxy/"))
        assertEquals(1, tw.proxyCalls.size)
        val (url, headers) = tw.proxyCalls[0]
        assertEquals("https://px1.example/live/streamer?allow_source=true&allow_audio_only=true&fast_bread=true", url)
        assertTrue("keine Anmeldung, keine Geräte-ID: $headers", headers.keys.none { it.equals("Authorization", true) || it.contains("Device", true) || it.equals("Cookie", true) })
        assertTrue(events.toString(), events.any { it.contains("BackupUsed(type=proxy)") })
    }

    @Test
    fun proxyOffMeansBlackAndNoRequestToThirdParties() {
        val tw = FakeTwitch()
        tw.proxies[px1] = "ok"
        val ab = player(tw, ArrayList(), proxy = { TwitchAdBlock.Proxy("off", px1) })
        refresh(ab)
        tw.ads += everyone
        tw.head++
        assertTrue(hold(refresh(ab)) > 0)
        assertTrue(tw.proxyCalls.isEmpty())
    }

    @Test
    fun proxyWithForeignAddressesIsNeverUsed() {
        val tw = FakeTwitch()
        tw.proxies[px1] = "evil"
        tw.proxies[px2] = "ok"
        val ab = player(tw, ArrayList(), proxy = { TwitchAdBlock.Proxy("fallback", "$px1 $px2") })
        refresh(ab)
        tw.ads += everyone
        tw.head++
        val p = refresh(ab)
        assertTrue(p.segs.none { it.uri.contains("evil.example") })
        assertTrue(p.segs.last().uri.contains("/proxy/"))
        assertEquals(px2, ab.proxyGoodForTest())
        assertFalse(TwitchAdBlock.trustedMaster("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nhttps://evil.example/a.m3u8\n"))
        assertFalse("nur https", TwitchAdBlock.trustedMaster("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nhttp://x.hls.ttvnw.net/a.m3u8\n"))
        assertFalse(TwitchAdBlock.trustedMaster("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nhttps://x.hls.ttvnw.net.evil.example/a.m3u8\n"))
        assertTrue(TwitchAdBlock.trustedMaster("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nhttps://euc11.playlist.ttvnw.net/v1/playlist/a.m3u8\n"))
        assertEquals(TwitchAdBlock.DEFAULT_PROXIES, TwitchAdBlock.parseProxyUrls("http://offen.example quatsch"))
    }

    @Test
    fun theLastGoodProxyFirstTheOthersOnlyIfItFails() {
        val tw = FakeTwitch()
        tw.proxies[px1] = "fail"
        tw.proxies[px2] = "ok"
        val ab = player(tw, ArrayList(), proxy = { TwitchAdBlock.Proxy("fallback", "$px1, $px2") })
        ab.proxyMaster("streamer")
        // Der zweite kann schon geantwortet haben, bevor die Anfrage an den ersten auch nur losging
        for (i in 0 until 100) if (synchronized(tw.proxyCalls) { tw.proxyCalls.size } < 2) Thread.sleep(20)
        assertEquals("beim ersten Mal alle gleichzeitig", setOf(px1, px2), tw.proxyCalls.map { c -> tw.proxies.keys.first { c.first.startsWith(it) } }.toSet())
        tw.proxyCalls.clear()
        tw.proxies[px1] = "ok"
        ab.proxyMaster("streamer")
        assertEquals("danach nur der gute", listOf(px2), tw.proxyCalls.map { c -> tw.proxies.keys.first { c.first.startsWith(it) } })
        assertEquals(
            "https://my.proxy/hls/a%20b.m3u8?x=1&allow_source=true&allow_audio_only=true&fast_bread=true",
            TwitchAdBlock.proxyMasterUrl("https://my.proxy/hls/{channel}.m3u8?x=1", "a b"),
        )
    }

    @Test
    fun proxyWithAdsIsPausedAndTheAdHeldBlack() {
        val tw = FakeTwitch()
        tw.proxies[px1] = "ads"
        val ab = player(tw, ArrayList(), proxy = { TwitchAdBlock.Proxy("fallback", px1) })
        refresh(ab)
        tw.ads += everyone
        tw.head++
        val p = refresh(ab)
        assertTrue(hold(p) > 0)
        assertTrue(p.segs.none { it.uri.contains("/proxyads/") })
        assertTrue(ab.proxyPausedForTest(px1))
    }

    @Test
    fun aProxyWithAdsIsSkippedForTheNextAdFreeOneInTheSameRequest() {
        val tw = FakeTwitch()
        tw.proxies[px1] = "ads"
        tw.proxies[px2] = "ok"
        val ab = player(tw, ArrayList(), proxy = { TwitchAdBlock.Proxy("fallback", "$px1 $px2") })
        refresh(ab)
        tw.ads += everyone
        tw.head++
        val p = refresh(ab)
        assertEquals("kein schwarzes Bild, obwohl ein Proxy selbst Werbung hat", 0, hold(p))
        assertTrue(p.segs.last().uri.contains("/proxy/"))
        // px1 prüft im Hintergrund noch zu Ende (px2 hat das Rennen schon gewonnen)
        val until = System.currentTimeMillis() + 2000
        while (!ab.proxyPausedForTest(px1) && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue("der Proxy mit Werbung pausiert", ab.proxyPausedForTest(px1))
        assertEquals(px2, ab.proxyGoodForTest())
    }

    @Test
    fun aProxyThatGetsAnAdMidBreakHandsOverRightAwayNotAfter20SecondsOfBlack() {
        val tw = FakeTwitch()
        tw.proxies[px1] = "fail"
        tw.proxies[px2] = "ok"
        val ab = player(tw, ArrayList(), proxy = { TwitchAdBlock.Proxy("fallback", "$px1 $px2") })
        refresh(ab)
        tw.ads += everyone
        tw.head++
        assertTrue(refresh(ab).segs.last().uri.contains("/proxy/"))
        assertEquals(px2, ab.proxyGoodForTest())
        // px2 bekommt selbst Werbung, px1 ist wieder da (eigene Sitzung)
        tw.ads += "proxy"
        tw.proxies[px1] = "ok:proxy1"
        ab.unpauseProxiesForTest()
        tw.head++
        val p = refresh(ab)
        assertEquals(0, hold(p))
        assertTrue("gleich der andere Proxy: ${p.segs.last().uri}", p.segs.last().uri.contains("/proxy1/"))
        assertTrue(ab.proxyPausedForTest(px2))
    }

    @Test
    fun whenAllProxiesArePausedTheyAreAskedAgainOnceTheFirstMayWithoutAGrowingWait() {
        val tw = FakeTwitch()
        tw.proxies[px1] = "fail"
        val ab = player(tw, ArrayList(), proxy = { TwitchAdBlock.Proxy("fallback", px1) })
        refresh(ab)
        tw.ads += everyone
        repeat(4) { i ->
            tw.head++
            assertTrue(hold(refresh(ab)) > 0)
            // früher: 5, 10, 20, 40 … s Wartezeit obendrauf
            val wait = ab.retryInForTest("proxy")
            assertTrue("Wartezeit nach ${i + 1} Fehlern: $wait ms", wait <= 20_500)
            ab.unpauseProxiesForTest()
            ab.retryNowForTest("proxy")
        }
        tw.proxies[px1] = "ok"
        tw.head++
        assertTrue(refresh(ab).segs.last().uri.contains("/proxy/"))
    }

    @Test
    fun afterBlackTheProxyIsAskedAlongsideNotOnlyAfterTheSlowBridges() {
        val tw = FakeTwitch()
        tw.proxies[px1] = "fail"
        val ab = player(tw, ArrayList(), proxy = { TwitchAdBlock.Proxy("fallback", px1) })
        refresh(ab)
        tw.ads += everyone
        tw.head++
        assertTrue("schwarz: Proxy kaputt", hold(refresh(ab)) > 0)
        tw.proxies[px1] = "ok"
        ab.unpauseProxiesForTest()
        ab.retryNowForTest("proxy")
        // die Ersatz-Sitzungen antworten langsam
        val backups = everyone - "native"
        backups.forEach { tw.slow[it] = 1500L; ab.retryNowForTest(it) }
        tw.head++
        val t0 = System.currentTimeMillis()
        val p = refresh(ab)
        assertTrue(p.segs.last().uri.contains("/proxy/"))
        val askedAfter = synchronized(tw.proxyCalls) { tw.proxyCallTimes.last() } - t0
        assertTrue("Proxy erst nach $askedAfter ms gefragt", askedAfter in 0..400)
    }

    @Test
    fun defaultProxiesAreOnlyLuminousBecauseCdnPerfprodAnswersWithACloudflareWall() {
        assertEquals(listOf("https://eu.luminous.dev", "https://eu2.luminous.dev", "https://as.luminous.dev"), TwitchAdBlock.DEFAULT_PROXIES)
    }

    @Test
    fun proxyAlwaysTakesTheMasterPlaylistFromTheProxy() {
        val tw = FakeTwitch()
        tw.proxies[px1] = "ok"
        val ab = TwitchAdBlock(tw.client, { ByteArray(188) }, { true }, { TwitchAdBlock.Proxy("always", px1) }, classic)
        val m = String(ab.handle(usher)!!)
        assertTrue(m, m.contains("/v1/playlist/proxy-720.m3u8"))
        assertEquals("Twitch selbst nicht gefragt", 0, tw.usherCalls)
        val url = "https://video-weaver.example.hls.ttvnw.net/v1/playlist/proxy-720.m3u8"
        assertTrue(TwitchAdBlock.parseMedia(String(ab.handle(url)!!), url).segs.last().uri.contains("/proxy/"))
        // Proxy kaputt: wie immer von Twitch
        val tw2 = FakeTwitch()
        tw2.proxies[px1] = "fail"
        val ab2 = TwitchAdBlock(tw2.client, { ByteArray(188) }, { true }, { TwitchAdBlock.Proxy("always", px1) }, classic)
        assertTrue(String(ab2.handle(usher)!!).contains("native-720"))
        assertEquals(1, tw2.usherCalls)
    }

    @Test
    fun proxySettingTakesEffectRightAway() {
        val tw = FakeTwitch()
        tw.proxies[px1] = "ok"
        var mode = "off"
        val ab = player(tw, ArrayList(), proxy = { TwitchAdBlock.Proxy(mode, px1) })
        refresh(ab)
        tw.ads += everyone
        tw.head++
        assertTrue(hold(refresh(ab)) > 0)
        mode = "fallback"
        tw.head++
        assertTrue(refresh(ab).segs.last().uri.contains("/proxy/"))
    }

    // ---- Token: andere Player-Typen, eigene Geräte-ID, gespeicherte Abfrage

    @Test
    fun storedQueryWhenTwitchRefusesTheQueryText() {
        val tw = FakeTwitch()
        tw.rejectTemplate = true
        val ab = player(tw, ArrayList())
        refresh(ab)
        tw.ads += listOf("native") + hq
        tw.head++
        val p = refresh(ab)
        assertEquals(0, hold(p))
        assertTrue(isBridge(p))
        assertTrue(tw.tokenCalls.any { it.second == "PlaybackAccessToken" })
    }

    @Test
    fun appConfigTvSessionWithItsOwnClientIdAndOwnDeviceIds() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList(), config = TwitchAdBlock.Config(prewarmDelay = 60_000))
        refresh(ab)
        // alle mit Werbung außer der TV-Sitzung
        tw.ads += prodAll.filter { it != "tv" }
        tw.head++
        refresh(ab)
        repeat(4) {
            Thread.sleep(20)
            tw.head++
            refresh(ab)
        }
        val tv = tw.tokenCalls.firstOrNull { it.first == "tv" }
        assertTrue(tw.tokenRequests.toString(), tv != null)
        assertEquals(TwitchAdBlock.TV_CLIENT, tv!!.third["Client-ID"])
        val devices = tw.tokenCalls.map { it.third["X-Device-Id"]!! }
        assertTrue("nie die gemeinsame Geräte-ID", devices.none { it == TwitchAdBlock.sharedDeviceId })
        assertEquals("jede Sitzung ihre eigene", devices.size, devices.toSet().size)
        assertTrue("wie ein Browser", tw.tokenCalls.all { it.third["User-Agent"]?.startsWith("Mozilla/") == true })
    }

    @Test
    fun aBackupWithAdsGetsANewDeviceIdNextTime() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList(), config = classic.copy(freshIdentity = true, lqAdCooldown = 0))
        refresh(ab)
        tw.ads += everyone
        tw.head++
        refresh(ab)
        tw.head++
        refresh(ab)
        val auto = tw.tokenCalls.filter { it.first == "autoplay" }.map { it.third["X-Device-Id"] }
        assertTrue(auto.toString(), auto.size >= 2 && auto[0] != auto[1])
    }

    @Test
    fun prewarmOpensTheBridgesBeforeTheFirstAd() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList(), config = TwitchAdBlock.Config(prewarmDelay = 5, keepaliveInterval = 60_000))
        refresh(ab)
        val deadline = System.currentTimeMillis() + 3000
        val want = listOf("autoplay/android", "autoplay/ios", "channel_home_live/web", "dashboard/web")
        // Eine erst jetzt geöffnete Brücke braucht drei Anfragen (Token, Master, Playlist), eine vorgewärmte nur eine. Hier
        // antwortet alles sofort – ohne diese Verzögerung entschiede unter Last der Zufall, welche zuerst da ist.
        tw.slow["picture-by-picture"] = 300
        while (System.currentTimeMillis() < deadline && !synchronized(tw.tokenRequests) { tw.tokenRequests.containsAll(want) }) Thread.sleep(10)
        assertTrue(tw.tokenRequests.toString(), tw.tokenRequests.containsAll(want))
        Thread.sleep(50)
        val before = tw.tokenRequests.size
        tw.ads += listOf("native", "channel_home_live", "dashboard", "mobile_feed", "popout", "site", "mobile_web", "tv", "frontpage", "embed")
        tw.head++
        val p = refresh(ab)
        assertTrue(p.segs.last().uri, p.segs.last().uri.contains("/autoplay/"))
        assertTrue("kein neues Token für die vorgewärmten Brücken", synchronized(tw.tokenRequests) { tw.tokenRequests.drop(before) }.none { it.startsWith("autoplay/") })
    }

    // ---- Ad-Spoofing: noch einmal schauen, angekündigte Werbung, Reihenfolge, Zusammenfassung

    @Test
    fun adSpoofingLooksOnceMoreWhenTwitchTakesAMoment() {
        val tw = FakeTwitch()
        tw.clearAfterSpoofMs = 15
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, config = classic.copy(spoofSettle = 60))
        refresh(ab)
        tw.ads += "native"
        tw.head++
        val p = refresh(ab)
        assertTrue("keine Ersatz-Sitzung: ${tw.tokenRequests}", tw.tokenRequests.isEmpty())
        assertTrue(p.segs.last().uri.contains("/native/"))
        assertTrue(events.toString(), events.any { it.contains("Summary") && it.contains("spoofed=true") })
    }

    @Test
    fun announcedAdIsReportedRightAway() {
        for (early in listOf(true, false)) {
            val tw = FakeTwitch()
            val ab = player(tw, ArrayList(), config = classic.copy(earlySpoof = early))
            refresh(ab)
            tw.tagsOnly += "native"
            tw.adStart = T0 + (tw.head + 3) * 2000L // beginnt erst hinter dem Live-Ende
            tw.head++
            refresh(ab)
            Thread.sleep(100)
            assertEquals("früh melden: $early", if (early) 1 else 0, tw.spoofCalls)
        }
    }

    @Test
    fun adSpoofingOrderAnonymousFirstWithTvLoginViewerFirstWithWebLogin() {
        for ((client, firstAuth) in listOf(TwitchAdBlock.TV_CLIENT to false, TwitchAdBlock.WEB_CLIENT to true)) {
            withLogin(client) {
                val tw = FakeTwitch()
                tw.spoofFails = true
                val ab = player(tw, ArrayList())
                refresh(ab)
                tw.ads += "native"
                tw.head++
                refresh(ab)
                assertEquals("beide Wege versucht", 2, tw.spoofCalls)
                assertEquals(client, firstAuth, tw.spoofHeaders[0].containsKey("Authorization"))
            }
        }
    }

    @Test
    fun summaryAtTheEndOfEveryAdBreak() {
        val tw = FakeTwitch()
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events)
        refresh(ab)
        tw.ads += listOf("native") + hq
        tw.head++
        refresh(ab)
        tw.ads.clear()
        repeat(4) {
            tw.head++
            refresh(ab)
        }
        val sum = events.firstOrNull { it.startsWith("Summary") }
        assertTrue(events.toString(), sum != null && (sum.contains("autoplay=") || sum.contains("picture-by-picture=")) && sum.contains("hold=0"))
    }

    // ---- Aufzeichnung statt schwarz: die laufende Aufzeichnung des Streams (Archiv-VOD)

    private fun archived(p: TwitchAdBlock.Media) = p.segs.filter { it.uri.startsWith(ARCHIVE_BASE) }

    /** Anfragen im Test liegen Millisekunden auseinander statt Sekunden: jede Playlist frisch holen */
    private val withArchive = classic.copy(archive = true, archiveRefresh = 0, archiveQuiet = 0)

    private fun noAds(p: TwitchAdBlock.Media) = p.segs.none { it.ad && !it.uri.startsWith(TwitchAdBlock.HOLD_URL) }

    @Test
    fun archiveContinuesTheStreamInsteadOfBlackAndThenGoesBackLive() {
        val tw = FakeTwitch().apply { archive = FakeArchive(); head = 53 } // der Player hat die Live-Stücke bis 106 s
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, config = withArchive)
        val seen = HashMap<Long, Pair<Long, Double>>()
        val before = refresh(ab)
        assertSmoothTime(before, seen, "vorher")
        tw.ads += everyone
        tw.head++ // Live-Ende 108 s, die Aufzeichnung reicht bis 100 s: das Gesehene hat sie noch nicht eingeholt
        var p = refresh(ab)
        assertEquals("nicht schwarz: der Player spielt erst seinen Puffer", 0, hold(p))
        assertEquals("die Playlist bleibt, wie sie war – keine Werbung", before.segs.last().uri, p.segs.last().uri)
        assertSmoothTime(p, seen, "Puffer")
        tw.head = 57 // Live-Ende 114 s: das Stück 100–110 s der Aufzeichnung ist da
        p = refresh(ab)
        val first = archived(p).first()
        assertEquals("gleiche Qualität, ab dem Stück mit der ersten ungesehenen Sekunde", "${ARCHIVE_BASE}720p60/10.ts", first.uri)
        assertTrue("Wechsel der Quelle als Bruch markiert", first.disc)
        assertTrue(noAds(p))
        assertSmoothTime(p, seen, "Wechsel zur Aufzeichnung")
        assertTrue(events.toString(), events.any { it.startsWith("Archive(on=true") })
        assertTrue(events.toString(), "BackupUsed(type=archive)" in events)
        var seq = p.segs.last().seq
        repeat(6) {
            tw.head++
            p = refresh(ab)
            assertSmoothTime(p, seen, "Aufzeichnung")
            assertTrue("Nummern steigen nur", p.segs.last().seq >= seq)
            assertEquals("kein schwarzes Bild", 0, hold(p))
            assertTrue(noAds(p))
            seq = p.segs.last().seq
        }
        assertTrue("das nächste Stück der Aufzeichnung: ${p.segs.last().uri}", p.segs.last().uri.endsWith("/720p60/11.ts"))
        assertFalse("nie schwarz oder verdeckt: $events", events.any { it.startsWith("Masked") })
        assertEquals("nur einmal gesucht", 1, tw.archiveCalls)
        tw.ads.clear()
        var back: String? = null
        repeat(3) {
            tw.head++
            p = refresh(ab)
            assertSmoothTime(p, seen, "zurück")
            back = back ?: p.segs.firstOrNull { it.seq > seq && it.uri.contains("/native/") }?.uri
        }
        // die Aufzeichnung kam bis 120 s; 100–106 s kamen doppelt: Die eigene Sitzung geht bei 126 s weiter, nicht bei 120 s
        assertEquals("https://video-edge.example/native/63.ts", back)
        assertTrue(refresh(ab).segs.last().uri.contains("/native/"))
        assertTrue(events.toString(), events.any { it.startsWith("Archive(on=false") })
        assertTrue(events.toString(), events.any { it.startsWith("Summary") && it.contains("archive=") && it.contains("hold=0") })
    }

    @Test
    fun archiveAfterAPreRollAndBackToTheLiveEdge() {
        val tw = FakeTwitch().apply { archive = FakeArchive(); head = 53; ads += everyone }
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, config = withArchive)
        val seen = HashMap<Long, Pair<Long, Double>>()
        var p = refresh(ab)
        assertTrue("die Aufzeichnung wird erst gesucht: schwarz", hold(p) > 0)
        assertSmoothTime(p, seen, "Start")
        tw.head = 55
        p = refresh(ab)
        assertEquals("noch nichts gesehen: ab dem zweitneuesten Stück (Vorlauf)", "${ARCHIVE_BASE}720p60/8.ts", archived(p).firstOrNull()?.uri)
        assertSmoothTime(p, seen, "Aufzeichnung")
        repeat(3) {
            tw.head += 2
            p = refresh(ab)
            assertSmoothTime(p, seen, "Aufzeichnung")
        }
        assertEquals("während der Aufzeichnung wird nichts aufgeholt", 0L, ab.clockAhead)
        val seq = p.segs.last().seq
        tw.ads.clear()
        tw.head = 63
        p = refresh(ab)
        assertSmoothTime(p, seen, "zurück")
        assertEquals("gleich ans Live-Ende", "https://video-edge.example/native/62.ts", p.segs.firstOrNull { it.seq > seq && it.uri.contains("/native/") }?.uri)
        // Die Uhr des Players lief über die Aufzeichnung hinweg weiter und geht der Sendezeit jetzt vor: So viel mehr als
        // gedacht liegt er zurück – das muss die Aufhol-Regelung wissen
        val live = p.segs.last { it.uri.contains("/native/") }
        val real = T0 + live.uri.substringAfterLast('/').removeSuffix(".ts").toLong() * 2000
        assertEquals(live.pdt!! - real, ab.clockAhead)
        assertTrue("${ab.clockAhead}", ab.clockAhead > 10_000)
    }

    @Test
    fun newestArchiveSegmentAgainInsteadOfBlack() {
        val tw = FakeTwitch().apply { archive = FakeArchive(); head = 53 }
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, config = withArchive.copy(archiveKeep = 30))
        val seen = HashMap<Long, Pair<Long, Double>>()
        assertSmoothTime(refresh(ab), seen, "vorher")
        tw.ads += everyone
        tw.head++
        assertEquals("erst der Puffer", 0, hold(refresh(ab)))
        Thread.sleep(40)
        var p = refresh(ab)
        assertEquals("Puffer aufgebraucht: trotzdem nicht schwarz: $events", 0, hold(p))
        assertEquals("das neueste Stück der Aufzeichnung (bis 100 s)", "${ARCHIVE_BASE}720p60/9.ts", archived(p).firstOrNull()?.uri)
        assertSmoothTime(p, seen, "Wiederholung")
        tw.head = 57
        p = refresh(ab)
        assertEquals("weiter mit dem nächsten Stück", "${ARCHIVE_BASE}720p60/10.ts", archived(p).last().uri)
        assertEquals("nur einmal wiederholt", 1, archived(p).count { it.uri.endsWith("/9.ts") })
        assertSmoothTime(p, seen, "Aufzeichnung")
        val seq = p.segs.last().seq
        tw.ads.clear()
        tw.head++
        p = refresh(ab)
        assertSmoothTime(p, seen, "zurück")
        assertEquals("gleich das neueste Live-Stück (114 s) statt 110 s", "https://video-edge.example/native/57.ts", p.segs.firstOrNull { it.seq > seq }?.uri)
    }

    @Test
    fun waitsForTheArchiveWhileThePlayerStillHasEnough() {
        val tw = FakeTwitch().apply { archive = FakeArchive(); head = 53 }
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, config = withArchive.copy(archiveKeep = 10))
        refresh(ab)
        tw.ads += everyone
        for (ms in listOf(9000L, 7000L, 4500L)) {
            tw.head++
            ab.ahead(ms)
            Thread.sleep(20) // länger als archiveKeep: der gemeldete Vorrat zählt
            val p = refresh(ab)
            assertEquals("$ms ms Vorrat: nichts doppelt, nichts schwarz", 0, hold(p) + archived(p).size)
            assertFalse("keine Werbung", p.segs.any { it.ad })
        }
        assertTrue(events.toString(), events.any { it.contains("erst den Puffer (") })
        ab.ahead(1500)
        val p = refresh(ab)
        assertEquals(0, hold(p))
        assertTrue("der Vorrat geht zu Ende: jetzt aus der Aufzeichnung", archived(p).isNotEmpty())
    }

    @Test
    fun noJumpBackFromTheArchiveToLiveSegmentsBeforeTheAd() {
        val tw = FakeTwitch().apply { archive = FakeArchive(lag = 5000); head = 57 }
        val ab = player(tw, ArrayList(), config = withArchive.copy(archiveKeep = 0))
        refresh(ab)
        tw.ads += everyone
        everyone.forEach { tw.adFrom[it] = 57 } // davor stehen noch Live-Stücke im Fenster
        val played = LinkedHashMap<Long, String>()
        repeat(4) {
            tw.head++
            refresh(ab).segs.forEach { played.putIfAbsent(it.seq, it.uri.split('/').takeLast(2).joinToString("/")) }
        }
        val uris = played.values.toList()
        assertEquals("nichts zweimal: $uris", uris.size, uris.toSet().size)
        val archive = uris.indexOfFirst { it.startsWith("720p60/") }
        assertTrue("aus der Aufzeichnung: $uris", archive >= 0)
        assertFalse("nicht zurück: $uris", uris.drop(archive).any { it.startsWith("native/") })
    }

    @Test
    fun qualityChangeOnTheArchiveKeepsNumbersAndTimes() {
        val tw = FakeTwitch().apply { archive = FakeArchive(lag = 0); twoQualities = true; head = 57 }
        val ab = player(tw, ArrayList(), config = withArchive.copy(archiveKeep = 0))
        val low = media.replace("-720.", "-480.")
        fun refresh480() = TwitchAdBlock.parseMedia(String(ab.handle(low)!!), low)
        val seen = HashMap<Long, Pair<Long, Double>>()
        assertSmoothTime(refresh(ab), seen, "720p")
        tw.ads += everyone
        tw.head += 3
        assertSmoothTime(refresh(ab), seen, "720p aus der Aufzeichnung")
        val p = refresh480()
        assertTrue(p.segs.last().uri, p.segs.last().uri.contains("/480p30/"))
        assertTrue("mit dem, was davor lief", p.segs.size > 1)
        assertSmoothTime(p, seen, "480p") // der Abgleich der Zeitstempel gilt für alle Qualitäten
        tw.head += 5
        assertSmoothTime(refresh480(), seen, "480p, das nächste Stück")
        assertSmoothTime(refresh(ab), seen, "zurück zu 720p")
        tw.ads.clear()
        tw.head++
        assertSmoothTime(refresh480(), seen, "wieder live")
        assertSmoothTime(refresh(ab), seen, "wieder live in 720p")
    }

    @Test
    fun slowBackupsDoNotHoldUpThePlayerWhileTheArchiveIsReady() {
        val tw = FakeTwitch().apply { archive = FakeArchive(); head = 55 }
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, config = withArchive.copy(liveTry = 60, bridgeWait = 2500, search = 2500))
        refresh(ab)
        tw.ads += everyone
        (everyone - "native").forEach { tw.slow[it] = 2500L }
        tw.head++
        val began = System.currentTimeMillis()
        val p = refresh(ab)
        val took = System.currentTimeMillis() - began
        assertTrue("Antwort nach $took ms", took < 1500)
        assertEquals("nicht schwarz: $events", 0, hold(p))
        assertFalse("keine Werbung", p.segs.any { it.ad })
    }

    @Test
    fun archiveFarEnoughTakesOverAtOnce() {
        val tw = FakeTwitch().apply { archive = FakeArchive(lag = 0); head = 54 }
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, config = withArchive)
        val seen = HashMap<Long, Pair<Long, Double>>()
        assertSmoothTime(refresh(ab), seen, "vorher")
        tw.ads += everyone
        tw.head = 55
        val p = refresh(ab)
        assertEquals(0, hold(p))
        assertEquals("${ARCHIVE_BASE}720p60/10.ts", p.segs.last().uri)
        assertSmoothTime(p, seen, "Wechsel")
        assertFalse(events.toString(), events.any { it.startsWith("Masked") })
    }

    @Test
    fun fmp4ArchiveWithoutTimestampsGetsItsTimeFromTheLivePlaylist() {
        val tw = FakeTwitch().apply { archive = FakeArchive(); fmp4 = true; head = 53 }
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, config = withArchive)
        val seen = HashMap<Long, Pair<Long, Double>>()
        assertSmoothTime(refresh(ab), seen, "vorher")
        tw.ads += everyone
        tw.head = 57
        val p = refresh(ab)
        val first = archived(p).first()
        assertEquals("das Stück mit der ersten ungesehenen Sekunde – richtig eingeordnet", "${ARCHIVE_BASE}720p60/10.mp4", first.uri)
        assertTrue("mit dem Init-Stück der Aufzeichnung: ${first.map}", first.map.orEmpty().contains("${ARCHIVE_BASE}720p60/init-0.mp4"))
        assertSmoothTime(p, seen, "Wechsel")
        assertFalse("statt verdeckter Werbung: $events", events.any { it.startsWith("Masked") })
    }

    @Test
    fun archiveTimesFromElapsedSecondsOrTheLastWrite() {
        val tw = FakeTwitch().apply { archive = FakeArchive(); fmp4 = true; head = 57 }
        val base = "${ARCHIVE_BASE}720p60/index-dvr.m3u8"
        val live = TwitchAdBlock.parseArchive(tw.archivePlaylist(), base, T0)
        assertEquals(listOf(50L, 60L, 70L, 80L, 90L, 100L), live.segs.map { (it.pdt!! - T0) / 1000 })
        assertEquals("Nummern wie in der ganzen Aufzeichnung", listOf(5L, 6L, 7L, 8L, 9L, 10L), live.segs.map { it.seq })
        tw.head = 50
        val written = TwitchAdBlock.parseArchive(tw.archivePlaylist(), base, null)
        assertEquals("Ende des neuesten Stücks = Zeit des letzten Schreibens", T0 + 90_000, written.segs.last().end)
        assertFalse(written.header.joinToString(" "), written.header.any { Regex("PLAYLIST-TYPE|ELAPSED|TOTAL-SECS|TDTG").containsMatchIn(it) })
    }

    @Test
    fun channelWithoutArchiveIsHeldBlackAndAskedOnce() {
        val tw = FakeTwitch().apply { archive = FakeArchive(none = true) }
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, config = withArchive)
        refresh(ab)
        tw.ads += everyone
        repeat(4) {
            tw.head++
            assertTrue(hold(refresh(ab)) > 0)
        }
        assertEquals("einmal gefragt, dann Pause", 1, tw.archiveCalls)
        assertTrue(events.toString(), "Result(type=archive, result=fehler, detail=keine Aufzeichnung)" in events)
        assertFalse(events.any { it.startsWith("Archive(") })
        assertEquals("auf dem CDN jeder bekannte Host einmal", TwitchAdBlock.ARCHIVE_HOSTS.size, tw.cdnFetches.size)
    }

    @Test
    fun hiddenArchiveComesStraightFromTheCdn() {
        val tw = FakeTwitch().apply { archive = FakeArchive(lag = 0, hidden = true, cdnOffset = -1); head = 54 }
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, config = withArchive)
        val seen = HashMap<Long, Pair<Long, Double>>()
        assertSmoothTime(refresh(ab), seen, "vorher")
        tw.ads += everyone
        tw.head = 55
        val p = refresh(ab)
        assertEquals("kein schwarzes Bild", 0, hold(p))
        assertEquals("Startsekunde eine daneben gefunden, gleiche Qualität", "https://$CDN_HOST/${cdnDir(-1)}/720p60/10.ts", p.segs.last().uri)
        assertTrue(noAds(p))
        assertSmoothTime(p, seen, "Wechsel")
        assertTrue("ohne VOD-Token", tw.vodTokenCalls.isEmpty())
        assertTrue("nur beim Host des Kanals gesucht", tw.cdnFetches.all { it.startsWith("https://$CDN_HOST/") })
        tw.head += 5
        assertTrue(refresh(ab).segs.last().uri.endsWith("/720p60/11.ts"))
        assertEquals(1, tw.archiveCalls)
    }

    @Test
    fun cdnArchiveWithoutThePlayersQualityUsesTheNextLower() {
        val tw = FakeTwitch().apply { archive = FakeArchive(lag = 0, hidden = true, cdnMissing = listOf("720p60")); twoQualities = true; head = 54 }
        val ab = player(tw, ArrayList(), config = withArchive)
        refresh(ab)
        tw.ads += everyone
        tw.head = 55
        val p = refresh(ab)
        assertEquals(0, hold(p))
        assertEquals("https://$CDN_HOST/${cdnDir(0)}/480p30/10.ts", p.segs.last().uri)
    }

    @Test
    fun archiveInAnotherFormatOrFarBehindOrEndedIsNeverUsed() {
        for ((archive, reason) in listOf(
            FakeArchive(lag = 0, fmp4 = true, pdt = true) to "anderes Format",
            FakeArchive(lag = 45_000) to "zu weit hinter live",
            FakeArchive(lag = 0, ended = true) to "beendet",
        )) {
            val tw = FakeTwitch().apply { this.archive = archive }
            val events = CopyOnWriteArrayList<String>()
            val ab = player(tw, events, config = withArchive.copy(archiveMaxBehind = 30_000))
            refresh(ab)
            tw.ads += everyone
            tw.head += 5
            val p = refresh(ab)
            assertTrue(reason, hold(p) > 0)
            assertTrue(reason, archived(p).isEmpty())
            assertTrue("$reason: $events", events.any { it.startsWith("Result(type=archive, result=fehler") && it.contains(reason) })
        }
    }

    @Test
    fun adFreeLiveSessionGoesBeforeTheArchive() {
        val tw = FakeTwitch().apply { archive = FakeArchive(lag = 0) }
        val events = CopyOnWriteArrayList<String>()
        val ab = player(tw, events, config = withArchive.copy(lqAdCooldown = 0))
        val seen = HashMap<Long, Pair<Long, Double>>()
        assertSmoothTime(refresh(ab), seen, "vorher")
        tw.ads += everyone
        tw.head = 60
        var p = refresh(ab)
        assertTrue("erst die Aufzeichnung", archived(p).isNotEmpty())
        tw.ads -= "autoplay"
        tw.head++
        p = refresh(ab)
        assertTrue("live (360p) statt zeitversetzt: ${p.segs.last().uri}", p.segs.last().uri.contains("/autoplay/"))
        assertSmoothTime(p, seen, "Wechsel zur Brücke")
        assertTrue(events.indexOfFirst { it.startsWith("Archive(on=false") } in 0 until events.indexOf("Bridge(on=true)"))
    }

    @Test
    fun archiveSwitchedOffAsksNobody() {
        val tw = FakeTwitch().apply { archive = FakeArchive(lag = 0) }
        var on = false
        val ab = player(tw, ArrayList(), config = withArchive, archive = { on })
        refresh(ab)
        tw.ads += everyone
        tw.head += 5
        assertTrue(hold(refresh(ab)) > 0)
        assertEquals(0, tw.archiveCalls)
        on = true
        tw.head++
        assertTrue("wieder an: die Aufzeichnung übernimmt", archived(refresh(ab)).isNotEmpty())
    }

    @Test
    fun archiveIsSearchedAnonymouslyWithItsOwnDevice() = withLogin("web-client") {
        val tw = FakeTwitch().apply { archive = FakeArchive(lag = 0) }
        val ab = player(tw, ArrayList(), config = withArchive.copy(freshIdentity = true))
        refresh(ab)
        tw.ads += everyone
        tw.head += 5
        refresh(ab)
        assertEquals("ohne Anmeldung", null, tw.archiveHeaders["Authorization"])
        assertEquals("777", tw.vodTokenCalls.firstOrNull()?.first)
        assertEquals(null, tw.vodTokenCalls.first().second["Authorization"])
        val device = tw.archiveHeaders.entries.first { it.key.equals("X-Device-Id", true) }.value
        assertFalse("eigene Geräte-ID", device == TwitchAdBlock.sharedDeviceId)
    }

    @Test
    fun aHiccupOfTheAdFreeSourcePlaysTheBufferInsteadOfBlack() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList(), config = classic.copy(failKeep = 60))
        refresh(ab)
        tw.ads += listOf("native") + hq + "picture-by-picture"
        tw.head++
        val bridge = refresh(ab)
        assertTrue(bridge.segs.last().uri.contains("/autoplay/"))
        tw.failing += "autoplay"
        tw.head++
        val kept = refresh(ab)
        assertEquals("kein schwarzes Bild", 0, hold(kept))
        assertEquals("die Playlist bleibt, wie sie war", bridge.segs.last().uri, kept.segs.last().uri)
        tw.failing.clear()
        tw.head++
        assertEquals("antwortet wieder: ohne Schwarz weiter", 0, hold(refresh(ab)))
        // bleibt sie weg, kommt doch das Ersatzbild (nie die Werbung)
        tw.failing += "autoplay"
        tw.head++
        refresh(ab)
        Thread.sleep(80)
        tw.head++
        val p = refresh(ab)
        assertTrue(hold(p) > 0)
        assertTrue(noAds(p))
    }

    /** Ein Kanal, dessen Name "stitched" enthält: seine Aufzeichnung (der Name steht im Pfad) ist keine Werbung. */
    @Test
    fun channelNameInTheArchivePathIsNotAnAd() {
        val dir = "0123456789abcdef0123_stitched_girl_123456_1792000000"
        fun p(uri: String) = TwitchAdBlock.parseMedia("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:10.000,\n$uri\n", "https://$CDN_HOST/$dir/chunked/index-dvr.m3u8")
        assertFalse(p("5.ts").segs.single().ad)
        assertTrue(p("https://video-edge.example/stitched-ad/5.ts").segs.single().ad)
    }

    /** Die Einblendung (und die Stummschaltung) braucht, wo Werbung bzw. Schwarz auf der Uhr des Players liegt. */
    @Test
    fun maskedTellsWhereThePlayerSeesIt() {
        val tw = FakeTwitch()
        val masked = ArrayList<TwitchAdBlock.Event.Masked>()
        val ab = TwitchAdBlock(tw.client, { ByteArray(188) }, config = classic) { e -> if (e is TwitchAdBlock.Event.Masked) masked += e }
        ab.handle(usher)
        val end = refresh(ab).segs.last().end!!
        tw.ads += everyone
        repeat(3) {
            tw.head++
            refresh(ab)
        }
        assertEquals("ab dem ersten schwarzen Stück, nicht ab der Playlist", listOf(end, end, end), masked.map { it.from })
        assertTrue("wird mit jeder Abfrage länger", masked[0].until > end && masked[2].until > masked[0].until)
    }

    // ---- ExoPlayer: lädt oft genug nach und findet immer sein nächstes Stück

    @Test
    fun playlistsAreReloadedEveryTwoSeconds() {
        assertEquals("#EXTM3U\n#EXT-X-TARGETDURATION:2\nx", TwitchAdBlock.quickRefresh("#EXTM3U\n#EXT-X-TARGETDURATION:6\nx"))
        assertEquals("#EXTM3U\n#EXT-X-TARGETDURATION:1\nx", TwitchAdBlock.quickRefresh("#EXTM3U\n#EXT-X-TARGETDURATION:1\nx"))
    }

    @Test
    fun blackKeepsTheLastSegmentsAPlayerOnASlowLineStillNeeds() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList())
        val before = refresh(ab)
        tw.ads += everyone
        tw.head++
        val p = refresh(ab)
        assertTrue(hold(p) > 0)
        assertTrue("das letzte Live-Stück ist noch da: ${p.segs.map { it.uri }}", p.segs.any { it.uri == before.segs.last().uri })
        for (i in 1 until p.segs.size) assertEquals("lückenlos", p.segs[i - 1].seq + 1, p.segs[i].seq)
        val black = p.segs.last { it.uri.startsWith(TwitchAdBlock.HOLD_URL) }.seq
        tw.ads.clear()
        tw.head++
        val back = refresh(ab)
        assertTrue("und nach dem Schwarz auch dessen Ende: ${back.segs.map { it.seq }}", back.segs.any { it.seq == black })
    }

    // ---- dieselben Fälle mit den Einstellungen der App (Config())

    private val prodAll = listOf(
        "native", "channel_home_live", "dashboard", "mobile_feed", "popout", "site", "mobile_web", "tv", "frontpage", "embed", "thunderdome",
        "autoplay", "picture-by-picture",
    )

    @Test
    fun appConfigEverythingWithAdsIsHeldBlack() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList(), config = TwitchAdBlock.Config(prewarmDelay = 60_000))
        refresh(ab)
        tw.ads += prodAll
        tw.head++
        val p = refresh(ab)
        assertTrue(hold(p) > 0)
        assertTrue(p.segs.none { it.ad && !it.uri.startsWith(TwitchAdBlock.HOLD_URL) })
    }

    @Test
    fun appConfigAdSpoofingNoBackup() {
        val tw = FakeTwitch()
        tw.spoofClearsNativeAds = true
        val ab = player(tw, ArrayList(), config = TwitchAdBlock.Config(prewarmDelay = 60_000))
        refresh(ab)
        tw.ads += "native"
        tw.head++
        val p = refresh(ab)
        assertTrue(p.segs.last().uri.contains("/native/"))
        assertFalse(p.segs.any { it.ad })
    }

    @Test
    fun appConfigBridgeRightAwayFullQualitySoonAfter() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList(), config = TwitchAdBlock.Config(prewarmDelay = 60_000, hqDwell = 30, proof = 0))
        refresh(ab)
        tw.ads += prodAll.filter { it != "popout" && it != "autoplay" }
        tw.head++
        assertTrue("erst die Brücke", refresh(ab).segs.last().uri.contains("/autoplay/"))
        var p = refresh(ab)
        repeat(6) {
            Thread.sleep(20)
            tw.head++
            p = refresh(ab)
        }
        assertTrue("dann volle Qualität: ${p.segs.last().uri}", p.segs.last().uri.contains("/popout/"))
        assertEquals(2000L, TwitchAdBlock.Config().hqDwell)
    }

    // ---- Phase 2 (12/2026): gehaltene Ersatz-Sitzungen, Wachhalten, Rückkehr-Markierung, Ad-Spoofing, httpproxy://

    private fun waitFor(ms: Long = 3000, ok: () -> Boolean) {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline && !ok()) Thread.sleep(5)
    }

    @Test
    fun heldBackupTakesOverWithoutANewTokenOnceItsPreRollEnds() {
        val tw = FakeTwitch()
        val config = classic.copy(
            holdBackups = true, freshIdentity = true, backupTypes = listOf("popout", "autoplay"),
            heldRecheck = 10, rotateAfterAd = 60_000, adCooldown = 60_000, lqAdCooldown = 60_000,
        )
        val ab = player(tw, ArrayList(), config = config)
        refresh(ab)
        tw.ads += listOf("native", "popout", "autoplay")
        tw.head++
        val black = refresh(ab)
        assertTrue("zuerst schwarz, überall Werbung", hold(black) > 0)
        val tokens = tw.tokenCalls.size
        // Start-Werbung auf popout vorbei (Reste stehen noch oben im Fenster), die eigene Sitzung hat weiter Werbung
        tw.ads -= "popout"
        tw.tailLive += "popout"
        Thread.sleep(20)
        tw.head++
        val p = refresh(ab)
        // die schwarzen Stücke, die der Player schon kennt, bleiben noch in der Playlist – neu ist nur noch Live
        val fresh = p.segs.filter { it.seq > black.segs.last().seq }
        assertTrue("gleich kein schwarzes Bild mehr: ${fresh.map { it.uri }}", fresh.isNotEmpty() && fresh.all { it.uri.contains("/popout/") })
        assertFalse("ohne ihre alten Werbestücke", fresh.any { it.ad })
        assertEquals("kein neues Token (Sitzung gehalten)", tokens, tw.tokenCalls.size)
    }

    @Test
    fun heldBackupGetsANewDeviceIdOnlyAfterRotateAfterAd() {
        val tw = FakeTwitch()
        val config = classic.copy(holdBackups = true, freshIdentity = true, backupTypes = listOf("autoplay"), heldRecheck = 5, rotateAfterAd = 30, lqAdCooldown = 5)
        val ab = player(tw, ArrayList(), config = config)
        refresh(ab)
        tw.ads += listOf("native", "autoplay")
        tw.head++
        refresh(ab)
        fun auto() = synchronized(tw.tokenRequests) { tw.tokenCalls.filter { it.first == "autoplay" }.map { it.third["X-Device-Id"] } }
        val first = auto().single()
        Thread.sleep(10)
        tw.head++
        refresh(ab)
        assertEquals("vor rotateAfterAd kein neues Token", 1, auto().size)
        Thread.sleep(35)
        tw.head++
        refresh(ab)
        Thread.sleep(10)
        tw.head++
        refresh(ab)
        val devices = auto()
        assertTrue("danach ein neues Token: $devices", devices.size >= 2)
        assertTrue("mit neuer Geräte-ID", devices.last() != first)
    }

    @Test
    fun liveSegmentsWithOnlyAnAdMarkerAreNeverReplacedByBlack() {
        val tw = FakeTwitch()
        tw.adSeconds = 100_000.0 // die Markierung sagt "läuft noch", alle Stücke sind live
        val ab = player(tw, ArrayList(), config = classic.copy(backupTypes = listOf("popout", "autoplay")))
        refresh(ab)
        tw.tagsOnly += "native"
        tw.ads += listOf("popout", "autoplay")
        tw.head++
        val p = refresh(ab)
        assertEquals("kein schwarzes Bild über echten Live-Stücken", 0, hold(p))
        assertTrue(p.segs.last().uri.contains("/native/"))
        assertFalse("Markierung entfernt", p.text.contains("stitched-ad"))
    }

    @Test
    fun liveReturnMarkerEndsTheBreak() {
        val raw = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n" +
            "#EXT-X-DATERANGE:ID=\"stitched-ad-1\",CLASS=\"twitch-stitched-ad\",START-DATE=\"2026-12-11T00:10:00.000Z\",DURATION=90.0\n" +
            "#EXT-X-DATERANGE:ID=\"source-1\",CLASS=\"twitch-stream-source\",START-DATE=\"2026-12-11T00:10:15.000Z\",X-TV-TWITCH-STREAM-SOURCE=\"live\"\n" +
            "#EXTINF:2.000,live\nhttps://video-edge.example/native/10.ts\n"
        assertTrue(TwitchAdBlock.liveSourceAfterAd(raw))
        assertFalse("Rückkehr vor der Werbung zählt nicht", TwitchAdBlock.liveSourceAfterAd(raw.replace("00:10:15", "00:09:15")))
    }

    private fun jwt(payload: String) =
        "eyJhbGciOiJIUzUxMiJ9." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray()) + ".sig"

    private fun eventNames(body: String) = Regex("\"eventName\":\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }.toList()

    private fun adSessionIds(body: String) = kotlinx.serialization.json.Json.parseToJsonElement(body).let { it as kotlinx.serialization.json.JsonArray }.map {
        val input = it.jsonObject["variables"]!!.jsonObject["input"]!!.jsonObject
        kotlinx.serialization.json.Json.parseToJsonElement(input["eventPayload"]!!.jsonPrimitive.content).jsonObject["ad_session_id"]!!.jsonPrimitive.content
    }.toSet()

    @Test
    fun adSpoofingReadsTheAdSessionIdReportsBothWaysWithTvLoginAndJwtViewerAndEndsThePodLast() = withLogin(TwitchAdBlock.TV_CLIENT) {
        val tw = FakeTwitch()
        val ab = TwitchAdBlock(tw.client, { ByteArray(188) }, { true }, { TwitchAdBlock.Proxy() }, classic)
        val rads = jwt("{\"viewer\":\"123456\",\"session\":\"sess-jwt\",\"duration\":15}")
        fun pl(n: Int) = "#EXTM3U\n#EXT-X-DATERANGE:ID=\"stitched-ad-a$n\",CLASS=\"twitch-stitched-ad\",DURATION=15.0," +
            "X-TV-TWITCH-AD-AD-SESSION-ID=\"ad-sess-42\",X-TV-TWITCH-AD-RADS-TOKEN=\"$rads\",X-TV-TWITCH-AD-ROLL-TYPE=\"MIDROLL\"," +
            "X-TV-TWITCH-AD-POD-POSITION=\"${n - 1}\",X-TV-TWITCH-AD-POD-LENGTH=\"2\"\n"
        assertTrue(ab.notifyAdCompleteForTest(pl(1)))
        assertEquals("TV-Anmeldung + JWT-Zuschauer: angemeldet und anonym gleichzeitig", 2, tw.spoofCalls)
        assertEquals(setOf(true, false), tw.spoofHeaders.map { it.containsKey("Authorization") }.toSet())
        for (body in tw.spoofBodies) {
            assertFalse("bei Spot 1 von 2 noch kein Ende des Blocks", "video_ad_pod_complete" in eventNames(body))
            assertEquals(setOf("ad-sess-42"), adSessionIds(body))
        }
        assertTrue(ab.notifyAdCompleteForTest(pl(2)))
        assertEquals(4, tw.spoofCalls)
        for (body in tw.spoofBodies.drop(2)) assertTrue("bei Spot 2 von 2 das Ende des Blocks", "video_ad_pod_complete" in eventNames(body))
    }

    @Test
    fun adSpoofingWithWebLoginAndJwtViewerStaysSequentialLoggedInFirst() = withLogin(TwitchAdBlock.WEB_CLIENT) {
        val tw = FakeTwitch()
        val ab = TwitchAdBlock(tw.client, { ByteArray(188) }, { true }, { TwitchAdBlock.Proxy() }, classic)
        val pl = "#EXTM3U\n#EXT-X-DATERANGE:ID=\"stitched-ad-w1\",CLASS=\"twitch-stitched-ad\",DURATION=15.0," +
            "X-TV-TWITCH-AD-RADS-TOKEN=\"${jwt("{\"viewer\":\"123456\"}")}\",X-TV-TWITCH-AD-POD-POSITION=\"0\",X-TV-TWITCH-AD-POD-LENGTH=\"1\"\n"
        assertTrue(ab.notifyAdCompleteForTest(pl))
        assertEquals("der erste Weg klappt: kein zweiter", 1, tw.spoofCalls)
        assertEquals("OAuth geheim", tw.spoofHeaders[0]["Authorization"])
        assertEquals(setOf("123456"), setOf(TwitchAdBlock.decodeJwtPayload(jwt("{\"viewer\":\"123456\"}"))!!["viewer"]!!.jsonPrimitive.content))
    }

    @Test
    fun aBackupWithOnlyTheMarkerOfARunningAdIsNotAdFree() {
        val tw = FakeTwitch()
        tw.adSeconds = 100_000.0 // angekündigte bzw. laufende Werbung: Markierung im Fenster, alle Stücke live
        val ab = player(tw, ArrayList(), config = classic.copy(backupTypes = listOf("popout", "autoplay")))
        refresh(ab)
        tw.tagsOnly += listOf("native", "popout", "autoplay")
        tw.head++
        val p = refresh(ab)
        assertEquals("kein schwarzes Bild", 0, hold(p))
        assertTrue("keine 360p-Brücke mit derselben Markierung: ${p.segs.last().uri}", p.segs.last().uri.contains("/native/"))
    }

    @Test
    fun aBackupWithTheMarkerOfAFinishedAdIsUsableRightAway() {
        val tw = FakeTwitch()
        val ab = player(tw, ArrayList(), config = classic.copy(backupTypes = listOf("popout"), proof = 0))
        refresh(ab)
        tw.adStart = T0 - 600_000 // die Werbung ist lange vorbei, ihre Markierung steht noch im Fenster
        tw.tagsOnly += "popout"
        tw.ads += "native"
        tw.head++
        val p = refresh(ab)
        assertEquals(0, hold(p))
        assertTrue("popout übernimmt: ${p.segs.last().uri}", p.segs.last().uri.contains("/popout/"))
        assertFalse("ohne die Markierung", p.text.contains("stitched-ad"))
    }

    @Test
    fun keepaliveReopensARenewedSessionAndStopsForAnotherChannel() {
        val tw = FakeTwitch()
        val config = classic.copy(
            prewarm = true, keepalive = true, holdBackups = true, freshIdentity = true, backupTypes = listOf("autoplay", "popout"),
            prewarmDelay = 5, keepaliveInterval = 20, rotateAfterAd = 1, lqAdCooldown = 1, adCooldown = 1,
        )
        val ab = player(tw, ArrayList(), config = config)
        refresh(ab)
        tw.ads += "autoplay"
        fun auto() = synchronized(tw.tokenRequests) { tw.tokenCalls.filter { it.first == "autoplay" }.map { it.third["X-Device-Id"] } }
        var i = 0
        while (i++ < 40 && auto().size < 2) {
            Thread.sleep(15)
            tw.head++
            refresh(ab) // der Player fragt weiter (der Stream läuft)
        }
        val devices = auto()
        assertTrue("nach dem Erneuern wieder geöffnet: $devices", devices.size >= 2)
        assertTrue("mit neuer Geräte-ID", devices[0] != devices[1])
        assertTrue("läuft", ab.keepaliveForTest("live:streamer"))
        ab.handle("https://usher.ttvnw.net/api/channel/hls/other.m3u8?token=other&sig=x&supported_codecs=avc1")
        assertFalse("anderer Kanal: kein Wachhalten mehr für den alten", ab.keepaliveForTest("live:streamer"))
        tw.head++
        refresh(ab)
        assertTrue("zurück auf dem Kanal: läuft wieder", ab.keepaliveForTest("live:streamer"))
    }

    private val tokenJson = "{\"data\":{\"streamPlaybackAccessToken\":{\"value\":\"proxy\",\"signature\":\"sig\",\"authorization\":{\"isForbidden\":false}}}}"

    @Test
    fun alwaysWithAFailingHttpProxyPausesItAndLoadsDirectly() {
        val tw = FakeTwitch()
        val proxyMedia = ArrayList<String>()
        tw.viaProxy = { url, _ ->
            when {
                url.startsWith("https://gql.twitch.tv/") -> 200 to tokenJson
                url.contains("usher.ttvnw.net/") -> 200 to tw.master("proxy")
                else -> {
                    synchronized(proxyMedia) { proxyMedia += url }
                    502 to "" // hängt bzw. versagt
                }
            }
        }
        val ab = TwitchAdBlock(tw.client, { ByteArray(188) }, { true }, { TwitchAdBlock.Proxy("always", "httpproxy://px.example:2023") }, classic)
        val m = String(ab.handle(usher)!!)
        assertTrue(m, m.contains("/v1/playlist/proxy-720.m3u8"))
        assertEquals("Twitch selbst nicht gefragt", 0, tw.usherCalls)
        val url = "https://video-weaver.example.hls.ttvnw.net/v1/playlist/proxy-720.m3u8"
        assertTrue("direkt geladen", TwitchAdBlock.parseMedia(String(ab.handle(url)!!), url).segs.isNotEmpty())
        tw.head++
        assertTrue(TwitchAdBlock.parseMedia(String(ab.handle(url)!!), url).segs.isNotEmpty())
        assertEquals("ein pausierter Proxy wird nicht bei jeder Aktualisierung gefragt", 1, proxyMedia.size)
    }

    @Test
    fun httpProxyTunnelsTokenUsherAndEveryMediaPlaylistWithoutTheAccount() = withLogin(TwitchAdBlock.WEB_CLIENT) {
        val tw = FakeTwitch()
        tw.viaProxy = { url, headers ->
            assertTrue("kein Konto über den Proxy: $headers", headers.keys.none { it.equals("Authorization", true) || it.equals("Cookie", true) })
            when {
                url.startsWith("https://gql.twitch.tv/") -> 200 to tokenJson
                url.contains("usher.ttvnw.net/") -> 200 to "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=3422999,RESOLUTION=1280x720,CODECS=\"avc1.4D401F,mp4a.40.2\",FRAME-RATE=60.000\n" +
                    "https://eun11.playlist.ttvnw.net/v1/playlist/proxy-720.m3u8\n"
                url.contains("playlist.ttvnw.net/") -> 200 to tw.playlist("proxy")
                else -> 404 to ""
            }
        }
        val ab = player(tw, ArrayList(), config = classic.copy(backupTypes = listOf("autoplay")), proxy = { TwitchAdBlock.Proxy("fallback", "httpproxy://px.example:2023") })
        refresh(ab)
        tw.ads += listOf("native", "autoplay")
        tw.head++
        val p = refresh(ab)
        assertEquals("kein schwarzes Bild", 0, hold(p))
        assertTrue("werbefreie Playlist über den HTTP-Proxy: ${p.segs.last().uri}", p.segs.last().uri.contains("/proxy/"))
        val calls = synchronized(tw.viaProxyCalls) { tw.viaProxyCalls.toList() }
        assertTrue(calls.all { it.first == "httpproxy://px.example:2023" })
        assertTrue("Token über den Proxy", calls.any { it.second.startsWith("https://gql.twitch.tv/") })
        assertTrue("Usher über den Proxy", calls.any { it.second.contains("usher.ttvnw.net/") })
        assertTrue("Media-Playlist über den Proxy", calls.any { it.second.contains("playlist.ttvnw.net/") })
        assertTrue("Videostücke nie über den Proxy", calls.none { it.second.endsWith(".ts") })
    }

    @Test
    fun httpProxyAddressesAndTargets() {
        assertEquals(TwitchAdBlock.Companion.HttpProxy("px.example", 80, null, null), TwitchAdBlock.parseHttpProxy("httpproxy://px.example:80"))
        assertEquals(TwitchAdBlock.Companion.HttpProxy("px.example", 8080, null, null), TwitchAdBlock.parseHttpProxy("httpproxy://px.example"))
        assertEquals(TwitchAdBlock.Companion.HttpProxy("::1", 3128, "u ser", "p@ss"), TwitchAdBlock.parseHttpProxy("httpproxy://u%20ser:p%40ss@[::1]:3128"))
        assertEquals("kaputte Prozent-Kodierung bleibt", "a%zz", TwitchAdBlock.parseHttpProxy("httpproxy://a%zz:b@h:1")!!.user)
        assertEquals(null, TwitchAdBlock.parseHttpProxy("https://px.example"))
        assertEquals(null, TwitchAdBlock.parseHttpProxy("httpproxy://px.example:70000"))
        assertEquals(listOf("httpproxy://px.example:2023", "https://eu.luminous.dev"), TwitchAdBlock.parseProxyUrls("httpproxy://px.example:2023, http://offen.example https://eu.luminous.dev"))
        assertTrue(TwitchAdBlock.isProxyTarget("https://gql.twitch.tv/gql"))
        assertTrue(TwitchAdBlock.isProxyTarget("https://usher.ttvnw.net/api/channel/hls/x.m3u8"))
        assertTrue(TwitchAdBlock.isProxyTarget("https://eun11.playlist.live-video.net/v1/playlist/a.m3u8"))
        assertTrue(TwitchAdBlock.isProxyTarget("https://video-weaver.fra05.hls.ttvnw.net/v1/playlist/a.m3u8"))
        assertFalse("nur /gql", TwitchAdBlock.isProxyTarget("https://gql.twitch.tv/other"))
        assertFalse("keine Videostücke", TwitchAdBlock.isProxyTarget("https://video-edge-abc.fra05.abs.hls.ttvnw.net/v1/segment/x.ts"))
        assertFalse(TwitchAdBlock.isProxyTarget("http://usher.ttvnw.net/api/channel/hls/x.m3u8"))
        assertTrue("live-video.net gehört Twitch", TwitchAdBlock.isTwitchUrl("https://x.playlist.live-video.net/v1/playlist/a.m3u8"))
    }

    private companion object {
        const val T0 = 1_792_872_000_000L
        const val ARCHIVE_BASE = "https://d1.cloudfront.example/abc_streamer_1/"
        const val CDN_HOST = "dvod0test.cloudfront.net"

        /** Ordner der Aufzeichnung auf dem CDN: Sendung 1, Start T0 */
        fun cdnDir(offset: Int): String {
            val name = "streamer_1_${T0 / 1000 + offset}"
            val sha = java.security.MessageDigest.getInstance("SHA-1").digest(name.toByteArray()).joinToString("") { "%02x".format(it) }
            return "${sha.take(20)}_$name"
        }
    }
}
