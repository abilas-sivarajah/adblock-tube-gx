package de.abilas.gxtube.twitch

import android.util.Log
import de.abilas.gxtube.data.Http
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.CookieJar
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.nio.channels.ClosedByInterruptException
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Abgebrochen? ExoPlayer unterbricht den Lade-Thread (Kanalwechsel, Stopp). Nicht an der Fehlerklasse erkennbar:
 * Auch eine Zeitüberschreitung von OkHttp ist eine InterruptedIOException – deshalb zählt das Flag des Threads.
 */
private fun Throwable.isInterruption() =
    this is InterruptedException || this is ClosedByInterruptException || Thread.currentThread().isInterrupted

/** Für den Abbruch: das Flag bleibt gesetzt, damit auch alles Weitere auf diesem Thread sofort aufhört. */
private fun interrupted(): InterruptedIOException {
    Thread.currentThread().interrupt()
    return InterruptedIOException("abgebrochen")
}

/**
 * Twitch-Werbeblocker für ExoPlayer – die Kotlin-Fassung von `twitch_worker.js` aus Adblock GX
 * (dort für den Web-Player von twitch.tv, in GX Tube Desktop vor Shaka). Techniken nach TTV-AB von
 * GosuDRM (https://github.com/GosuDRM/TTV-AB, MIT).
 *
 * Twitch schneidet Werbung in die Live-Playlist. Eine zweite Sitzung desselben Streams (anderer
 * "playerType") ist im selben Moment oft werbefrei:
 *  - Während der Werbung bekommt der Player die Playlist einer werbefreien Ersatz-Sitzung: sofort eine
 *    360p-Brücke ("autoplay" als Android, sonst "picture-by-picture" als iOS), volle Qualität, sobald
 *    eine Sitzung zweimal (1,5 s auseinander) frei war. Liegt die Ersatz-Sitzung ein paar Sekunden
 *    zurück, wird trotzdem sofort gewechselt (kurz doppelt statt schwarz) – die Werbung wird übersprungen.
 *  - Sobald am Ende der eigenen Playlist wieder Live-Stücke liegen, geht es dorthin zurück – auch wenn
 *    Twitch die Werbestücke noch im Fenster stehen lässt (nach einer Start-Werbung minutenlang).
 *  - Alles läuft auf einer Zeitleiste: Segmentnummern steigen nur, ein Quellwechsel ist eine
 *    Diskontinuität, ausgerichtet nach EXT-X-PROGRAM-DATE-TIME (nichts doppelt, nichts übersprungen).
 *  - Sobald Werbung in der eigenen Sitzung auftaucht, wird zuerst per Ad-Spoofing (`RecordAdEvent`)
 *    versucht, den Werbeblock direkt bei Twitch als beendet zu melden. Ist die eigene Playlist danach
 *    sofort wieder werbefrei, läuft der Original-Stream ohne Wechsel weiter.
 *  - Als Fallback (wenn die Werbung in der eigenen Playlist bleibt) bekommt der Player die Playlist
 *    einer werbefreien Ersatz-Sitzung: sofort eine 360p-Brücke ("autoplay" als Android, sonst
 *    "picture-by-picture" als iOS), volle Qualität, sobald eine Sitzung zweimal (1,5 s auseinander)
 *    frei war.
 *  - Ersatz-Sitzungen werden kurz nach dem Start geöffnet und außerhalb der Werbepausen sanft wachgehalten
 *    ([Config.keepalive]): ihre eigene Start-Werbung ist dann vor der ersten Werbepause vorbei. Eine Ersatz-Sitzung
 *    mit kurzer eigener Werbung bleibt offen und wird erneut angesehen ([Config.holdBackups]) – erst nach
 *    [Config.rotateAfterAd] bekommt sie eine neue Geräte-ID und ein neues Token.
 *  - Ist nichts werbefrei, läuft der Stream aus seiner **laufenden Aufzeichnung** weiter ([Config.archive]): Twitch
 *    schreibt sie während der Sendung in 10-s-Stücken, ohne die in die Live-Playlist geschnittene Werbung, ein paar
 *    Sekunden hinter live. Der Player macht mit dem ersten Moment weiter, den er noch nicht hatte (bis zu 10 s doppelt,
 *    nichts übersprungen), und kehrt zu live zurück, sobald dort etwas werbefrei ist.
 *  - Gibt es keine (Kanal zeichnet nicht auf, anderes Format), ersetzen schwarze, stumme 1,024-s-Stücke ("hold") die
 *    Werbung – nie echte Live-Stücke, wenn nur die Markierung der Werbung im Fenster steht.
 *  - Playlist-Proxys: https://… liefert die Master-Playlist aus einem Land ohne Werbung (luminous.dev);
 *    httpproxy://[user:pass@]host:port ist ein HTTP-Proxy für Token, Master- und Media-Playlists
 *    (nie für Videostücke oder das Twitch-Konto).
 *
 * Die Playlists holt [TwitchDataSource] hierüber; die Videostücke lädt ExoPlayer selbst.
 */
