package de.abilas.gxtube.twitch

import android.util.Log
import de.abilas.gxtube.data.Http
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.channels.ClosedByInterruptException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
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
 *  - Ist nichts werbefrei, ersetzen schwarze, stumme 1,024-s-Stücke ("hold") die Werbung.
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
        /** ein Proxy, der versagt oder Werbung gezeigt hat, wird erst danach wieder gefragt */
        val proxyCooldown: Long = 20000,
        /** länger wartet der Player nicht auf den Proxy (sonst jetzt schwarz, beim nächsten Mal der Proxy) */
        val proxyWait: Long = 2000,
        /** Brücken kurz nach dem Start schon öffnen: die erste Werbepause wartet nicht auf Tokens */
        val prewarm: Boolean = true,
        /** angekündigte Werbung (nur ihre Markierung im Fenster) gleich melden */
        val earlySpoof: Boolean = true,
        /** anonyme Ersatz-Sitzungen mit eigener Geräte-ID, nach Werbung eine neue */
        val freshIdentity: Boolean = true,
        /** volle Qualität der Reihe nach, dann die beiden 360p-Brücken (Android-, iOS-App) */
        val backupTypes: List<String> = listOf("embed", "popout", "tv", "frontpage", "thunderdome", "mobile_web", "autoplay", "picture-by-picture"),
    )

    /** Playlist-Proxy: [mode] "off" | "fallback" (nur wenn keine eigene Sitzung werbefrei ist) | "always"; [urls] eigene Adressen, leer: luminous.dev. */
    data class Proxy(val mode: String = "off", val urls: String = "")

    sealed interface Event {
        data object AdStart : Event
        data object AdEnd : Event
        data class Masked(val hold: Boolean) : Event
        data object Unmasked : Event
        data class Bridge(val on: Boolean) : Event
        data class BackupUsed(val type: String) : Event
        data class AdSpoofed(val id: String, val roll: String) : Event
        /** Am Ende jeder Werbepause: wie lange, woher (Aktualisierungen je Quelle), wie oft schwarz / verdeckt */
        data class Summary(val ms: Long, val spoofed: Boolean, val sources: Map<String, Int>, val hold: Int, val masked: Int) : Event
    }

    private val T = config
    private val lqTypes = config.backupTypes.filter { it in LQ_ALL }
    private val hqTypes = config.backupTypes.filter { it !in LQ_ALL }

    private val http = client.newBuilder().callTimeout(T.fetch, TimeUnit.MILLISECONDS).build()
    private val scanner = Executors.newCachedThreadPool { r -> Thread(r, "twitch-adblock").apply { isDaemon = true } }

    private val contexts = ConcurrentHashMap<String, Ctx>()
    /** Adresse einer Media-Playlist → Kanal und Variante, älteste zuerst (zum Aufräumen, siehe [cleanUp]) */
    private val variantIndex = LinkedHashMap<String, VariantRef>()
    private val tokens = ConcurrentHashMap<String, Token>()
    private val recentSpoofedAdIds = ConcurrentHashMap<String, Long>()
    /** Werbe-ID -> Zeitpunkt des letzten gescheiterten Versuchs (nicht bei jeder Aktualisierung erneut melden) */
    private val failedSpoofAt = ConcurrentHashMap<String, Long>()
    private val adSpoofing: Boolean get() = spoofingEnabled()
    private var sessionSeq = 0
    @Volatile private var fallbackMasked = false
    /** Proxy -> wieder fragen ab; der zuletzt funktionierende; die Einstellung, für die das gilt */
    private val proxyPaused = ConcurrentHashMap<String, Long>()
    @Volatile private var proxyGood: String? = null
    @Volatile private var proxyConf: Proxy? = null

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
                val m = proxyMaster(usher.login)
                registerMaster(usher, url, m.text)
                Log.i(TAG, "Master-Playlist über den Proxy ${m.base}")
                return withoutAudioOnly(m.text).toByteArray()
            } catch (e: Exception) {
                if (e.isInterruption()) throw interrupted()
                Log.w(TAG, "Proxy: ${e.message}")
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

    // ------------------------------------------------------------ Playlists lesen

    data class Variant(
        val uri: String,
        val raw: String,
        val res: String,
        val fps: Double,
        val height: Int,
        val family: String,
        val name: String,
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
    )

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
        var retryAt = 0L
        var cleanLooks = 0
        var firstClean = 0L
        var lastLook = 0L
        @Volatile var trusted = false
        @Volatile var stalledAt = 0L
    }

    private class Ctx(val key: String, val login: String?, val vod: String?) {
        val sessions = ConcurrentHashMap<String, Session>()
        /** Gemeldete Werbung – das Melden kann im Hintergrund weiterlaufen, während der Player schon weiter ist */
        val spoofedAdIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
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
        var inAd = false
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
        val lq: Boolean,
        val res: String,
        val want: Variant,
        val proven: Boolean,
    )

    private class Token(val value: String, val signature: String, val until: Long)

    private class Ident(val device: String, val session: String)

    private class AdStats(val start: Long) {
        val sources = LinkedHashMap<String, Int>()
        var hold = 0
        var masked = 0
        var spoofed = false
    }

    internal class ProxyMaster(val base: String, val text: String, val variants: List<Variant>)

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

    private fun registerMaster(u: Usher, url: String, text: String) {
        val ctx = contexts.getOrPut(u.key) { Ctx(u.key, u.login, u.vod) }
        ctx.lastUsed = now()
        synchronized(ctx.lock) {
            ctx.usher = url
            ctx.gen++
            ctx.nativeId = "native:${ctx.gen}"
            ctx.natLastSeq = null
            // Neue eigene Sitzung des Players: neu nummeriert – war er schon auf unserer Zeitleiste, läuft sie weiter
            if (!ctx.tl.switched) ctx.tl = Timeline(ctx.nativeId)
            val list = parseVariants(text, url)
            ctx.variants = list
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
     * Kurz nach dem Start ([Config.prewarm]): die 360p-Brücken und die erste volle Qualität öffnen, damit die erste
     * Werbepause nicht auf Tokens und Master-Playlists wartet. Ihre Playlists werden noch nicht geladen.
     */
    private fun prewarm(ctx: Ctx, gen: Int) {
        runCatching {
            scanner.execute {
                try {
                    Thread.sleep(T.prewarmDelay)
                    for (type in lqTypes + hqTypes.take(1)) {
                        if (ctx.gen != gen) return@execute
                        val s = ctx.sessions[type]
                        if (s != null && (s.variants != null || s.retryAt > now())) continue
                        val fresh = runCatching { openSession(ctx, type, s) }.getOrNull() ?: continue
                        val cur = ctx.sessions[type]
                        if (ctx.gen == gen && (cur == null || cur.variants == null)) ctx.sessions[type] = fresh
                    }
                } catch (_: InterruptedException) {
                }
            }
        }
    }

    /**
     * Aufräumen, damit der Speicher nicht endlos wächst: nur die zuletzt benutzten [MAX_CHANNELS] Kanäle, je Kanal
     * die Adressen der letzten zwei Master-Playlists, keine abgelaufenen Tokens. Die neueste Master-Playlist eines
     * Kanals bleibt immer – früher konnte das Aufräumen die gerade laufende Variante erwischen (dann kam die
     * Werbung ungefiltert durch).
     */
    private fun cleanUp(current: Ctx) {
        val drop = contexts.values.filter { it !== current }.sortedByDescending { it.lastUsed }.drop(MAX_CHANNELS - 1).toSet()
        drop.forEach { contexts.remove(it.key, it) }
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
                if (ctx.vod != null) processVod(text) else processLive(ctx, url, want, text)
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
        events(Event.Masked(hold = false))
        return text
    }

    // ------------------------------------------------------------ Ad-Spoofing (RecordAdEvent)

    /**
     * Meldet Werbe-Impressionen und Quartile (1..4) sowie das Pod-Ende an Twitchs GraphQL-API,
     * damit Twitch den Werbeblock für diese Sitzung vorzeitig als gesehen beendet.
     */
    private fun notifyAdComplete(ctx: Ctx?, text: String): Boolean {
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

            val rollType = (attrs["X-TV-TWITCH-AD-ROLL-TYPE"] ?: "midroll").lowercase()
            val adPos = (attrs["X-TV-TWITCH-AD-POD-POSITION"] ?: i.toString()).toIntOrNull() ?: 0
            val dur = (attrs["X-TV-TWITCH-AD-DURATION"] ?: attrs["DURATION"] ?: attrs["X-TV-TWITCH-AD-POD-FILLED-DURATION"] ?: "30").toDoubleOrNull() ?: 30.0
            val adDuration = max(1, dur.roundToInt())

            fun makePacket(eventName: String, quartile: Int? = null, adTime: Int = 0): JsonObject {
                val payload = buildJsonObject {
                    put("stitched", true)
                    put("ad_id", stitchedAdId)
                    put("ad_session_id", attrs["X-TV-TWITCH-AD-SESSION-ID"] ?: attrs["X-TV-TWITCH-AD-POD-ID"] ?: "")
                    put("roll_type", rollType)
                    put("creative_id", attrs["X-TV-TWITCH-AD-CREATIVE-ID"] ?: "")
                    put("order_id", attrs["X-TV-TWITCH-AD-ORDER-ID"] ?: "")
                    put("line_item_id", attrs["X-TV-TWITCH-AD-LINE-ITEM-ID"] ?: "")
                    put("player_mute", false)
                    put("player_volume", 1.0)
                    put("visible", true)
                    put("duration", adDuration)
                    put("ad_position", adPos)
                    put("total_ads", podLength)
                    put("ad_time", adTime)
                    if (quartile != null) put("quartile", quartile)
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

            val isLastInPod = adPos + 1 >= podLength || i == adLines.lastIndex || (ctx != null && ctx.spoofedAdIds.size >= podLength)
            val batch = buildJsonArray {
                add(makePacket("video_ad_impression", adTime = 0))
                add(makePacket("video_ad_quartile_complete", quartile = 1, adTime = (adDuration * 0.25).roundToInt()))
                add(makePacket("video_ad_quartile_complete", quartile = 2, adTime = (adDuration * 0.5).roundToInt()))
                add(makePacket("video_ad_quartile_complete", quartile = 3, adTime = (adDuration * 0.75).roundToInt()))
                add(makePacket("video_ad_quartile_complete", quartile = 4, adTime = adDuration))
                if (isLastInPod) add(makePacket("video_ad_pod_complete", adTime = adDuration))
            }.toString()

            var ok = false
            // RecordAdEvent ist eine Mutation des Web-Players: mit dem Login einer anderen App (TV) lehnt Twitch sie oft
            // ab – dann zuerst die anonyme Meldung
            val acc = TwitchApi.auth?.invoke()
            val tries = when {
                acc == null -> listOf(false)
                acc.second == WEB_CLIENT -> listOf(true, false)
                else -> listOf(false, true)
            }
            for (asViewer in tries) {
                try {
                    val respText = fetchText(GQL_URL, batch, gqlHeaders(asViewer = asViewer))
                    val parsed = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(respText) }.getOrNull()
                    fun JsonElement?.failed() = this !is JsonObject || (this["errors"] as? JsonArray)?.isNotEmpty() == true
                    val hasError = when (parsed) {
                        is JsonArray -> parsed.isEmpty() || parsed.any { it.failed() }
                        is JsonObject -> parsed.failed()
                        else -> true // keine Antwort, die man lesen kann: nicht als Erfolg werten
                    }
                    if (!hasError) {
                        ok = true
                        break
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Ad-Spoofing fehlgeschlagen: ${e.message}")
                }
            }
            if (ok) {
                failedSpoofAt.remove(stitchedAdId)
                spoofedAny = true
                events(Event.AdSpoofed(stitchedAdId, rollType))
            } else {
                ctx?.spoofedAdIds?.remove(stitchedAdId)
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
                        freshText = fetchText(url)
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
        val nid = ctx.nativeId

        // Die eigene Sitzung des Players, sobald sie (wieder) werbefrei ist
        if (!natAds && (tl.source == nid || ctx.cleanStreak >= T.nativeClean)) {
            val wasBackup = typeOf(tl.source)
            serve(ctx, url, nid, nat)?.let { out ->
                if (wasBackup != null) Log.i(TAG, "zurück zur eigenen Sitzung (von $wasBackup)")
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
                if (from != null) Log.i(TAG, "Werbung vorbei: zurück zur eigenen Sitzung (von $from)")
                setBridge(ctx, false)
                endAd(ctx)
                return out
            }
        }
        if (natAds) startAd(ctx)

        // 2. FALLBACK: Wenn die Werbung trotz Ad-Spoofing weiter in der eigenen Playlist steckt,
        // auf eine werbefreie Ersatz-Sitzung (360p-Brücke bzw. volle Qualität) ausweichen.
        val curType = typeOf(ctx.tl.source)
        val cur = curType?.let { backupPlaylist(ctx, it, want, false) }
        val curOk = cur != null && !cur.ads
        if (!curOk && !natAds) {
            // Ersatz weg oder mit Werbung, eigene Sitzung frei: zurück
            serve(ctx, url, nid, nat, force = true)?.let { out ->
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
                hq = if (curOk || scan == null) null else within(scan, T.search)
                if (hq != null && hq.want != want) hq = backupPlaylist(ctx, hq.type, want, true)
                if (hq != null && hq.ads) hq = null
            }
        }
        // Die erste werbefreie Brücke gewinnt: Eine langsame darf die Anfrage des Players nicht aufhalten
        val lqs = lqF?.firstGood(T.bridgeWait) { !it.ads }.orEmpty().filter { !it.ads }
        val picks = ArrayList<Backup>()
        if (curOk && !cur!!.lq) picks += cur
        if (hq != null && hq.proven) picks += hq
        if (curOk) picks += cur!!
        picks += lqs
        if (hq != null) picks += hq
        fun use(b: Backup, force: Boolean): String? {
            val before = ctx.tl.source
            val out = serve(ctx, url, b.id, b.parsed, force = force) ?: return null
            if (before != b.id) {
                Log.i(TAG, "Ersatz-Sitzung ${b.type} (${b.res})${if (force) " sofort" else ""}")
                events(Event.BackupUsed(b.type))
            }
            b.session.trusted = true
            ctx.adStats?.let { it.sources[b.type] = (it.sources[b.type] ?: 0) + 1 }
            setBridge(ctx, b.lq)
            unmask(ctx)
            return out
        }
        // Letzte Möglichkeit vor Schwarz: der Playlist-Proxy (anderes Land, meist ohne Werbung) – erst jetzt, damit er
        // nicht erfährt, was geschaut wird, solange eine eigene Sitzung werbefrei ist
        if (picks.isEmpty() && proxyMode() != "off" && ctx.login != null) {
            val px = within(scanner.submit<Backup?> { backupPlaylist(ctx, "proxy", want, true) }, T.proxyWait)
            if (px != null && !px.ads) picks += px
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
                Log.i(TAG, "warte kurz auf ${picks[0].type} (liegt zurück)")
                return keep
            }
        }
        for (b in picks) use(b, true)?.let { return it }

        // Nichts werbefrei
        setBridge(ctx, false)
        if (canHold(ctx, want)) {
            // Neue Live-Stücke aus der eigenen Playlist, sonst schwarze Ersatz-Stücke
            val tl2 = ctx.tl
            val fresh = liveRun(nat.segs).any { s ->
                tl2.lastOut < 0 || if (tl2.source == nid) s.seq + tl2.offset > tl2.lastOut else s.pdt != null && s.pdt >= tl2.lastEnd - 500
            }
            val live = if (fresh) serve(ctx, url, nid, nat, strip = true) else null
            if (live != null) {
                unmask(ctx) // die Werbung ist vorbei, nur ihre Tags stehen noch in Twitchs Fenster
                return live
            }
            return mask(ctx, hold(ctx, url, nat), true)
        }
        // Beim Bisherigen bleiben, die Oberfläche deckt die Werbung ab
        if (cur != null) serve(ctx, url, cur.id, cur.parsed)?.let { return mask(ctx, it, false) }
        return mask(ctx, serve(ctx, url, nid, nat, force = true) ?: curText, false)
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
        ctx.sessions.values.forEach { if (it.last == "werbung") it.retryAt = 0 } // neue Werbepause: neu fragen
        events(Event.AdStart)
    }

    private fun endAd(ctx: Ctx) {
        unmask(ctx)
        if (!ctx.inAd) return
        ctx.inAd = false
        ctx.spoofedAdIds.clear()
        events(Event.AdEnd)
        val st = ctx.adStats ?: return
        ctx.adStats = null
        val sum = Event.Summary(now() - st.start, st.spoofed, st.sources.toMap(), st.hold, st.masked)
        Log.i(TAG, "Werbepause: $sum")
        events(sum)
    }

    private fun mask(ctx: Ctx, out: String, hold: Boolean): String {
        ctx.adStats?.let { if (hold) it.hold++ else it.masked++ }
        ctx.masked = true
        events(Event.Masked(hold))
        return out
    }

    private fun unmask(ctx: Ctx) {
        if (!ctx.masked) return
        ctx.masked = false
        events(Event.Unmasked)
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
    private class Race<R : Any>(private val count: Int, private val done: LinkedBlockingQueue<List<R>>) {
        /**
         * Die Ergebnisse, die da sind, sobald das erste gute eintrifft (oder alle fertig sind, oder [ms] um sind).
         * Eine langsame Anfrage hält die anderen nicht auf; sie läuft im Hintergrund zu Ende.
         */
        fun firstGood(ms: Long, good: (R) -> Boolean): List<R> {
            val got = ArrayList<R>()
            val deadline = System.nanoTime() + ms * 1_000_000
            repeat(count) {
                val r = try {
                    done.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    throw interrupted()
                } ?: return got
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
     * deren Endzeit. Nach einer Start-Werbung lässt Twitch Werbestücke und Markierung minutenlang stehen.
     */
    private fun adOver(p: Media, text: String, need: Int): Boolean {
        val segs = p.segs
        val live = segs.size - 1 - segs.indexOfLast { it.ad }
        if (live < max(1, need)) return false
        if (live < segs.size) return true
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

    private fun getToken(ctx: Ctx, type: String): Token {
        val key = ctx.key + "|" + type
        tokens[key]?.let { if (it.until > now()) return it }
        val variables = buildJsonObject {
            put("isLive", ctx.vod == null)
            put("login", ctx.login ?: "")
            put("isVod", ctx.vod != null)
            put("vodID", ctx.vod ?: "")
            put("playerType", gqlPlayerType(type))
            put("platform", platformOf(type))
        }
        val clientId = if (type == "tv") TV_CLIENT else null
        val ident = identityFor(ctx, type)
        var lastError = "kein Token"
        // Zuerst anonym; mit dem angemeldeten Konto nur, falls Twitch ablehnt (z. B. Sub-Only-Streams). Die TV-Sitzung nur
        // mit einem Login der TV-App (ein Token gehört zu seiner App).
        for (asViewer in listOf(false, true)) {
            val acc = if (asViewer) TwitchApi.auth?.invoke() ?: break else null
            if (acc != null && clientId != null && acc.second != clientId) break
            // die Abfrage selbst; nimmt Twitch sie nicht (Fehler, kein Token): die gespeicherte des Web-Players
            for (persisted in listOf(false, true)) {
                val body = buildJsonObject {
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
    // Nur Master-Playlists kommen vom Proxy: ohne Anmeldung, Cookies und Geräte-ID, und nur, wenn jede Adresse darin von
    // Twitch ist (ein Proxy kann dem Player nichts anderes unterschieben).

    /** Die Einstellung; hat sie sich geändert, fängt alles neu an. */
    private fun proxy(): Proxy {
        val p = proxySettings()
        if (p != proxyConf) {
            proxyConf = p
            proxyGood = null
            proxyPaused.clear()
            contexts.values.forEach { it.sessions.remove("proxy") }
        }
        return p
    }

    private fun proxyMode(): String = proxy().mode.takeIf { it == "fallback" || it == "always" } ?: "off"

    /** Der zuletzt funktionierende Proxy zuerst, sonst alle anderen gleichzeitig (die erste Antwort gewinnt). */
    internal fun proxyMaster(login: String): ProxyMaster {
        val t = now()
        val usable = parseProxyUrls(proxy().urls).filter { (proxyPaused[it] ?: 0L) <= t }
        if (usable.isEmpty()) throw IOException("Proxys pausieren")
        fun ask(base: String): ProxyMaster? = try {
            val url = proxyMasterUrl(base, login)
            val text = fetchText(url)
            if (!trustedMaster(text)) throw IOException("keine Twitch-Playlist")
            val variants = parseVariants(text, url)
            if (variants.isEmpty()) throw IOException("keine Varianten")
            ProxyMaster(base, text, variants)
        } catch (e: Exception) {
            if (e.isInterruption()) throw interrupted()
            Log.d(TAG, "Proxy $base: ${e.message}")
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

    private fun pauseProxy(base: String?) {
        if (base == null) return
        proxyPaused[base] = now() + T.proxyCooldown
        if (proxyGood == base) proxyGood = null
    }

    private fun openSession(ctx: Ctx, type: String, old: Session?): Session {
        if (type == "proxy") {
            val m = proxyMaster(ctx.login ?: throw IOException("kein Kanal"))
            val id = synchronized(this) { ++sessionSeq }
            return Session(id, type, m.variants, old?.errors ?: 0, old?.last).also { it.base = m.base }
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
        return Session(id, type, variants, old?.errors ?: 0, old?.last)
    }

    /** Der Proxy steht in einem Land ohne Werbung: Ein werbefreier Blick genügt. */
    private fun proven(s: Session) = isLq(s.type) || s.type == "proxy" || s.trusted || (s.cleanLooks >= 2 && now() - s.firstClean >= T.proof)

    private fun fail(ctx: Ctx, type: String, old: Session?, error: String, cooldown: Long = 0) {
        val s = old ?: Session(0, type, null, 0, null)
        s.variants = null
        s.errors++
        s.cleanLooks = 0
        s.retryAt = now() + (cooldown.takeIf { it > 0 } ?: min(60000L, (T.errorCooldown * 2.0.pow(s.errors - 1)).toLong()))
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
                    s = openSession(ctx, type, s).also { ctx.sessions[type] = it }
                }
                val sess = s!!
                val v = pickVariant(sess.variants!!, want)
                if (v == null) {
                    fail(ctx, type, sess, "kein passender Codec (${want.family})", T.forbidden)
                    return null
                }
                val text = fetchText(v.uri)
                val parsed = parseMedia(text, v.uri)
                if (parsed.segs.isEmpty() || parsed.ended) throw IOException("leere Playlist")
                learnFormat(ctx, parsed.segs, own = false)
                val ads = hasAds(text)
                sess.lastLook = now()
                sess.errors = 0
                if (ads) {
                    sess.cleanLooks = 0
                    sess.trusted = false
                    sess.retryAt = now() + when {
                        type == "proxy" -> T.proxyCooldown
                        isLq(type) -> T.lqAdCooldown
                        else -> T.adCooldown
                    }
                    sess.last = "werbung"
                    // beim nächsten Mal eine neue Sitzung: ein anderer Proxy bzw. ([Config.freshIdentity]) eine andere Geräte-ID
                    if (type == "proxy") pauseProxy(sess.base)
                    if (type == "proxy" || newIdentity(ctx, type)) sess.variants = null
                } else {
                    if (sess.cleanLooks == 0) sess.firstClean = sess.lastLook
                    sess.cleanLooks++
                    sess.retryAt = 0
                    sess.last = "frei"
                }
                return Backup(type, "$type:${sess.id}", sess, parsed, text, ads, isLq(type), v.res, want, !ads && proven(sess))
            } catch (e: Exception) {
                // abgebrochen (Kanalwechsel): die Sitzung ist nicht kaputt – nicht als Fehler zählen
                if (e.isInterruption()) throw interrupted()
                if (!fresh) { // die alte Sitzung ist abgelaufen: einmal mit einer neuen
                    s!!.variants = null
                    return@repeat
                }
                val msg = e.message ?: e.toString()
                fail(ctx, type, s, msg, if (msg.contains("forbidden", true)) T.forbidden else 0)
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

    /** Die vollen Qualitäten nacheinander durchsehen (immer nur eine Suche zugleich). */
    private fun searchHq(ctx: Ctx, want: Variant, exclude: String?): Future<Backup?>? {
        ctx.scan?.let { if (!it.isDone) return it }
        if (ctx.bridgeSince != 0L && now() - ctx.bridgeSince < T.hqDwell) return null
        val order = hqTypes.filter { it != exclude }.sortedWith(
            compareByDescending<String> { ctx.sessions[it]?.cleanLooks ?: 0 }
                .thenBy { ctx.sessions[it]?.errors ?: 0 },
        )
        val f = scanner.submit<Backup?> {
            try {
                for (type in order) {
                    val b = backupPlaylist(ctx, type, want, true)
                    if (b != null && !b.ads) return@submit b
                }
                null
            } catch (_: Exception) {
                null
            }
        }
        ctx.scan = f
        return f
    }

    // ------------------------------------------------------------ Eine Zeitleiste für alles, was der Player bekommt

    /** Das erste Stück aus [segs], das der Player noch nicht hat (nach Zeit), oder null. */
    private fun align(tl: Timeline, segs: List<Seg>): Seg? {
        if (tl.lastOut < 0) return segs.firstOrNull()
        if (tl.lastEnd != 0L && segs.any { it.pdt != null }) return segs.firstOrNull { it.pdt != null && it.pdt >= tl.lastEnd - 500 }
        return segs.lastOrNull()
    }

    /** Zeitleiste mit Quelle [id] fortsetzen: ihr nächstes neues Stück bekommt die nächste Nummer, hinter einer Diskontinuität. */
    private fun switchTo(tl: Timeline, id: String, segs: List<Seg>, force: Boolean): Boolean {
        var cand = align(tl, segs)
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
            if (cand.pdt != null && tl.outEnd != 0L) tl.pdtShift = tl.outEnd - cand.pdt
        }
        return true
    }

    /** Die Playlist für die Anfrage [url] aus Quelle [id] (null: Quelle noch nicht nutzbar). */
    private fun serve(ctx: Ctx, url: String, id: String, src: Media, strip: Boolean = false, force: Boolean = false): String? {
        val tl = ctx.tl
        val segs = if (strip) liveRun(src.segs) else src.segs
        if (segs.isEmpty()) return null
        if (tl.source != id) {
            // Eine Quelle, die lange zurückbleibt, wird trotzdem genommen (ein paar Sekunden doppelt)
            val waited = ctx.wait?.let { it.first == id && now() - it.second > 6000 } == true
            if (!switchTo(tl, id, segs, force || waited)) {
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
            val prev = ArrayDeque<Entry>()
            for (i in hist.indices.reversed()) {
                val e = hist[i]
                if (e.epoch == tl.epoch) continue
                if (e.ad || e.out != (prev.firstOrNull()?.out ?: cur[0].out) - 1) break
                prev.addFirst(e)
            }
            if (prev.isEmpty() && cur[0].out == tl.boundary && tl.lastOut >= 0) {
                // Eine Playlist, die der Player seit dem Wechsel nicht hatte (die andere Qualität): Sie bekommt auch die
                // Stücke der neuen Quelle vor dem Wechsel, damit der Player die Stelle findet, an der es weitergeht (sonst
                // sprang er zum Wechsel vor). Nie eine Nummer, die er schon hatte.
                val had = hist.lastOrNull()?.out ?: Long.MIN_VALUE
                val b = cur[0]
                for (s in segs) {
                    val out = s.seq + tl.offset
                    if (out >= tl.boundary || out <= had || s.ad || s.ds + tl.dsShift != b.ds) continue
                    prev.addLast(Entry(out, b.ds - 1, false, s.map, s.key, s.seq, tags(s), s.uri, s.dur, s.pdt, false, tl.epoch - 1,
                        s.pdt?.let { it + tl.pdtShift }, true))
                }
            }
            val room = max(src.segs.size, 4) - cur.size
            entries = (if (room > 0) prev.toList().takeLast(room) else emptyList()) + cur
        }
        if (entries.isEmpty()) return null
        tl.hist[url] = entries
        val last = entries.last()
        if (last.out > tl.lastOut) {
            tl.lastOut = last.out
            tl.lastDs = last.ds
            if (last.opdt != null) tl.outEnd = last.opdt + (last.dur * 1000).toLong()
            ctx.lagSince = 0
        }
        if (last.pdt != null) tl.lastEnd = max(tl.lastEnd, last.pdt + (last.dur * 1000).toLong())
        val header = if (strip) src.header.filterNot { isAdLine(it) } else src.header
        val text = verbatim ?: render(header, entries, if (cur.isNotEmpty() && !strip) src.tail else emptyList())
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
        val entries = ArrayList<Entry>()
        repeat(count) {
            tl.holdSeq++
            tl.lastOut++
            tl.lastDs++
            // auf der Zeit des Players gleich hinter dem, was er hat – wie jedes andere Stück
            entries += Entry(tl.lastOut, tl.lastDs, true, null, null, tl.lastOut, listOf("#EXTINF:1.024,live"), "$HOLD_URL?n=${tl.holdSeq}", 1.024, null, true, tl.epoch,
                tl.outEnd.takeIf { it != 0L }, true)
            if (tl.outEnd != 0L) tl.outEnd += 1024
        }
        tl.source = "hold"
        tl.switched = true
        if (last.pdt != null) tl.lastEnd = max(tl.lastEnd, last.pdt + (last.dur * 1000).toLong())
        tl.hist[url] = entries
        ctx.lagSince = 0
        val td = max(2, ceil(src.header.firstOrNull { it.startsWith("#EXT-X-TARGETDURATION:") }?.substringAfter(':')?.toDoubleOrNull() ?: 2.0).toInt())
        val text = render(listOf("#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:$td", "#EXT-X-MEDIA-SEQUENCE:"), entries, emptyList())
        tl.texts[url] = text to t
        return text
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
        private val FMP4_URI = Regex("\\.(mp4|m4s|m4v|cmfv)(\\?|$)", RegexOption.IGNORE_CASE)

        private fun isFmp4Seg(s: Seg) = s.map != null || FMP4_URI.containsMatchIn(s.uri)

        /** fMP4 (true) oder MPEG-TS (false) nach den Live-Stücken – null: keins in [segs] */
        internal fun formatOf(segs: List<Seg>): Boolean? {
            val live = segs.filter { !it.ad }
            return if (live.isEmpty()) null else live.any(::isFmp4Seg)
        }
        val sharedDeviceId: String = randomHex(32)
        val sharedSessionId: String = randomHex(16)
        /** Nur 360p, aber schnell und meist werbefrei – zwei getrennte Sitzungen, damit eine Werbung nicht beide trifft */
        private val LQ_ALL = listOf("autoplay", "picture-by-picture")
        private fun isLq(type: String) = type in LQ_ALL
        /**
         * "tv" ist kein Player-Typ von Twitch: die "site"-Sitzung, wie die TV-App sie anfragt (eigene Client-ID, die kein
         * Integrity-Token braucht) – Twitch entscheidet Werbung auch nach App
         */
        const val TV_CLIENT = "ue6666qo983tsx6so1t0vnawi233wa"
        private fun gqlPlayerType(type: String) = if (type == "tv") "site" else type
        /** Gespeicherte Abfrage des Web-Players für PlaybackAccessToken – falls Twitch die Abfrage selbst nicht annimmt */
        const val PAT_HASH = "ed230aa1e33e07eebb8928504583da78a5173989fadfb1ac94be06a04f3cdbe9"

        /** Playlist-Proxys (wie streamlink-ttvlol / Xtra): holen den Stream aus einem Land, in dem Twitch keine Werbung zeigt */
        val DEFAULT_PROXIES = listOf("https://eu.luminous.dev", "https://eu2.luminous.dev", "https://eu3.luminous.dev", "https://as.luminous.dev")

        /** Proxy-Adressen aus der Einstellung (Leerzeichen, Komma, Semikolon) – nur https, sonst ginge der Kanal offen durchs Netz */
        fun parseProxyUrls(text: String?): List<String> =
            (text ?: "").split(Regex("[\\s,;]+")).map { it.trim() }
                .filter { Regex("^https://[^/\\s]+", RegexOption.IGNORE_CASE).containsMatchIn(it) }
                .ifEmpty { DEFAULT_PROXIES }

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
        private val TWITCH_HOST = Regex("(^|\\.)(ttvnw\\.net|twitch\\.tv)$", RegexOption.IGNORE_CASE)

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

        /** Twitch entscheidet Werbung auch nach Plattform: die Brücken als Android- bzw. iOS-App */
        private fun platformOf(type: String) = when (type) {
            "autoplay" -> "android"
            "picture-by-picture" -> "ios"
            else -> "web"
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

        private fun isAdUri(uri: String) = Regex("stitched|/adsquared/|/_404/|edge\\.ads\\.twitch\\.tv|amazon-adsystem", RegexOption.IGNORE_CASE).containsMatchIn(uri)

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

        fun hasAds(text: String): Boolean {
            if (AD_TEXT.containsMatchIn(text)) return true
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if ((line.startsWith("#EXTINF:") && isAdTitle(line)) || isAdMarker(line)) return true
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
