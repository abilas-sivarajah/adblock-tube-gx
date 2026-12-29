package de.abilas.gxtube.twitch

import android.util.Log
import de.abilas.gxtube.data.Http
import de.abilas.gxtube.data.VideoItem
import de.abilas.gxtube.player.PlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.time.Instant
import java.util.concurrent.TimeUnit

// ------------------------------------------------------------ Daten

/** Raid zu einem anderen Kanal; [endsAt]: wann Twitch alle mitnimmt. */
data class TwitchRaid(
    val id: String,
    val login: String?,
    val name: String,
    val avatar: String?,
    val viewers: Long,
    val endsAt: Long,
)

data class PredictionOutcome(val id: String, val title: String, val blue: Boolean, val points: Long, val users: Long)

/** Vorhersage mit Kanalpunkten. */
data class TwitchPrediction(
    val id: String,
    val title: String,
    /** ACTIVE, LOCKED, RESOLVE_PENDING, RESOLVED, CANCEL_PENDING, CANCELED */
    val status: String,
    val createdAt: Long,
    val windowSeconds: Int,
    val winner: String?,
    val outcomes: List<PredictionOutcome>,
) {
    val open get() = status == "ACTIVE"
    val ended get() = status == "RESOLVED" || status == "CANCELED"
    val canceled get() = status == "CANCELED" || status == "CANCEL_PENDING"
    val closesAt get() = createdAt + windowSeconds * 1000L
    val totalPoints get() = outcomes.sumOf { it.points }
}

data class PollChoice(val id: String, val title: String, val votes: Long)

/** Umfrage; [endsAt] nur, solange sie läuft. */
data class TwitchPoll(
    val id: String,
    val title: String,
    /** ACTIVE, COMPLETED, TERMINATED, ARCHIVED, MODERATED, INVALID */
    val status: String,
    val endsAt: Long?,
    val choices: List<PollChoice>,
    val voters: Long,
) {
    val open get() = status == "ACTIVE"
    val gone get() = status == "ARCHIVED" || status == "MODERATED" || status == "INVALID"
    val totalVotes get() = choices.sumOf { it.votes }
}

/** Angepinnte Chat-Nachricht; [endsAt] null = bis sie jemand löst. */
data class PinnedMessage(
    val id: String,
    val sender: String,
    val color: String?,
    val text: String,
    val pinnedBy: String?,
    val endsAt: Long?,
)

sealed interface ChannelEvent {
    enum class RaidKind { UPDATE, GO, CANCEL }
    data class Raid(val kind: RaidKind, val channelId: String, val raid: TwitchRaid) : ChannelEvent
    data class Prediction(val prediction: TwitchPrediction) : ChannelEvent
    data class Poll(val poll: TwitchPoll) : ChannelEvent
    data class Pin(val message: PinnedMessage) : ChannelEvent
    data class PinUpdate(val id: String, val endsAt: Long?) : ChannelEvent
    data class Unpin(val id: String) : ChannelEvent
}

// ------------------------------------------------------------ Lesen (ohne Android, testbar)

/**
 * Nachrichten von Twitchs Echtzeit-Diensten (Hermes, ersatzweise PubSub) zu Raids, Vorhersagen, Umfragen
 * und angepinnten Nachrichten – alles ohne Anmeldung lesbar.
 */
object ChannelEvents {
    private val json = Json { ignoreUnknownKeys = true }
    private val LOGIN = Regex("^[a-z0-9_]{1,25}$")
    private val CHANNEL_ID = Regex("^\\d{1,15}$")
    private val TOPIC = Regex("^(raid|predictions-channel-v1|polls|pinned-chat-updates-v1)\\.(\\d{1,15})$")

    fun validChannelId(id: String?) = id != null && CHANNEL_ID.matches(id)

    fun topics(channelId: String) = listOf("raid", "predictions-channel-v1", "polls", "pinned-chat-updates-v1").map { "$it.$channelId" }