class TwitchAdBlock(
    client: OkHttpClient,
    private val holdTs: () -> ByteArray,
    /** Ad-Spoofing an? Wird bei jeder Playlist neu gefragt, damit der Schalter in den Einstellungen sofort greift. */
    private val spoofingEnabled: () -> Boolean = { true },
    /** Playlist-Proxy (Einstellung) – ebenfalls bei jeder Playlist neu gefragt */
    private val proxySettings: () -> Proxy = { Proxy() },
    config: Config = Config(),
    /** Aufzeichnung statt schwarzem Bild (Einstellung) – ebenfalls bei jeder Playlist neu gefragt */
    private val archiveEnabled: () -> Boolean = { true },
    private val events: (Event) -> Unit = {},
) {
    /**
     * Zeiten und Techniken. Standard: wie in der App (wie `scripts/twitch-init.mjs` in GX Tube Desktop); die Tests
     * schalten damit auch einzelne Techniken ab.
     */
    data class Config(
        val fetch: Long = 3500,
        val search: Long = 1500,
        val proof: Long = 1500,
        val adCooldown: Long = 15000,
        /** die Brücken öfter fragen: jede Sekunde ohne sie ist schwarz */
        val lqAdCooldown: Long = 5000,
        /** gehaltene Ersatz-Sitzungen mit Werbung so oft erneut ansehen (ohne neues Token), solange nichts werbefrei ist */
        val heldRecheck: Long = 2500,
        /** eine Ersatz-Sitzung erst nach so langer eigener Werbung erneuern (neue Geräte-ID, neues Token) */
        val rotateAfterAd: Long = 35000,
        val errorCooldown: Long = 5000,
        val forbidden: Long = 300000,
        val stalled: Long = 10000,
        /** so lange mindestens auf der 360p-Brücke, bevor volle Qualität gesucht wird */
        val hqDwell: Long = 2000,
        val nativeClean: Int = 3,
        /** ... oder so viele Live-Stücke hinter der Werbung, solange sie noch im Fenster steht */
        val nativeTail: Int = 2,
        /** länger wartet der Player nicht auf die 360p-Brücken (die erste werbefreie gewinnt) */
        val bridgeWait: Long = 2500,
        /** eine werbefreie Quelle ein paar Sekunden zurück: so lange darauf warten, dass sie aufholt */
        val lagWait: Long = 1500,
        /** länger wartet der Player nicht auf das Melden der Werbung */
        val spoofWait: Long = 1500,
        /** gemeldet, Werbung noch am Live-Ende: nach dieser Zeit noch einmal schauen (0: nicht) */
        val spoofSettle: Long = 400,
        /** nach dem Start eines Streams: die ersten Ersatz-Sitzungen so viel später öffnen ([prewarm]) */
        val prewarmDelay: Long = 1500,
        /** vorgewärmte Sitzungen außerhalb von Werbepausen so oft sanft auffrischen ([keepalive]) */
        val keepaliveInterval: Long = 25000,
        /** ein Proxy, der versagt oder Werbung gezeigt hat, wird erst danach wieder gefragt */
        val proxyCooldown: Long = 20000,
        /** länger wartet der Player nicht auf den Proxy (sonst jetzt schwarz, beim nächsten Mal der Proxy) */
        val proxyWait: Long = 2500,
        /** Brücken und erste volle Qualitäten kurz nach dem Start schon öffnen: die erste Werbepause wartet nicht auf Tokens */
        val prewarm: Boolean = true,
        /** vorgewärmte Sitzungen außerhalb von Werbepausen wachhalten: ihre Start-Werbung ist vor der ersten Werbepause vorbei */
        val keepalive: Boolean = true,
        /** Ersatz-Sitzungen mit kurzer eigener Werbung offen halten und erneut ansehen, statt sie sofort wegzuwerfen */
        val holdBackups: Boolean = true,
        /** angekündigte Werbung (nur ihre Markierung im Fenster) gleich melden */
        val earlySpoof: Boolean = true,
        /** anonyme Ersatz-Sitzungen mit eigener Geräte-ID, nach langer Werbung eine neue */
        val freshIdentity: Boolean = true,
        /** statt schwarz: die laufende Aufzeichnung des Streams (werbefrei, ein paar Sekunden hinter live) */
        val archive: Boolean = true,
        /** länger wartet der Player nicht auf die Aufzeichnung */
        val archiveWait: Long = 2500,
        /** keine Aufzeichnung (Kanal hat keine, anderes Format): erst danach wieder fragen */
        val archiveCooldown: Long = 60000,
        /** eine Aufzeichnung, die weiter hinter der Live-Kante liegt, wird nicht benutzt */
        val archiveMaxBehind: Long = 60000,
        /** eine geholte Aufzeichnungs-Playlist so lange wieder verwenden (Anfragen im selben Moment) */
        val archiveRefresh: Long = 500,
        /** kam gerade ein neues Stück (10 s), so lange nicht nachfragen – die Playlist einer langen Sendung ist groß */
        val archiveQuiet: Long = 6000,
        /**
         * Aufzeichnung noch nicht so weit wie der Player: So lange nach seinem letzten neuen Stück bleibt seine Playlist, wie
         * sie ist (Puffer) – solange er nicht sagt, wie viel er noch hat ([ahead])
         */
        val archiveKeep: Long = 3000,
        /** ... sagt er es: bis nur noch so viel übrig ist (das nächste Stück der Aufzeichnung muss noch laden) */
        val archiveLead: Long = 2500,
        /** Die Aufzeichnung liegt bereit: länger sucht eine Anfrage des Players nicht nach einer werbefreien Live-Quelle */
        val liveTry: Long = 1200,
        /** nach der Aufzeichnung zurück zu live: höchstens so viel überspringen */
        val archiveMaxDebt: Long = 20000,
        /** Die werbefreie Quelle antwortet gerade nicht (Netz): So lange bleibt die Playlist des Players, wie sie ist (Puffer) */
        val failKeep: Long = 1500,
        /**
         * Ersatz-Sitzungen (Stand 12/2026), die saubersten zuerst; "<playerType>@<plattform>" fragt als andere App
         * ("site@android" mit der Client-ID der Android-App), "tv" als TV-App. embed / picture-by-picture tragen oft Werbung.
         */
        val backupTypes: List<String> = listOf(
            "channel_home_live", "dashboard", "mobile_feed@android", "popout", "site@android", "mobile_web", "tv", "site@ios",
            "frontpage", "embed", "autoplay", "autoplay@ios", "picture-by-picture",
        ),
    )

    /**
     * Playlist-Proxy: [mode] "off" | "fallback" (nur wenn keine eigene Sitzung werbefrei ist) | "always"; [urls] eigene
     * Adressen (https://… oder httpproxy://[user:pass@]host:port), leer: luminous.dev.
     */
    data class Proxy(val mode: String = "off", val urls: String = "")

    sealed interface Event {
        data object AdStart : Event
        data object AdEnd : Event
        /**
         * [endsAt]: Ende der Werbepause laut ihrer Markierung (Millisekunden seit 1970, 0: unbekannt) · [from], [until]: wo
         * die Werbung bzw. das schwarze Bild auf der Uhr des Players liegt (EXT-X-PROGRAM-DATE-TIME, das er bekommt;
         * 0: unbekannt) – er spielt ein paar Sekunden hinter dem Ende der Playlist · [archive]: die Aufzeichnung ist schon
         * da, hat aber noch nicht aufgeholt und übernimmt gleich
         */
        data class Masked(val hold: Boolean, val endsAt: Long = 0, val from: Long = 0, val until: Long = 0, val archive: Boolean = false) : Event
        data object Unmasked : Event
        /** Der Stream läuft aus seiner laufenden Aufzeichnung (statt schwarz) */
        data class Archive(val on: Boolean, val endsAt: Long = 0) : Event
        /** Fürs Protokoll: was eine Ersatz-Quelle ergab ("frei", "werbung", "fehler" …) – nur Änderungen */
        data class Result(val type: String, val result: String, val detail: String = "") : Event
        /** Fürs Protokoll: Wechsel der Quelle und anderes */
        data class Note(val text: String) : Event
        data class Bridge(val on: Boolean) : Event
        data class BackupUsed(val type: String) : Event
        /** [backup]: die eigene Werbung einer Ersatz-Sitzung (zählt nicht als Werbepause des Players) */
        data class AdSpoofed(val id: String, val roll: String, val backup: Boolean = false) : Event
        /** Am Ende jeder Werbepause: wie lange, woher (Aktualisierungen je Quelle), wie oft schwarz / verdeckt */
        data class Summary(val ms: Long, val spoofed: Boolean, val sources: Map<String, Int>, val hold: Int, val masked: Int) : Event
    }

    private val T = config
    private val lqTypes = config.backupTypes.filter { isLq(it) }
    private val hqTypes = config.backupTypes.filter { !isLq(it) }

    private val http = client.newBuilder().callTimeout(T.fetch, TimeUnit.MILLISECONDS).build()
    private val scanner = Executors.newCachedThreadPool { r -> Thread(r, "twitch-adblock").apply { isDaemon = true } }
    /** Vorwärmen und Wachhalten: plant nur, die Anfragen laufen auf [scanner] */
    private val timer get() = TIMER

    private val contexts = ConcurrentHashMap<String, Ctx>()
    /** Adresse einer Media-Playlist → Kanal und Variante, älteste zuerst (zum Aufräumen, siehe [cleanUp]) */
    private val variantIndex = LinkedHashMap<String, VariantRef>()
    private val tokens = ConcurrentHashMap<String, Token>()
    private val recentSpoofedAdIds = ConcurrentHashMap<String, Long>()
    /** Werbe-ID -> Zeitpunkt des letzten gescheiterten Versuchs (nicht bei jeder Aktualisierung erneut melden) */
    private val failedSpoofAt = ConcurrentHashMap<String, Long>()
    private val adSpoofing: Boolean get() = spoofingEnabled()
    private val archiveOn: Boolean get() = T.archive && archiveEnabled()
    private var sessionSeq = 0
    @Volatile private var fallbackMasked = false
    /** Proxy -> wieder fragen ab; der zuletzt funktionierende; die Einstellung, für die das gilt */
    private val proxyPaused = ConcurrentHashMap<String, Long>()
    @Volatile private var proxyGood: String? = null
    @Volatile private var proxyConf: Proxy? = null
    /** httpproxy://-Adresse -> OkHttp über diesen Proxy (ohne Cookies) */
    private val proxyClients = ConcurrentHashMap<String, OkHttpClient>()

    // ------------------------------------------------------------ Einstieg (aus TwitchDataSource)

    /**
     * Antwort für eine Adresse, die der Werbeblocker selbst beantwortet (Master- und Media-Playlists,
     * schwarzes Ersatz-Stück) – null: ganz normal laden.
     */
    fun handle(url: String): ByteArray? {
        if (url.startsWith(HOLD_URL)) {
            val n = Regex("[?&]n=(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull() ?: 1
            return holdSegment(n)
        }
        val usher = usherContext(url)
        val media = usher == null && (url.contains(".ttvnw.net/v1/playlist/") || lookupVariant(url) != null)
        if (usher == null && !media) return null
        // Proxy "immer": die Master-Playlist vom Proxy (Werbeentscheidung seines Landes), sonst wie gewohnt
        if (usher?.login != null && proxyMode() == "always") {
            try {
                val m = proxyMaster(usher.login, url)
                registerMaster(usher, url, m.text, m.httpProxy)
                Log.i(TAG, "Master-Playlist über den Proxy ${proxyLabel(m.base)}")
                return withoutAudioOnly(m.text).toByteArray()
            } catch (e: Exception) {
                if (e.isInterruption()) throw interrupted()
                Log.w(TAG, "Proxy: ${e.message}")
            }
        }
        // Proxy "immer" mit einem HTTP-Proxy (httpproxy://): auch jede Media-Playlist kommt über ihn. Versagt er, pausiert
        // er (T.proxyCooldown) – solange kommen sie direkt, sonst wartete jede Aktualisierung auf den hängenden Proxy.
        if (media && proxyMode() == "always") {
            val px = lookupVariant(url)?.first?.let { alwaysProxyOf(it) }
            if (px != null) {
                val pText = try {
                    proxyFetchText(px, url)
                } catch (e: Exception) {
                    if (e.isInterruption()) throw interrupted()
                    pauseProxy(px)
                    Log.w(TAG, "Proxy ${proxyLabel(px)}: ${e.message}")
                    null
                }
                if (pText != null) {
                    return try {
                        processMediaPlaylist(url, pText)
                    } catch (e: Exception) {
                        if (e.isInterruption() || Thread.currentThread().isInterrupted) throw interrupted()
                        Log.w(TAG, "Playlist nicht umgeschrieben", e)
                        pText
                    }.toByteArray()
                }
            }
        }
        val text = fetchText(url)
        val out = try {
            if (usher != null) {
                registerMaster(usher, url, text)
                withoutAudioOnly(text)
            } else processMediaPlaylist(url, text)
        } catch (e: Exception) {
            // ExoPlayer bricht das Laden per Unterbrechung ab (z. B. beim Kanalwechsel): weitergeben, nicht
            // die alte Playlist liefern – sonst lief das Abgebrochene weiter und das neue Laden hing dahinter
            if (e.isInterruption() || Thread.currentThread().isInterrupted) throw interrupted()
            Log.w(TAG, "Playlist nicht umgeschrieben", e)
            text
        }
        return out.toByteArray()
    }

    /** Die Variante "nur Ton" weglassen – sonst schaltet die Automatik bei schlechtem Netz aufs schwarze Bild. */
    private fun withoutAudioOnly(master: String): String {
        if (!master.contains("audio_only")) return master
        val lines = master.split('\n')
        val out = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            val l = lines[i]
            if (l.startsWith("#EXT-X-STREAM-INF:") && l.contains("audio_only")) {
                i += 2
                continue
            }
            if (l.startsWith("#EXT-X-MEDIA:") && l.contains("audio_only")) {
                i++
                continue
            }
            out += l
            i++
        }
        return out.joinToString("\n")
    }

    /** Qualitätsstufen aus der zuletzt gesehenen Master-Playlist (für das Qualitäts-Menü). */
    fun variants(key: String): List<Variant> = contexts[key]?.variants.orEmpty()

    /** Wann der Player zuletzt gesagt hat, wie viel er noch im Puffer hat, und wie viel (ms) */
    @Volatile private var playerAhead: Pair<Long, Long>? = null

    /** Vorrat des Players in ms – meldet er bei Twitch-Livestreams alle halbe Sekunde. */
    fun ahead(ms: Long) {
        playerAhead = now() to ms
    }

    /** ... jetzt noch (null: nicht gemeldet) */
    private fun aheadLeft(): Long? = playerAhead?.let { (at, ms) -> (now() - at).takeIf { it < 3000 }?.let { max(0L, ms - it) } }

    /** Der Player hängt: die gerade benutzte Ersatz-Sitzung beiseitelegen. */
    fun onStalled() {
        contexts.values.forEach { ctx ->
            val type = typeOf(ctx.tl.source) ?: return@forEach
            val s = ctx.sessions[type] ?: return@forEach
            s.stalledAt = now()
            s.trusted = false
        }
    }

    // ------------------------------------------------------------ Netz

    private fun fetchText(url: String, body: String? = null, headers: Map<String, String> = emptyMap()): String {
        // wie ein Browser, nicht als "okhttp/…" (Twitch behandelt unbekannte Clients anders)
        val b = Request.Builder().url(url).header("User-Agent", Http.USER_AGENT)
        headers.forEach { (k, v) -> b.header(k, v) }
        if (body != null) b.post(body.toRequestBody("text/plain;charset=UTF-8".toMediaType()))
        http.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) throw HttpError(r.code)
            return r.body.string()
        }
    }

    class HttpError(val code: Int) : IOException("HTTP $code")

    /** Markiert eine Anfrage, die über den HTTP-Proxy [proxy] läuft (OkHttp-Tag, für Tests sichtbar). */
    class ViaProxy(val proxy: String)

    /** OkHttp über den HTTP-Proxy [base] (httpproxy://[user:pass@]host:port): ohne Cookies, Anmeldung am Proxy per Basic. */
    private fun proxyClient(base: String): OkHttpClient = proxyClients.getOrPut(base) {
        val p = parseHttpProxy(base) ?: throw IOException("ungültige Proxy-Adresse")
        val b = http.newBuilder()
            .proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress.createUnresolved(p.host, p.port)))
            .cookieJar(CookieJar.NO_COOKIES)
        if (p.user != null) {
            val cred = Credentials.basic(p.user, p.password.orEmpty())
            // OkHttp fragt vor dem Tunnel (CONNECT) schon einmal; ein zweites Mal mit derselben Anmeldung nicht
            b.proxyAuthenticator { _, response ->
                if (response.request.header("Proxy-Authorization") != null) null
                else response.request.newBuilder().header("Proxy-Authorization", cred).build()
            }
        }
        b.build()
    }

    /**
     * Eine Playlist bzw. ein Token über den HTTP-Proxy [base] – nur zu Twitchs Token-, Usher- und Playlist-Adressen, nie
     * mit dem Twitch-Konto (Authorization, Cookies, Integrity-Token).
     */
    private fun proxyFetchText(base: String, url: String, body: String? = null, headers: Map<String, String> = emptyMap()): String {
        if (!isProxyTarget(url)) throw IOException("kein Twitch-Ziel für den Proxy")
        val b = Request.Builder().url(url).header("User-Agent", Http.USER_AGENT).tag(ViaProxy::class.java, ViaProxy(base))
        headers.forEach { (k, v) -> if (k.lowercase() !in PROXY_BLOCKED_HEADERS) b.header(k, v) }
        if (body != null) b.post(body.toRequestBody("text/plain;charset=UTF-8".toMediaType()))
        proxyClient(base).newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) throw HttpError(r.code)
            return r.body.string()
        }
    }

    // ------------------------------------------------------------ Playlists lesen

    data class Variant(
        val uri: String,
        val raw: String,
        val res: String,
        val fps: Double,
        val height: Int,
        val family: String,
        val name: String,
        /** Name der Qualität bei Twitch (VIDEO="720p60", "chunked") – so heißt auch ihr Ordner in der Aufzeichnung */
        val group: String = "",
    )

    class Seg(
        val seq: Long,
        val ds: Long,
        val disc: Boolean,
        val map: String?,
        val key: String?,
        val tags: List<String>,
        val uri: String,
        val dur: Double,
        val pdt: Long?,
        val ad: Boolean,
    ) {
        /** Ende auf der Uhr der Quelle */
        val end: Long? get() = pdt?.plus((dur * 1000).toLong())

        fun at(time: Long) = Seg(seq, ds, disc, map, key, tags, uri, dur, time, ad)
    }

    class Media(val header: MutableList<String>, val segs: MutableList<Seg>, val tail: MutableList<String>, var ended: Boolean, val text: String)

    class Entry(
        val out: Long,
        val ds: Long,
        val disc: Boolean,
        val map: String?,
        val key: String?,
        val seq: Long,
        val tags: List<String>,
        val uri: String,
        val dur: Double,
        val pdt: Long?,
        val ad: Boolean,
        val epoch: Int,
        /** Zeit auf der Zeitleiste des Players (EXT-X-PROGRAM-DATE-TIME, das er bekommt) */
        val opdt: Long? = null,
        /** [opdt] statt der Zeit der Quelle schreiben (Live; VODs bleiben, wie sie sind) */
        val retime: Boolean = false,
    )

    private class Timeline(var source: String) {
        var switched = false
        var epoch = 0
        var offset = 0L
        var dsShift = 0L
        var boundary = Long.MIN_VALUE
        var lastOut = -1L
        var lastDs = 0L
        var lastEnd = 0L
        var lastHoldAt = 0L
        var holdSeq = 0L
        val hist = HashMap<String, List<Entry>>()
        /** Zeit des Players minus Zeit der aktuellen Quelle; Ende des Neuesten auf der Zeit des Players (0: offen) */
        var pdtShift = 0L
        var outEnd = 0L
        /**
         * Ende des neuesten echten Stücks (keine Werbung, nicht schwarz) auf der Zeit der Quelle – dort macht die
         * Aufzeichnung weiter ([lastEnd] läuft mit der Zeit der Werbung mit, während der Player Schwarz bekommt)
         */
        var contentEnd = 0L
        /** Wann der Player zuletzt ein neues Stück bekam */
        var fedAt = 0L
        /** Um so viel ist der Player durch die Aufzeichnung (doppelt, schwarz) weiter hinter live: beim Zurück überspringen */
        var debt = 0L
        /** Live-Kante der eigenen Playlist (0: unbekannt) – ist eine Quelle selbst hinter live? */
        var liveEnd = 0L
        /** Von wo bis wo der Player Werbung bzw. Schwarz bekommen hat (seine Zeit, 0: nichts) */
        var coverFrom = 0L
        var coverUntil = 0L

        fun cover(from: Long?, durMs: Long) {
            if (from == null || from == 0L) return
            val until = from + durMs
            when {
                // neue Strecke (dazwischen lief wieder etwas anderes, z. B. die Aufzeichnung)
                coverFrom == 0L || from > coverUntil + COVER_GAP -> {
                    coverFrom = from
                    coverUntil = until
                }
                until < coverFrom - COVER_GAP -> Unit // eine frühere Strecke, steht noch in der Playlist
                else -> {
                    coverFrom = min(coverFrom, from)
                    coverUntil = max(coverUntil, until)
                }
            }
        }

        /** Zuletzt ausgelieferte Playlist je Adresse (zum Festhalten, während eine Quelle aufholt) */
        val texts = HashMap<String, Pair<String, Long>>()
    }

    private class Session(
        val id: Int,
        val type: String,
        var variants: List<Variant>?,
        var errors: Int,
        var last: String?,
    ) {
        /** Proxy, von dem die Sitzung kommt */
        @Volatile var base: String? = null
        /** HTTP-Proxy (httpproxy://), über den auch ihre Media-Playlists kommen */
        @Volatile var httpProxy: String? = null
        /** Geräte-/Sitzungs-ID und Client-ID, mit denen sie geöffnet wurde (für das Melden ihrer eigenen Werbung) */
        var ident: Ident? = null
        var clientId: String? = null
        /** Seit wann sie ohne Unterbrechung Werbung hat (0: werbefrei) – [Config.rotateAfterAd] */
        @Volatile var adSince = 0L
        @Volatile var retryAt = 0L
        var cleanLooks = 0
        var firstClean = 0L
        var lastLook = 0L
        @Volatile var trusted = false
        @Volatile var stalledAt = 0L
    }

    /** Die laufende Aufzeichnung eines Kanals: welche, ihre Qualitäten, zuletzt geholte Playlists */
    private class Archive(val id: String) {
        val lock = Any()
        var key: String? = null
        var vod: String? = null
        /** auf dem VOD-CDN gefunden (Twitch verlinkt sie nicht) */
        var cdn = false
        var variants: List<Variant>? = null
        @Volatile var retryAt = 0L
        var errors = 0
        val texts = HashMap<String, ArchiveText>()
        var last: String? = null
        /** da, aber noch nicht so weit wie der Player */
        @Volatile var pending = false
    }

    /** [changed]: seit wann sie so aussieht (0: erst einmal geholt) */
    private class ArchiveText(val text: String, val at: Long, val changed: Long)

    private class ArchiveFound(val key: String, val vod: String?, val cdn: Boolean, val variants: List<Variant>)

    private class ArchivePlaylist(val id: String, val parsed: Media, val res: String, val behind: Long)

    private class ArchiveError(message: String, val cooldown: Long = 0) : IOException(message)

    private class Ctx(val key: String, val login: String?, val vod: String?) {
        @Volatile var archive: Archive? = null
        /** Anfrage der Aufzeichnung, die noch läuft (und für welche Variante) */
        var archiveJob: Pair<Variant, Future<ArchivePlaylist?>>? = null
        /** Seit wann der Player auf der Aufzeichnung ist bzw. auf sie wartet und seinen Puffer spielt (0: nicht) */
        var archiveSince = 0L
        var archiveKeepSince = 0L
        /** Seit wann die werbefreie Quelle des Players nicht antwortet (0: tut sie) */
        var failSince = 0L
        /** Aus der eigenen Playlist, für die Aufzeichnung: Live-Kante und Uhrzeit von Sendesekunde 0 */
        @Volatile var liveEnd = 0L
        @Volatile var elapsedBase: Long? = null
        val sessions = ConcurrentHashMap<String, Session>()
        /** Gemeldete Werbung – das Melden kann im Hintergrund weiterlaufen, während der Player schon weiter ist */
        val spoofedAdIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** Gemeldete Werbung je Werbeblock (AD-SESSION-ID): das Ende des Blocks erst mit seiner letzten */
        val spoofedPods = ConcurrentHashMap<String, MutableSet<String>>()
        /** Wann der Player zuletzt seine Playlist geholt hat, welche Variante (fürs Wachhalten) */
        @Volatile var lastNativeAt = System.currentTimeMillis()
        @Volatile var lastWant: Variant? = null
        /** Wachhalten ([Config.keepalive]): geplanter nächster Blick; [kaRun] gehört zum laufenden Plan */
        val kaLock = Any()
        var keepalive: ScheduledFuture<*>? = null
        var kaRun: Any? = null
        /** Die Master-Playlist mit dieser [gen] ist vorgewärmt (-1: keine) */
        @Volatile var prewarmed = -1
        /** Proxy "immer" über einen HTTP-Proxy: über ihn auch die eigenen Media-Playlists */
        @Volatile var alwaysHttpProxy: String? = null
        /** 360p-Brücken, deren Anfrage noch läuft (hängt eine, wird sie nicht bei jeder Aktualisierung neu gefragt) */
        val lqBusy: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val lock = Any()
        /** Eigene Geräte-/Sitzungs-ID je anonymer Ersatz-Sitzung ([Config.freshIdentity]) */
        val ids = ConcurrentHashMap<String, Ident>()
        /** Seit wann der Player auf eine werbefreie Quelle wartet, die ein Stück zurückliegt (0: nicht) */
        var lagSince = 0L
        var adStats: AdStats? = null
        @Volatile var gen = 0
        var tl = Timeline("native:0")
        @Volatile var inAd = false
        var masked = false
        @Volatile var bridgeSince = 0L
        @Volatile var scan: Future<Backup?>? = null
        var cleanStreak = 0
        var natLastSeq: Long? = null
        /** fMP4 (true) oder MPEG-TS (false)? null: noch kein Live-Stück gesehen */
        @Volatile var fmp4: Boolean? = null
        /** Die Werbestücke der eigenen Playlist sind fMP4 (zählt nur, solange [fmp4] offen ist) */
        @Volatile var adFmp4 = false
        /** Zuletzt benutzt (Master- oder Media-Playlist) – beim Aufräumen bleiben die neuesten Kanäle */
        @Volatile var lastUsed = 0L
        var wait: Pair<String, Long>? = null
        var usher = ""
        var nativeId = "native:0"
        var variants: List<Variant> = emptyList()
    }

    private class Backup(
        val type: String,
        val id: String,
        val session: Session,
        val parsed: Media,
        val text: String,
        val ads: Boolean,
        /** Werbefrei, aber mit Resten einer beendeten Werbung im Fenster: nur ohne sie ausliefern */
        val strip: Boolean,
        val lq: Boolean,
        val res: String,
        val want: Variant,
        val proven: Boolean,
    )

    private class Token(val value: String, val signature: String, val until: Long)

    private class Ident(val device: String, val session: String)

    /** Die eigene Werbung einer Ersatz-Sitzung melden: anonym, mit ihrer Geräte-ID und Client-ID */
    private class BackupSpoof(val ident: Ident?, val clientId: String?)

    private class AdStats(val start: Long) {
        val sources = LinkedHashMap<String, Int>()
        var hold = 0
        var masked = 0
        var spoofed = false
    }

    /** [httpProxy]: kam über einen HTTP-Proxy (httpproxy://) – über ihn auch die Media-Playlists */
    internal class ProxyMaster(val base: String, val text: String, val variants: List<Variant>, val httpProxy: String? = null)

    /** Eine Variante aus der [gen]-ten Master-Playlist des Kanals [ctx] */
    private class VariantRef(val ctx: Ctx, val want: Variant, val gen: Int)

    private fun now() = System.currentTimeMillis()

    // ------------------------------------------------------------ Master-Playlist

    private class Usher(val key: String, val login: String?, val vod: String?)

    private fun usherContext(url: String): Usher? {
        if (!url.contains("usher.ttvnw.net/")) return null
        Regex("/channel/hls/([^/.?]+)\\.m3u8").find(url)?.let {
            val login = java.net.URLDecoder.decode(it.groupValues[1], "UTF-8").lowercase()
            return Usher("live:$login", login, null)
        }
        return Regex("/vod/(?:v2/)?(\\d+)\\.m3u8").find(url)?.let { Usher("vod:${it.groupValues[1]}", null, it.groupValues[1]) }
    }

    private fun registerMaster(u: Usher, url: String, text: String, alwaysHttpProxy: String? = null) {
        val ctx = contexts.getOrPut(u.key) { Ctx(u.key, u.login, u.vod) }
        ctx.lastUsed = now()
        stopKeepalive(ctx)
        // ein Player: die warmen Sitzungen eines anderen Kanals brauchen keine Blicke mehr (zurück dort, startet processLive sie neu)
        contexts.values.forEach { if (it !== ctx) stopKeepalive(it) }
        synchronized(ctx.lock) {
            ctx.usher = url
            ctx.alwaysHttpProxy = alwaysHttpProxy
            ctx.lastNativeAt = now()
            ctx.gen++
            ctx.nativeId = "native:${ctx.gen}"
            ctx.natLastSeq = null
            // Neue eigene Sitzung des Players: neu nummeriert – war er schon auf unserer Zeitleiste, läuft sie weiter
            if (!ctx.tl.switched) ctx.tl = Timeline(ctx.nativeId)
            val list = parseVariants(text, url)
            ctx.variants = list
            if (ctx.lastWant == null) ctx.lastWant = list.firstOrNull()
            synchronized(variantIndex) {
                list.forEach { v ->
                    val ref = VariantRef(ctx, v, ctx.gen)
                    // neu eingereiht: Was gerade gebraucht wird, steht hinten und wird zuletzt aufgeräumt
                    variantIndex.remove(v.uri)
                    variantIndex[v.uri] = ref
                    if (v.raw != v.uri) {
                        variantIndex.remove(v.raw)
                        variantIndex[v.raw] = ref
                    }
                }
            }
        }
        cleanUp(ctx)
        if (T.prewarm && ctx.vod == null) prewarm(ctx, ctx.gen)
    }

    /**
     * Kurz nach dem Start ([Config.prewarm]): die ersten beiden 360p-Brücken und vollen Qualitäten öffnen, damit die erste
     * Werbepause nicht auf Tokens und Master-Playlists wartet. Mit [Config.keepalive] bekommen die ersten (siehe
     * [keepTypes]) gleich einen Blick und werden danach wachgehalten: Messungen (12/2026) zeigen, dass vorher geöffnete,
     * aktive anonyme Sitzungen die meisten Werbepausen ohne Werbung überstehen – in einer Werbepause geöffnete fast nie.
     */
    private fun prewarm(ctx: Ctx, gen: Int) {
        val warm = lqTypes.take(2) + hqTypes.take(2)
        runCatching {
            timer.schedule({
                if (ctx.gen != gen) return@schedule
                for (type in warm) {
                    val s = ctx.sessions[type]
                    if (s != null && (s.variants != null || s.retryAt > now())) continue
                    runCatching {
                        scanner.execute {
                            val fresh = runCatching { openSession(ctx, type, s) }.getOrNull() ?: return@execute
                            if (ctx.gen != gen) return@execute
                            val cur = ctx.sessions[type]
                            if (cur == null || cur.variants == null) ctx.sessions[type] = fresh
                            val want = ctx.lastWant
                            if (T.keepalive && !ctx.inAd && want != null && type in keepTypes()) {
                                runCatching { backupPlaylist(ctx, type, want, false) }
                            }
                        }
                    }
                }
                // auch die Aufzeichnung: gibt es keine, weiß er es schon vor der ersten Werbepause
                if (archiveOn) runCatching {
                    scanner.execute {
                        val a = archiveOf(ctx)
                        if (a.retryAt > now()) return@execute
                        runCatching { synchronized(a.lock) { ensureArchive(ctx, a) } }.onFailure { archiveFailed(a, it) }
                    }
                }
                ctx.prewarmed = gen
                startKeepalive(ctx)
            }, T.prewarmDelay, TimeUnit.MILLISECONDS)
        }
    }

    /** Wachgehalten werden die erste Brücke und die erste volle Qualität. */
    private fun keepTypes() = lqTypes.take(1) + hqTypes.take(1)

    private fun stopKeepalive(ctx: Ctx) = synchronized(ctx.kaLock) {
        ctx.keepalive?.cancel(false)
        ctx.keepalive = null
        ctx.kaRun = null
    }

    /**
     * [Config.keepalive]: alle [Config.keepaliveInterval] ein Blick auf [keepTypes], außerhalb von Werbepausen. Eine
     * Sitzung, die nach langer eigener Werbung erneuert wurde ([Config.rotateAfterAd]) oder versagt hat, wird nach ihrer
     * Pause wieder geöffnet – so ist auch ihre neue Start-Werbung vor der nächsten Werbepause vorbei. Hält an, solange
     * der Player nichts fragt (Pause, geschlossen); [processLive] startet es wieder.
     */
    private fun startKeepalive(ctx: Ctx) {
        if (!T.keepalive || T.keepaliveInterval <= 0 || ctx.vod != null) return
        synchronized(ctx.kaLock) {
            if (ctx.keepalive == null) scheduleKeepalive(ctx, ctx.gen)
        }
    }

    /** Nur mit [Ctx.kaLock] */
    private fun scheduleKeepalive(ctx: Ctx, gen: Int) {
        val run = Any()
        ctx.kaRun = run
        ctx.keepalive = runCatching { timer.schedule({ keepaliveTick(ctx, gen, run) }, T.keepaliveInterval, TimeUnit.MILLISECONDS) }.getOrNull()
        if (ctx.keepalive == null) ctx.kaRun = null
    }

    private fun keepaliveTick(ctx: Ctx, gen: Int, run: Any) {
        synchronized(ctx.kaLock) {
            if (ctx.kaRun !== run) return // angehalten oder neu geplant
            ctx.keepalive = null
            ctx.kaRun = null
            if (ctx.gen != gen || now() - ctx.lastNativeAt > max(20000L, T.keepaliveInterval * 3 / 2)) return
            scheduleKeepalive(ctx, gen)
        }
        val want = ctx.lastWant ?: return
        if (ctx.inAd) return
        for (type in keepTypes()) runCatching { scanner.execute { runCatching { backupPlaylist(ctx, type, want, true) } } }
    }

    /** Nur für Tests: wird der Kanal [key] gerade wachgehalten? */
    internal fun keepaliveForTest(key: String) = contexts[key]?.let { synchronized(it.kaLock) { it.keepalive != null } } == true

    private val testCtx by lazy { Ctx("test", null, null) }

    /** Nur für Tests: Werbung in [text] melden (immer derselbe Kanal, wie aufeinanderfolgende Playlists eines Streams) */
    internal fun notifyAdCompleteForTest(text: String): Boolean = notifyAdComplete(testCtx, text)

    /**
     * Aufräumen, damit der Speicher nicht endlos wächst: nur die zuletzt benutzten [MAX_CHANNELS] Kanäle, je Kanal
     * die Adressen der letzten zwei Master-Playlists, keine abgelaufenen Tokens. Die neueste Master-Playlist eines
     * Kanals bleibt immer – früher konnte das Aufräumen die gerade laufende Variante erwischen (dann kam die
     * Werbung ungefiltert durch).
     */
    private fun cleanUp(current: Ctx) {
        val drop = contexts.values.filter { it !== current }.sortedByDescending { it.lastUsed }.drop(MAX_CHANNELS - 1).toSet()
        drop.forEach {
            contexts.remove(it.key, it)
            stopKeepalive(it)
        }
        synchronized(variantIndex) {
            variantIndex.values.removeIf { it.ctx in drop || it.gen < it.ctx.gen - 1 }
            val it = variantIndex.values.iterator()
            while (variantIndex.size > MAX_VARIANTS && it.hasNext()) {
                val r = it.next()
                if (r.gen != r.ctx.gen) it.remove()
            }
        }
        val t = now()
        tokens.entries.removeIf { (k, tok) -> tok.until <= t || drop.any { k.startsWith(it.key + "|") } }
        // Zeitleiste: nur die Playlists, die es noch gibt
        synchronized(current.lock) { current.tl.hist.keys.removeIf { k -> lookupVariant(k)?.first !== current } }
    }

    /** Nur für Tests: Kanäle, bekannte Playlist-Adressen, Tokens */
    internal fun cacheSizes(): Triple<Int, Int, Int> = Triple(contexts.size, synchronized(variantIndex) { variantIndex.size }, tokens.size)

    private fun lookupVariant(url: String): Pair<Ctx, Variant>? = synchronized(variantIndex) {
        val ref = variantIndex[url]
            ?: if (url.contains("_HLS_")) variantIndex[url.replace(Regex("([?&])_HLS_[a-z]+=[^&]*&?", RegexOption.IGNORE_CASE), "$1").trimEnd('?', '&')] else null
        ref?.let { it.ctx to it.want }
    }

    private fun processMediaPlaylist(url: String, text: String): String {
        val v = lookupVariant(url)
        if (v != null) {
            val (ctx, want) = v
            ctx.lastUsed = now()
            return synchronized(ctx.lock) {
                if (ctx.vod != null) processVod(text) else quickRefresh(processLive(ctx, url, want, text))
            }
        }
        // Nicht auf die Meldung warten: Der Player wartet sonst auf seine Playlist
        if (hasAds(text) && adSpoofing) runCatching { scanner.execute { runCatching { notifyAdComplete(null, text) } } }
        // Playlist, die in keiner Master-Playlist stand (sollte nicht vorkommen): Werbung nur abdecken
        if (!hasAds(text)) {
            if (fallbackMasked) events(Event.Unmasked)
            fallbackMasked = false
            return text
        }
        fallbackMasked = true
        events(Event.Masked(hold = false, endsAt = adEndsAt(text) ?: 0))
        return text
    }

    // ------------------------------------------------------------ Ad-Spoofing (RecordAdEvent)

    /**
     * Meldet Werbe-Impressionen und Quartile (1..4) sowie das Pod-Ende an Twitchs GraphQL-API,
     * damit Twitch den Werbeblock für diese Sitzung vorzeitig als gesehen beendet. [backup]: die eigene Werbung einer
     * Ersatz-Sitzung – immer anonym, mit deren Geräte-ID und Client-ID.
     */
    private fun notifyAdComplete(ctx: Ctx?, text: String, backup: BackupSpoof? = null): Boolean {
        if (!adSpoofing || text.isEmpty()) return false
        val adLines = text.lineSequence().filter { line ->
            line.startsWith("#EXT-X-DATERANGE") &&
                (line.contains("stitched-ad") || line.contains("twitch-stitched-ad") || line.contains("X-TV-TWITCH-AD-RADS-TOKEN"))
        }.toList()
        if (adLines.isEmpty()) return false

        val explicitPodLen = Regex("X-TV-TWITCH-AD-POD-LENGTH=\"(\\d+)\"").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val podLength = if (explicitPodLen > 0) explicitPodLen else adLines.size
        val nowMs = now()
        var spoofedAny = false

        for ((i, line) in adLines.withIndex()) {
            val attrs = parseAttrs(line)
            val radToken = attrs["X-TV-TWITCH-AD-RADS-TOKEN"]?.takeIf { it.isNotEmpty() } ?: continue
            val stitchedAdId = Regex("\\bID=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                ?: attrs["ID"]?.takeIf { it.isNotEmpty() }
                ?: attrs["X-TV-TWITCH-AD-COMMERCIAL-ID"]?.takeIf { it.isNotEmpty() }
                ?: radToken.take(32)
            if (stitchedAdId.isEmpty()) continue

            val recentAt = recentSpoofedAdIds[stitchedAdId]
            if (recentAt != null && nowMs - recentAt < 90_000L) {
                ctx?.spoofedAdIds?.add(stitchedAdId)
                continue
            }
            // Gerade erst gescheitert: nicht jede Aktualisierung mit denselben aussichtslosen Anfragen aufhalten
            val failedAt = failedSpoofAt[stitchedAdId]
            if (failedAt != null && nowMs - failedAt < SPOOF_RETRY_MS) continue
            if (ctx != null && !ctx.spoofedAdIds.add(stitchedAdId)) continue
            recentSpoofedAdIds[stitchedAdId] = nowMs
            if (recentSpoofedAdIds.size > 50) {
                recentSpoofedAdIds.entries.minByOrNull { it.value }?.key?.let { recentSpoofedAdIds.remove(it) }
            }

            val jwt = decodeJwtPayload(radToken)
            fun jwtText(key: String) = (jwt?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            fun first(vararg v: String?) = v.firstOrNull { !it.isNullOrEmpty() }
            val rollType = (attrs["X-TV-TWITCH-AD-ROLL-TYPE"] ?: "midroll").lowercase()
            val adPos = attrs["X-TV-TWITCH-AD-POD-POSITION"]?.toIntOrNull()?.takeIf { it >= 0 } ?: i
            val dur = first(attrs["X-TV-TWITCH-AD-DURATION"], attrs["DURATION"], attrs["X-TV-TWITCH-AD-POD-FILLED-DURATION"], jwtText("duration"))
                ?.toDoubleOrNull()?.takeIf { it > 0 } ?: 30.0
            val adDuration = max(1, dur.roundToInt())
            // In echten Playlists heißt das Attribut X-TV-TWITCH-AD-AD-SESSION-ID (zweimal AD-)
            val adSessionId = first(
                attrs["X-TV-TWITCH-AD-AD-SESSION-ID"], attrs["X-TV-TWITCH-AD-SESSION-ID"], attrs["X-TV-TWITCH-AD-POD-ID"], jwtText("session"),
            ).orEmpty()
            val linePodLen = attrs["X-TV-TWITCH-AD-POD-LENGTH"]?.toIntOrNull()?.takeIf { it > 0 }
            val thisPodLength = linePodLen ?: podLength

            fun makePacket(eventName: String, quartile: Int? = null, adTime: Int = 0): JsonObject {
                val payload = buildJsonObject {
                    put("stitched", true)
                    put("ad_id", stitchedAdId)
                    put("ad_session_id", adSessionId)
                    put("roll_type", rollType)
                    put("creative_id", attrs["X-TV-TWITCH-AD-CREATIVE-ID"] ?: "")
                    put("order_id", attrs["X-TV-TWITCH-AD-ORDER-ID"] ?: "")
                    put("line_item_id", attrs["X-TV-TWITCH-AD-LINE-ITEM-ID"] ?: "")
                    put("player_mute", false)
                    put("player_volume", 1.0)
                    put("visible", true)
                    put("duration", adDuration)
                    put("ad_position", adPos)
                    put("total_ads", thisPodLength)
                    put("ad_time", adTime)
                    if (quartile != null) put("quartile", quartile)
                    attrs["X-TV-TWITCH-AD-AD-FORMAT"]?.takeIf { it.isNotEmpty() }?.let { put("ad_format", it) }
                    attrs["X-TV-TWITCH-AD-COMMERCIAL-ID"]?.takeIf { it.isNotEmpty() }?.let { put("commercial_id", it) }
                }.toString()
                return buildJsonObject {
                    put("operationName", "ClientSideAdEventHandling_RecordAdEvent")
                    putJsonObject("variables") {
                        putJsonObject("input") {
                            put("eventName", eventName)
                            put("eventPayload", payload)
                            put("radToken", radToken)
                        }
                    }
                    putJsonObject("extensions") {
                        putJsonObject("persistedQuery") {
                            put("version", 1)
                            put("sha256Hash", GQL_EVENT_HASH)
                        }
                    }
                }
            }

            // Gemeldete Werbung je Werbeblock: dessen Ende (pod_complete) erst mit der letzten
            val podSet = ctx?.spoofedPods?.getOrPut(adSessionId.ifEmpty { "pod:$thisPodLength" }) { ConcurrentHashMap.newKeySet() }
            podSet?.add(stitchedAdId)
            val podDone = if (explicitPodLen > 0 || linePodLen != null) {
                adPos + 1 >= thisPodLength || (podSet?.size ?: 0) >= thisPodLength
            } else {
                i == adLines.lastIndex
            }
            val batch = buildJsonArray {
                add(makePacket("video_ad_impression", adTime = 0))
                add(makePacket("video_ad_quartile_complete", quartile = 1, adTime = (adDuration * 0.25).roundToInt()))
                add(makePacket("video_ad_quartile_complete", quartile = 2, adTime = (adDuration * 0.5).roundToInt()))
                add(makePacket("video_ad_quartile_complete", quartile = 3, adTime = (adDuration * 0.75).roundToInt()))
                add(makePacket("video_ad_quartile_complete", quartile = 4, adTime = adDuration))
                if (podDone) add(makePacket("video_ad_pod_complete", adTime = adDuration))
            }.toString()

            val tries: List<Boolean>
            var parallel = false
            if (backup != null) {
                tries = listOf(false)
            } else {
                // RecordAdEvent ist eine Mutation des Web-Players: mit seinem Login zuerst angemeldet. Mit dem Login einer
                // anderen App (TV) lehnt Twitch sie oft ab – dann zuerst die anonyme Meldung. Nennt das RADS-Token (JWT)
                // einen angemeldeten Zuschauer, ist unklar, welchen Weg Twitch anrechnet: dann beide gleichzeitig, damit
                // keiner auf den anderen wartet (T.spoofWait).
                val acc = TwitchApi.auth?.invoke()
                val webViewer = acc != null && (acc.second.isEmpty() || acc.second == WEB_CLIENT)
                tries = when {
                    acc == null -> listOf(false)
                    webViewer -> listOf(true, false)
                    else -> listOf(false, true)
                }
                parallel = acc != null && !webViewer && jwtText("viewer") != null
            }
            fun reportOnce(asViewer: Boolean): Boolean = try {
                val headers = if (backup != null) gqlHeaders(false, backup.clientId, backup.ident) else gqlHeaders(asViewer = asViewer)
                val parsed = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(fetchText(GQL_URL, batch, headers)) }.getOrNull()
                fun JsonElement?.failed(): Boolean {
                    if (this !is JsonObject) return true
                    if ((this["errors"] as? JsonArray)?.isNotEmpty() == true) return true
                    val error = ((this["data"] as? JsonObject)?.get("recordAdEvent") as? JsonObject)?.get("error")
                    return error != null && error !is JsonNull
                }
                when (parsed) {
                    is JsonArray -> parsed.isNotEmpty() && parsed.none { it.failed() }
                    is JsonObject -> !parsed.failed()
                    else -> false // keine Antwort, die man lesen kann: nicht als Erfolg werten
                }
            } catch (e: Exception) {
                Log.w(TAG, "Ad-Spoofing fehlgeschlagen: ${e.message}")
                false
            }
            val ok = if (parallel) {
                tries.map { asViewer -> scanner.submit<Boolean> { reportOnce(asViewer) } }.map { f ->
                    try {
                        f.get()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        false
                    } catch (_: Exception) {
                        false
                    }
                }.any { it }
            } else {
                tries.any { reportOnce(it) } // nacheinander bis zum ersten Erfolg
            }
            if (ok) {
                failedSpoofAt.remove(stitchedAdId)
                spoofedAny = true
                events(Event.AdSpoofed(stitchedAdId, rollType, backup != null))
            } else {
                ctx?.spoofedAdIds?.remove(stitchedAdId)
                podSet?.remove(stitchedAdId)
                recentSpoofedAdIds.remove(stitchedAdId)
                failedSpoofAt[stitchedAdId] = nowMs
                if (failedSpoofAt.size > 50) {
                    failedSpoofAt.entries.minByOrNull { it.value }?.key?.let { failedSpoofAt.remove(it) }
                }
            }
        }
        return spoofedAny
    }

    // ------------------------------------------------------------ Live

    private fun processLive(ctx: Ctx, url: String, want: Variant, text: String): String {
        val tl = ctx.tl
        ctx.lastNativeAt = now()
        ctx.lastWant = want
        if (ctx.prewarmed == ctx.gen) startKeepalive(ctx) // nach einer Pause wieder
        var curText = text
        var nat = parseMedia(curText, url)
        if (nat.segs.isEmpty() || nat.ended) return curText
        var natAds = hasAds(curText)

        // 1. PRIMÄR: Ad-Spoofing versuchen, sobald Werbung in der eigenen Sitzung auftaucht.
        // Wenn Twitch nach dem Spoofing (RecordAdEvent) die Werbung sofort aus der eigenen Playlist
        // entfernt, läuft der Original-Stream ohne Qualitätswechsel direkt weiter.
        // Nur solange die Werbung am Live-Ende läuft (nicht für alte Werbestücke weiter oben im Fenster),
        // und der Player wartet darauf höchstens T.spoofWait – die Meldung läuft sonst im Hintergrund weiter.
        if (natAds && adSpoofing && nat.segs.last().ad) {
            val adText = curText
            val began = now()
            if (within(scanner.submit<Boolean> { notifyAdComplete(ctx, adText) }, T.spoofWait) == true) {
                ctx.adStats?.spoofed = true
                // Noch einmal schauen; Twitch braucht oft einen Moment: Ist die Werbung noch am Live-Ende, nach
                // T.spoofSettle ein zweites Mal (solange der Player insgesamt nicht zu lange wartet)
                for (look in 0 until 2) {
                    if (look > 0) {
                        if (T.spoofSettle <= 0 || now() - began + T.spoofSettle > T.spoofWait * 2) break
                        try {
                            Thread.sleep(T.spoofSettle)
                        } catch (_: InterruptedException) {
                            throw interrupted()
                        }
                    }
                    val freshText: String
                    val freshNat: Media
                    try {
                        freshText = fetchNativeText(ctx, url)
                        freshNat = parseMedia(freshText, url)
                    } catch (e: Exception) {
                        if (e.isInterruption()) throw interrupted()
                        break
                    }
                    if (freshNat.segs.isEmpty() || freshNat.ended) break
                    if (!hasAds(freshText)) {
                        curText = freshText
                        nat = freshNat
                        natAds = false
                        ctx.cleanStreak = T.nativeClean
                        if (!ctx.inAd) events(Event.Summary(now() - began, true, mapOf("native" to 1), 0, 0))
                        break
                    }
                    if (freshNat.segs.any { it.ad } && !freshNat.segs.last().ad) {
                        curText = freshText
                        nat = freshNat
                        break
                    }
                }
            }
        } else if (natAds && adSpoofing && T.earlySpoof && adAnnounced(nat, curText)) {
            // Twitch kündigt eine Werbepause an (ihre Markierung, noch kein Werbestück): gleich melden, im Hintergrund
            val adText = curText
            runCatching { scanner.execute { runCatching { notifyAdComplete(ctx, adText) } } }
        }

        trackNative(ctx, nat, natAds)
        noteLive(ctx, nat)
        val nid = ctx.nativeId

        // Die eigene Sitzung des Players, sobald sie (wieder) werbefrei ist
        if (!natAds && (tl.source == nid || ctx.cleanStreak >= T.nativeClean)) {
            val wasBackup = typeOf(tl.source)
            serve(ctx, url, nid, nat)?.let { out ->
                if (wasBackup != null) note("zurück zur eigenen Sitzung (von $wasBackup)")
                setBridge(ctx, false)
                endAd(ctx)
                return out
            }
        }
        // Die Werbung ist vorbei – am Live-Ende liegen wieder Live-Stücke –, steht aber noch im HLS-Fenster
        // (nach einer Start-Werbung minutenlang): Der Player bekommt gleich wieder die eigene Sitzung, ohne
        // die Werbestücke. Vorher blieb er auf der Ersatz-Sitzung (oft 360p), bis das Fenster ganz sauber war.
        if (natAds && adOver(nat, curText, if (tl.source == nid) 1 else T.nativeTail)) {
            val from = typeOf(tl.source)
            serve(ctx, url, nid, nat, strip = true)?.let { out ->
                if (from != null) note("Werbung vorbei: zurück zur eigenen Sitzung (von $from)")
                setBridge(ctx, false)
                endAd(ctx)
                return out
            }
        }
        if (natAds) startAd(ctx)

        // 2. FALLBACK: Wenn die Werbung trotz Ad-Spoofing weiter in der eigenen Playlist steckt,
        // auf eine werbefreie Ersatz-Sitzung (360p-Brücke bzw. volle Qualität) ausweichen.
        // Die Aufzeichnung ist keine solche Sitzung: Auf ihr werden die Live-Quellen durchgesehen wie bei Schwarz.
        val srcType = typeOf(ctx.tl.source)
        val curType = srcType.takeIf { it != "archive" }
        // Die laufende Aufzeichnung (statt Schwarz): Hat der Player schon Schwarz oder die Aufzeichnung, wird sie gleich
        // gefragt, sonst neben den letzten Versuchen unten – nacheinander würde sein Puffer leerlaufen.
        val archiveNow = archiveOn && ctx.login != null
        fun askArchive(): Future<ArchivePlaylist?> {
            ctx.archiveJob?.let { (w, f) -> if (w == want && !f.isDone) return f }
            return scanner.submit<ArchivePlaylist?> { archivePlaylist(ctx, want) }.also { ctx.archiveJob = want to it }
        }
        var arF: Future<ArchivePlaylist?>? = if (archiveNow && (ctx.tl.source == "hold" || srcType == "archive")) askArchive() else null
        // Liegt sie bereit, wird auf eine werbefreie Live-Quelle höchstens T.liveTry gewartet: Jede Sekunde, in der der Player
        // nichts Neues bekommt, leert seinen Puffer (tote Proxys hielten ihn 4 s auf, dann war er schwarz). Was noch
        // unterwegs ist, läuft im Hintergrund weiter – für die nächste Abfrage.
        val began = now()
        val enough = { now() - began >= T.liveTry && arF?.let { it.isDone && within(it, 0) != null } == true }
        // Der Proxy (letzte Möglichkeit vor Schwarz): Hat der Player schon das schwarze Bild – eben war nichts Eigenes
        // werbefrei –, wird er gleich mitgefragt, neben der Suche unten; sonst erst danach, neben dem zweiten Blick auf die
        // gehaltenen Ersatz-Sitzungen. Jede Sekunde nacheinander hier leert den Puffer des Players.
        val wantProxy = proxyMode() != "off" && ctx.login != null
        var pxF: Future<Backup?>? = null
        fun askProxy(): Future<Backup?> = pxF ?: scanner.submit<Backup?> {
            var px = backupPlaylist(ctx, "proxy", want, true)
            // der bisherige Proxy hat jetzt selbst Werbung (pausiert): gleich der nächste
            if (px != null && px.ads) px = backupPlaylist(ctx, "proxy", want, true)
            px
        }.also { pxF = it }
        if (wantProxy && ctx.tl.source == "hold") askProxy()
        val cur = curType?.let { backupPlaylist(ctx, it, want, false) }
        val curOk = cur != null && !cur.ads
        // Nichts Werbefreies läuft: Die Aufzeichnung macht sich nebenher bereit
        if (!curOk && natAds && archiveNow && ctx.tl.lastOut >= 0 && arF == null) arF = askArchive()
        if (!curOk && !natAds) {
            // Ersatz weg oder mit Werbung, eigene Sitzung frei: zurück
            serve(ctx, url, nid, nat, force = true)?.let { out ->
                if (srcType != null) note("zurück zur eigenen Sitzung (von $srcType)")
                setBridge(ctx, false)
                endAd(ctx)
                return out
            }
        }

        // Sonst / besser: sofort die 360p-Brücke, volle Qualität, sobald sie sich als frei erwiesen hat
        val lqF = if (curOk) null else race(
            lqTypes.filter { it != curType && ctx.lqBusy.add(it) }.map { type ->
                {
                    try {
                        backupPlaylist(ctx, type, want, true)
                    } finally {
                        ctx.lqBusy.remove(type)
                    }
                }
            },
        )
        var hq: Backup? = null
        if (!curOk || cur!!.lq) {
            hq = provenHq(ctx, want, curType)
            if (hq == null) {
                val scan = searchHq(ctx, want, curType)
                hq = if (curOk || scan == null) null else patient(scan, T.search, enough)
                if (hq != null && hq.want != want) hq = backupPlaylist(ctx, hq.type, want, true)
                if (hq != null && hq.ads) hq = null
            }
        }
        // Die erste werbefreie Brücke gewinnt: Eine langsame darf die Anfrage des Players nicht aufhalten
        val lqs = lqF?.firstGood(T.bridgeWait, enough) { !it.ads }.orEmpty().filter { !it.ads }
        val picks = ArrayList<Backup>()
        if (curOk && !cur!!.lq) picks += cur
        if (hq != null && hq.proven) picks += hq
        if (curOk) picks += cur!!
        picks += lqs
        if (hq != null) picks += hq
        fun use(b: Backup, force: Boolean): String? {
            val before = ctx.tl.source
            val out = serve(ctx, url, b.id, b.parsed, strip = b.strip, force = force) ?: return null
            if (before != b.id) {
                note("Ersatz-Sitzung ${b.type} (${b.res})${if (force) " sofort" else ""}")
                events(Event.BackupUsed(b.type))
            }
            b.session.trusted = true
            ctx.failSince = 0
            ctx.adStats?.let { it.sources[b.type] = (it.sources[b.type] ?: 0) + 1 }
            unmask(ctx)
            setArchive(ctx, false)
            setBridge(ctx, b.lq)
            return out
        }
        if (picks.isEmpty() && archiveNow && arF == null) arF = askArchive()
        // Vor Schwarz: die gehaltenen Ersatz-Sitzungen mit Werbung noch einmal ansehen (ohne neue Tokens) – ist die kurze
        // Start-Werbung einer vorbei, übernimmt sie den Rest einer langen Werbepause – und zugleich der Playlist-Proxy
        // (anderes Land, meist ohne Werbung). Erst jetzt, damit er nicht erfährt, was geschaut wird, solange eine eigene
        // Sitzung werbefrei ist; eine wieder freie gehaltene Sitzung hat Vorrang.
        if (picks.isEmpty() && (T.holdBackups || wantProxy)) {
            val pxNow = if (wantProxy) askProxy() else null
            if (T.holdBackups) picks += recheckHeldBackups(ctx, want, curType, enough)
            if (picks.isEmpty() && pxNow != null) {
                val px = patient(pxNow, T.proxyWait, enough)
                if (px != null && !px.ads) picks += px
            }
        }
        for (b in picks) use(b, false)?.let { return it } // null: noch nichts Neueres als beim Player
        // Werbefrei, aber ein paar Sekunden zurück: Der Player hat noch ein paar Sekunden im Puffer, also bleibt seine
        // Playlist eine Aktualisierung lang, wie sie ist (T.lagWait) – meist hat die Quelle dann aufgeholt und nichts
        // kommt doppelt. Danach trotzdem hin: ein paar Sekunden doppelt sind besser als die Werbepause schwarz.
        val tlNow = ctx.tl
        if (picks.isNotEmpty() && tlNow.source != "hold" && tlNow.lastOut >= 0 && T.lagWait > 0 &&
            (ctx.lagSince == 0L || now() - ctx.lagSince < T.lagWait)
        ) {
            // die Playlist, die der Player gerade hatte – oder, für eine, die er länger nicht hatte (andere Qualität),
            // die aktuelle Quelle ohne Werbung
            val kept = tlNow.texts[url]?.takeIf { now() - it.second < 4000 }?.first
            val keep = kept ?: run {
                val own = if (tlNow.source == nid) nat else if (cur != null && cur.id == tlNow.source) cur.parsed else null
                own?.let { serve(ctx, url, tlNow.source, it, strip = true) }
            }
            if (keep != null) {
                if (ctx.lagSince == 0L) ctx.lagSince = now()
                note("warte kurz auf ${picks[0].type} (liegt zurück)")
                return keep
            }
        }
        for (b in picks) use(b, true)?.let { return it }

        // Die werbefreie Quelle, auf der der Player ist, antwortet nicht (Netz, Sitzung abgelaufen), und sonst ist gerade
        // nichts werbefrei: Er hat noch ein paar Sekunden im Puffer – seine Playlist bleibt einen Moment, wie sie ist
        // (T.failKeep), meist antwortet sie bei der nächsten Abfrage wieder. Kein Schwarz wegen eines Aussetzers.
        val hiccup = if (curType != null && cur == null) ctx.tl.texts[url]?.takeIf { now() - it.second < 4000 }?.first else null
        if (hiccup != null) {
            if (ctx.failSince == 0L) {
                ctx.failSince = now()
                note("$curType antwortet nicht: erst den Puffer")
            }
            if (now() - ctx.failSince < T.failKeep) return hiccup
        }

        // Nichts werbefrei
        setBridge(ctx, false)
        // Echte Live-Stücke (nur die Markierung einer Werbung steht im Fenster) nie durch Schwarz ersetzen
        if (nat.segs.none { it.ad }) {
            serve(ctx, url, nid, nat, strip = true, force = true)?.let { out ->
                unmask(ctx)
                setArchive(ctx, false)
                return out
            }
        }
        val black = canHold(ctx, want)
        if (black) {
            // Neue Live-Stücke aus der eigenen Playlist, sonst schwarze Ersatz-Stücke
            val tl2 = ctx.tl
            // (auf der Aufzeichnung nur hinter der Werbung: Die davor stecken in deren nächsten Stücken – sonst ginge es hin und her)
            val behind = typeOf(tl2.source) == "archive" && nat.segs.last().ad
            val fresh = !behind && liveRun(nat.segs).any { s ->
                tl2.lastOut < 0 || if (tl2.source == nid) s.seq + tl2.offset > tl2.lastOut else s.pdt != null && s.pdt >= tl2.lastEnd - 500
            }
            val live = if (fresh) serve(ctx, url, nid, nat, strip = true) else null
            if (live != null) {
                unmask(ctx) // die Werbung ist vorbei, nur ihre Tags stehen noch in Twitchs Fenster
                setArchive(ctx, false)
                return live
            }
        }
        // Die laufende Aufzeichnung statt Schwarz (oder der verdeckten Werbung): Der Stream läuft ein paar Sekunden hinter
        // live weiter. Reicht sie noch nicht so weit wie das, was der Player hat (10-s-Stücke), bleibt seine Playlist, wie
        // sie ist, solange sein Puffer reicht – oft holt sie das auf. Sonst kommt ihr neuestes Stück noch einmal: bis zu
        // 20 s doppelt, aber kein Schwarz.
        if (archiveNow && ctx.tl.lastOut >= 0) {
            val job = arF ?: askArchive()
            val ar = within(job, T.archiveWait)
            ctx.archive?.pending = !job.isDone // sie lässt auf sich warten: gleich geht es aus ihr weiter
            if (ar != null) {
                val was = ctx.tl.source
                var out = serve(ctx, url, ar.id, ar.parsed, overlap = true)
                if (out == null) {
                    val kept = if (was != "hold") ctx.tl.texts[url]?.first else null
                    val left = aheadLeft()
                    val enoughBuffer = if (left != null) left > T.archiveLead else now() - ctx.tl.fedAt < T.archiveKeep
                    if (kept != null && enoughBuffer) {
                        if (ctx.archiveKeepSince == 0L) {
                            ctx.archiveKeepSince = now()
                            note("Aufzeichnung noch nicht so weit: erst den Puffer" + if (left != null) " (${left / 100 / 10.0} s)" else "")
                        }
                        return kept
                    }
                    out = serve(ctx, url, ar.id, ar.parsed, overlap = true, again = true)
                }
                if (out != null) {
                    if (was != ar.id) {
                        note("Aufzeichnung statt Schwarz (${ar.res}, ${ar.behind / 1000} s hinter live)")
                        events(Event.BackupUsed("archive"))
                    }
                    ctx.adStats?.let { it.sources["archive"] = (it.sources["archive"] ?: 0) + 1 }
                    unmask(ctx)
                    setArchive(ctx, true, adEndsAt(curText) ?: 0)
                    ctx.archiveKeepSince = 0
                    return out
                }
            }
        }
        setArchive(ctx, false)
        if (black) return mask(ctx, hold(ctx, url, nat), curText, true)
        // Beim Bisherigen bleiben, die Oberfläche deckt die Werbung ab
        if (cur != null) serve(ctx, url, cur.id, cur.parsed)?.let { return mask(ctx, it, curText, false) }
        return mask(ctx, serve(ctx, url, nid, nat, force = true) ?: curText, curText, false)
    }

    /** VODs: Die Playlist ist komplett, Werbestücke fallen einfach weg. */
    private fun processVod(text: String): String {
        if (!hasAds(text)) return text
        val p = parseMedia(text, null)
        val keep = p.segs.filter { !it.ad }
        if (keep.isEmpty() || keep.size == p.segs.size) return text
        val first = p.segs[0].seq
        val entries = keep.mapIndexed { i, s ->
            Entry(first + i, s.ds, s.disc, s.map, s.key, s.seq, s.tags.filterNot { isAdLine(it) }, s.uri, s.dur, s.pdt, false, 0)
        }
        return render(p.header.filterNot { isAdLine(it) }, entries, if (p.ended) listOf("#EXT-X-ENDLIST") else emptyList())
    }

    private fun trackNative(ctx: Ctx, nat: Media, ads: Boolean) {
        val lastSeq = nat.segs.last().seq
        if (ads) ctx.cleanStreak = 0
        else if (ctx.natLastSeq == null || lastSeq > ctx.natLastSeq!!) ctx.cleanStreak++ // nur neue Playlists zählen
        learnFormat(ctx, nat.segs, own = true)
        ctx.natLastSeq = lastSeq
    }

    /**
     * fMP4 oder MPEG-TS? Das sagen die Live-Stücke (Werbung kann als fMP4 in einem MPEG-TS-Stream kommen) – auch
     * solange eine Werbung, die vorbei ist, noch im Fenster steht. Eine Ersatz-Sitzung ist derselbe Stream: Sie
     * verrät das Format, wenn die eigene Playlist nur Werbung hat (Start-Werbung).
     */
    private fun learnFormat(ctx: Ctx, segs: List<Seg>, own: Boolean) {
        val f = formatOf(segs)
        if (f != null && (own || ctx.fmp4 == null)) ctx.fmp4 = f
        if (own && f == null) ctx.adFmp4 = segs.any(::isFmp4Seg)
    }

    /**
     * Das schwarze Ersatz-Stück ist MPEG-TS: In einem fMP4-Stream bricht es den Decoder. Solange das Format offen
     * ist (Start-Werbung), entscheiden die Werbestücke: Sind sie fMP4, ist es der Stream womöglich auch; sind sie
     * MPEG-TS, bekommt der Player ohnehin MPEG-TS.
     */
    private fun canHold(ctx: Ctx, want: Variant): Boolean {
        if (ctx.vod != null || want.family == "hevc" || want.family == "av1") return false
        val f = ctx.fmp4
        return if (f == null) !ctx.adFmp4 else !f
    }

    private fun startAd(ctx: Ctx) {
        if (ctx.inAd) return
        ctx.inAd = true
        // für die Zusammenfassung an ihrem Ende
        ctx.adStats = AdStats(now())
        ctx.tl.coverFrom = 0
        ctx.tl.coverUntil = 0
        ctx.failSince = 0
        ctx.sessions.values.forEach { if (it.last == "werbung") it.retryAt = 0 } // neue Werbepause: neu fragen
        events(Event.AdStart)
    }

    private fun endAd(ctx: Ctx) {
        unmask(ctx)
        setArchive(ctx, false)
        if (!ctx.inAd) return
        ctx.inAd = false
        ctx.spoofedAdIds.clear()
        ctx.spoofedPods.clear()
        events(Event.AdEnd)
        val st = ctx.adStats ?: return
        ctx.adStats = null
        val sum = Event.Summary(now() - st.start, st.spoofed, st.sources.toMap(), st.hold, st.masked)
        Log.i(TAG, "Werbepause: $sum")
        events(sum)
    }

    /** [adText]: die eigene Playlist mit der Werbung (für das Ende der Werbepause laut Markierung, Countdown). */
    private fun mask(ctx: Ctx, out: String, adText: String, hold: Boolean): String {
        ctx.adStats?.let { if (hold) it.hold++ else it.masked++ }
        ctx.masked = true
        events(Event.Masked(hold, adEndsAt(adText) ?: 0, ctx.tl.coverFrom, ctx.tl.coverUntil, ctx.archive?.pending == true))
        return out
    }

    private fun unmask(ctx: Ctx) {
        if (!ctx.masked) return
        ctx.masked = false
        events(Event.Unmasked)
    }

    /** Solange der Player auf der Aufzeichnung ist: Die Oberfläche zeigt einen kleinen Hinweis statt des schwarzen Bilds. */
    private fun setArchive(ctx: Ctx, on: Boolean, endsAt: Long = 0) {
        if (!on) ctx.archiveKeepSince = 0
        if ((ctx.archiveSince != 0L) == on) return
        ctx.archiveSince = if (on) now() else 0
        events(Event.Archive(on, endsAt))
    }

    private fun note(text: String) {
        Log.i(TAG, text)
        events(Event.Note(text))
    }

    private fun setBridge(ctx: Ctx, on: Boolean) {
        if ((ctx.bridgeSince != 0L) == on) return
        ctx.bridgeSince = if (on) now() else 0
        events(Event.Bridge(on))
    }

    private fun typeOf(source: String): String? {
        val i = source.indexOf(':')
        val type = if (i < 0) "" else source.substring(0, i)
        return type.takeIf { it.isNotEmpty() && it != "native" }
    }

    private fun <T> within(f: Future<T>, ms: Long): T? = try {
        f.get(ms, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        null
    } catch (_: InterruptedException) {
        throw interrupted()
    } catch (_: Exception) {
        null
    }

    /** Mehrere Anfragen, die gleichzeitig laufen ([race]). */
    /** Wie [within], aber nur, bis es [enough] ist (siehe T.liveTry). */
    private fun <T> patient(f: Future<T>, ms: Long, enough: () -> Boolean): T? {
        val end = now() + ms
        while (true) {
            val left = end - now()
            val r = within(f, left.coerceIn(0, PATIENCE_STEP))
            if (f.isDone || left <= 0 || enough()) return r
        }
    }

    private class Race<R : Any>(private val count: Int, private val done: LinkedBlockingQueue<List<R>>) {
        /**
         * Die Ergebnisse, die da sind, sobald das erste gute eintrifft (oder alle fertig sind, oder [ms] um sind).
         * Eine langsame Anfrage hält die anderen nicht auf; sie läuft im Hintergrund zu Ende.
         */
        fun firstGood(ms: Long, enough: () -> Boolean = { false }, good: (R) -> Boolean): List<R> {
            val got = ArrayList<R>()
            val deadline = System.nanoTime() + ms * 1_000_000
            repeat(count) {
                var r: List<R>? = null
                while (r == null) {
                    val left = deadline - System.nanoTime()
                    r = try {
                        done.poll(min(left, PATIENCE_STEP * 1_000_000), TimeUnit.NANOSECONDS)
                    } catch (_: InterruptedException) {
                        throw interrupted()
                    }
                    if (r == null && (left <= 0 || enough())) return got
                }
                got += r
                if (r.any(good)) return got
            }
            return got
        }
    }

    private fun <R : Any> race(tasks: List<() -> R?>): Race<R> {
        val done = LinkedBlockingQueue<List<R>>()
        tasks.forEach { task -> scanner.execute { done.put(listOfNotNull(runCatching(task).getOrNull())) } }
        return Race(tasks.size, done)
    }

    /**
     * Ist die Werbung in dieser Playlist vorbei? Am Ende liegen wieder Live-Stücke (mindestens [need]),
     * hinter den Werbestücken – oder, wenn nur noch die Markierung der Werbung im Fenster steht, hinter
     * deren Endzeit bzw. hinter Twitchs Markierung der Rückkehr zu Live ([liveSourceAfterAd]). Nach einer
     * Start-Werbung lässt Twitch Werbestücke und Markierung minutenlang stehen.
     */
    private fun adOver(p: Media, text: String, need: Int): Boolean {
        val segs = p.segs
        val live = segs.size - 1 - segs.indexOfLast { it.ad }
        if (live < max(1, need)) return false
        if (live < segs.size) return true
        if (liveSourceAfterAd(text)) return true
        val end = adEndsAt(text) ?: return false
        val first = segs[0].pdt ?: return false
        return first >= end - 1000
    }

    /**
     * Nur die Markierung der Werbung im Fenster, noch kein Werbestück, und nach ihr kommt die Werbung erst noch oder läuft
     * gerade am Live-Ende: Twitch kündigt eine Pause an. Jetzt gemeldet, bleibt sie oft ganz aus.
     */
    private fun adAnnounced(p: Media, text: String): Boolean {
        if (p.segs.isEmpty() || p.segs.any { it.ad } || !text.contains("X-TV-TWITCH-AD-RADS-TOKEN")) return false
        val end = adEndsAt(text) ?: return false
        val last = p.segs.last()
        val pdt = last.pdt ?: return false
        return pdt + (last.dur * 1000).toLong() < end
    }

    // ------------------------------------------------------------ Ersatz-Sitzungen

    /** [clientId]: die Client-ID einer anderen App ("tv") · [ident]: eigene Geräte-/Sitzungs-ID einer anonymen Ersatz-Sitzung */
    private fun gqlHeaders(asViewer: Boolean = false, clientId: String? = null, ident: Ident? = null): Map<String, String> {
        val acc = if (asViewer) TwitchApi.auth?.invoke() else null
        val h = LinkedHashMap<String, String>(8)
        val client = clientId ?: acc?.second ?: WEB_CLIENT
        h["Client-ID"] = client
        val id = if (acc == null) ident else null
        h["Device-ID"] = id?.device ?: deviceId
        h["X-Device-Id"] = id?.device ?: deviceId
        h["Client-Session-Id"] = id?.session ?: sessionId
        if (acc != null) h["Authorization"] = "OAuth ${acc.first}"
        // wie twitch.tv im Browser
        if (client == WEB_CLIENT) {
            h["Origin"] = "https://www.twitch.tv"
            h["Referer"] = "https://www.twitch.tv/"
        }
        return h
    }

    /**
     * Anonyme Ersatz-Sitzungen fragen mit eigener Geräte-/Sitzungs-ID ([Config.freshIdentity]): Twitch entscheidet Werbung
     * auch je Gerät, und die eigene ID hängt nicht an jeder Ersatz-Sitzung. Nach Werbung eine neue.
     */
    private fun identityFor(ctx: Ctx, type: String): Ident? =
        if (!T.freshIdentity) null else ctx.ids.getOrPut(type) { Ident(randomHex(32), randomHex(16)) }

    private fun newIdentity(ctx: Ctx, type: String): Boolean {
        if (!T.freshIdentity) return false
        ctx.ids.remove(type)
        tokens.remove(ctx.key + "|" + type)
        return true
    }

    private val deviceId = sharedDeviceId
    private val sessionId = sharedSessionId

    private fun tokenUntil(value: String): Long = runCatching {
        val exp = kotlinx.serialization.json.Json.parseToJsonElement(value).jsonObject["expires"]?.jsonPrimitive?.content?.toLong()
        if (exp != null) min(exp * 1000 - 60000, now() + 15 * 60000) else null
    }.getOrNull() ?: (now() + 5 * 60000)

    /** PlaybackAccessToken: die Abfrage selbst oder ([persisted]) die gespeicherte des Web-Players */
    private fun tokenBody(variables: JsonObject, persisted: Boolean): String = buildJsonObject {
        if (persisted) {
            put("operationName", "PlaybackAccessToken")
            put("variables", variables)
            putJsonObject("extensions") {
                putJsonObject("persistedQuery") {
                    put("version", 1)
                    put("sha256Hash", PAT_HASH)
                }
            }
        } else {
            put("operationName", "PlaybackAccessToken_Template")
            put("query", TwitchApi.TOKEN_QUERY)
            put("variables", variables)
        }
    }.toString()

    private fun getToken(ctx: Ctx, type: String): Token {
        val key = ctx.key + "|" + type
        tokens[key]?.let { if (it.until > now()) return it }
        val pt = parseType(type)
        val variables = buildJsonObject {
            put("isLive", ctx.vod == null)
            put("login", ctx.login ?: "")
            put("isVod", ctx.vod != null)
            put("vodID", ctx.vod ?: "")
            put("playerType", pt.playerType)
            put("platform", pt.platform)
        }
        val clientId = pt.clientId
        val ident = identityFor(ctx, type)
        var lastError = "kein Token"
        // Zuerst anonym; mit dem angemeldeten Konto nur, falls Twitch ablehnt (z. B. Sub-Only-Streams). Sitzungen einer
        // anderen App (TV, Android) nur mit einem Login dieser App (ein Token gehört zu seiner Client-ID).
        for (asViewer in listOf(false, true)) {
            val acc = if (asViewer) TwitchApi.auth?.invoke() ?: break else null
            if (acc != null && clientId != null && acc.second != clientId) break
            // die Abfrage selbst; nimmt Twitch sie nicht (Fehler, kein Token): die gespeicherte des Web-Players
            for (persisted in listOf(false, true)) {
                val body = tokenBody(variables, persisted)
                val json = kotlinx.serialization.json.Json.parseToJsonElement(fetchText(GQL_URL, body, gqlHeaders(asViewer, clientId, ident))).jsonObject
                val data = json["data"] as? JsonObject
                val t = (data?.get("streamPlaybackAccessToken") ?: data?.get("videoPlaybackAccessToken")) as? JsonObject
                val auth = t?.get("authorization") as? JsonObject
                if ((auth?.get("isForbidden") as? JsonPrimitive)?.contentOrNull == "true") {
                    lastError = "forbidden ${(auth["forbiddenReasonCode"] as? JsonPrimitive)?.contentOrNull.orEmpty()}"
                    break
                }
                val value = (t?.get("value") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
                val sig = (t?.get("signature") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
                if (value != null && sig != null) {
                    return Token(value, sig, tokenUntil(value)).also { tokens[key] = it }
                }
                val errMsg = ((json["errors"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("message")?.let { (it as? JsonPrimitive)?.contentOrNull }
                if (!errMsg.isNullOrBlank()) lastError = errMsg
            }
        }
        throw IOException(lastError)
    }

    // ------------------------------------------------------------ Playlist-Proxy
    // v1 (https://…): nur die Master-Playlist kommt vom Proxy (luminous.dev).
    // v2 (httpproxy://[user:pass@]host:port): ein HTTP-Proxy für das anonyme Token, die Master-Playlist und jede Media-
    // Playlist. Immer ohne Anmeldung, Cookies und die eigene Geräte-ID, nie für Videostücke, und nur, wenn jede Adresse in
    // der Master-Playlist von Twitch ist (ein Proxy kann dem Player nichts anderes unterschieben).

    /** Die Einstellung; hat sie sich geändert, fängt alles neu an. */
    private fun proxy(): Proxy {
        val p = proxySettings()
        if (p != proxyConf) {
            proxyConf = p
            proxyGood = null
            proxyPaused.clear()
            proxyClients.clear()
            contexts.values.forEach {
                it.sessions.remove("proxy")
                it.alwaysHttpProxy = null
            }
        }
        return p
    }

    private fun proxyMode(): String = proxy().mode.takeIf { it == "fallback" || it == "always" } ?: "off"

    /** Proxy "immer" über einen HTTP-Proxy, der gerade nicht pausiert: über ihn auch die eigenen Media-Playlists. */
    private fun alwaysProxyOf(ctx: Ctx): String? {
        val px = ctx.alwaysHttpProxy ?: return null
        if (proxyMode() != "always") return null
        return px.takeIf { (proxyPaused[it] ?: 0L) <= now() }
    }

    /** Die eigene Media-Playlist noch einmal – mit Proxy "immer" über den HTTP-Proxy, versagt er, direkt. */
    private fun fetchNativeText(ctx: Ctx, url: String): String {
        alwaysProxyOf(ctx)?.let { px ->
            try {
                return proxyFetchText(px, url)
            } catch (e: Exception) {
                if (e.isInterruption()) throw interrupted()
                pauseProxy(px)
                Log.w(TAG, "Proxy ${proxyLabel(px)}: ${e.message}")
            }
        }
        return fetchText(url)
    }

    /**
     * Master-Playlist über einen HTTP-Proxy: ein anonymes Token (eigene Geräte-ID, kein Konto) und die Usher-Anfrage, beide
     * durch den Proxy. [usherTemplate]: die Usher-Adresse des Players (Codecs, niedrige Latenz usw. passen dann).
     */
    private fun httpProxyMaster(base: String, login: String, usherTemplate: String?): ProxyMaster {
        val ident = Ident(randomHex(32), randomHex(16))
        val variables = buildJsonObject {
            put("isLive", true)
            put("login", login)
            put("isVod", false)
            put("vodID", "")
            put("playerType", "site")
            put("platform", "web")
        }
        val headers = mapOf("Client-ID" to WEB_CLIENT, "Device-ID" to ident.device, "X-Device-Id" to ident.device, "Client-Session-Id" to ident.session)
        var tok: Pair<String, String>? = null
        var error = "Proxy: kein Token"
        // zuerst die gespeicherte Abfrage des Web-Players, dann die Abfrage selbst – auch, wenn die erste ganz scheitert
        for (persisted in listOf(true, false)) {
            val json = try {
                kotlinx.serialization.json.Json.parseToJsonElement(proxyFetchText(base, GQL_URL, tokenBody(variables, persisted), headers)) as? JsonObject
            } catch (e: Exception) {
                if (e.isInterruption()) throw interrupted()
                error = "Proxy: ${e.message ?: e}"
                continue
            }
            val t = (json?.get("data") as? JsonObject)?.get("streamPlaybackAccessToken") as? JsonObject
            val auth = t?.get("authorization") as? JsonObject
            if ((auth?.get("isForbidden") as? JsonPrimitive)?.contentOrNull == "true") {
                throw IOException("Proxy: forbidden ${(auth["forbiddenReasonCode"] as? JsonPrimitive)?.contentOrNull.orEmpty()}")
            }
            val value = (t?.get("value") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            val sig = (t?.get("signature") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            if (value != null && sig != null) {
                tok = value to sig
                break
            }
        }
        val (value, sig) = tok ?: throw IOException(error)
        val ch = java.net.URLEncoder.encode(login, "UTF-8").replace("+", "%20")
        val u = (usherTemplate?.toHttpUrlOrNull()
            ?: ("https://usher.ttvnw.net/api/channel/hls/$ch.m3u8?allow_source=true&allow_audio_only=true&fast_bread=true" +
                "&player_backend=mediaplayer&playlist_include_framerate=true&reassignments_supported=true&supported_codecs=h264").toHttpUrlOrNull()
            ?: throw IOException("ungültiger Kanal")).newBuilder()
        u.setQueryParameter("sig", sig)
        u.setQueryParameter("token", value)
        u.setQueryParameter("p", Random.nextInt(10_000_000).toString())
        u.setQueryParameter("play_session_id", randomHex(32))
        val href = u.build().toString()
        val text = proxyFetchText(base, href)
        if (!trustedMaster(text)) throw IOException("keine Twitch-Playlist")
        val variants = parseVariants(text, href)
        if (variants.isEmpty()) throw IOException("keine Varianten")
        return ProxyMaster(base, text, variants, httpProxy = base)
    }

    /** Alle Proxys pausieren – frühestens ab [until] darf wieder einer. */
    private class ProxiesPaused(val until: Long) : IOException("Proxys pausieren")

    /**
     * Der zuletzt funktionierende Proxy zuerst, sonst alle anderen gleichzeitig. [usherTemplate]: die Usher-Adresse des
     * Players (für HTTP-Proxys). Mit [want] (Notlösung in der Werbepause) entscheidet auch die Media-Playlist dieser
     * Qualität: Ein Proxy, dessen Land selbst Werbung zeigt, ist kein Ausweg – es gewinnt der erste **werbefreie**, nicht
     * der erste, der antwortet. Jeder Proxy mit Werbung oder Fehler pausiert für sich.
     */
    internal fun proxyMaster(login: String, usherTemplate: String? = null, want: Variant? = null): ProxyMaster {
        val t = now()
        val usable = parseProxyUrls(proxy().urls).filter { (proxyPaused[it] ?: 0L) <= t }
        if (usable.isEmpty()) throw ProxiesPaused(proxyResumeAt())
        fun ask(base: String): ProxyMaster? = try {
            val m = if (isHttpProxy(base)) {
                httpProxyMaster(base, login, usherTemplate)
            } else {
                val url = proxyMasterUrl(base, login)
                val text = fetchText(url)
                if (!trustedMaster(text)) throw IOException("keine Twitch-Playlist")
                val variants = parseVariants(text, url)
                if (variants.isEmpty()) throw IOException("keine Varianten")
                ProxyMaster(base, text, variants)
            }
            if (want != null) {
                val v = pickVariant(m.variants, want) ?: throw IOException("kein passender Codec (${want.family})")
                val mt = m.httpProxy?.let { proxyFetchText(it, v.uri) } ?: fetchText(v.uri)
                val mp = parseMedia(mt, v.uri)
                if (mp.segs.isEmpty() || mp.ended) throw IOException("leere Playlist")
                if ((hasAds(mt) || mp.segs.any { it.ad }) && !adOver(mp, mt, 1)) throw IOException("Werbung")
            }
            m
        } catch (e: Exception) {
            if (e.isInterruption()) throw interrupted()
            note("Proxy ${proxyLabel(base)}: ${e.message}")
            proxyPaused[base] = now() + T.proxyCooldown
            null
        }
        var rest = usable
        proxyGood?.takeIf { it in usable }?.let { good ->
            ask(good)?.let { return it }
            rest = usable - good
        }
        val m = race(rest.map { base -> { ask(base) } }).firstGood(T.fetch + 500) { true }.firstOrNull()
            ?: throw IOException("kein Proxy erreichbar")
        proxyGood = m.base
        return m
    }

    /** Nur für Tests */
    internal fun proxyGoodForTest() = proxyGood
    internal fun proxyPausedForTest(base: String) = (proxyPaused[base] ?: 0L) > now()
    internal fun unpauseProxiesForTest() = proxyPaused.clear()
    /** Nur für Tests: wie lange die Ersatz-Sitzung [type] noch wartet (ms) */
    internal fun retryInForTest(type: String): Long = contexts.values.firstNotNullOfOrNull { it.sessions[type] }?.let { it.retryAt - now() } ?: 0L
    internal fun retryNowForTest(type: String) = contexts.values.forEach { c -> c.sessions[type]?.retryAt = 0L }

    private fun pauseProxy(base: String?) {
        if (base == null) return
        proxyPaused[base] = now() + T.proxyCooldown
        if (proxyGood == base) proxyGood = null
    }

    /** Ab wann der erste pausierte Proxy wieder gefragt werden darf (jetzt, wenn einer frei ist). */
    private fun proxyResumeAt(): Long {
        val t = now()
        return parseProxyUrls(proxy().urls).minOfOrNull { max(t, proxyPaused[it] ?: 0L) } ?: (t + T.proxyCooldown)
    }

    private fun openSession(ctx: Ctx, type: String, old: Session?, want: Variant? = null): Session {
        if (type == "proxy") {
            val m = proxyMaster(ctx.login ?: throw IOException("kein Kanal"), ctx.usher, want)
            val id = synchronized(this) { ++sessionSeq }
            return Session(id, type, m.variants, old?.errors ?: 0, old?.last).also {
                it.base = m.base
                it.httpProxy = m.httpProxy
            }
        }
        val token = getToken(ctx, type)
        // Wie die eigene Anfrage des Players – Codecs, niedrige Latenz usw. passen dann
        val u = ctx.usher.toHttpUrlOrNull()?.newBuilder() ?: throw IOException("keine Usher-Adresse")
        u.setQueryParameter("sig", token.signature)
        u.setQueryParameter("token", token.value)
        u.setQueryParameter("p", Random.nextInt(10_000_000).toString())
        u.setQueryParameter("play_session_id", randomHex(32))
        val href = u.build().toString()
        val variants = parseVariants(fetchText(href), href)
        if (variants.isEmpty()) throw IOException("keine Varianten")
        val id = synchronized(this) { ++sessionSeq }
        return Session(id, type, variants, old?.errors ?: 0, old?.last).also {
            it.ident = ctx.ids[type]
            it.clientId = parseType(type).clientId
        }
    }

    /** Für Logs: der Proxy ohne Anmeldedaten */
    private fun proxyLabel(base: String): String =
        if (isHttpProxy(base)) base.replace(Regex("^httpproxy://([^/]*@)?", RegexOption.IGNORE_CASE), "").substringBefore('/')
        else base.toHttpUrlOrNull()?.host ?: base

    /** Der Proxy steht in einem Land ohne Werbung: Ein werbefreier Blick genügt. */
    private fun proven(s: Session) = isLq(s.type) || s.type == "proxy" || s.trusted || (s.cleanLooks >= 2 && now() - s.firstClean >= T.proof)

    private fun fail(ctx: Ctx, type: String, old: Session?, error: String, cooldown: Long = 0) {
        val s = old ?: Session(0, type, null, 0, null)
        s.variants = null
        s.errors++
        s.cleanLooks = 0
        s.retryAt = now() + (cooldown.takeIf { it > 0 } ?: min(60000L, (T.errorCooldown * 2.0.pow(s.errors - 1)).toLong()))
        if (s.last != "fehler") events(Event.Result(type, "fehler", error))
        s.last = "fehler"
        ctx.sessions[type] = s
        Log.d(TAG, "Ersatz $type: $error")
    }

    /** Die Playlist der Ersatz-Sitzung für die Variante, die der Player will (null: gerade nicht nutzbar). */
    private fun backupPlaylist(ctx: Ctx, type: String, want: Variant, respectCooldown: Boolean): Backup? {
        var s = ctx.sessions[type]
        val t = now()
        if (s != null && s.stalledAt != 0L && t - s.stalledAt < T.stalled) return null
        if (respectCooldown && s != null && s.retryAt > t) return null
        repeat(2) {
            val fresh = s == null || s!!.variants == null
            try {
                if (fresh) {
                    s = openSession(ctx, type, s, want).also { ctx.sessions[type] = it }
                }
                val sess = s!!
                val v = pickVariant(sess.variants!!, want)
                if (v == null) {
                    fail(ctx, type, sess, "kein passender Codec (${want.family})", T.forbidden)
                    return null
                }
                val text = sess.httpProxy?.let { proxyFetchText(it, v.uri) } ?: fetchText(v.uri)
                val parsed = parseMedia(text, v.uri)
                if (parsed.segs.isEmpty() || parsed.ended) throw IOException("leere Playlist")
                learnFormat(ctx, parsed.segs, own = false)
                val rawAds = hasAds(text)
                val segAds = parsed.segs.any { it.ad }
                // Ist die eigene Werbung der Ersatz-Sitzung vorbei – Live-Stücke wieder am Ende oder nur noch die Markierung
                // einer beendeten Werbung (Endzeit vorbei, Rückkehr zu Live) –, ist sie gleich nutzbar, ohne die Reste.
                // Die Markierung einer angekündigten oder laufenden Werbung zählt als Werbung, genau wie bei der eigenen
                // Sitzung: sonst wechselte der Player aus voller Qualität auf eine 360p-Brücke mit derselben Markierung.
                val over = (rawAds || segAds) && adOver(parsed, text, 1)
                val ads = (rawAds || segAds) && !over
                val strip = !ads && (rawAds || segAds)
                val lookedAt = now()
                sess.lastLook = lookedAt
                sess.errors = 0
                if (ads) {
                    sess.cleanLooks = 0
                    sess.trusted = false
                    if (sess.adSince == 0L) sess.adSince = lookedAt
                    // die eigene Werbung der Ersatz-Sitzung melden (anonym, mit ihrer Geräte-ID), im Hintergrund
                    if (adSpoofing && type != "proxy") {
                        val spoof = BackupSpoof(sess.ident, sess.clientId)
                        runCatching { scanner.execute { runCatching { notifyAdComplete(ctx, text, spoof) } } }
                    }
                    // ein Proxy mit Werbung pausiert für sich (pauseProxy unten), die anderen dürfen sofort
                    sess.retryAt = when {
                        type == "proxy" -> 0L
                        isLq(type) -> lookedAt + T.lqAdCooldown
                        else -> lookedAt + T.adCooldown
                    }
                    if (sess.last != "werbung") events(Event.Result(type, "werbung"))
                    sess.last = "werbung"
                    // Eine Ersatz-Sitzung mit kurzer Start-Werbung offen halten, statt sie gleich wegzuwerfen (die neue hätte
                    // wieder Start-Werbung) – erst nach T.rotateAfterAd eine neue Sitzung mit ([Config.freshIdentity]) neuer
                    // Geräte-ID; ein Proxy mit Werbung gleich: beim nächsten Mal ein anderer
                    val holdSession = type != "proxy" && T.holdBackups && T.rotateAfterAd > 0 && !(isLq(type) && T.lqAdCooldown == 0L)
                    if (type == "proxy") {
                        pauseProxy(sess.base)
                        note("Proxy ${sess.base?.let { proxyLabel(it) }}: Werbung")
                        sess.variants = null
                        sess.httpProxy = null
                        sess.adSince = 0
                    } else if (!holdSession || lookedAt - sess.adSince >= T.rotateAfterAd) {
                        if (newIdentity(ctx, type)) {
                            sess.variants = null
                            sess.adSince = 0
                        }
                    }
                } else {
                    if (sess.cleanLooks == 0) sess.firstClean = lookedAt
                    sess.cleanLooks++
                    sess.adSince = 0
                    sess.retryAt = 0
                    if (sess.last != "frei") events(Event.Result(type, "frei", v.res))
                    sess.last = "frei"
                }
                return Backup(type, "$type:${sess.id}", sess, parsed, text, ads, strip, isLq(type), v.res, want, !ads && proven(sess))
            } catch (e: Exception) {
                // abgebrochen (Kanalwechsel): die Sitzung ist nicht kaputt – nicht als Fehler zählen
                if (e.isInterruption()) throw interrupted()
                if (!fresh) { // die alte Sitzung ist abgelaufen: einmal mit einer neuen
                    s!!.variants = null
                    s!!.httpProxy = null
                    s!!.adSince = 0
                    return@repeat
                }
                val msg = e.message ?: e.toString()
                // Proxys: jeder fehlerhafte pausiert für sich (proxyMaster) – wieder fragen, sobald einer darf, nicht nach
                // einer von Fehler zu Fehler wachsenden Wartezeit (bis 60 s schwarz in einer langen Werbepause)
                val cooldown = when {
                    type == "proxy" -> max(500L, ((e as? ProxiesPaused)?.until ?: proxyResumeAt()) - now())
                    msg.contains("forbidden", true) -> T.forbidden
                    else -> 0L
                }
                fail(ctx, type, s, msg, cooldown)
                return null
            }
        }
        return null
    }

    /** Zweiter Blick auf eine volle Qualität, die vorher frei war (null: keine bereit). */
    private fun provenHq(ctx: Ctx, want: Variant, exclude: String?): Backup? {
        val t = now()
        val candidate = hqTypes.mapNotNull { ctx.sessions[it] }.filter { s ->
            s.type != exclude && s.variants != null && s.cleanLooks > 0 && s.retryAt <= t && (proven(s) || t - s.firstClean >= T.proof)
        }.maxByOrNull { it.lastLook } ?: return null
        val b = backupPlaylist(ctx, candidate.type, want, true)
        return if (b != null && !b.ads && b.proven) b else null
    }

    /**
     * Die gehaltenen Ersatz-Sitzungen mit Werbung noch einmal ansehen (ohne neue Tokens), wenn sonst nichts werbefrei ist:
     * Ist die kurze Start-Werbung einer vorbei, übernimmt sie den Rest einer langen Werbepause. Volle Qualität zuerst,
     * dann die am längsten nicht angesehenen; höchstens drei zugleich.
     */
    private fun recheckHeldBackups(ctx: Ctx, want: Variant, exclude: String?, enough: () -> Boolean): List<Backup> {
        if (!T.holdBackups) return emptyList()
        val t = now()
        val candidates = T.backupTypes.mapNotNull { ctx.sessions[it] }.filter { s ->
            s.type != exclude && s.type != "proxy" && s.variants != null && s.last == "werbung" &&
                (s.stalledAt == 0L || t - s.stalledAt >= T.stalled) && t - s.lastLook >= T.heldRecheck
        }.sortedWith(compareBy<Session> { if (isLq(it.type)) 1 else 0 }.thenBy { it.lastLook })
        val held = ArrayList<Session>(3)
        for (s in candidates) {
            if (held.size >= 3) break
            if (isLq(s.type) && !ctx.lqBusy.add(s.type)) continue // eine hängende Brücke nicht doppelt fragen
            held += s
        }
        if (held.isEmpty()) return emptyList()
        val tasks = held.map { s ->
            {
                try {
                    backupPlaylist(ctx, s.type, want, false)
                } finally {
                    if (isLq(s.type)) ctx.lqBusy.remove(s.type)
                }
            }
        }
        return race(tasks).firstGood(min(T.search, T.fetch), enough) { !it.ads }.filter { !it.ads }
    }

    /** Die vollen Qualitäten in kleinen Gruppen gleichzeitig durchsehen (immer nur eine Suche zugleich). */
    private fun searchHq(ctx: Ctx, want: Variant, exclude: String?): Future<Backup?>? {
        ctx.scan?.let { if (!it.isDone) return it }
        if (ctx.bridgeSince != 0L && now() - ctx.bridgeSince < T.hqDwell) return null
        val order = hqTypes.filter { it != exclude }.sortedWith(
            compareByDescending<String> { ctx.sessions[it]?.cleanLooks ?: 0 }
                .thenBy { ctx.sessions[it]?.errors ?: 0 },
        )
        val f = scanner.submit<Backup?> {
            try {
                for (group in order.chunked(HQ_BATCH)) {
                    val got = race(group.map { type -> { backupPlaylist(ctx, type, want, true) } }).firstGood(T.fetch) { !it.ads }
                    got.firstOrNull { !it.ads }?.let { return@submit it }
                }
                null
            } catch (_: Exception) {
                null
            }
        }
        ctx.scan = f
        return f
    }

    // ------------------------------------------------------------ Laufende Aufzeichnung (statt Schwarz)
    // Twitch zeichnet einen Stream auf, während er läuft (das VOD, wenn der Kanal seine Übertragungen behält). Gesucht wird
    // sie anonym mit eigener Geräte-ID, mit dem Konto nur, wenn Twitch sie Abonnenten vorbehält. Manche Kanäle lassen sie
    // verstecken, solange sie live sind (kein archiveVideo): Geschrieben wird sie trotzdem, auf dem VOD-CDN unter einem Pfad
    // aus Login, Sendungs-ID und Startzeit; der Host ist der der letzten Aufzeichnung des Kanals. Der Player bekommt immer
    // nur ihre neuesten Stücke – das, was gerade live läuft.

    private fun archiveOf(ctx: Ctx): Archive = ctx.archive ?: synchronized(this) {
        ctx.archive ?: Archive("archive:${++sessionSeq}").also { ctx.archive = it }
    }

    private fun noteArchive(a: Archive, result: String, detail: String) {
        if (a.last == result) return
        a.last = result
        events(Event.Result("archive", result, detail))
    }

    private fun archiveFailed(a: Archive, e: Throwable) {
        a.errors++
        val wait = (e as? ArchiveError)?.cooldown?.takeIf { it > 0 } ?: min(T.archiveCooldown, (2500 * 2.0.pow(min(10, a.errors - 1))).toLong())
        a.retryAt = now() + wait
        noteArchive(a, "fehler", e.message ?: e.toString())
    }

    private fun json(text: String): JsonObject? = kotlinx.serialization.json.Json.parseToJsonElement(text) as? JsonObject

    private fun JsonElement?.obj(key: String): JsonObject? = (this as? JsonObject)?.get(key) as? JsonObject
    private fun JsonElement?.str(key: String): String? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

    private fun archiveToken(ctx: Ctx, vod: String, asViewer: Boolean): Pair<String, String> {
        val variables = buildJsonObject {
            put("isLive", false)
            put("login", "")
            put("isVod", true)
            put("vodID", vod)
            put("playerType", "site")
            put("platform", "web")
        }
        val headers = gqlHeaders(asViewer, null, if (asViewer) null else identityFor(ctx, "archive"))
        for (persisted in listOf(false, true)) {
            val t = json(fetchText(GQL_URL, tokenBody(variables, persisted), headers)).obj("data").obj("videoPlaybackAccessToken")
            val value = t.str("value")
            val sig = t.str("signature")
            if (value != null && sig != null) return value to sig
        }
        throw IOException("kein Token")
    }

    /** Die Qualitäten der Aufzeichnung [vod] über usher – leer: keine (Grund in [error]). */
    private fun usherArchive(ctx: Ctx, vod: String, error: (String) -> Unit): List<Variant> {
        val codecs = ctx.usher.toHttpUrlOrNull()?.queryParameter("supported_codecs") ?: "h264"
        error("keine Varianten")
        for (asViewer in listOf(false, true)) {
            if (asViewer && TwitchApi.auth?.invoke() == null) break
            try {
                val (value, sig) = archiveToken(ctx, vod, asViewer)
                val u = "https://usher.ttvnw.net/vod/$vod.m3u8".toHttpUrlOrNull()!!.newBuilder()
                    .addQueryParameter("allow_source", "true").addQueryParameter("allow_audio_only", "true")
                    .addQueryParameter("player_backend", "mediaplayer").addQueryParameter("playlist_include_framerate", "true")
                    .addQueryParameter("supported_codecs", codecs).addQueryParameter("sig", sig).addQueryParameter("token", value)
                    .addQueryParameter("p", Random.nextInt(10_000_000).toString()).addQueryParameter("play_session_id", randomHex(32))
                    .build().toString()
                val variants = parseVariants(fetchText(u), u).filter { it.group != "audio_only" }
                if (variants.isNotEmpty()) return variants
            } catch (e: Exception) {
                if (e.isInterruption()) throw interrupted()
                error(e.message ?: e.toString()) // HTTP 403: nur für Abonnenten – noch einmal mit dem Konto
            }
        }
        return emptyList()
    }

    /**
     * Die laufende Aufzeichnung auf dem VOD-CDN, ohne Twitchs Verweis: https://<Host>/<sha1(Name), erste 20 Zeichen>_<Name>/
     * <Qualität>/index-dvr.m3u8, Name = <Login>_<Sendungs-ID>_<Start in Unix-Sekunden> (createdAt, manchmal 1–2 s daneben).
     */
    private fun cdnArchive(ctx: Ctx, user: JsonObject?, stream: JsonObject): ArchiveFound? {
        val id = stream.str("id")?.takeIf { it.matches(Regex("\\d{1,20}")) } ?: return null
        val start = stream.str("createdAt")?.let { runCatching { Instant.parse(it).epochSecond }.getOrNull() } ?: return null
        val login = ctx.login?.lowercase()?.takeIf { it.matches(Regex("[a-z0-9_]{1,40}")) } ?: return null
        val preview = ((user.obj("videos")?.get("edges") as? JsonArray)?.firstOrNull()).obj("node").str("seekPreviewsURL")
        val host = preview?.toHttpUrlOrNull()?.host?.takeIf { ARCHIVE_HOST.matches(it) }
        val rounds = ArrayList<List<Pair<String, Long>>>()
        if (host != null) rounds += listOf(0L, -1L, 1L, -2L, 2L).map { host to start + it }
        rounds += ARCHIVE_HOSTS.filter { it != host }.map { it to start }
        for (round in rounds) {
            val found = race(
                round.map { (h, ts) ->
                    {
                        val name = "${login}_${id}_$ts"
                        val base = "https://$h/${sha1Hex(name).take(20)}_$name/"
                        base.takeIf { fetchText(it + "chunked/index-dvr.m3u8").startsWith("#EXTM3U") }
                    }
                },
            ).firstGood(T.fetch + 500) { true }.firstOrNull()
            if (found != null) return ArchiveFound(found, null, true, cdnVariants(ctx, found))
        }
        return null
    }

    /** Ihre Qualitäten sind die des Live-Streams (die Ordner heißen wie VIDEO in der Master-Playlist). */
    private fun cdnVariants(ctx: Ctx, base: String): List<Variant> {
        val live = ctx.variants.filter { it.group != "audio_only" && it.group.matches(Regex("[A-Za-z0-9_]{1,40}")) }
        fun uri(group: String) = "$base$group/index-dvr.m3u8"
        if (live.isEmpty()) return listOf(Variant(uri("chunked"), uri("chunked"), "", 0.0, 0, "", "", "chunked"))
        return live.map { it.copy(uri = uri(it.group), raw = uri(it.group)) }
    }

    private fun openArchive(ctx: Ctx): ArchiveFound {
        val body = buildJsonObject {
            put("operationName", "ArchiveVideo")
            put("query", ARCHIVE_QUERY)
            putJsonObject("variables") { put("login", ctx.login ?: "") }
        }.toString()
        val j = json(fetchText(GQL_URL, body, gqlHeaders(false, null, identityFor(ctx, "archive"))))
        val user = j.obj("data").obj("user")
        val stream = user.obj("stream") ?: throw ArchiveError((j?.get("errors") as? JsonArray)?.firstOrNull().str("message") ?: "offline")
        var error = "keine Aufzeichnung"
        stream.obj("archiveVideo").str("id")?.takeIf { it.matches(Regex("\\d{1,15}")) }?.let { vod ->
            val variants = usherArchive(ctx, vod) { error = it }
            if (variants.isNotEmpty()) return ArchiveFound("vod:$vod", vod, false, variants)
        }
        return cdnArchive(ctx, user, stream) ?: throw ArchiveError(error, T.archiveCooldown)
    }

    /** Nur mit [Archive.lock] */
    private fun ensureArchive(ctx: Ctx, a: Archive) {
        if (a.variants != null) return
        val o = openArchive(ctx)
        if (a.key != o.key) a.texts.clear()
        a.key = o.key
        a.vod = o.vod
        a.cdn = o.cdn
        a.variants = o.variants
    }

    /** Die Playlist der Aufzeichnung für die Variante, die der Player spielt – null: gerade nicht nutzbar (Grund im Protokoll). */
    private fun archivePlaylist(ctx: Ctx, want: Variant): ArchivePlaylist? {
        if (!archiveOn || ctx.login == null || ctx.vod != null) return null
        val a = archiveOf(ctx)
        if (a.retryAt > now()) return null
        synchronized(a.lock) {
            if (a.retryAt > now()) return null
            try {
                ensureArchive(ctx, a)
                var v: Variant
                var text: String
                while (true) {
                    v = pickVariant(a.variants.orEmpty(), want) ?: throw ArchiveError("kein passender Codec (${want.family})", T.archiveCooldown)
                    val old = a.texts[v.uri]
                    val t = now()
                    if (old != null && (t - old.at < T.archiveRefresh || t - old.changed < T.archiveQuiet)) {
                        text = old.text
                        break
                    }
                    try {
                        text = fetchText(v.uri)
                    } catch (e: Exception) {
                        if (e.isInterruption()) throw interrupted()
                        // eine Qualität, die der Aufzeichnung auf dem CDN fehlt (sie kommen vom Live-Stream): gleich die nächste
                        if (a.cdn && a.variants.orEmpty().size > 1 && e is HttpError && (e.code == 403 || e.code == 404)) {
                            a.variants = a.variants!!.filter { it != v }
                            continue
                        }
                        a.variants = null // nächstes Mal mit neuem Token
                        throw e
                    }
                    a.texts[v.uri] = ArchiveText(text, now(), if (old != null && old.text != text) now() else old?.changed ?: 0L)
                    break
                }
                val parsed = parseArchive(text, v.uri, ctx.elapsedBase)
                if (parsed.ended) {
                    a.variants = null // eine neue Sendung hat ihre eigene Aufzeichnung
                    throw ArchiveError("beendet")
                }
                if (parsed.segs.isEmpty()) throw ArchiveError("leere Playlist")
                if (parsed.segs.any { it.pdt == null }) throw ArchiveError("ohne Zeitstempel")
                if (hasAds(parsed.text) || parsed.segs.any { it.ad }) throw ArchiveError("Werbung")
                // der Decoder des Players: Ein MPEG-TS-Stream nimmt keine fMP4-Stücke und umgekehrt
                val fmp4 = parsed.segs.any(::isFmp4Seg)
                if (fmp4 != (ctx.fmp4 ?: ctx.adFmp4)) throw ArchiveError("anderes Format (${if (fmp4) "fMP4" else "MPEG-TS"})", T.archiveCooldown)
                val behind = if (ctx.liveEnd > 0) max(0L, ctx.liveEnd - parsed.segs.last().end!!) else 0L
                if (behind > T.archiveMaxBehind) throw ArchiveError("zu weit hinter live (${behind / 1000} s)")
                a.errors = 0
                noteArchive(a, "frei", "${v.res} ${behind / 1000} s hinter live" + if (a.cdn) " (CDN)" else "")
                return ArchivePlaylist(a.id, parsed, v.res, behind)
            } catch (e: Exception) {
                if (e.isInterruption()) throw interrupted()
                archiveFailed(a, e)
                return null
            }
        }
    }

    /**
     * Was die Aufzeichnung aus der eigenen Playlist braucht: die Live-Kante und die Uhrzeit von Sendesekunde 0
     * (EXT-X-TWITCH-ELAPSED-SECS ist die Stelle ihres ersten Stücks in der Sendung).
     */
    private fun noteLive(ctx: Ctx, p: Media) {
        p.segs.last().end?.let { ctx.liveEnd = it }
        ctx.tl.liveEnd = ctx.liveEnd
        val first = p.segs.first()
        if (first.pdt == null || first.ad) return
        val secs = p.header.firstOrNull { it.startsWith("#EXT-X-TWITCH-ELAPSED-SECS:") }?.substring(27)?.trim()?.toDoubleOrNull() ?: return
        ctx.elapsedBase = first.pdt - (secs * 1000).toLong()
    }

    // ------------------------------------------------------------ Eine Zeitleiste für alles, was der Player bekommt

    /**
     * Das erste Stück aus [segs], das der Player noch nicht hat (nach Zeit), oder null.
     *
     * [overlap] (die Aufzeichnung: 10-s-Stücke, ein paar Sekunden hinter live): das Stück mit dem ersten Moment, den der
     * Player noch nicht hatte – es darf bis zu 10 s früher anfangen (die kommen doppelt, nichts fehlt), aber nicht weiter
     * zurück als das zweitneueste. Noch keins so weit: null (warten) – oder, mit [again], ihr neuestes: bis zu 20 s kommen
     * doppelt, aber das Bild läuft weiter statt schwarz zu werden.
     *
     * Nach der Aufzeichnung zurück zu live: Was doppelt oder schwarz kam ([Timeline.debt]), wird übersprungen, so weit die
     * Quelle reicht – sonst läge der Player nach jeder Werbepause ein Stück weiter hinter live.
     */
    private fun align(tl: Timeline, segs: List<Seg>, overlap: Boolean, again: Boolean): Seg? {
        if (overlap && tl.lastOut >= 0) {
            val floor = max(0, segs.size - 2)
            if (tl.contentEnd == 0L) return segs.getOrNull(floor)
            val i = segs.indexOfFirst { s -> s.end.let { it != null && it > tl.contentEnd + 250 } }
            return if (i >= 0) segs[max(i, floor)] else if (again) segs.lastOrNull() else null
        }
        if (tl.lastOut < 0) return segs.firstOrNull()
        if (tl.lastEnd != 0L && segs.any { it.pdt != null }) {
            val from = tl.lastEnd - 500
            if (tl.debt > 0) {
                val ahead = segs.filter { it.pdt != null && it.pdt >= from }
                return ahead.firstOrNull { it.pdt!! >= from + tl.debt } ?: ahead.lastOrNull()
            }
            return segs.firstOrNull { it.pdt != null && it.pdt >= from }
        }
        return segs.lastOrNull()
    }

    /** Zeitleiste mit Quelle [id] fortsetzen: ihr nächstes neues Stück bekommt die nächste Nummer, hinter einer Diskontinuität. */
    private fun switchTo(tl: Timeline, id: String, segs: List<Seg>, force: Boolean, overlap: Boolean = false, again: Boolean = false): Boolean {
        var cand = align(tl, segs, overlap, again)
        if (cand == null) {
            if (!force || segs.isEmpty()) return false
            cand = segs.last()
        }
        tl.epoch++
        tl.source = id
        tl.lastHoldAt = 0
        if (tl.lastOut < 0) {
            tl.offset = 0
            tl.dsShift = 0
            tl.boundary = Long.MIN_VALUE
        } else {
            tl.boundary = tl.lastOut + 1
            tl.offset = tl.boundary - cand.seq
            tl.dsShift = tl.lastDs + 1 - cand.ds
            tl.switched = true
            // Die Zeit des Players läuft weiter, wo sie stand – auch wenn die neue Quelle ein paar Sekunden zurückliegt
            // (die kommen doppelt) oder die Zeit der Werbung übersprungen wird
            val shift = tl.pdtShift
            if (cand.pdt != null && tl.outEnd != 0L) tl.pdtShift = tl.outEnd - cand.pdt
            if (overlap) {
                // Die Aufzeichnung geht in der Zeit zurück: Nach der Uhr der Quelle endet das Bisherige jetzt, wo sie
                // anfängt. Was doppelt kommt und das Schwarz davor liegt der Player nun zusätzlich hinter live.
                if (cand.pdt != null) tl.lastEnd = cand.pdt
                tl.debt = min(T.archiveMaxDebt, tl.debt + max(0L, tl.pdtShift - shift))
            } else if (tl.debt > 0 && cand.pdt != null && tl.lastEnd != 0L) {
                // align hat aufgeholt, so weit diese Quelle reicht. Liegt sie selbst hinter live (z. B. ein Proxy), bleibt
                // der Rest für den nächsten Wechsel (meist zurück zur eigenen Sitzung) – am Live-Ende gibt es keinen mehr.
                val newest = segs.last().end
                val behind = newest != null && tl.liveEnd > 0 && newest < tl.liveEnd - 1000
                tl.debt = if (behind) max(0L, tl.debt - max(0L, cand.pdt - tl.lastEnd)) else 0
                if (tl.debt < 1000) tl.debt = 0
            } else {
                tl.debt = 0
            }
        }
        return true
    }

    /** Die Playlist für die Anfrage [url] aus Quelle [id] (null: Quelle noch nicht nutzbar). [overlap]: die Aufzeichnung ([align]). */
    private fun serve(
        ctx: Ctx,
        url: String,
        id: String,
        src: Media,
        strip: Boolean = false,
        force: Boolean = false,
        overlap: Boolean = false,
        again: Boolean = false,
    ): String? {
        val tl = ctx.tl
        val segs = if (strip) liveRun(src.segs) else src.segs
        if (segs.isEmpty()) return null
        if (tl.source != id) {
            // Eine Quelle, die lange zurückbleibt, wird trotzdem genommen (ein paar Sekunden doppelt) – nicht die
            // Aufzeichnung: Sie brächte nur, was der Player schon hatte, und dann wieder Warten
            val waited = !overlap && ctx.wait?.let { it.first == id && now() - it.second > 6000 } == true
            if (!switchTo(tl, id, segs, force || waited, overlap, again)) {
                if (ctx.wait?.first != id) ctx.wait = id to now()
                return null
            }
            ctx.wait = null
        } else if ((tl.switched || strip) && tl.lastOut >= 0) {
            // Gleiche Quelle, aber herausgeschnittene Werbung lässt eine Lücke: hinter einer Diskontinuität weiter
            val next = segs.firstOrNull { it.seq + tl.offset > tl.lastOut }
            if (next != null && next.seq + tl.offset > tl.lastOut + 1) switchTo(tl, id, segs, true)
        }
        val verbatim = !tl.switched && id == ctx.nativeId && !strip
        return emit(ctx, url, src, segs, strip, if (verbatim) src.text else null)
    }

    /**
     * Die Stücke aus [hist] gleich vor der Nummer [out], ohne Lücke und ohne Werbung – und ohne die der Quelle [epoch].
     * Schwarze bleiben: ExoPlayer bricht ab, wenn das nächste, das er laden will, nicht mehr da ist.
     */
    private fun endingAt(hist: List<Entry>, out: Long, epoch: Int? = null): ArrayList<Entry> {
        val prev = ArrayList<Entry>()
        for (e in hist.asReversed()) {
            if (e.epoch == epoch || e.out >= out) continue
            if ((e.ad && !isHold(e)) || e.out != (prev.lastOrNull()?.out ?: out) - 1) break
            prev.add(e)
        }
        prev.reverse()
        return prev
    }

    /** Was der Player gleich vor der Nummer [out] bekam, egal in welcher Qualität. */
    private fun gotBefore(tl: Timeline, url: String, out: Long): List<Entry> =
        endingAt(tl.hist[url].orEmpty(), out).ifEmpty { tl.hist.values.firstNotNullOfOrNull { h -> endingAt(h, out).ifEmpty { null } }.orEmpty() }

    private fun emit(ctx: Ctx, url: String, src: Media, segs: List<Seg>, strip: Boolean, verbatim: String?): String? {
        val tl = ctx.tl
        fun tags(s: Seg) = if (strip) s.tags.filterNot { isAdLine(it) } else s.tags
        val cur = ArrayList<Entry>()
        for (s in segs) {
            val out = s.seq + tl.offset
            if (out < tl.boundary) continue
            cur += Entry(out, s.ds + tl.dsShift, s.disc || out == tl.boundary, s.map, s.key, s.seq, tags(s), s.uri, s.dur, s.pdt, s.ad, tl.epoch,
                s.pdt?.let { it + tl.pdtShift }, true)
        }
        val hist = tl.hist[url].orEmpty()
        var entries = hist
        if (cur.isNotEmpty()) {
            // Das Ende dessen behalten, was der Player von der vorigen Quelle hat – so ist der Wechsel nahtlos
            var prev = endingAt(hist, cur[0].out, tl.epoch)
            if (prev.isEmpty() && cur[0].out == tl.boundary && tl.lastOut >= 0) {
                // Eine Playlist, die der Player seit dem Wechsel nicht hatte (die andere Qualität): Sie bekommt auch die
                // Stücke der neuen Quelle vor dem Wechsel, damit der Player die Stelle findet, an der es weitergeht (sonst
                // sprang er zum Wechsel vor). Nie eine Nummer, die er schon hatte.
                val had = hist.lastOrNull()?.out ?: Long.MIN_VALUE
                val b = cur[0]
                for (s in segs) {
                    val out = s.seq + tl.offset
                    if (out >= tl.boundary || out <= had || s.ad || s.ds + tl.dsShift != b.ds) continue
                    prev.add(Entry(out, b.ds - 1, false, s.map, s.key, s.seq, tags(s), s.uri, s.dur, s.pdt, false, tl.epoch - 1,
                        s.pdt?.let { it + tl.pdtShift }, true))
                }
                // Von oder zu der Aufzeichnung (10-s-Stücke) hätten dieselben Nummern hier andere Zeiten als in der Qualität
                // davor – dann das, was der Player vor dem Wechsel wirklich bekam
                val got = gotBefore(tl, url, b.out)
                val fits = prev.all { e ->
                    val g = got.firstOrNull { it.out == e.out }?.opdt
                    g == null || e.opdt == null || abs(g - e.opdt) < 500
                }
                if (!fits) prev = got.filterTo(ArrayList()) { it.out > had }
            }
            val room = max(src.segs.size, 4) - cur.size
            entries = (if (room > 0) prev.takeLast(room) else emptyList()) + cur
        }
        if (entries.isEmpty()) return null
        tl.hist[url] = entries
        // Wo der Player sie sieht: ExoPlayer rechnet vom Zeitstempel des ersten Stücks mit den Längen weiter
        var at = entries.first().opdt
        for (e in entries) {
            val ms = (e.dur * 1000).toLong()
            if (e.ad) tl.cover(at ?: e.opdt, ms)
            at = at?.plus(ms)
        }
        cur.lastOrNull { !it.ad && it.pdt != null }?.let { tl.contentEnd = max(tl.contentEnd, it.pdt!! + (it.dur * 1000).toLong()) }
        val last = entries.last()
        if (last.out > tl.lastOut) {
            tl.lastOut = last.out
            tl.lastDs = last.ds
            if (last.opdt != null) tl.outEnd = last.opdt + (last.dur * 1000).toLong()
            ctx.lagSince = 0
            tl.fedAt = now()
        }
        if (last.pdt != null) tl.lastEnd = max(tl.lastEnd, last.pdt + (last.dur * 1000).toLong())
        val header = if (strip) src.header.filterNot { isAdLine(it) } else src.header
        val text = verbatim ?: render(header, entries, if (cur.isNotEmpty() && !strip) src.tail else emptyList())
        updateClock(tl)
        tl.texts[url] = text to now()
        return text
    }

    /**
     * Schwarze, stumme Stücke statt der Werbung – so viele, wie Zeit vergangen ist, damit der Puffer
     * weder leerläuft noch wächst. Die Zeit der Werbung fällt weg: danach geht es live weiter.
     */
    private fun hold(ctx: Ctx, url: String, src: Media): String {
        val tl = ctx.tl
        val t = now()
        val last = src.segs.last()
        if (tl.lastOut < 0) {
            tl.lastOut = src.segs[0].seq - 1
            tl.lastDs = src.segs[0].ds
            if (last.pdt != null) tl.outEnd = last.pdt + (last.dur * 1000).toLong()
        }
        val count = if (tl.lastHoldAt != 0L) min(3, max(1, ((t - tl.lastHoldAt) / 1024.0).roundToInt())) else 2
        tl.lastHoldAt = t
        tl.epoch++
        // Die letzten Stücke davor bleiben in der Playlist: Auf langsamer Leitung lädt ExoPlayer sie womöglich noch – fehlte
        // das nächste, bräche er ab ("behind live window") und finge neu an
        val entries = ArrayList(gotBefore(tl, url, tl.lastOut + 1).takeLast(HOLD_KEEP))
        repeat(count) {
            tl.holdSeq++
            tl.lastOut++
            tl.lastDs++
            // auf der Zeit des Players gleich hinter dem, was er hat – wie jedes andere Stück
            entries += Entry(tl.lastOut, tl.lastDs, true, null, null, tl.lastOut, listOf("#EXTINF:1.024,live"), "$HOLD_URL?n=${tl.holdSeq}", 1.024, null, true, tl.epoch,
                tl.outEnd.takeIf { it != 0L }, true)
            tl.cover(tl.outEnd, 1024)
            if (tl.outEnd != 0L) tl.outEnd += 1024
        }
        tl.source = "hold"
        tl.switched = true
        if (last.pdt != null) tl.lastEnd = max(tl.lastEnd, last.pdt + (last.dur * 1000).toLong())
        tl.debt = 0 // nach dem Schwarz geht es ohnehin am Live-Ende weiter
        updateClock(tl)
        tl.hist[url] = entries
        ctx.lagSince = 0
        tl.fedAt = t
        val td = max(2, ceil(src.header.firstOrNull { it.startsWith("#EXT-X-TARGETDURATION:") }?.substringAfter(':')?.toDoubleOrNull() ?: 2.0).toInt())
        val text = render(listOf("#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:$td", "#EXT-X-MEDIA-SEQUENCE:"), entries, emptyList())
        tl.texts[url] = text to t
        return text
    }

    /**
     * So viel geht die Zeit des Players der echten Sendezeit am Ende seiner Playlist vor (ms). Sie läuft lückenlos weiter,
     * auch wenn die Aufzeichnung ihn zurückgeworfen hat – ExoPlayer hielte den Rückstand sonst für kleiner, als er ist, und
     * holte ihn nicht auf. 0, solange Aufzeichnung oder Schwarz laufen: Dann gibt es noch nichts aufzuholen.
     */
    @Volatile
    var clockAhead = 0L
        private set

    private fun updateClock(tl: Timeline) {
        clockAhead = if (tl.source == "hold" || typeOf(tl.source) == "archive") 0 else tl.pdtShift
    }

    @Volatile private var holdBytes: ByteArray? = null

    /** Das Ersatz-Stück mit um n × 1,024 s verschobenen Zeitstempeln (90-kHz-Takt, 33 Bit). */
    fun holdSegment(n: Long): ByteArray {
        val base = holdBytes ?: holdTs().also { holdBytes = it }
        return shiftTimestamps(base, n)
    }

    companion object {
        private const val TAG = "TwitchAdBlock"
        const val WEB_CLIENT = "kimne78kx3ncx6brgo4mv6wki5h1ko"
        const val GQL_URL = "https://gql.twitch.tv/gql"
        const val HOLD_URL = "https://www.twitch.tv/__adblock_gx_hold.ts"
        private const val SPOOF_RETRY_MS = 60_000L
        const val GQL_EVENT_HASH = "7e6c69e6eb59f8ccb97ab73686f3d8b7d85a72a0298745ccd8bfc68e4054ca5b"
        /** So viele Kanäle merkt sich der Werbeblocker (Ersatz-Sitzungen, Zeitleiste) – ältere werden aufgeräumt */
        private const val MAX_CHANNELS = 4
        /** Notbremse für die bekannten Playlist-Adressen */
        private const val MAX_VARIANTS = 200
        /** So viele Stücke bleiben vor den schwarzen in der Playlist */
        private const val HOLD_KEEP = 6
        /** So oft (ms) fragt [patient] nach, ob es reicht */
        private const val PATIENCE_STEP = 50L
        /** Strecken mit Werbung bzw. Schwarz, die näher beieinander liegen (ms), gelten als eine */
        private const val COVER_GAP = 1500L

        private fun isHold(e: Entry) = e.uri.startsWith(HOLD_URL)

        private val TARGET = Regex("#EXT-X-TARGETDURATION:(\\d+)")

        /**
         * ExoPlayer lädt eine Live-Playlist erst nach TARGETDURATION neu (unverändert: nach der Hälfte). Twitch nennt dort
         * mehr, als seine 2-s-Stücke lang sind, und die Aufzeichnung hat 10-s-Stücke: Er bekäme Neues zu spät, und das
         * Schwarz (höchstens 3 s je Abfrage) reichte nicht. Deshalb alle 2 s – [TwitchPlayer] gibt ihm dafür mehr Geduld,
         * bis eine Playlist als hängend gilt.
         */
        internal fun quickRefresh(text: String): String {
            val m = TARGET.find(text) ?: return text
            return if ((m.groupValues[1].toIntOrNull() ?: 0) <= 2) text else text.replaceRange(m.range, "#EXT-X-TARGETDURATION:2")
        }

        // ---- laufende Aufzeichnung
        /** So viele der neuesten Stücke der Aufzeichnung bekommt der Player */
        internal const val ARCHIVE_TAIL = 6
        private const val ARCHIVE_QUERY = "query ArchiveVideo(\$login: String!) { user(login: \$login) { stream { id createdAt archiveVideo { id } } " +
            "videos(first: 1, type: ARCHIVE, sort: TIME) { edges { node { seekPreviewsURL } } } } }"
        /** Hosts des VOD-CDN (Stand 12/2026), für Kanäle ohne eigene Aufzeichnung, die ihren Host verrät */
        val ARCHIVE_HOSTS = listOf(
            "d2nvs31859zcd8.cloudfront.net", "d2vi6trrdongqn.cloudfront.net", "d3fi1amfgojobc.cloudfront.net", "d3stzm2eumvgb4.cloudfront.net",
            "d1m7jfoe9zdc1j.cloudfront.net", "dgeft87wbj63p.cloudfront.net", "d3vd9lfkzbru3h.cloudfront.net",
        )
        private val ARCHIVE_HOST = Regex("^[a-z0-9-]+\\.cloudfront\\.net$", RegexOption.IGNORE_CASE)

        internal fun sha1Hex(text: String): String =
            java.security.MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

        /**
         * Die neuesten [ARCHIVE_TAIL] Stücke der Aufzeichnung als eigene Playlist: Nummern, Diskontinuitäten und Init-Stück
         * wie in der ganzen. Jedes Stück bekommt seine Zeit auf der Uhr des Live-Streams – MPEG-TS-Aufzeichnungen haben sie
         * (EXT-X-PROGRAM-DATE-TIME), bei fMP4 ergibt sie sich aus der Stelle in der Sendung: [elapsedBase] ist die Uhrzeit
         * von Sendesekunde 0 (aus der Live-Playlist), sonst zählt, wann die Aufzeichnung zuletzt geschrieben wurde
         * (ID3-EQUIV-TDTG, etwa das Ende ihres neuesten Stücks).
         */
        internal fun parseArchive(text: String, base: String, elapsedBase: Long?): Media {
            val lines = text.split(Regex("\r?\n"))
            val uris = ArrayList<Int>()
            var firstSeg = -1
            lines.forEachIndexed { i, raw ->
                val l = raw.trim()
                if (l.isEmpty()) return@forEachIndexed
                if (!l.startsWith("#")) uris += i
                if (firstSeg < 0 && (!l.startsWith("#") || SEG_TAG.containsMatchIn(l))) firstSeg = i
            }
            val drop = max(0, uris.size - ARCHIVE_TAIL)
            val cut = if (drop > 0) uris[drop - 1] + 1 else max(0, firstSeg)
            var seq = 0L
            var ds = 0L
            var map: String? = null
            var key: String? = null
            var version = "#EXT-X-VERSION:3"
            var elapsed = 0.0
            var pos = 0.0
            var written: Long? = null
            for (i in 0 until cut) {
                val l = lines[i].trim()
                when {
                    l.startsWith("#EXTINF:") -> pos += l.substring(8).substringBefore(',').toDoubleOrNull() ?: 0.0
                    l == "#EXT-X-DISCONTINUITY" -> ds++
                    l.startsWith("#EXT-X-MAP:") -> map = l
                    l.startsWith("#EXT-X-KEY:") -> key = if (l.contains("METHOD=NONE")) null else l
                    l.startsWith("#EXT-X-VERSION:") -> version = l
                    l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> seq = l.substring(22).trim().toLongOrNull() ?: 0
                    l.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:") -> ds = l.substring(30).trim().toLongOrNull() ?: 0
                    l.startsWith("#EXT-X-TWITCH-ELAPSED-SECS:") -> elapsed = l.substring(27).trim().toDoubleOrNull() ?: 0.0
                    l.startsWith("#ID3-EQUIV-TDTG:") -> {
                        val t = l.substring(16).trim()
                        written = runCatching { Instant.parse(if (t.endsWith("Z")) t else t + "Z").toEpochMilli() }.getOrNull()
                    }
                }
            }
            val head = arrayListOf("#EXTM3U", version, "#EXT-X-TARGETDURATION:2", "#EXT-X-MEDIA-SEQUENCE:${seq + drop}")
            if (ds > 0) head += "#EXT-X-DISCONTINUITY-SEQUENCE:$ds"
            map?.let { head += it }
            key?.let { head += it }
            val p = parseMedia((head + lines.subList(cut, lines.size)).joinToString("\n"), base)
            if (p.segs.any { it.pdt == null }) {
                var at = elapsed + pos // Stelle des ersten Stücks in der Sendung (s)
                val zero = elapsedBase ?: written?.let { it - ((at + p.segs.sumOf { s -> s.dur }) * 1000).toLong() }
                if (zero != null) p.segs.forEachIndexed { i, s ->
                    if (s.pdt == null) p.segs[i] = s.at(zero + (at * 1000).toLong())
                    at += s.dur
                }
            }
            return p
        }

        private val FMP4_URI = Regex("\\.(mp4|m4s|m4v|cmfv)(\\?|$)", RegexOption.IGNORE_CASE)

        private fun isFmp4Seg(s: Seg) = s.map != null || FMP4_URI.containsMatchIn(s.uri)

        /** fMP4 (true) oder MPEG-TS (false) nach den Live-Stücken – null: keins in [segs] */
        internal fun formatOf(segs: List<Seg>): Boolean? {
            val live = segs.filter { !it.ad }
            return if (live.isEmpty()) null else live.any(::isFmp4Seg)
        }
        val sharedDeviceId: String = randomHex(32)
        val sharedSessionId: String = randomHex(16)
        /** Ein Zeitgeber für alle (er plant nur, nichts darauf blockiert) */
        private val TIMER = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "twitch-adblock-timer").apply { isDaemon = true } }
        /** So viele volle Qualitäten fragt die Suche gleichzeitig ([searchHq]) */
        private const val HQ_BATCH = 3
        /**
         * "tv" ist kein Player-Typ von Twitch: die "site"-Sitzung, wie die TV-App sie anfragt (eigene Client-ID, die kein
         * Integrity-Token braucht) – Twitch entscheidet Werbung auch nach App
         */
        const val TV_CLIENT = "ue6666qo983tsx6so1t0vnawi233wa"
        /** Client-ID der Android-App von Twitch ("site@android") */
        const val ANDROID_CLIENT = "kd1unb4b3q4t58fwlpcbzcbnm76a8fp"
        /** Nur 360p, aber schnell und meist werbefrei – getrennte Sitzungen (Android, iOS), damit eine Werbung nicht alle trifft */
        private val LQ_BASE = listOf("autoplay", "picture-by-picture")

        /** Player-Typ, Plattform und Client-ID (null: die des Web-Players) einer Ersatz-Sitzung; [lq]: nur 360p (Brücke) */
        internal data class PlayerType(val playerType: String, val platform: String, val clientId: String?, val lq: Boolean)

        /**
         * "<playerType>@<plattform>" fragt als andere App ("mobile_feed@android", "site@android" mit der Client-ID der
         * Android-App, "autoplay@ios"); "tv" ist die "site"-Sitzung der TV-App. Ohne "@": die Brücken als Android-
         * ("autoplay") bzw. iOS-App ("picture-by-picture"), alles andere als Web.
         */
        internal fun parseType(type: String): PlayerType {
            if (type == "tv") return PlayerType("site", "web", TV_CLIENT, false)
            val at = type.indexOf('@')
            if (at > 0) {
                val pt = type.substring(0, at)
                val pl = type.substring(at + 1)
                return PlayerType(pt, pl, if (pt == "site" && pl == "android") ANDROID_CLIENT else null, pt in LQ_BASE)
            }
            val platform = when (type) {
                "autoplay" -> "android"
                "picture-by-picture" -> "ios"
                else -> "web"
            }
            return PlayerType(type, platform, null, type in LQ_BASE)
        }

        private fun isLq(type: String) = parseType(type).lq
        /** Gespeicherte Abfrage des Web-Players für PlaybackAccessToken – falls Twitch die Abfrage selbst nicht annimmt */
        const val PAT_HASH = "ed230aa1e33e07eebb8928504583da78a5173989fadfb1ac94be06a04f3cdbe9"

        /** Playlist-Proxys (wie streamlink-ttvlol / Xtra): holen den Stream aus einem Land, in dem Twitch keine Werbung zeigt */
        // lb-as.cdn-perfprod.com antwortet seit 12/2026 nur noch mit einer Cloudflare-Sperre (HTTP 403 „Just a moment“)
        val DEFAULT_PROXIES = listOf("https://eu.luminous.dev", "https://eu2.luminous.dev", "https://as.luminous.dev")

        private val PROXY_URL = Regex("^(https|httpproxy)://[^/\\s]+", RegexOption.IGNORE_CASE)

        /**
         * Proxy-Adressen aus der Einstellung (Leerzeichen, Komma, Semikolon): https://… (Playlist-Proxy) oder
         * httpproxy://[user:pass@]host:port (HTTP-Proxy) – kein http://, sonst ginge der Kanal offen durchs Netz.
         */
        fun parseProxyUrls(text: String?): List<String> =
            (text ?: "").split(Regex("[\\s,;]+")).map { it.trim() }
                .filter { PROXY_URL.containsMatchIn(it) }
                .ifEmpty { DEFAULT_PROXIES }

        fun isHttpProxy(base: String) = Regex("^httpproxy://[^/\\s]+", RegexOption.IGNORE_CASE).containsMatchIn(base)

        /** Ein HTTP-Proxy aus der Einstellung: Host, Port (ohne Angabe 8080), Anmeldung */
        data class HttpProxy(val host: String, val port: Int, val user: String?, val password: String?)

        /** httpproxy://[user:pass@]host[:port] zerlegen (IPv6 in eckigen Klammern) – null: keine gültige Adresse. */
        fun parseHttpProxy(raw: String): HttpProxy? {
            val s = raw.trim()
            if (!s.startsWith("httpproxy://", ignoreCase = true)) return null
            val authority = s.substring(12).split('/', '?', '#')[0]
            val at = authority.lastIndexOf('@')
            val userInfo = if (at >= 0) authority.substring(0, at) else null
            val hostPort = authority.substring(at + 1)
            val m = Regex("^(\\[[0-9a-fA-F:.]+]|[^:\\[\\]\\s]+)(?::(\\d{1,5}))?$").matchEntire(hostPort) ?: return null
            val host = m.groupValues[1].removePrefix("[").removeSuffix("]")
            if (host.isEmpty()) return null
            val port = m.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 8080
            if (port !in 1..65535) return null
            fun decode(x: String) = runCatching { java.net.URLDecoder.decode(x.replace("+", "%2B"), "UTF-8") }.getOrDefault(x)
            val user = userInfo?.substringBefore(':')?.takeIf { it.isNotEmpty() }?.let(::decode)
            val password = userInfo?.takeIf { it.contains(':') }?.substringAfter(':')?.takeIf { it.isNotEmpty() }?.let(::decode)
            return HttpProxy(host, port, user, password)
        }

        private val PROXY_TARGETS = listOf(
            Regex("^gql\\.twitch\\.tv$", RegexOption.IGNORE_CASE),
            Regex("^usher\\.ttvnw\\.net$", RegexOption.IGNORE_CASE),
            Regex("^[a-z0-9-]+\\.playlist\\.(?:ttvnw|live-video)\\.net$", RegexOption.IGNORE_CASE),
            Regex("^video-weaver\\.[a-z0-9-]+\\.hls\\.(?:ttvnw|live-video)\\.net$", RegexOption.IGNORE_CASE),
        )

        /** Kopfzeilen, die nie über einen HTTP-Proxy gehen (Konto, Cookies) */
        private val PROXY_BLOCKED_HEADERS = setOf("authorization", "cookie", "client-integrity", "proxy-authorization")

        /** Über einen HTTP-Proxy nur Twitchs Token-, Usher- und Playlist-Adressen über HTTPS – nie Videostücke oder anderes. */
        fun isProxyTarget(url: String): Boolean {
            val u = url.toHttpUrlOrNull() ?: return false
            if (u.scheme != "https" || PROXY_TARGETS.none { it.matches(u.host) }) return false
            return !u.host.equals("gql.twitch.tv", true) || u.encodedPath == "/gql"
        }

        /** Master-Playlist beim Proxy: "{channel}" in der Adresse oder …/live/<kanal> */
        fun proxyMasterUrl(base: String, login: String): String {
            val ch = java.net.URLEncoder.encode(login, "UTF-8").replace("+", "%20")
            val raw = if (base.contains("{channel}")) base.replace("{channel}", ch) else base.trimEnd('/') + "/live/" + ch
            val url = raw.toHttpUrlOrNull() ?: throw IOException("ungültige Proxy-Adresse")
            val b = url.newBuilder()
            for (k in listOf("allow_source", "allow_audio_only", "fast_bread")) if (url.queryParameter(k) == null) b.addQueryParameter(k, "true")
            return b.build().toString()
        }

        fun isTwitchUrl(uri: String): Boolean {
            val u = uri.toHttpUrlOrNull() ?: return false
            return u.scheme == "https" && TWITCH_HOST.containsMatchIn(u.host)
        }
        /** live-video.net: Twitchs neuere Playlist- und Video-Adressen (Amazon IVS), auch in Usher-Master-Playlists */
        private val TWITCH_HOST = Regex("(^|\\.)(ttvnw\\.net|live-video\\.net|twitch\\.tv)$", RegexOption.IGNORE_CASE)

        /** Jede Adresse in der Master-Playlist absolut und von Twitch – so darf sie unverändert zum Player. */
        fun trustedMaster(text: String): Boolean {
            if (!text.startsWith("#EXTM3U")) return false
            var any = false
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (!line.startsWith("#")) {
                    if (!isTwitchUrl(line)) return false
                    any = true
                } else {
                    val m = Regex("URI=\"([^\"]*)\"").find(line)
                    if (m != null && !isTwitchUrl(m.groupValues[1])) return false
                }
            }
            return any
        }

        private val AD_TEXT = Regex(
            "stitched-ad|X-TV-TWITCH-AD|/adsquared/|SCTE35-OUT|EXT-X-CUE-OUT|CLASS=\"twitch-(?:stitched-)?ad(?:-|\")|\"MIDROLL\"",
            RegexOption.IGNORE_CASE,
        )
        private val SEG_TAG = Regex("^#EXT(INF|-X-(DISCONTINUITY$|PROGRAM-DATE-TIME|MAP|KEY|BYTERANGE|GAP|TWITCH-PREFETCH|PART|PRELOAD-HINT))")
        private val ATTR_REGEX = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)", RegexOption.IGNORE_CASE)

        fun randomHex(n: Int): String = buildString { repeat(n) { append("0123456789abcdef"[Random.nextInt(16)]) } }

        fun parseAttrs(line: String): Map<String, String> {
            val out = HashMap<String, String>()
            for (m in ATTR_REGEX.findAll(line)) {
                out[m.groupValues[1].uppercase()] = m.groupValues[2].removeSurrounding("\"")
            }
            return out
        }

        private fun attr(line: String, name: String): String =
            Regex("[:,]$name=(\"[^\"]*\"|[^,]*)").find(line)?.groupValues?.get(1)?.trim('"').orEmpty()

        private fun absolute(uri: String, base: String?): String {
            if (base == null || Regex("^[a-z][a-z0-9+.-]*:", RegexOption.IGNORE_CASE).containsMatchIn(uri)) return uri
            return base.toHttpUrlOrNull()?.resolve(uri)?.toString() ?: uri
        }

        private fun absoluteTag(line: String, base: String?): String =
            line.replace(Regex("URI=\"([^\"]+)\"")) { "URI=\"" + absolute(it.groupValues[1], base) + "\"" }

        private fun isAdTitle(extinf: String): Boolean {
            val i = extinf.indexOf(',')
            val title = if (i < 0) "" else extinf.substring(i + 1).trim()
            return title.isNotEmpty() && title != "live"
        }

        private val AD_URI = Regex("stitched|/adsquared/|/_404/|edge\\.ads\\.twitch\\.tv|amazon-adsystem", RegexOption.IGNORE_CASE)
        /** Ordner einer Aufzeichnung: <20 Zeichen sha1>_<Login>_<Sendung>_<Start> – der Login darf auch "stitched…" heißen */
        private val ARCHIVE_DIR = Regex("/[0-9a-f]{20}_[a-z0-9_]+_\\d+_\\d+/", RegexOption.IGNORE_CASE)

        private fun isAdUri(uri: String) = AD_URI.containsMatchIn(uri) && AD_URI.containsMatchIn(uri.replace(ARCHIVE_DIR, "/"))

        private fun isAdMarker(line: String): Boolean {
            if (!line.startsWith("#EXT-X-DATERANGE")) return false
            if (line.contains("stitched-ad") || line.contains("X-TV-TWITCH-AD")) return true
            // Quelle "Amazon|…" statt "live" steuert beim Web-Player die Werbe-Einblendung
            val m = Regex("X-TV-TWITCH-STREAM-SOURCE=\"([^\"]*)\"").find(line)
            return m != null && m.groupValues[1] != "live"
        }

        fun isAdLine(line: String) = line.startsWith("#") && (AD_TEXT.containsMatchIn(line) || isAdMarker(line))

        private val AD_START = Regex("START-DATE=\"([^\"]+)\"")
        private val AD_DURATION = Regex("[,:]DURATION=([\\d.]+)")
        private val AD_POD_DURATION = Regex("AD-POD-FILLED-DURATION=\"([\\d.]+)\"")

        /** Wann endet die Werbepause? (START-DATE + DURATION der stitched-ad-Markierungen) – null: unbekannt. */
        fun adEndsAt(text: String): Long? {
            var end = 0L
            for (line in text.lineSequence()) {
                if (!line.startsWith("#EXT-X-DATERANGE") || !line.contains("stitched-ad")) continue
                val start = AD_START.find(line)?.groupValues?.get(1)?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: continue
                val dur = (AD_DURATION.find(line) ?: AD_POD_DURATION.find(line))?.groupValues?.get(1)?.toDoubleOrNull() ?: continue
                end = max(end, start + (dur * 1000).toLong())
            }
            return end.takeIf { it > 0 }
        }

        /**
         * Nach einer Werbung setzt Twitch eine Markierung mit X-TV-TWITCH-STREAM-SOURCE="live" – die Stücke und Tags der
         * beendeten Werbung bleiben aber noch etwa 30 s im Fenster. Steht so eine Markierung hinter der letzten Werbung?
         */
        fun liveSourceAfterAd(text: String): Boolean {
            var lastAd = 0L
            var lastLive = 0L
            for (line in text.lineSequence()) {
                if (!line.startsWith("#EXT-X-DATERANGE")) continue
                val start = AD_START.find(line)?.groupValues?.get(1)?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: continue
                if (line.contains("stitched-ad")) lastAd = max(lastAd, start)
                else if (line.contains("X-TV-TWITCH-STREAM-SOURCE=\"live\"")) lastLive = max(lastLive, start)
            }
            return lastAd > 0 && lastLive > lastAd
        }

        /** Der Inhalt eines JWT (das RADS-Token der Werbung): Zuschauer, Sitzung, Dauer – null: kein JWT. */
        fun decodeJwtPayload(token: String?): JsonObject? {
            val parts = token?.split('.') ?: return null
            if (parts.size < 2 || parts[1].isEmpty()) return null
            return runCatching {
                val b64 = parts[1].replace('+', '-').replace('/', '_').trimEnd('=')
                kotlinx.serialization.json.Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(b64), Charsets.UTF_8)) as? JsonObject
            }.getOrNull()
        }

        fun hasAds(text: String): Boolean {
            if (AD_TEXT.containsMatchIn(text)) return true
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if ((line.startsWith("#EXTINF:") && isAdTitle(line)) || isAdMarker(line)) return true
                if (line.startsWith("#EXT-X-TWITCH-PREFETCH:") && isAdUri(line.substring(23))) return true
                if (line.isNotEmpty() && !line.startsWith("#") && isAdUri(line)) return true
            }
            return false
        }

        private fun codecFamily(codecs: String): String {
            val c = codecs.lowercase()
            return when {
                Regex("(^|,)\\s*(hev1|hvc1)").containsMatchIn(c) -> "hevc"
                Regex("(^|,)\\s*av01").containsMatchIn(c) -> "av1"
                Regex("(^|,)\\s*avc[13]").containsMatchIn(c) -> "avc"
                else -> ""
            }
        }

        fun parseVariants(master: String, base: String?): List<Variant> {
            val lines = master.split(Regex("\r?\n"))
            val list = ArrayList<Variant>()
            for (i in 0 until lines.size - 1) {
                if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue
                val uri = lines[i + 1].trim()
                if (uri.isEmpty() || uri.startsWith("#")) continue
                val res = attr(lines[i], "RESOLUTION")
                list += Variant(
                    uri = absolute(uri, base),
                    raw = uri,
                    res = res,
                    fps = attr(lines[i], "FRAME-RATE").toDoubleOrNull() ?: 0.0,
                    height = res.substringAfter('x', "0").toIntOrNull() ?: 0,
                    family = codecFamily(attr(lines[i], "CODECS")),
                    name = attr(lines[i], "IVS-NAME").ifEmpty { attr(lines[i], "STABLE-VARIANT-ID") },
                    group = attr(lines[i], "VIDEO"),
                )
            }
            return list
        }

        /** Ersatz-Variante für das, was der Player spielt: gleiche Codec-Familie, dann Name/Auflösung/Bildrate, sonst die beste darunter. */
        fun pickVariant(list: List<Variant>, want: Variant): Variant? {
            var pool = list
            if (want.family.isNotEmpty()) {
                pool = list.filter { it.family.isEmpty() || it.family == want.family }
                if (pool.isEmpty()) return null
            }
            if (want.name.isNotEmpty()) pool.firstOrNull { it.name == want.name }?.let { return it }
            val exact = pool.filter { it.res.isNotEmpty() && it.res == want.res }
            if (exact.isNotEmpty()) return exact.minBy { abs(it.fps - want.fps) }
            val lower = pool.filter { it.height <= want.height }
            return (lower.ifEmpty { pool }).sortedWith(compareByDescending<Variant> { it.height }.thenByDescending { it.fps }).firstOrNull()
        }

        /** Media-Playlist → Kopf, Stücke (mit MAP/KEY, Diskontinuitäts-Nummer und Startzeit), Rest. */
        fun parseMedia(text: String, base: String?): Media {
            val lines = text.split(Regex("\r?\n"))
            var lastUri = -1
            for (i in lines.indices.reversed()) {
                val l = lines[i].trim()
                if (l.isNotEmpty() && !l.startsWith("#")) {
                    lastUri = i
                    break
                }
            }
            val p = Media(ArrayList(), ArrayList(), ArrayList(), false, text)
            var seq = 0L
            var ds = 0L
            var inHeader = true
            var tags = ArrayList<String>()
            var disc = false
            var map: String? = null
            var key: String? = null
            var pdt: Long? = null
            var nextPdt: Long? = null
            var extinf: String? = null
            for (i in lines.indices) {
                val line = lines[i].trim()
                if (line.isEmpty()) continue
                if (line == "#EXT-X-ENDLIST") {
                    p.ended = true
                    continue
                }
                if (inHeader) {
                    if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                        seq = line.substring(22).trim().toLongOrNull() ?: 0
                        p.header += "#EXT-X-MEDIA-SEQUENCE:" // füllt render() aus
                        continue
                    }
                    if (line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:")) {
                        ds = line.substring(30).trim().toLongOrNull() ?: 0
                        continue
                    }
                    if (line.startsWith("#") && !SEG_TAG.containsMatchIn(line)) {
                        p.header += line
                        continue
                    }
                    inHeader = false
                }
                if (lastUri >= 0 && i > lastUri) {
                    if (!isAdLine(line) && !(line.startsWith("#EXT-X-TWITCH-PREFETCH:") && isAdUri(line.substring(23)))) {
                        p.tail += line // Prefetch-Hinweise usw.
                    }
                    continue
                }
                if (line == "#EXT-X-DISCONTINUITY") {
                    disc = true
                    map = null // Twitch: fMP4-Werbung in MPEG-TS-Streams – ihre MAP darf nicht an Live-Stücken hängen
                    continue
                }
                if (line.startsWith("#EXT-X-MAP:")) {
                    map = absoluteTag(line, base)
                    continue
                }
                if (line.startsWith("#EXT-X-KEY:")) {
                    key = if (line.contains("METHOD=NONE")) null else absoluteTag(line, base)
                    continue
                }
                if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) {
                    runCatching { Instant.parse(line.substring(25).trim()).toEpochMilli() }.getOrNull()?.let { pdt = it }
                    tags += line
                    continue
                }
                if (line.startsWith("#EXTINF:")) extinf = line
                if (line.startsWith("#")) {
                    tags += line
                    continue
                }
                val dur = extinf?.substring(8)?.substringBefore(',')?.toDoubleOrNull() ?: 0.0
                val uri = absolute(line, base)
                val start = pdt ?: nextPdt
                if (disc) ds++
                p.segs += Seg(seq, ds, disc, map, key, tags, uri, dur, start, (extinf != null && isAdTitle(extinf!!)) || isAdUri(uri))
                seq++
                nextPdt = start?.let { it + (dur * 1000).toLong() }
                tags = ArrayList()
                disc = false
                pdt = null
                extinf = null
            }
            return p
        }

        private fun keyLine(e: Entry): String? {
            val k = e.key ?: return null
            if (e.out == e.seq || Regex("[:,]IV=").containsMatchIn(k)) return k
            // AES-128 ohne IV nimmt die Stücknummer als IV: die ursprüngliche behalten
            return k + ",IV=0x" + e.seq.toString(16).padStart(32, '0')
        }

        /** Die Tags des Stücks mit seiner Zeit auf der Zeitleiste des Players als EXT-X-PROGRAM-DATE-TIME (nur Live). */
        private fun tagsOf(e: Entry): List<String> {
            if (!e.retime) return e.tags
            val tags = e.tags.filterNot { it.startsWith("#EXT-X-PROGRAM-DATE-TIME:") }.toMutableList()
            val t = e.opdt ?: return tags
            val at = tags.indexOfFirst { it.startsWith("#EXTINF:") }.let { if (it < 0) tags.size else it }
            tags.add(at, "#EXT-X-PROGRAM-DATE-TIME:" + Instant.ofEpochMilli(t))
            return tags
        }

        fun render(header: List<String>, entries: List<Entry>, tail: List<String>): String {
            val first = entries[0]
            val ds = max(0, first.ds - if (first.disc) 1 else 0)
            val seqLines = mutableListOf("#EXT-X-MEDIA-SEQUENCE:${first.out}")
            if (ds > 0) seqLines += "#EXT-X-DISCONTINUITY-SEQUENCE:$ds"
            val out = if (header.firstOrNull() == "#EXTM3U") ArrayList<String>() else arrayListOf("#EXTM3U")
            var seqWritten = false
            for (l in header) {
                if (l == "#EXT-X-MEDIA-SEQUENCE:") {
                    if (!seqWritten) out += seqLines
                    seqWritten = true
                } else out += l
            }
            if (!seqWritten) out.addAll(1, seqLines)
            var map: String? = null
            var key: String? = null
            for (e in entries) {
                if (e.disc) out += "#EXT-X-DISCONTINUITY"
                if (e.map != null && e.map != map) out += e.map
                map = e.map
                val k = keyLine(e)
                if (k != key) {
                    if (k != null || key != null) out += (k ?: "#EXT-X-KEY:METHOD=NONE")
                    key = k
                }
                out += tagsOf(e)
                out += e.uri
            }
            out += tail
            return out.joinToString("\n") + "\n"
        }

        /** Ohne Werbung: die Live-Stücke nach der Werbung (vorbei) oder davor (läuft noch) – zusammenhängend. */
        fun liveRun(segs: List<Seg>): List<Seg> {
            var firstAd = -1
            var lastAd = -1
            segs.forEachIndexed { i, s ->
                if (!s.ad) return@forEachIndexed
                if (firstAd < 0) firstAd = i
                lastAd = i
            }
            if (lastAd < 0) return segs
            return if (lastAd < segs.size - 1) segs.subList(lastAd + 1, segs.size) else segs.subList(0, firstAd)
        }

        fun shiftTimestamps(base: ByteArray, n: Long): ByteArray {
            val b = base.copyOf()
            val shift = (n % 80000) * 92160L
            val wrap = 8589934592L // 2^33
            fun u(i: Int) = b[i].toInt() and 0xFF
            fun moveTs(o: Int) {
                var v = ((u(o) shr 1) and 7).toLong() * 1073741824L + u(o + 1) * 4194304L + (u(o + 2) shr 1) * 32768L +
                    u(o + 3) * 128L + (u(o + 4) shr 1)
                v = (v + shift) % wrap
                b[o] = ((u(o) and 0xF1) or (((v / 1073741824L).toInt() and 7) shl 1)).toByte()
                b[o + 1] = ((v / 4194304L).toInt() and 0xFF).toByte()
                b[o + 2] = ((((v / 32768L).toInt() and 0x7F) shl 1) or 1).toByte()
                b[o + 3] = ((v / 128L).toInt() and 0xFF).toByte()
                b[o + 4] = ((((v % 128L).toInt()) shl 1) or 1).toByte()
            }
            fun movePcr(o: Int) {
                var v = u(o) * 33554432L + u(o + 1) * 131072L + u(o + 2) * 512L + u(o + 3) * 2L + (u(o + 4) shr 7)
                v = (v + shift) % wrap
                b[o] = ((v / 33554432L).toInt() and 0xFF).toByte()
                b[o + 1] = ((v / 131072L).toInt() and 0xFF).toByte()
                b[o + 2] = ((v / 512L).toInt() and 0xFF).toByte()
                b[o + 3] = ((v / 2L).toInt() and 0xFF).toByte()
                b[o + 4] = ((u(o + 4) and 0x7F) or (((v % 2L).toInt()) shl 7)).toByte()
            }
            var i = 0
            while (i + 188 <= b.size) {
                if (u(i) != 0x47) break
                var p = i + 4
                val afc = (u(i + 3) shr 4) and 3
                if (afc and 2 != 0) {
                    val len = u(p)
                    if (len >= 7 && (u(p + 1) and 0x10) != 0) movePcr(p + 2)
                    p += 1 + len
                }
                // keine Nutzdaten / kein Anfang eines PES-Pakets
                if ((afc and 1) != 0 && (u(i + 1) and 0x40) != 0 && p + 19 <= i + 188 && u(p) == 0 && u(p + 1) == 0 && u(p + 2) == 1) {
                    val flags = u(p + 7) shr 6
                    if (flags and 2 != 0) moveTs(p + 9)
                    if (flags == 3) moveTs(p + 14)
                }
                i += 188
            }
            return b
        }
    }
}
