package de.abilas.gxtube.twitch

import de.abilas.gxtube.data.Http
import de.abilas.gxtube.data.VideoItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import kotlin.random.Random

/** Ein Spiel bzw. eine Kategorie auf Twitch. */
@Serializable
data class TwitchGame(
    val id: String? = null,
    val name: String,
    val displayName: String,
    val boxArt: String? = null,
    val viewers: Long = -1,
)

/** Ein Twitch-Kanal (Suche, Folgen, Kanalseite). */
data class TwitchChannel(
    val login: String,
    val userId: String?,
    val name: String,
    val avatar: String?,
    val followers: Long = -1,
    val live: VideoItem? = null,
    val description: String? = null,
    val banner: String? = null,
)

/** Ein Termin im Zeitplan eines Kanals. */
data class TwitchScheduleItem(val id: String, val start: Long, val end: Long?, val title: String, val cancelled: Boolean, val category: TwitchGame?)

/** Letzte Übertragung eines Kanals (für „Zuletzt live …“). */
data class TwitchLastLive(val startedAt: Long, val title: String, val game: TwitchGame?)

/** Kanal-Panel wie unter dem Stream auf twitch.tv: Bild, Überschrift, Text, Link. */
data class TwitchPanel(val id: String, val title: String, val text: String, val image: String?, val link: String?)

/** "Über …": Beschreibung, Panels, zuletzt live und die nächsten Termine. */
data class TwitchAbout(
    val description: String,
    val panels: List<TwitchPanel>,
    val lastLive: TwitchLastLive?,
    val schedule: List<TwitchScheduleItem>,
)

/** Art der Videos eines Kanals – wie der Filter auf twitch.tv. */
enum class TwitchVideoType(val gql: String?, val label: String) {
    ALL(null, "Alle"),
    ARCHIVE("ARCHIVE", "Übertragungen"),
    HIGHLIGHT("HIGHLIGHT", "Highlights"),
    UPLOAD("UPLOAD", "Uploads"),
}

data class TwitchHome(val streams: List<VideoItem>, val next: String?, val top: List<VideoItem>, val games: List<TwitchGame>)
data class TwitchPage<T>(val items: List<T>, val next: String?)
data class TwitchCategory(val game: TwitchGame, val streams: TwitchPage<VideoItem>)
data class TwitchChannelPage(val channel: TwitchChannel, val videos: TwitchPage<VideoItem>)
/**
 * Suchergebnis wie auf twitch.tv: Kanäle ([next]: weitere Seite), Kategorien, Live-Kanäle mit passendem Tag
 * ([tag]: der Tag, über den sie gefunden wurden, falls er der Suche entspricht) und vergangene Videos.
 */
data class TwitchSearch(
    val channels: List<TwitchChannel>,
    val games: List<TwitchGame>,
    val next: String? = null,
    val live: List<VideoItem> = emptyList(),
    val tag: String? = null,
    val videos: List<VideoItem> = emptyList(),
)

/** Vorschlag beim Tippen (wie im Suchfeld auf twitch.tv): Kanal, Kategorie oder sonst ein Suchbegriff. */
data class TwitchSuggestion(
    val text: String,
    /** Getippter Teil in [text] (Anfang bis Ende, exklusiv) zum Hervorheben – oder null. */
    val match: IntRange? = null,
    val channel: TwitchChannel? = null,
    val verified: Boolean = false,
    val game: TwitchGame? = null,
) {
    val key get() = channel?.let { "c:" + it.login } ?: game?.let { "g:" + it.name.lowercase() } ?: ("q:" + text.lowercase())
}
data class TwitchPlayback(val url: String, val isLive: Boolean, val login: String?, val vod: String?, val account: Boolean, val clip: Boolean = false)

/** Was gerade läuft: der Stream bzw. das VOD und der Kanal dazu. */
data class TwitchWatchInfo(
    val video: VideoItem,
    val login: String?,
    val userId: String?,
    val followers: Long,
    val startedAt: Long?,
    val game: TwitchGame?,
    /** Clip: wer ihn erstellt hat und aus welchem VOD (mit Stelle in Sekunden) er stammt */
    val clipCurator: String? = null,
    val clipVod: String? = null,
    val clipOffset: Int = 0,
)

/** Zeitraum für die Clips eines Kanals. */
enum class ClipPeriod(val gql: String, val label: String) {
    DAY("LAST_DAY", "24 Stunden"),
    WEEK("LAST_WEEK", "7 Tage"),
    MONTH("LAST_MONTH", "30 Tage"),
    ALL("ALL_TIME", "Alle"),
}

class TwitchException(message: String, val code: String? = null, val signIn: Boolean = false) : IOException(message)

/** Fehler für die Oberfläche: Twitchs eigene Meldung oder "keine Verbindung" (statt "Unable to resolve host …"). */
internal fun twitchErrorText(t: Throwable): String = when (t) {
    is TwitchException -> t.message ?: "Twitch ist gerade nicht erreichbar"
    is IOException -> "Keine Verbindung zu Twitch. Bitte Internet prüfen."
    else -> t.message ?: "Twitch ist gerade nicht erreichbar"
}

/**
 * Twitch über die GraphQL-Schnittstelle von twitch.tv – Live-Streams, VODs, Kategorien, Kanäle,
 * Wiedergabe-Adressen und die Anmeldung per Code (twitch.tv/activate, wie die Fernseher-App).
 * Ohne Konto mit der Kennung der Fernseher-App: dort verlangt Twitch beim Weiterblättern keine
 * Integritätsprüfung.
 */
object TwitchApi {
    const val WEB_CLIENT = "kimne78kx3ncx6brgo4mv6wki5h1ko"
    const val TV_CLIENT = "ue6666qo983tsx6so1t0vnawi233wa"
    /** Grundrechte: Chat lesen/schreiben, Folgen. */
    const val BASE_SCOPES = "chat:read chat:edit user:read:follows user:edit:follows"
    /** Dazu alles für die /-Befehle im Chat (Moderation, Namensfarbe, Flüstern, Emotes …). */
    const val SCOPES = BASE_SCOPES +
        " user:read:emotes user:manage:chat_color user:manage:whispers user:manage:blocked_users" +
        " moderator:manage:banned_users moderator:manage:chat_messages moderator:manage:chat_settings" +
        " moderator:manage:announcements moderator:manage:shoutouts moderator:manage:warnings moderator:read:chatters" +
        " moderation:read channel:manage:moderators channel:manage:vips channel:read:vips channel:manage:raids" +
        " channel:edit:commercial channel:manage:broadcast"
    private const val GQL = "https://gql.twitch.tv/gql"