    private val JsonElement?.obj get() = this as? JsonObject
    private val JsonElement?.str get() = (this as? JsonPrimitive)?.contentOrNull
    private val JsonElement?.num get() = (this as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
    private val JsonElement?.list get() = (this as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    private fun parseObject(text: String?): JsonObject? = text?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }

    /** Zeitpunkt aus ISO-Text oder Unix-Zeit (Sekunden oder Millisekunden). */
    fun time(e: JsonElement?): Long? {
        val p = e as? JsonPrimitive ?: return null
        val s = p.contentOrNull?.takeIf { it.isNotBlank() && it != "null" } ?: return null
        s.toDoubleOrNull()?.let { n -> return if (n <= 0) null else if (n < 1e11) (n * 1000).toLong() else n.toLong() }
        return runCatching { Instant.parse(s).toEpochMilli() }.getOrNull()
    }

    /** Hermes: { type: notification, notification: { subscription: { id }, pubsub: "<JSON>" } } → (Abo-ID, Inhalt). */
    fun hermesNotification(text: String): Pair<String, String>? {
        val o = parseObject(text) ?: return null
        if (o["type"].str != "notification") return null
        val n = o["notification"].obj ?: return null
        val sub = n["subscription"].obj?.get("id").str ?: return null
        val payload = n["pubsub"].str ?: return null
        return sub to payload
    }

    /** PubSub: { type: MESSAGE, data: { topic, message: "<JSON>" } } → (Thema, Inhalt). */
    fun pubSubMessage(text: String): Pair<String, String>? {
        val o = parseObject(text) ?: return null
        if (o["type"].str != "MESSAGE") return null
        val d = o["data"].obj ?: return null
        return (d["topic"].str ?: return null) to (d["message"].str ?: return null)
    }

    /** Inhalt einer Nachricht zu [topic] → Ereignis (null: unbekannt oder kaputt). */
    fun parse(topic: String, message: String, now: Long = System.currentTimeMillis()): ChannelEvent? {
        val t = TOPIC.matchEntire(topic) ?: return null
        val inner = parseObject(message) ?: return null
        val type = inner["type"].str.orEmpty()
        return when (t.groupValues[1]) {
            "raid" -> raid(type, t.groupValues[2], inner["raid"].obj, now)
            "predictions-channel-v1" -> if (type == "event-created" || type == "event-updated") {
                inner["data"].obj?.get("event").obj?.let(::predictionFromPubSub)?.let { ChannelEvent.Prediction(it) }
            } else null
            "polls" -> inner["data"].obj?.get("poll").obj?.let { pollFromPubSub(it, type, now) }?.let { ChannelEvent.Poll(it) }
            "pinned-chat-updates-v1" -> pinned(type, inner["data"].obj)
            else -> null
        }
    }

    private fun raid(type: String, channelId: String, r: JsonObject?, now: Long): ChannelEvent? {
        r ?: return null
        val kind = when (type) {
            "raid_update_v2", "raid_update" -> ChannelEvent.RaidKind.UPDATE
            "raid_go_v2", "raid_go" -> ChannelEvent.RaidKind.GO
            "raid_cancel_v2", "raid_cancel" -> ChannelEvent.RaidKind.CANCEL
            else -> return null
        }
        val login = r["target_login"].str?.lowercase()?.takeIf { LOGIN.matches(it) }
        if (kind != ChannelEvent.RaidKind.CANCEL && login == null) return null
        val avatar = r["target_profile_image"].str?.takeIf { it.startsWith("https://") }?.replace("%s", "70x70")
        val seconds = r["force_raid_now_seconds"].num?.toLong()?.coerceIn(0, 600) ?: 0
        return ChannelEvent.Raid(
            kind,
            channelId,
            TwitchRaid(
                id = r["id"].str.orEmpty(),
                login = login,
                name = r["target_display_name"].str?.takeIf { it.isNotBlank() } ?: login.orEmpty(),
                avatar = avatar,
                viewers = r["viewer_count"].num?.toLong() ?: 0,
                endsAt = now + seconds * 1000,
            ),
        )
    }

    fun predictionFromPubSub(e: JsonObject): TwitchPrediction? {
        val id = e["id"].str ?: return null
        val outcomes = e["outcomes"].list.mapNotNull { o ->
            PredictionOutcome(
                id = o["id"].str ?: return@mapNotNull null,
                title = o["title"].str.orEmpty(),
                blue = o["color"].str != "PINK",
                points = o["total_points"].num?.toLong() ?: 0,
                users = o["total_users"].num?.toLong() ?: 0,
            )
        }
        if (outcomes.size < 2) return null
        return TwitchPrediction(
            id = id,
            title = e["title"].str.orEmpty(),
            status = e["status"].str ?: "ACTIVE",
            createdAt = time(e["created_at"]) ?: 0,
            windowSeconds = e["prediction_window_seconds"].num?.toInt() ?: 0,
            winner = e["winning_outcome_id"].str,
            outcomes = outcomes,
        )
    }

    /** Aus GQL (activePredictionEvents/lockedPredictionEvents). */
    fun predictionFromGql(e: JsonObject): TwitchPrediction? {
        val id = e["id"].str ?: return null
        val outcomes = e["outcomes"].list.mapNotNull { o ->
            PredictionOutcome(
                id = o["id"].str ?: return@mapNotNull null,
                title = o["title"].str.orEmpty(),
                blue = o["color"].str != "PINK",
                points = o["totalPoints"].num?.toLong() ?: 0,
                users = o["totalUsers"].num?.toLong() ?: 0,
            )
        }
        if (outcomes.size < 2) return null
        return TwitchPrediction(
            id = id,
            title = e["title"].str.orEmpty(),
            status = e["status"].str ?: "ACTIVE",
            createdAt = time(e["createdAt"]) ?: 0,
            windowSeconds = e["predictionWindowSeconds"].num?.toInt() ?: 0,
            winner = e["winningOutcome"].obj?.get("id").str,
            outcomes = outcomes,
        )
    }

    fun pollFromPubSub(p: JsonObject, type: String, now: Long): TwitchPoll? {
        val id = p["poll_id"].str ?: p["id"].str ?: return null
        val status = when (type) {
            "POLL_ARCHIVE" -> "ARCHIVED"
            "POLL_MODERATE" -> "MODERATED"
            "POLL_INVALID" -> "INVALID"
            else -> p["status"].str ?: "ACTIVE"
        }
        val choices = p["choices"].list.mapNotNull { c ->
            PollChoice(
                id = c["choice_id"].str ?: c["id"].str ?: return@mapNotNull null,
                title = c["title"].str.orEmpty(),
                votes = c["votes"].obj?.get("total").num?.toLong() ?: c["votes"].num?.toLong() ?: 0,
            )
        }
        if (choices.isEmpty()) return null
        val endsAt = if (status == "ACTIVE") {
            p["remaining_duration_milliseconds"].num?.toLong()?.let { now + it.coerceAtLeast(0) }
                ?: time(p["started_at"])?.let { start -> p["duration_seconds"].num?.toLong()?.let { start + it * 1000 } }
        } else null
        return TwitchPoll(
            id = id,
            title = p["title"].str.orEmpty(),
            status = status,
            endsAt = endsAt,
            choices = choices,
            voters = p["total_voters"].num?.toLong() ?: 0,
        )
    }

    private fun pinned(type: String, d: JsonObject?): ChannelEvent? {
        d ?: return null
        return when (type) {
            "pin-message" -> {
                val m = d["message"].obj ?: return null
                val sender = m["sender"].obj
                val text = m["content"].obj?.get("text").str?.takeIf { it.isNotBlank() } ?: return null
                ChannelEvent.Pin(
                    PinnedMessage(
                        id = d["id"].str ?: m["id"].str ?: return null,
                        sender = sender?.get("display_name").str ?: sender?.get("login").str.orEmpty(),
                        color = sender?.get("chat_color").str?.takeIf { it.startsWith("#") },
                        text = text,
                        pinnedBy = d["pinned_by"].obj?.get("display_name").str,
                        endsAt = time(m["ends_at"]) ?: time(d["ends_at"]),
                    ),
                )
            }
            "update-message" -> ChannelEvent.PinUpdate(d["id"].str ?: return null, time(d["ends_at"]))
            "unpin-message" -> ChannelEvent.Unpin(d["id"].str ?: return null)
            else -> null
        }
    }

    /** Aus GQL (pinnedChatMessages). */
    fun pinnedFromGql(node: JsonObject): PinnedMessage? {
        val m = node["pinnedMessage"].obj ?: return null
        val text = m["content"].obj?.get("text").str?.takeIf { it.isNotBlank() } ?: return null
        val sender = m["sender"].obj
        return PinnedMessage(
            id = node["id"].str ?: return null,
            sender = sender?.get("displayName").str ?: sender?.get("login").str.orEmpty(),
            color = sender?.get("chatColor").str?.takeIf { it.startsWith("#") },
            text = text,
            pinnedBy = node["pinnedBy"].obj?.get("displayName").str,
            endsAt = time(node["endsAt"]),
        )
    }

    /** Ereignis auf den bisherigen Stand anwenden. */
    fun apply(s: TwitchEvents.State, e: ChannelEvent): TwitchEvents.State = when (e) {
        is ChannelEvent.Raid -> when (e.kind) {
            ChannelEvent.RaidKind.CANCEL -> s.copy(raid = null)
            else -> s.copy(raid = e.raid, raidGo = e.kind == ChannelEvent.RaidKind.GO)
        }
        is ChannelEvent.Prediction -> s.copy(prediction = e.prediction)
        is ChannelEvent.Poll -> s.copy(poll = e.poll.takeUnless { it.gone })
        is ChannelEvent.Pin -> s.copy(pinned = e.message)
        is ChannelEvent.PinUpdate -> s.copy(pinned = s.pinned?.takeIf { it.id == e.id }?.copy(endsAt = e.endsAt) ?: s.pinned)
        is ChannelEvent.Unpin -> s.copy(pinned = s.pinned?.takeUnless { it.id == e.id })
    }
}

// ------------------------------------------------------------ Verbindung

/**
 * Raid, Vorhersage, Umfrage und angepinnte Nachricht des Twitch-Kanals, der gerade live läuft – wie über dem
 * Chat auf twitch.tv. Folgt selbst dem Player; startet der Streamer einen Raid, geht GX Tube mit (außer man lehnt ab).
 */
object TwitchEvents {
    private const val TAG = "TwitchEvents"
    private const val HERMES = "wss://hermes.twitch.tv/v1?clientId=${TwitchApi.WEB_CLIENT}"
    private const val PUBSUB = "wss://pubsub-edge.twitch.tv/v1"
    private const val PING_MS = 4 * 60_000L
    private const val LINGER_MS = 30_000L
    /** So lange bleibt ein Ergebnis (Vorhersage aufgelöst, Umfrage beendet) stehen. */
    const val RESULT_MS = 45_000L