    private val json = Json { ignoreUnknownKeys = true }

    /** Konto für Abfragen (gesetzt von [TwitchAccount]). */
    @Volatile var auth: (() -> Pair<String, String>?)? = null // (Token, Client-ID)
    /** Twitch hat dieses Token abgelehnt; true = es wurde erneuert, die Anfrage lohnt sich noch einmal. */
    @Volatile var onUnauthorized: suspend (String) -> Boolean = { false }

    // ------------------------------------------------------------ IDs

    private val LOGIN = Regex("^[a-z0-9_]{1,25}$")
    private val ID = Regex("^twitch:[a-z0-9_]{1,25}$|^twitch-vod:\\d{1,15}$|^twitch-clip:[A-Za-z0-9_-]{1,120}$")
    private val CLIP_SLUG = Regex("^[A-Za-z0-9_-]{1,120}$")

    fun isTwitch(id: String?) = id != null && ID.matches(id)
    fun liveId(login: String) = "twitch:" + login.lowercase()
    fun vodId(id: String) = "twitch-vod:$id"
    fun clipId(slug: String) = "twitch-clip:$slug"
    /** Slug eines Clips ('twitch-clip:<slug>'), sonst null. */
    fun clipSlug(id: String?): String? = id?.takeIf { it.startsWith("twitch-clip:") }?.removePrefix("twitch-clip:")?.takeIf { CLIP_SLUG.matches(it) }
    fun channelUrl(login: String) = "twitch:" + login.lowercase()
    fun loginOfChannelUrl(url: String?): String? = url?.takeIf { it.startsWith("twitch:") }?.removePrefix("twitch:")?.takeIf { LOGIN.matches(it) }
    fun validLogin(login: String?) = login != null && LOGIN.matches(login.lowercase())

    /** Login (live) bzw. VOD-Nummer aus der ID. */
    fun target(id: String): Pair<String?, String?>? = when {
        !isTwitch(id) || id.startsWith("twitch-clip:") -> null
        id.startsWith("twitch-vod:") -> null to id.removePrefix("twitch-vod:")
        else -> id.removePrefix("twitch:") to null
    }

    fun livePreview(login: String, w: Int = 440, h: Int = 248) =
        "https://static-cdn.jtvnw.net/previews-ttv/live_user_$login-${w}x$h.jpg"

    // ------------------------------------------------------------ GraphQL

    private const val STREAM = "id title viewersCount createdAt type previewImageURL(width: 640, height: 360) freeformTags { name } game { id name displayName boxArtURL(width: 72, height: 96) }"
    private const val USER = "id login displayName profileImageURL(width: 70)"
    private const val VIDEO = "id title lengthSeconds viewCount publishedAt broadcastType previewThumbnailURL(width: 640, height: 360) game { name displayName }"
    private const val GAME = "id name displayName viewersCount boxArtURL(width: 188, height: 250)"

    const val TOKEN_QUERY =
        "query PlaybackAccessToken_Template(\$login: String!, \$isLive: Boolean!, \$vodID: ID!, \$isVod: Boolean!, \$playerType: String!, \$platform: String!) {" +
            "  streamPlaybackAccessToken(channelName: \$login, params: {platform: \$platform, playerBackend: \"mediaplayer\", playerType: \$playerType}) @include(if: \$isLive) { value signature authorization { isForbidden forbiddenReasonCode } __typename }" +
            "  videoPlaybackAccessToken(id: \$vodID, params: {platform: \$platform, playerBackend: \"mediaplayer\", playerType: \$playerType}) @include(if: \$isVod) { value signature __typename } }"

    suspend fun gql(query: String, variables: JsonObject = JsonObject(emptyMap()), withAuth: Boolean = false, clientId: String? = null): JsonObject = withContext(Dispatchers.IO) {
        val account = if (withAuth) auth?.invoke() ?: throw TwitchException("Nicht bei Twitch angemeldet", signIn = true) else null
        val body = buildJsonObject {
            put("query", query)
            put("variables", variables)
        }.toString()
        val req = Request.Builder()
            .url(GQL)
            .header("Client-ID", account?.second ?: clientId ?: TV_CLIENT)
            .header("Device-ID", TwitchAdBlock.sharedDeviceId)
            .header("X-Device-Id", TwitchAdBlock.sharedDeviceId)
            .header("Client-Session-Id", TwitchAdBlock.sharedSessionId)
            .apply { if (account != null) header("Authorization", "OAuth ${account.first}") }
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        Http.client.newCall(req).execute().use { r ->
            val text = r.body.string()
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            if (r.code == 401 || obj?.get("status")?.str == "401") {
                if (account != null && onUnauthorized(account.first)) return@withContext gql(query, variables, withAuth, clientId)
                throw TwitchException("Twitch-Anmeldung abgelaufen", "401", signIn = true)
            }
            if (!r.isSuccessful || obj == null) throw TwitchException("Twitch antwortet nicht (HTTP ${r.code})")
            val data = obj["data"] as? JsonObject
            val error = (obj["errors"] as? JsonArray)?.firstOrNull()?.obj?.get("message")?.str
            if (data == null) {
                if (error != null && Regex("unauthenticated|unauthorized", RegexOption.IGNORE_CASE).containsMatchIn(error)) {
                    throw TwitchException("Dafür musst du bei Twitch angemeldet sein", "auth", signIn = true)
                }
                throw TwitchException("Twitch: ${error ?: "unbekannter Fehler"}")
            }
            if (account != null && error != null && error.contains("unauthenticated", true)) {
                if (onUnauthorized(account.first)) return@withContext gql(query, variables, withAuth, clientId)
                throw TwitchException("Twitch-Anmeldung abgelaufen", "401", signIn = true)
            }
            data
        }
    }

    // ------------------------------------------------------------ Umwandeln

    private val JsonElement?.obj get() = this as? JsonObject
    private val JsonElement?.str get() = (this as? JsonPrimitive)?.contentOrNull
    private val JsonElement?.long get() = (this as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toLong()
    private fun JsonObject?.edges(): List<JsonObject> = (this?.get("edges") as? JsonArray)?.mapNotNull { it.obj }.orEmpty()
    private fun JsonObject?.next(): String? {
        val e = edges()
        val more = (this?.get("pageInfo").obj?.get("hasNextPage") as? JsonPrimitive)?.contentOrNull == "true"
        return if (more && e.isNotEmpty()) e.last()["cursor"].str else null
    }

    private fun time(iso: String?): Long? = iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    /** Live-Vorschau wechselt alle paar Minuten – nicht ewig aus dem Zwischenspeicher. */
    private fun fresh(url: String) = url + (if ('?' in url) "&" else "?") + "t=" + System.currentTimeMillis() / 300_000

    fun game(obj: JsonObject?): TwitchGame? {
        val o = obj ?: return null
        val name = o["name"].str ?: return null
        return TwitchGame(o["id"].str, name, o["displayName"].str ?: name, o["boxArtURL"].str, o["viewersCount"].long ?: -1)
    }

    /** Live-Stream als Video ('twitch:<login>'); [user]: Kanal, falls der Stream ihn nicht mitbringt. */
    fun stream(node: JsonObject?, user: JsonObject? = null): VideoItem? {
        node ?: return null
        val b = node["broadcaster"].obj ?: user ?: return null
        val login = b["login"].str?.lowercase() ?: return null
        val g = game(node["game"].obj)
        return VideoItem(
            id = liveId(login),
            title = node["title"].str.orEmpty(),
            channelName = b["displayName"].str ?: login,
            channelUrl = channelUrl(login),
            channelAvatar = b["profileImageURL"].str,
            thumbnail = fresh(node["previewImageURL"].str ?: livePreview(login, 640, 360)),
            durationSec = -1,
            viewCount = node["viewersCount"].long ?: -1,
            uploadedAt = time(node["createdAt"].str),
            isLive = true,
            game = g?.displayName,
            gameName = g?.name,
            tags = (node["freeformTags"] as? JsonArray).orEmpty().mapNotNull { it.obj?.get("name").str?.trim()?.takeIf(String::isNotEmpty) }.distinct().take(6),
        )
    }

    private val PROCESSING = Regex("/_404/|404_processing")

    /** VOD ('twitch-vod:<id>'). */
    fun vod(obj: JsonObject?, owner: JsonObject? = null): VideoItem? {
        val node = obj ?: return null
        val id = node["id"].str?.takeIf { it.all(Char::isDigit) } ?: return null
        val o = node["owner"].obj ?: owner
        val login = o?.get("login").str?.lowercase()
        val thumb = node["previewThumbnailURL"].str?.takeIf { !PROCESSING.containsMatchIn(it) }
        val g = game(node["game"].obj)
        return VideoItem(
            id = vodId(id),
            title = node["title"].str.orEmpty(),
            channelName = o?.get("displayName").str ?: login.orEmpty(),
            channelUrl = login?.let { channelUrl(it) },
            channelAvatar = o?.get("profileImageURL").str,
            // Noch laufendes VOD hat kein Vorschaubild ("404_processing") → Live-Vorschau
            thumbnail = thumb ?: login?.let { fresh(livePreview(it, 640, 360)) },
            durationSec = node["lengthSeconds"].long ?: -1,
            viewCount = node["viewCount"].long ?: -1,
            uploadedAt = time(node["publishedAt"].str),
            isLive = false,
            game = g?.displayName,
            gameName = g?.name,
        )
    }

    private const val CLIP = "id slug title viewCount durationSeconds createdAt thumbnailURL(width: 480, height: 272) game { name displayName } curator { login displayName } broadcaster { id login displayName profileImageURL(width: 70) }"

    /** Clip ('twitch-clip:<slug>'). */
    fun clip(obj: JsonObject?): VideoItem? {
        val node = obj ?: return null
        val slug = node["slug"].str?.takeIf { CLIP_SLUG.matches(it) } ?: return null
        val b = node["broadcaster"].obj
        val login = b?.get("login").str?.lowercase()
        val g = game(node["game"].obj)
        return VideoItem(
            id = clipId(slug),
            title = node["title"].str.orEmpty(),
            channelName = b?.get("displayName").str ?: login.orEmpty(),
            channelUrl = login?.let { channelUrl(it) },
            channelAvatar = b?.get("profileImageURL").str,
            thumbnail = node["thumbnailURL"].str,
            durationSec = node["durationSeconds"].long ?: -1,
            viewCount = node["viewCount"].long ?: -1,
            uploadedAt = time(node["createdAt"].str),
            isLive = false,
            game = g?.displayName,
            gameName = g?.name,
        )
    }

    /** Beliebteste Clips eines Kanals im Zeitraum (Twitch blättert hier nicht weiter – höchstens 50). */
    suspend fun clips(login: String, period: ClipPeriod): List<VideoItem> {
        if (!validLogin(login)) throw TwitchException("Ungültiger Kanal")
        val d = gql(
            "query(\$login: String!) { user(login: \$login) { clips(first: 50, criteria: {period: ${period.gql}, sort: VIEWS_DESC}) { edges { node { $CLIP } } } } }",
            vars("login" to login.lowercase()),
        )
        val user = d["user"].obj ?: throw TwitchException("Kanal nicht gefunden")
        return user["clips"].obj.edges().mapNotNull { clip(it["node"].obj) }
    }

    fun channel(obj: JsonObject?): TwitchChannel? {
        val u = obj ?: return null
        val login = u["login"].str?.lowercase() ?: return null
        return TwitchChannel(
            login = login,
            userId = u["id"].str,
            name = u["displayName"].str ?: login,
            avatar = u["profileImageURL150"].str ?: u["profileImageURL"].str,
            followers = u["followers"].obj?.get("totalCount").long ?: -1,
            live = u["stream"].obj?.let { stream(it, u) },
            description = u["description"].str?.takeIf { it.isNotBlank() },
            banner = u["bannerImageURL"].str,
        )
    }

    // ------------------------------------------------------------ Abfragen

    private fun options(language: String) = when (language) {
        "de" -> "{sort: VIEWER_COUNT, broadcasterLanguages: [DE]}"
        "en" -> "{sort: VIEWER_COUNT, broadcasterLanguages: [EN]}"
        else -> "{sort: VIEWER_COUNT}"
    }

    private fun vars(vararg pairs: Pair<String, Any?>) = buildJsonObject {
        for ((k, v) in pairs) when (v) {
            null -> put(k, JsonNull)
            is String -> put(k, v)
            is Number -> put(k, v)
            is Boolean -> put(k, v)
            is List<*> -> put(k, JsonArray(v.map { JsonPrimitive(it.toString()) }))
            else -> put(k, v.toString())
        }
    }

    /** Startseite: beliebte Streams (Sprache), weltweit beliebt, größte Kategorien. */
    suspend fun home(language: String): TwitchHome {
        val d = gql(
            "query { lang: streams(first: 24, options: ${options(language)}) { edges { cursor node { $STREAM broadcaster { $USER } } } pageInfo { hasNextPage } }" +
                " top: streams(first: 12, options: {sort: VIEWER_COUNT}) { edges { node { $STREAM broadcaster { $USER } } } }" +
                " games(first: 30, options: {sort: VIEWER_COUNT}) { edges { node { $GAME } } } }",
        )
        return TwitchHome(
            streams = d["lang"].obj.edges().mapNotNull { stream(it["node"].obj) },
            next = d["lang"].obj.next(),
            top = d["top"].obj.edges().mapNotNull { stream(it["node"].obj) },
            games = d["games"].obj.edges().mapNotNull { game(it["node"].obj) }.distinctBy { it.name },
        )
    }

    suspend fun moreStreams(language: String, cursor: String): TwitchPage<VideoItem> {
        val d = gql(
            "query(\$after: Cursor) { streams(first: 24, after: \$after, options: ${options(language)}) { edges { cursor node { $STREAM broadcaster { $USER } } } pageInfo { hasNextPage } } }",
            vars("after" to cursor),
        )
        return TwitchPage(d["streams"].obj.edges().mapNotNull { stream(it["node"].obj) }, d["streams"].obj.next())
    }

    /** Streams einer Kategorie. */
    suspend fun category(name: String, language: String, cursor: String? = null): TwitchCategory {
        val d = gql(
            "query(\$name: String!, \$after: Cursor) { game(name: \$name) { $GAME streams(first: 30, after: \$after, options: ${options(language)}) { edges { cursor node { $STREAM broadcaster { $USER } } } pageInfo { hasNextPage } } } }",
            vars("name" to name.take(200), "after" to cursor),
        )
        val g = d["game"].obj ?: throw TwitchException("Kategorie nicht gefunden")
        val streams = g["streams"].obj
        return TwitchCategory(game(g)!!, TwitchPage(streams.edges().mapNotNull { stream(it["node"].obj) }, streams.next()))
    }

    private const val SEARCH_CHANNELS = "channels { cursor items { $USER followers { totalCount } stream { $STREAM } } }"

    /** Kanäle einer Suchseite: genau der gesuchte zuerst, dann wer live ist (nach Zuschauern), dann der Rest. */
    fun sortChannels(items: JsonArray?, query: String): List<TwitchChannel> {
        val channels = items?.mapNotNull { channel(it.obj) }.orEmpty().distinctBy { it.login }
        val wanted = query.trim().lowercase().removePrefix("@")
        val exact = channels.filter { it.login == wanted || it.name.lowercase() == wanted }
        val rest = channels - exact.toSet()
        return exact + rest.filter { it.live != null }.sortedByDescending { it.live?.viewCount ?: 0 } + rest.filter { it.live == null }
    }

    /**
     * Suche wie auf twitch.tv, in einer Abfrage: Kanäle (mit Weiterblättern), Kategorien, Live-Kanäle mit
     * passendem Tag ("deutsch", "speedrun" …) und vergangene Videos.
     */
    suspend fun search(query: String): TwitchSearch {
        val q = query.take(200)
        val d = gql(
            "query(\$q: String!) {" +
                " channels: searchFor(userQuery: \$q, platform: \"web\", options: {targets: [{index: CHANNEL}]}) { $SEARCH_CHANNELS }" +
                " more: searchFor(userQuery: \$q, platform: \"web\") {" +
                " channelsWithTag { items { $USER stream { $STREAM freeformTags { name } } } }" +
                " videos { items { $VIDEO owner { $USER } } } }" +
                " searchCategories(query: \$q, first: 12) { edges { node { $GAME } } } }",
            vars("q" to q),
        )
        return searchFrom(d, q)
    }

    /** Antwort von [search] umwandeln (öffentlich für Tests). */
    fun searchFrom(d: JsonObject, query: String): TwitchSearch {
        val channels = d["channels"].obj?.get("channels").obj
        val tagged = (d["more"].obj?.get("channelsWithTag").obj?.get("items") as? JsonArray)?.mapNotNull { it.obj?.takeIf { u -> u["stream"].obj != null } }.orEmpty()
        val wanted = query.trim().lowercase().replace(Regex("\\s+"), "")
        val tag = tagged.firstNotNullOfOrNull { u ->
            (u["stream"].obj?.get("freeformTags") as? JsonArray)?.mapNotNull { it.obj?.get("name").str }?.firstOrNull { it.lowercase() == wanted }
        }
        return TwitchSearch(
            channels = sortChannels(channels?.get("items") as? JsonArray, query),
            games = d["searchCategories"].obj.edges().mapNotNull { game(it["node"].obj) }.distinctBy { it.name },
            next = channels?.get("cursor").str?.takeIf { it.isNotEmpty() },
            live = tagged.mapNotNull { stream(it["stream"].obj, it) }.distinctBy { it.id }.sortedByDescending { it.viewCount }.take(60),
            tag = tag,
            videos = (d["more"].obj?.get("videos").obj?.get("items") as? JsonArray)?.mapNotNull { vod(it.obj) }.orEmpty().distinctBy { it.id },
        )
    }

    /** Weitere Kanäle zur Suche ([cursor] aus [search] bzw. dem letzten Aufruf). */
    suspend fun searchChannels(query: String, cursor: String): TwitchPage<TwitchChannel> {
        val d = gql(
            "query(\$q: String!, \$after: String) { searchFor(userQuery: \$q, platform: \"web\", options: {targets: [{index: CHANNEL, cursor: \$after}]}) { $SEARCH_CHANNELS } }",
            vars("q" to query.take(200), "after" to cursor.take(100)),
        )
        val c = d["searchFor"].obj?.get("channels").obj
        val items = sortChannels(c?.get("items") as? JsonArray, query)
        return TwitchPage(items, c?.get("cursor").str?.takeIf { it.isNotEmpty() && items.isNotEmpty() })
    }

    /** Vorschläge beim Tippen (wie im Suchfeld auf twitch.tv). */
    suspend fun suggestions(query: String): List<TwitchSuggestion> {
        val q = query.trim().take(100)
        if (q.isEmpty()) return emptyList()
        val d = gql(
            "query(\$q: String!) { searchSuggestions(queryFragment: \$q, withOfflineChannelContent: true) { edges { node { text" +
                " content { __typename" +
                " ... on SearchSuggestionChannel { isLive isVerified login profileImageURL(width: 50) user { $USER stream { $STREAM } } }" +
                " ... on SearchSuggestionCategory { game { $GAME } } }" +
                " matchingCharacters { start end } } } } }",
            vars("q" to q),
        )
        return suggestionsFrom(d["searchSuggestions"].obj)
    }

    /** Vorschläge aus der Antwort von [suggestions] (öffentlich für Tests). */
    fun suggestionsFrom(conn: JsonObject?): List<TwitchSuggestion> {
        val out = LinkedHashMap<String, TwitchSuggestion>()
        for (e in conn.edges()) {
            val n = e["node"].obj ?: continue
            val text = n["text"].str?.trim().orEmpty()
            if (text.isEmpty()) continue
            val m = n["matchingCharacters"].obj
            val start = m?.get("start").long?.toInt()
            val end = m?.get("end").long?.toInt()
            val match = if (start != null && end != null && start >= 0 && end > start && end <= text.length) start until end else null
            val c = n["content"].obj
            val s = when (c?.get("__typename").str) {
                "SearchSuggestionChannel" -> {
                    val user = c?.get("user").obj
                    val login = (c?.get("login").str ?: user?.get("login").str)?.lowercase()
                    if (login == null || !LOGIN.matches(login)) continue
                    val u = buildJsonObject {
                        user?.forEach { (k, v) -> put(k, v) }
                        put("login", login)
                        if (user?.get("profileImageURL") == null) put("profileImageURL", c?.get("profileImageURL") ?: JsonNull)
                    }
                    TwitchSuggestion(text, match, channel = channel(u)?.copy(name = user?.get("displayName").str ?: text), verified = c?.get("isVerified").str == "true")
                }
                "SearchSuggestionCategory" -> TwitchSuggestion(text, match, game = game(c?.get("game").obj) ?: continue)
                else -> TwitchSuggestion(text, match)
            }
            out.putIfAbsent(s.key, s)
        }
        return out.values.toList()
    }

    private const val CHANNEL_QUERY = "query(\$login: String!, \$after: Cursor) { user(login: \$login) {" +
        " $USER profileImageURL150: profileImageURL(width: 150) description bannerImageURL followers { totalCount }" +
        " stream { $STREAM }" +
        " videos(first: 30, after: \$after, sort: TIME) { edges { cursor node { $VIDEO } } pageInfo { hasNextPage } } } }"

    /** Kanalseite: Kopf, laufender Stream und VODs. */
    suspend fun channelPage(login: String, cursor: String? = null): TwitchChannelPage {
        if (!validLogin(login)) throw TwitchException("Ungültiger Kanal")
        val u = gql(CHANNEL_QUERY, vars("login" to login.lowercase(), "after" to cursor))["user"].obj
            ?: throw TwitchException("Kanal nicht gefunden")
        val c = channel(u)!!
        val videos = u["videos"].obj
        return TwitchChannelPage(c, TwitchPage(videos.edges().mapNotNull { vod(it["node"].obj, u) }, videos.next()))
    }

    /** Videos eines Kanals, nach Art gefiltert, mit Weiterblättern. */
    suspend fun channelVideos(login: String, type: TwitchVideoType, cursor: String? = null): TwitchPage<VideoItem> {
        if (!validLogin(login)) throw TwitchException("Ungültiger Kanal")
        val filter = type.gql?.let { ", type: $it" }.orEmpty()
        val u = gql(
            "query(\$login: String!, \$after: Cursor) { user(login: \$login) { $USER" +
                " videos(first: 30, after: \$after, sort: TIME$filter) { edges { cursor node { $VIDEO } } pageInfo { hasNextPage } } } }",
            vars("login" to login.lowercase(), "after" to cursor),
        )["user"].obj ?: throw TwitchException("Kanal nicht gefunden")
        val videos = u["videos"].obj
        return TwitchPage(videos.edges().mapNotNull { vod(it["node"].obj, u) }, videos.next())
    }

    /** "Über …": Beschreibung, Panels, zuletzt live und Zeitplan (eine Abfrage). */
    suspend fun about(login: String): TwitchAbout {
        if (!validLogin(login)) throw TwitchException("Ungültiger Kanal")
        val u = gql(
            "query(\$login: String!) { user(login: \$login) { id description" +
                " panels { id type ... on DefaultPanel { title description imageURL linkURL } }" +
                " lastBroadcast { startedAt title game { id name displayName } }" +
                " channel { schedule { segments { id startAt endAt title isCancelled categories { id name displayName } } } } } }",
            vars("login" to login.lowercase()),
        )["user"].obj ?: throw TwitchException("Kanal nicht gefunden")
        return aboutFrom(u)
    }

    /** Antwort von [about] auslesen (eigene Funktion für die Tests). */
    fun aboutFrom(u: JsonObject, now: Long = System.currentTimeMillis()): TwitchAbout {
        val https = { url: String? -> url?.takeIf { Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(it) }?.replaceFirst(Regex("^http:", RegexOption.IGNORE_CASE), "https:") }
        val panels = (u["panels"] as? JsonArray).orEmpty().mapNotNull { el ->
            val p = el.obj ?: return@mapNotNull null
            if (p["type"].str != "DEFAULT") return@mapNotNull null
            TwitchPanel(
                id = p["id"].str.orEmpty(),
                title = p["title"].str.orEmpty().trim().take(200),
                text = p["description"].str.orEmpty().trim().take(3000),
                image = https(p["imageURL"].str),
                link = https(p["linkURL"].str),
            ).takeIf { it.title.isNotEmpty() || it.text.isNotEmpty() || it.image != null }
        }.take(30)
        val last = u["lastBroadcast"].obj?.let { b ->
            time(b["startedAt"].str)?.let { TwitchLastLive(it, b["title"].str.orEmpty(), game(b["game"].obj)) }
        }
        val segments = (u["channel"].obj?.get("schedule").obj?.get("segments") as? JsonArray).orEmpty()
        val schedule = segments.mapNotNull { el ->
            val sg = el.obj ?: return@mapNotNull null
            val start = time(sg["startAt"].str) ?: return@mapNotNull null
            val end = time(sg["endAt"].str)
            TwitchScheduleItem(
                id = sg["id"].str.orEmpty(),
                start = start,
                end = end,
                title = sg["title"].str.orEmpty(),
                cancelled = sg["isCancelled"].str == "true",
                category = (sg["categories"] as? JsonArray)?.firstOrNull()?.obj?.let { game(it) },
            )
        }.filter { (it.end ?: (it.start + 3_600_000)) > now }.sortedBy { it.start }.take(7)
        return TwitchAbout(u["description"].str.orEmpty().trim().take(1000), panels, last, schedule)
    }

    /** Kanäle mit Live-Status (z. B. die gefolgten). */
    suspend fun users(logins: List<String>): List<TwitchChannel> {
        val list = logins.map { it.lowercase() }.filter { LOGIN.matches(it) }.distinct()
        val out = ArrayList<TwitchChannel>()
        for (chunk in list.chunked(50)) {
            val d = gql("query(\$logins: [String!]) { users(logins: \$logins) { $USER stream { $STREAM } } }", vars("logins" to chunk))
            (d["users"] as? JsonArray)?.forEach { el -> channel(el.obj)?.let { out += it } }
        }
        return out
    }

    /** Was gerade läuft (für den Player). */
    suspend fun watchInfo(id: String): TwitchWatchInfo {
        clipSlug(id)?.let { slug ->
            val c = gql(
                "query(\$slug: ID!) { clip(slug: \$slug) { $CLIP videoOffsetSeconds video { id } broadcaster { followers { totalCount } } } }",
                vars("slug" to slug),
            )["clip"].obj ?: throw TwitchException("Diesen Clip gibt es nicht mehr")
            val b = c["broadcaster"].obj
            return TwitchWatchInfo(
                video = clip(c) ?: throw TwitchException("Diesen Clip gibt es nicht mehr"),
                login = b?.get("login").str?.lowercase(),
                userId = b?.get("id").str,
                followers = b?.get("followers").obj?.get("totalCount").long ?: -1,
                startedAt = null,
                game = game(c["game"].obj),
                clipCurator = c["curator"].obj?.get("displayName").str,
                clipVod = c["video"].obj?.get("id").str,
                clipOffset = c["videoOffsetSeconds"].long?.toInt() ?: 0,
            )
        }
        val (login, vod) = target(id) ?: throw TwitchException("Ungültiger Twitch-Stream")
        if (vod != null) {
            val v = gql("query(\$id: ID!) { video(id: \$id) { $VIDEO owner { $USER followers { totalCount } } } }", vars("id" to vod))["video"].obj
                ?: throw TwitchException("Dieses Video gibt es nicht mehr")
            val owner = v["owner"].obj
            return TwitchWatchInfo(vod(v)!!, owner?.get("login").str?.lowercase(), owner?.get("id").str, owner?.get("followers").obj?.get("totalCount").long ?: -1, null, game(v["game"].obj))
        }
        val u = gql("query(\$login: String!) { user(login: \$login) { $USER followers { totalCount } stream { $STREAM } } }", vars("login" to login!!))["user"].obj
            ?: throw TwitchException("Kanal nicht gefunden")
        val s = u["stream"].obj ?: throw TwitchException("${u["displayName"].str ?: login} ist gerade nicht live", "offline")
        val video = stream(s, u)!!
        return TwitchWatchInfo(video, login, u["id"].str, u["followers"].obj?.get("totalCount").long ?: -1, video.uploadedAt, game(s["game"].obj))
    }

    // ------------------------------------------------------------ Wiedergabe

    /** Clip: MP4-Datei in der besten Qualität bis [maxHeight], mit Twitchs Zugangs-Token. */
    suspend fun clipPlayback(slug: String, maxHeight: Int = 1080): TwitchPlayback {
        val c = gql(
            "query(\$slug: ID!) { clip(slug: \$slug) { broadcaster { login } playbackAccessToken(params: {platform: \"web\", playerBackend: \"mediaplayer\", playerType: \"site\"}) { signature value } videoQualities { frameRate quality sourceURL } } }",
            vars("slug" to slug),
            clientId = WEB_CLIENT,
        )["clip"].obj ?: throw TwitchException("Diesen Clip gibt es nicht mehr")
        val token = c["playbackAccessToken"].obj
        val sig = token?.get("signature").str
        val value = token?.get("value").str
        if (sig == null || value == null) throw TwitchException("Twitch gibt den Clip gerade nicht heraus")
        val qualities = (c["videoQualities"] as? JsonArray)?.mapNotNull { q ->
            val o = q.obj ?: return@mapNotNull null
            val url = o["sourceURL"].str ?: return@mapNotNull null
            (o["quality"].str?.toIntOrNull() ?: 0) to url
        }.orEmpty().sortedByDescending { it.first }
        val pick = qualities.firstOrNull { it.first <= maxHeight } ?: qualities.lastOrNull() ?: throw TwitchException("Clip ohne Video")
        val url = pick.second + (if ('?' in pick.second) "&" else "?") + "sig=" + URLEncoder.encode(sig, "UTF-8") + "&token=" + URLEncoder.encode(value, "UTF-8")
        return TwitchPlayback(url, isLive = false, login = c["broadcaster"].obj?.get("login").str?.lowercase(), vod = null, account = false, clip = true)
    }

    private val FORBIDDEN = mapOf(
        "UNAUTHORIZED_ENTITLEMENTS" to "Nur für Abonnenten des Kanals – melde dich mit einem Konto an, das den Kanal abonniert hat.",
        "GEOBLOCK" to "Dieser Stream ist in deinem Land nicht verfügbar.",
    )

    /** [enhanced]: auch HEVC und AV1 anfragen (Enhanced Broadcasting, bis 1440p) – ExoPlayer nimmt nur, was das Gerät kann. */
    fun usherUrl(login: String?, vod: String?, value: String, signature: String, enhanced: Boolean = false): String {
        val base = if (vod != null) "https://usher.ttvnw.net/vod/$vod.m3u8" else "https://usher.ttvnw.net/api/channel/hls/$login.m3u8"
        val params = listOf(
            "allow_source" to "true",
            "allow_audio_only" to "true",
            "cdm" to "wv",
            "fast_bread" to "true",
            "p" to Random.nextInt(10_000_000).toString(),
            "play_session_id" to TwitchAdBlock.randomHex(32),
            "player_backend" to "mediaplayer",
            "playlist_include_framerate" to "true",
            "reassignments_supported" to "true",
            // Standard nur H.264: läuft überall, und das schwarze Ersatz-Stück des Werbeblockers ist H.264 (bei HEVC/AV1
            // verdeckt er die Werbung stattdessen)
            "supported_codecs" to if (enhanced) "av1,h265,h264" else "h264",
            "sig" to signature,
            "token" to value,
        )
        return base + "?" + params.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8") }
    }

    /** Wiedergabe-Adresse. Angemeldet zuerst mit Konto (Abo-Streams, Abonnenten ohne Werbung), sonst anonym. */
    suspend fun playback(id: String, maxHeight: Int = 1080): TwitchPlayback {
        clipSlug(id)?.let { return clipPlayback(it, maxHeight) }
        val (login, vod) = target(id) ?: throw TwitchException("Ungültiger Twitch-Stream")
        val v = vars("isLive" to (vod == null), "login" to (login ?: ""), "isVod" to (vod != null), "vodID" to (vod ?: ""), "playerType" to "site", "platform" to "web")
        var last: Exception? = null
        for (withAuth in if (auth?.invoke() != null) listOf(true, false) else listOf(false)) {
            try {
                val d = gql(TOKEN_QUERY, v, withAuth, clientId = WEB_CLIENT)
                val t = (d["streamPlaybackAccessToken"] ?: d["videoPlaybackAccessToken"]).obj
                    ?: throw TwitchException(if (vod != null) "Dieses Video gibt es nicht mehr" else "Kanal nicht gefunden")
                val value = t["value"].str
                val sig = t["signature"].str
                if (value == null || sig == null) throw TwitchException(if (vod != null) "Dieses Video gibt es nicht mehr" else "Kanal nicht gefunden")
                val a = t["authorization"].obj
                if (a != null && a["isForbidden"].str == "true") {
                    val code = a["forbiddenReasonCode"].str
                    throw TwitchException(FORBIDDEN[code] ?: "Twitch erlaubt die Wiedergabe nicht (${code ?: "gesperrt"})", code, signIn = code == "UNAUTHORIZED_ENTITLEMENTS" && auth?.invoke() == null)
                }
                return TwitchPlayback(usherUrl(login, vod, value, sig, de.abilas.gxtube.data.Library.settings.twitchEnhanced), vod == null, login, vod, withAuth)
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: TwitchException("Stream konnte nicht geladen werden")
    }

    // ------------------------------------------------------------ Mit Konto

    /**
     * Kanäle, denen das Konto folgt: über die offizielle Twitch-API (Berechtigung "user:read:follows"),
     * sonst über GraphQL. [userId]: das angemeldete Konto.
     */
    suspend fun followedChannels(userId: String?): List<TwitchChannel> {
        var helixError: Exception? = null
        if (userId != null) {
            try {
                return followedHelix(userId)
            } catch (e: TwitchException) {
                if (e.code == "401") throw e
                helixError = e
            }
        }
        val list = try {
            followedGql()
        } catch (e: Exception) {
            throw helixError ?: e
        }
        // GraphQL kennt das Konto nicht (currentUser leer) – dann lieber den Fehler der offiziellen API zeigen
        if (list.isEmpty() && helixError != null) throw helixError
        return list
    }

    /** Gefolgte über Helix: GET /helix/channels/followed (Bilder und Live-Status kommen danach über [users]). */
    suspend fun followedHelix(userId: String, limit: Int = 2000): List<TwitchChannel> = withContext(Dispatchers.IO) {
        val account = auth?.invoke() ?: throw TwitchException("Nicht bei Twitch angemeldet", signIn = true)
        val out = ArrayList<TwitchChannel>()
        var after: String? = null
        while (out.size < limit) {
            val url = "https://api.twitch.tv/helix/channels/followed?user_id=$userId&first=100" +
                (after?.let { "&after=" + URLEncoder.encode(it, "UTF-8") } ?: "")
            val req = Request.Builder().url(url)
                .header("Client-Id", account.second)
                .header("Authorization", "Bearer ${account.first}")
                .build()
            val (code, j) = Http.client.newCall(req).execute().use { r ->
                r.code to runCatching { json.parseToJsonElement(r.body.string()).jsonObject }.getOrNull()
            }
            val message = j?.get("message").str.orEmpty()
            if (code == 401) {
                // Fehlende Berechtigung heißt nicht, dass die Anmeldung abgelaufen ist
                if (message.contains("scope", true)) throw TwitchException("Twitch erlaubt das Lesen der gefolgten Kanäle nicht ($message)", "scope", signIn = true)
                if (onUnauthorized(account.first)) return@withContext followedHelix(userId, limit)
                throw TwitchException("Twitch-Anmeldung abgelaufen", "401", signIn = true)
            }
            if (code !in 200..299 || j == null) throw TwitchException("Twitch-API: HTTP $code ${message}".trim())
            (j["data"] as? JsonArray)?.forEach { e ->
                val o = e.obj ?: return@forEach
                val login = o["broadcaster_login"].str?.lowercase() ?: return@forEach
                out += TwitchChannel(login, o["broadcaster_id"].str, o["broadcaster_name"].str ?: login, null)
            }
            after = j["pagination"].obj?.get("cursor").str ?: break
        }
        out
    }

    private suspend fun followedGql(limit: Int = 300): List<TwitchChannel> {
        val out = ArrayList<TwitchChannel>()
        var after: String? = null
        while (out.size < limit) {
            val d = gql(
                "query(\$after: Cursor) { currentUser { follows(first: 100, after: \$after) { edges { cursor node { $USER stream { $STREAM } } } pageInfo { hasNextPage } } } }",
                vars("after" to after),
                withAuth = true,
            )
            val conn = d["currentUser"].obj?.get("follows").obj
            conn.edges().forEach { e -> channel(e["node"].obj)?.let { out += it } }
            after = conn.next() ?: break
        }
        return out
    }

    /** Folgen / entfolgen mit dem Konto. */
    suspend fun follow(userId: String, on: Boolean) {
        val q = if (on) "mutation(\$id: ID!) { followUser(input: {targetID: \$id, disableNotifications: false}) { follow { followedAt } error { code } } }"
        else "mutation(\$id: ID!) { unfollowUser(input: {targetID: \$id}) { follow { followedAt } } }"
        val d = gql(q, vars("id" to userId), withAuth = true)
        val code = d["followUser"].obj?.get("error").obj?.get("code").str
        if (code != null) throw TwitchException("Twitch: $code")
        if ((if (on) d["followUser"] else d["unfollowUser"]) !is JsonObject) throw TwitchException("Twitch hat nicht geantwortet")
    }

    // ------------------------------------------------------------ Anmeldung per Code

    @Serializable
    data class Tokens(
        val accessToken: String,
        val refreshToken: String? = null,
        val expiresAt: Long? = null,
        val scopes: List<String> = emptyList(),
        val clientId: String = TV_CLIENT,
    )

    data class DeviceCode(val deviceCode: String, val userCode: String, val verificationUrl: String, val expiresAt: Long, val interval: Int, val scopes: String = SCOPES) {
        /** Mit schon eingetragenem Code (fürs Anmelden hier in der App). */
        val activateUrl: String get() = verificationUrl + (if ('?' in verificationUrl) "&" else "?") + "device-code=" + URLEncoder.encode(userCode, "UTF-8")
    }

    class DeviceLoginException(val reason: String, message: String) : IOException(message)

    private suspend fun postForm(url: String, vararg fields: Pair<String, String>): Pair<Int, JsonObject> = withContext(Dispatchers.IO) {
        val form = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        Http.client.newCall(Request.Builder().url(url).post(form).build()).execute().use { r ->
            r.code to (runCatching { json.parseToJsonElement(r.body.string()).jsonObject }.getOrNull() ?: JsonObject(emptyMap()))
        }
    }

    suspend fun startDeviceLogin(): DeviceCode {
        var scopes = SCOPES
        var (code, j) = postForm("https://id.twitch.tv/oauth2/device", "client_id" to TV_CLIENT, "scopes" to scopes)
        // Nimmt Twitch die Rechte für die Chat-Befehle nicht an: mit den Grundrechten anmelden
        if (j["device_code"].str == null && code in 400..499) {
            scopes = BASE_SCOPES
            val retry = postForm("https://id.twitch.tv/oauth2/device", "client_id" to TV_CLIENT, "scopes" to scopes)
            code = retry.first
            j = retry.second
        }
        val deviceCode = j["device_code"].str ?: throw TwitchException("Twitch gibt gerade keinen Code heraus (${j["message"].str ?: code})")
        return DeviceCode(
            deviceCode = deviceCode,
            userCode = j["user_code"].str.orEmpty(),
            verificationUrl = j["verification_uri"].str ?: "https://www.twitch.tv/activate",
            expiresAt = System.currentTimeMillis() + (j["expires_in"].long ?: 1800) * 1000,
            interval = (j["interval"].long ?: 5).toInt(),
            scopes = scopes,
        )
    }

    /** Wartet, bis der Code bestätigt ist (wirft [DeviceLoginException] bei Ablauf/Ablehnung). */
    suspend fun awaitDeviceLogin(code: DeviceCode): Tokens {
        var delayMs = code.interval.coerceAtLeast(2) * 1000L
        while (true) {
            delay(delayMs)
            if (System.currentTimeMillis() > code.expiresAt) throw DeviceLoginException("expired", "Der Code ist abgelaufen")
            val (status, j) = runCatching {
                postForm(
                    "https://id.twitch.tv/oauth2/token",
                    "client_id" to TV_CLIENT,
                    "device_code" to code.deviceCode,
                    "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
                    "scopes" to code.scopes,
                )
            }.getOrNull() ?: continue
            if (status in 200..299 && j["access_token"].str != null) return tokens(j, null)
            val msg = j["message"].str.orEmpty()
            when {
                "authorization_pending" in msg -> Unit
                "slow_down" in msg -> delayMs += 5000
                Regex("expired|invalid device code", RegexOption.IGNORE_CASE).containsMatchIn(msg) -> throw DeviceLoginException("expired", "Der Code ist abgelaufen")
                msg.contains("denied", true) -> throw DeviceLoginException("denied", "Die Anmeldung wurde abgelehnt")
                // Twitch ist kurz überlastet oder gestört: weiter warten, der Code gilt noch
                status == 429 -> delayMs += 5000
                status == 408 || status !in 400..499 -> Unit
                else -> throw DeviceLoginException("error", msg.ifBlank { "HTTP $status" })
            }
        }
    }

    private fun tokens(j: JsonObject, oldRefresh: String?): Tokens {
        val scope = j["scope"]
        return Tokens(
            accessToken = j["access_token"].str!!,
            refreshToken = j["refresh_token"].str ?: oldRefresh,
            expiresAt = j["expires_in"].long?.let { System.currentTimeMillis() + it * 1000 },
            scopes = (scope as? JsonArray)?.mapNotNull { it.str } ?: scope.str?.split(' ')?.filter { it.isNotBlank() }.orEmpty(),
        )
    }

    suspend fun refresh(t: Tokens): Tokens {
        val refresh = t.refreshToken ?: throw TwitchException("Twitch-Anmeldung abgelaufen", "401", signIn = true)
        val (status, j) = postForm("https://id.twitch.tv/oauth2/token", "client_id" to t.clientId, "grant_type" to "refresh_token", "refresh_token" to refresh)
        // Nur eine Ablehnung heißt "abgelaufen" – Server-, Last- und Netzfehler (auch 408 und 429) sind vorübergehend
        if (status == 400 || status == 401 || status == 403) throw TwitchException("Twitch-Anmeldung abgelaufen", "401", signIn = true)
        if (status !in 200..299 || j["access_token"].str == null) throw TwitchException("Twitch ist gerade nicht erreichbar (HTTP $status)")
        return tokens(j, refresh).let { it.copy(clientId = t.clientId, scopes = it.scopes.ifEmpty { t.scopes }) }
    }

    data class Validation(val login: String, val userId: String?, val scopes: List<String>)

    /** Token prüfen (null: ungültig). */
    suspend fun validate(token: String): Validation? = withContext(Dispatchers.IO) {
        Http.client.newCall(Request.Builder().url("https://id.twitch.tv/oauth2/validate").header("Authorization", "OAuth $token").build()).execute().use { r ->
            if (r.code == 401) return@withContext null
            val j = runCatching { json.parseToJsonElement(r.body.string()).jsonObject }.getOrNull()
                ?: throw TwitchException("Twitch-Prüfung fehlgeschlagen (HTTP ${r.code})")
            val login = j["login"].str ?: throw TwitchException("Twitch-Prüfung fehlgeschlagen (HTTP ${r.code})")
            Validation(login, j["user_id"].str, (j["scopes"] as? JsonArray)?.mapNotNull { it.str }.orEmpty())
        }
    }

    suspend fun revoke(t: Tokens) {
        runCatching { postForm("https://id.twitch.tv/oauth2/revoke", "client_id" to t.clientId, "token" to t.accessToken) }
    }
}