    data class State(
        val channelId: String? = null,
        val login: String? = null,
        val raid: TwitchRaid? = null,
        /** Twitch nimmt gerade alle mit */
        val raidGo: Boolean = false,
        val prediction: TwitchPrediction? = null,
        val poll: TwitchPoll? = null,
        val pinned: PinnedMessage? = null,
        /** Vom Nutzer zugeklappt (IDs) */
        val hidden: Set<String> = emptySet(),
        /** Raid abgelehnt (ID) */
        val raidDeclined: String? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val client: OkHttpClient by lazy { Http.client.newBuilder().pingInterval(30, TimeUnit.SECONDS).build() }
    private var ws: WebSocket? = null
    private var channelId: String? = null
    private var useHermes = true
    private var failures = 0
    private var backoff = 2000L
    private var reconnectJob: Job? = null
    private var pingJob: Job? = null
    private var lingerJob: Job? = null
    private var generation = 0
    /** Hermes: Abo-ID → Thema */
    private val subs = HashMap<String, String>()

    /** Dem Player folgen: läuft ein Twitch-Livestream, dessen Kanal beobachten. */
    fun init() {
        scope.launch {
            PlayerController.now
                .map { n -> n?.takeIf { it.isLive && it.video.isTwitch }?.twitch?.let { it.userId to (it.login ?: n.video.twitchLogin) } }
                .distinctUntilChanged()
                .collect { target ->
                    if (target?.first != null) watch(target.first!!, target.second) else release()
                }
        }
    }

    fun watch(id: String, login: String?) {
        if (!ChannelEvents.validChannelId(id)) return release()
        synchronized(lock) {
            lingerJob?.cancel()
            lingerJob = null
            if (id == channelId && ws != null) return
            disconnect()
            channelId = id
            generation++
            failures = 0
            backoff = 2000
            if (_state.value.channelId != id) _state.value = State(channelId = id, login = login)
            connect()
            val gen = generation
            scope.launch { loadCurrent(id, login, gen) }
        }
    }

    /** Kein Stream mehr – Verbindung noch kurz halten (Qualitätswechsel, kurz weg), dann schließen. */
    fun release() {
        synchronized(lock) {
            if (channelId == null || lingerJob != null) return
            lingerJob = scope.launch {
                delay(LINGER_MS)
                synchronized(lock) {
                    lingerJob = null
                    disconnect()
                    channelId = null
                    generation++
                    _state.value = State()
                }
            }
        }
    }

    fun hide(id: String) = _state.update { it.copy(hidden = it.hidden + id) }
    fun show(id: String) = _state.update { it.copy(hidden = it.hidden - id) }
    fun declineRaid() = _state.update { s -> s.copy(raidDeclined = s.raid?.id) }

    /** Jetzt zum Raid-Ziel wechseln. */
    fun joinRaid() {
        val r = _state.value.raid ?: return
        follow(r)
    }

    private fun follow(r: TwitchRaid) {
        val login = r.login ?: return
        scope.launch(Dispatchers.Main) {
            PlayerController.play(
                VideoItem(
                    id = TwitchApi.liveId(login),
                    title = "",
                    channelName = r.name,
                    channelUrl = TwitchApi.channelUrl(login),
                    channelAvatar = r.avatar,
                    isLive = true,
                ),
            )
        }
    }

    private fun disconnect() {
        reconnectJob?.cancel()
        pingJob?.cancel()
        val w = ws
        ws = null
        w?.close(1000, null)
        synchronized(subs) { subs.clear() }
    }

    private fun connect(url: String? = null) {
        val id = channelId ?: return
        val hermes = useHermes
        val target = url ?: if (hermes) HERMES else PUBSUB
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== ws) return
                if (!hermes) {
                    val topics = ChannelEvents.topics(id).joinToString(",") { "\"$it\"" }
                    webSocket.send("""{"type":"LISTEN","nonce":"gx${System.nanoTime()}","data":{"topics":[$topics]}}""")
                    pingJob?.cancel()
                    pingJob = scope.launch {
                        while (true) {
                            delay(PING_MS)
                            webSocket.send("""{"type":"PING"}""")
                        }
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                runCatching { if (hermes) hermesLine(webSocket, id, text) else pubSubLine(webSocket, text) }
                    .onFailure { Log.w(TAG, "Nachricht: ${text.take(200)}", it) }
            }

            // Twitch schließt: antworten – ohne das kommt onClosed nie und es wird nie neu verbunden
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket, opened = true)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket, opened = response?.code == 101)
        }
        val req = Request.Builder().url(target).header("Origin", "https://www.twitch.tv").build()
        ws = client.newWebSocket(req, listener)
    }

    private fun hermesLine(webSocket: WebSocket, id: String, text: String) {
        when {
            text.contains("\"type\":\"welcome\"") -> {
                failures = 0
                backoff = 2000
                for (topic in ChannelEvents.topics(id)) {
                    val sub = "gx-$topic"
                    synchronized(subs) { subs[sub] = topic }
                    val msg = buildJsonObject {
                        put("type", "subscribe")
                        put("id", "gx-${System.nanoTime()}")
                        put("subscribe", buildJsonObject {
                            put("id", sub)
                            put("type", "pubsub")
                            put("pubsub", buildJsonObject { put("topic", topic) })
                        })
                        put("timestamp", Instant.now().toString())
                    }
                    webSocket.send(msg.toString())
                }
            }
            text.contains("\"type\":\"reconnect\"") -> {
                // Twitch zieht um: neue Adresse (nur Hermes selbst)
                val url = Regex("\"url\"\\s*:\\s*\"(wss://hermes\\.twitch\\.tv/[^\"]+)\"").find(text)?.groupValues?.get(1)
                synchronized(lock) {
                    if (webSocket !== ws) return
                    disconnect()
                    connect(url)
                }
            }
            else -> {
                val (sub, payload) = ChannelEvents.hermesNotification(text) ?: return
                val topic = synchronized(subs) { subs[sub] } ?: return
                handle(topic, payload)
            }
        }
    }

    private fun pubSubLine(webSocket: WebSocket, text: String) {
        if (text.contains("\"RECONNECT\"")) {
            webSocket.close(1000, null)
            return
        }
        if (text.contains("\"RESPONSE\"")) {
            failures = 0
            backoff = 2000
        }
        val (topic, payload) = ChannelEvents.pubSubMessage(text) ?: return
        handle(topic, payload)
    }

    private fun handle(topic: String, payload: String) {
        val e = ChannelEvents.parse(topic, payload) ?: return
        if (e is ChannelEvent.Raid && e.channelId != channelId) return
        val before = _state.value
        _state.update { ChannelEvents.apply(it, e) }
        when (e) {
            is ChannelEvent.Raid -> {
                val stillHere = PlayerController.now.value?.twitch?.userId == e.channelId
                if (e.kind == ChannelEvent.RaidKind.GO && stillHere && before.raidDeclined != e.raid.id && !before.raidGo) {
                    // Wie auf twitch.tv: alle gehen mit, außer man hat abgelehnt
                    follow(e.raid)
                }
            }
            is ChannelEvent.Prediction -> if (e.prediction.ended) clearLater { s -> s.prediction?.id == e.prediction.id && s.prediction.ended }
            is ChannelEvent.Poll -> if (!e.poll.open) clearLater { s -> s.poll?.id == e.poll.id && s.poll.open.not() }
            is ChannelEvent.Pin -> e.message.endsAt?.let { end -> unpinAt(e.message.id, end) }
            is ChannelEvent.PinUpdate -> e.endsAt?.let { end -> unpinAt(e.id, end) }
            else -> Unit
        }
    }

    private fun clearLater(stillSame: (State) -> Boolean) {
        val gen = generation
        scope.launch {
            delay(RESULT_MS)
            if (gen != generation) return@launch
            _state.update { s ->
                if (!stillSame(s)) s
                else s.copy(
                    prediction = s.prediction?.takeUnless { it.ended },
                    poll = s.poll?.takeIf { it.open },
                )
            }
        }
    }

    private fun unpinAt(id: String, end: Long) {
        val gen = generation
        scope.launch {
            delay((end - System.currentTimeMillis()).coerceIn(0, 6 * 3600_000L))
            if (gen != generation) return@launch
            _state.update { s -> if (s.pinned?.id == id && (s.pinned.endsAt ?: Long.MAX_VALUE) <= System.currentTimeMillis() + 500) s.copy(pinned = null) else s }
        }
    }

    private fun lost(webSocket: WebSocket, opened: Boolean) {
        synchronized(lock) {
            if (webSocket !== ws) return
            ws = null
            pingJob?.cancel()
            if (channelId == null) return
            // Hermes geht gar nicht auf → ersatzweise das alte PubSub
            if (!opened && ++failures >= 2) {
                useHermes = !useHermes
                failures = 0
                Log.i(TAG, "Wechsle zu ${if (useHermes) "Hermes" else "PubSub"}")
            }
            reconnectJob = scope.launch {
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000)
                synchronized(lock) { if (channelId != null && ws == null) connect() }
            }
        }
    }

    /** Laufende (oder gesperrte) Vorhersage und angepinnte Nachricht eines Kanals über GQL. */
    suspend fun current(id: String?, login: String?): Pair<TwitchPrediction?, PinnedMessage?> {
        val q = "query(\$id: ID, \$login: String) { user(id: \$id, login: \$login) { channel { " +
            "activePredictionEvents { ...P } lockedPredictionEvents { ...P } " +
            "pinnedChatMessages(first: 1) { edges { node { id endsAt pinnedBy { displayName } pinnedMessage { content { text } sender { login displayName chatColor } } } } } } } } " +
            "fragment P on PredictionEvent { id title status createdAt predictionWindowSeconds winningOutcome { id } outcomes { id title color totalPoints totalUsers } }"
        val vars = buildJsonObject { if (login != null) put("login", login) else put("id", id) }
        val d = TwitchApi.gql(q, vars)
        val ch = (d["user"] as? JsonObject)?.get("channel") as? JsonObject ?: return null to null
        val pred = listOf("activePredictionEvents", "lockedPredictionEvents").firstNotNullOfOrNull { key ->
            (ch[key] as? JsonArray)?.firstNotNullOfOrNull { (it as? JsonObject)?.let(ChannelEvents::predictionFromGql) }
        }
        val pin = ((ch["pinnedChatMessages"] as? JsonObject)?.get("edges") as? JsonArray)?.firstNotNullOfOrNull {
            ((it as? JsonObject)?.get("node") as? JsonObject)?.let(ChannelEvents::pinnedFromGql)
        }?.takeIf { (it.endsAt ?: Long.MAX_VALUE) > System.currentTimeMillis() }
        return pred to pin
    }

    /** Was beim Betreten schon läuft: Vorhersage und angepinnte Nachricht (Umfragen kommen mit dem nächsten Zwischenstand). */
    private suspend fun loadCurrent(id: String, login: String?, gen: Int) {
        val (pred, pin) = runCatching { current(id, login) }.onFailure { Log.w(TAG, "Stand nicht geladen", it) }.getOrNull() ?: return
        withContext(Dispatchers.Default) {
            if (gen != generation) return@withContext
            // Was inzwischen live kam, ist neuer
            _state.update { s -> s.copy(prediction = s.prediction ?: pred, pinned = s.pinned ?: pin) }
            pin?.endsAt?.let { unpinAt(pin.id, it) }
        }
    }
}
