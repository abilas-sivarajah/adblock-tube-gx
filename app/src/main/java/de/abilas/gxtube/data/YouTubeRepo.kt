package de.abilas.gxtube.data

import android.util.Log
import de.abilas.gxtube.player.StreamResolver
import de.abilas.gxtube.twitch.TwitchException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.grack.nanojson.JsonBuilder
import com.grack.nanojson.JsonWriter
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.ListExtractor
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs
import org.schabi.newpipe.extractor.comments.CommentsInfo
import org.schabi.newpipe.extractor.comments.CommentsInfoItem
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PaidContentException
import org.schabi.newpipe.extractor.exceptions.ParsingException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException
import org.schabi.newpipe.extractor.feed.FeedInfo
import org.schabi.newpipe.extractor.kiosk.KioskInfo
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler
import org.schabi.newpipe.extractor.playlist.PlaylistExtractor
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.Description
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import de.abilas.gxtube.util.Fmt
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/** Eine Liste, die beim Scrollen weitere Seiten nachlädt. */
class Paged<T>(val items: List<T>, val loadMore: (suspend () -> Paged<T>)?)

data class ChannelTab(val key: String, val label: String, val handler: ListLinkHandler)

data class ChannelPage(
    val ref: ChannelRef,
    val banner: String?,
    val tabs: List<ChannelTab>,
)

data class Comment(
    val id: String,
    val author: String,
    val authorUrl: String?,
    val avatar: String?,
    val text: Description,
    val likes: Int,
    val date: String,
    val replyCount: Int,
    val replies: Page?,
    val pinned: Boolean,
    val hearted: Boolean,
    val byChannelOwner: Boolean,
)

data class CommentsResult(val count: Int, val disabled: Boolean, val page: Paged<Comment>)

data class PlaylistPage(val ref: PlaylistRef, val uploaderAvatar: String?, val videos: Paged<VideoItem>)

enum class SearchFilter(val label: String, val filter: String) {
    ALL("Alle", "all"),
    VIDEOS("Videos", "videos"),
    CHANNELS("Kanäle", "channels"),
    PLAYLISTS("Playlists", "playlists"),
}

/** Startseiten-Kategorien (YouTube-"Trends" pro Bereich). */
enum class Kiosk(val id: String, val label: String, /** Suche, falls YouTube die Trends nicht herausgibt */ val search: String) {
    MUSIC("trending_music", "Musik", "official music video"),
    GAMING("trending_gaming", "Gaming", "Gaming deutsch"),
    LIVE("live", "Live", "Livestream deutsch"),
    MOVIES("trending_movies_and_shows", "Filme & Trailer", "Trailer deutsch"),
    PODCASTS("trending_podcasts_episodes", "Podcasts", "Podcast deutsch"),
}

/** Alle Abfragen an YouTube – direkt über NewPipe Extractor, ohne Werbedaten. */
object YouTubeRepo {
    val service: StreamingService get() = ServiceList.YouTube

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun <I : InfoItem, T : Any> paged(
        items: List<I>,
        next: Page?,
        map: (I) -> T?,
        fetch: (Page) -> ListExtractor.InfoItemsPage<out I>,
    ): Paged<T> {
        val loader: (suspend () -> Paged<T>)? =
            if (next != null && Page.isValid(next)) {
                suspend {
                    io {
                        val p = fetch(next)
                        paged(p.items, p.nextPage, map, fetch)
                    }
                }
            } else null
        return Paged(items.mapNotNull(map), loader)
    }

    // ---------------------------------------------------------------- Video

    /**
     * Stream-Infos eines Videos. Sperrt YouTube den Client von NewPipe mit „Bist du ein Bot?“, weicht schon der
     * Downloader auf einen anderen YouTube-Client aus (siehe [PlayerFallback]).
     */
    suspend fun stream(url: String): StreamInfo = io {
        try {
            StreamInfo.getInfo(service, url)
        } catch (e: StreamInfo.StreamExtractException) {
            // YouTube hat gar keinen Stream geschickt – kommt vor und klappt beim zweiten Mal meist
            StreamInfo.getInfo(service, url)
        }
    }

    fun relatedOf(info: StreamInfo): List<VideoItem> =
        info.relatedItems.mapNotNull { (it as? StreamInfoItem)?.toVideoItem() }

    // ---------------------------------------------------------------- Startseite

    suspend fun kiosk(kiosk: Kiosk): Paged<VideoItem> = io {
        val extractor = service.kioskList.getExtractorById(kiosk.id, null)
        extractor.fetchPage()
        val info = KioskInfo.getInfo(extractor)
        val url = info.url
        paged(info.relatedItems, info.nextPage, { it.toVideoItem() }) { page ->
            KioskInfo.getMoreItems(service, url, page)
        }
    }

    /**
     * Trends eines Bereichs der Startseite. Gibt YouTube sie nicht heraus (seit 12/2026: Musik sowie Filme & Trailer,
     * HTTP 403 – NewPipe meldet dann nur eine leere Liste), stattdessen passende Videos aus der Suche.
     */
    suspend fun category(kiosk: Kiosk): Paged<VideoItem> {
        kiosk(kiosk).let { if (it.items.isNotEmpty()) return it }
        val year = java.time.LocalDate.now().year
        return videosOnly(search("${kiosk.search} $year", SearchFilter.VIDEOS).second)
    }

    private fun videosOnly(page: Paged<ListEntry>): Paged<VideoItem> = Paged(
        page.items.mapNotNull { (it as? ListEntry.Video)?.video },
        page.loadMore?.let { more -> suspend { videosOnly(more()) } },
    )

    // ---------------------------------------------------------------- Suche

    suspend fun search(query: String, filter: SearchFilter): Pair<String?, Paged<ListEntry>> = io {
        val handler = service.searchQHFactory.fromQuery(query, listOf(filter.filter), "")
        val info = org.schabi.newpipe.extractor.search.SearchInfo.getInfo(service, handler)
        val suggestion = info.searchSuggestion?.takeIf { it.isNotBlank() && it != query }
        suggestion to paged(info.relatedItems, info.nextPage, { it.toEntry() }) { page ->
            org.schabi.newpipe.extractor.search.SearchInfo.getMoreItems(service, handler, page)
        }
    }

    suspend fun suggestions(query: String): List<String> = io {
        runCatching { service.suggestionExtractor.suggestionList(query).distinct() }.getOrDefault(emptyList())
    }

    // ---------------------------------------------------------------- Kanal

    /** Aufgelöste Kanal-Adressen von Videos (Video-ID → Kanal-URL). */
    private val channelOfVideo = ConcurrentHashMap<String, String>()

    /**
     * Kanal-Adresse aus einer Adresse, die auch ein Video sein kann: Bei Live-Streams verlinkt YouTube das
     * Profilbild (mit rotem Live-Ring) auf den Stream statt auf den Kanal – NewPipe übernimmt das als
     * Kanal-Adresse, und die Kanalseite scheiterte mit "URL not accepted". Dann über oEmbed (eine kleine
     * Anfrage, keine Player-Anfrage) den Kanal holen, notfalls über die Video-Infos.
     */
    fun resolveChannelUrl(url: String): String {
        if (CHANNEL_URL.containsMatchIn(url)) return url
        val videoId = videoIdOf(url) ?: return url
        channelOfVideo[videoId]?.let { return it }
        val oembed = runCatching {
            val request = okhttp3.Request.Builder()
                .url("https://www.youtube.com/oembed?format=json&url=" + java.net.URLEncoder.encode("https://www.youtube.com/watch?v=$videoId", "UTF-8"))
                .header("User-Agent", Http.USER_AGENT)
                .build()
            Http.client.newCall(request).execute().use { r ->
                if (!r.isSuccessful) return@use null
                val json = kotlinx.serialization.json.Json.parseToJsonElement(r.body.string()) as? JsonObject
                json?.get("author_url")?.jsonPrimitive?.contentOrNull?.takeIf { CHANNEL_URL.containsMatchIn(it) }
            }
        }.getOrNull()
        val resolved = oembed
            ?: runCatching { StreamInfo.getInfo(service, "https://www.youtube.com/watch?v=$videoId").uploaderUrl }.getOrNull()
            ?: throw IOException("Kanal zu diesem Video nicht gefunden")
        channelOfVideo[videoId] = resolved
        return resolved
    }

    suspend fun channel(url: String): ChannelPage = io {
        val info = ChannelInfo.getInfo(service, resolveChannelUrl(url))
        val ref = ChannelRef(
            url = info.url,
            name = info.name.orEmpty(),
            avatar = info.avatars.bestUrl(400),
            subscriberCount = info.subscriberCount,
            description = info.description,
            verified = runCatching { info.isVerified }.getOrDefault(false),
        )
        val tabs = info.tabs.mapNotNull { handler ->
            val key = handler.contentFilters.firstOrNull() ?: return@mapNotNull null
            val label = when (key) {
                ChannelTabs.VIDEOS -> "Videos"
                ChannelTabs.SHORTS -> "Shorts"
                ChannelTabs.LIVESTREAMS -> "Live"
                ChannelTabs.PLAYLISTS -> "Playlists"
                ChannelTabs.PODCASTS -> "Podcasts"
                else -> return@mapNotNull null
            }
            ChannelTab(key, label, handler)
        }
        ChannelPage(ref, info.banners.bestUrl(), tabs)
    }

    suspend fun channelTab(tab: ChannelTab): Paged<ListEntry> = io {
        val info = ChannelTabInfo.getInfo(service, tab.handler)
        paged(info.relatedItems, info.nextPage, { it.toEntry() }) { page ->
            ChannelTabInfo.getMoreItems(service, tab.handler, page)
        }
    }

    /** Direkte Anfrage an YouTubes interne Schnittstelle (für das, was NewPipe nicht ausliest). */
    private fun innertube(
        endpoint: String,
        build: (JsonBuilder<com.grack.nanojson.JsonObject>) -> JsonBuilder<com.grack.nanojson.JsonObject>,
    ): com.grack.nanojson.JsonObject {
        val loc = NewPipe.getPreferredLocalization()
        val body = build(YoutubeParsingHelper.prepareDesktopJsonBuilder(loc, NewPipe.getPreferredContentCountry())).done()
        return YoutubeParsingHelper.getJsonPostResponse(endpoint, JsonWriter.string(body).toByteArray(Charsets.UTF_8), loc)
    }

    /** Wie NewPipe die Tabs eines Kanals anfragt. */
    private val TAB_PARAMS = mapOf(
        ChannelTabs.VIDEOS to "EgZ2aWRlb3PyBgQKAjoA",
        ChannelTabs.SHORTS to "EgZzaG9ydHPyBgUKA5oBAA%3D%3D",
        ChannelTabs.LIVESTREAMS to "EgdzdHJlYW1z8gYECgJ6AA%3D%3D",
    )

    /** Ob YouTube für diesen Kanal-Tab eine Sortierung anbietet (Videos, Shorts, Live). */
    fun sortable(tabKey: String): Boolean = tabKey in TAB_PARAMS

    /**
     * Kopfzeile (@Name, Zahl der Videos) und Sortier-Chips eines Kanal-Tabs ("Neueste", "Beliebt", "Älteste") –
     * eine Anfrage. Tabs ohne Sortierung (Playlists …) liefern nur die Kopfzeile.
     */
    suspend fun channelExtras(channelUrl: String, tabKey: String?): Pair<ChannelMeta, List<ChannelSort>> = io {
        // "@name" → Kanal-ID (browse kennt nur UC…)
        val id = org.schabi.newpipe.extractor.services.youtube.YoutubeChannelHelper
            .resolveChannelId(service.channelLHFactory.fromUrl(resolveChannelUrl(channelUrl)).id)
        val json = innertube("browse") { b ->
            b.value("browseId", id).also { if (tabKey != null) TAB_PARAMS[tabKey]?.let { p -> it.value("params", p) } }
        }
        ChannelParse.meta(json) to (if (tabKey in TAB_PARAMS) ChannelParse.sorts(json) else emptyList())
    }

    /** Ein Kanal-Tab in der Sortierung eines Chips (aus [channelExtras]). */
    suspend fun channelTabSorted(tab: ChannelTab, ref: ChannelRef, token: String): Paged<ListEntry> = io {
        // Dieselbe Sprache wie NewPipes Tab-Seiten – sonst liest es "23 Mio. Aufrufe" als 23
        val ex = service.getChannelTabExtractor(tab.handler)
        val body = JsonWriter.string(
            YoutubeParsingHelper.prepareDesktopJsonBuilder(ex.extractorLocalization, ex.extractorContentCountry)
                .value("continuation", token).done(),
        ).toByteArray(Charsets.UTF_8)
        // Wie NewPipes eigene Folgeseiten: Name und Adresse des Kanals für die Videos darin
        val ids = listOf(ref.name, ref.url, if (ref.verified) "VERIFIED" else "UNVERIFIED")
        val first = Page("https://www.youtube.com/youtubei/v1/browse?prettyPrint=false", null, ids, null, body)
        val fetch = { page: Page ->
            Http.reloadAsAppend.set(true)
            try {
                ChannelTabInfo.getMoreItems(service, tab.handler, page)
            } finally {
                Http.reloadAsAppend.remove()
            }
        }
        val p = fetch(first)
        paged(p.items, p.nextPage, { it.toEntry() }, fetch)
    }

    /** Echte Kanal-Adressen (Kanal-ID, @Name, /c/, /user/) – im Gegensatz zu Video-Adressen. */
    private val CHANNEL_URL = Regex("youtube\\.com/(channel/UC|@|c/|user/)")

    /** Gemerkte Tabs der Kanäle (Kanal|Tab → Handler): ein Tab braucht dann keine Kanalseite mehr vorab. */
    private val tabHandlers = ConcurrentHashMap<String, ListLinkHandler>()

    /**
     * Handler für einen Tab eines Kanals. Zuerst direkt aus der Kanal-ID gebaut (keine zusätzliche Anfrage);
     * nur wenn das nicht geht, über die Kanalseite (und die Tabs gemerkt).
     */
    private fun channelTabHandler(url: String, tab: String): ListLinkHandler? {
        val channelUrl = resolveChannelUrl(url)
        val key = "$channelUrl|$tab"
        tabHandlers[key]?.let { return it }
        runCatching {
            val id = service.channelLHFactory.fromUrl(channelUrl).id
            service.channelTabLHFactory.fromQuery(id, listOf(tab), "")
        }.getOrNull()?.let { return it.also { h -> tabHandlers[key] = h } }
        val info = ChannelInfo.getInfo(service, channelUrl)
        info.tabs.forEach { h -> h.contentFilters.firstOrNull()?.let { tabHandlers["$channelUrl|$it"] = h } }
        return tabHandlers[key]
    }

    /** Die Shorts eines Kanals (für den Shorts-Tab) – eine Anfrage statt zwei (Kanalseite + Tab). */
    suspend fun channelShorts(channelUrl: String): List<VideoItem> = io {
        val handler = channelTabHandler(channelUrl, ChannelTabs.SHORTS) ?: return@io emptyList()
        ChannelTabInfo.getInfo(service, handler).relatedItems
            .mapNotNull { (it as? StreamInfoItem)?.toVideoItem()?.copy(isShort = true) }
    }

    /** Neueste Videos eines Kanals über den Videos-Tab – Ersatz, wenn die RSS-Feeds ausfallen. */
    suspend fun channelVideos(channelUrl: String): List<VideoItem> = io {
        val handler = channelTabHandler(channelUrl, ChannelTabs.VIDEOS) ?: return@io emptyList()
        ChannelTabInfo.getInfo(service, handler).relatedItems
            .mapNotNull { (it as? StreamInfoItem)?.toVideoItem() }
    }

    suspend fun channelAvatar(url: String): String? = io {
        ChannelInfo.getInfo(service, resolveChannelUrl(url)).avatars.bestUrl(400)
    }

    /** Neueste Videos eines Kanals über den RSS-Feed – schnell, ideal für den Abo-Feed. */
    suspend fun feed(channelUrl: String): List<VideoItem> = io {
        FeedInfo.getInfo(service, channelUrl).relatedItems.mapNotNull { it.toVideoItem() }
    }

    // ---------------------------------------------------------------- Kommentare

    private fun CommentsInfoItem.toComment(): Comment = Comment(
        id = commentId ?: url.orEmpty(),
        author = uploaderName.orEmpty(),
        authorUrl = uploaderUrl,
        avatar = uploaderAvatars.bestUrl(160),
        text = commentText ?: Description.EMPTY_DESCRIPTION,
        likes = likeCount,
        date = commentDate(runCatching { uploadDate?.instant?.toEpochMilli() }.getOrNull(), textualUploadDate),
        replyCount = replyCount,
        replies = replies,
        pinned = isPinned,
        hearted = isHeartedByUploader,
        byChannelOwner = isChannelOwner,
    )

    /** "vor 7 Jahren (bearbeitet)" – NewPipe fragt auf Englisch, da stünde sonst "7 years ago (edited)". */
    internal fun commentDate(at: Long?, text: String?): String {
        val date = Fmt.ago(at, text)
        return if (date != text && text.orEmpty().contains("(edited)")) "$date (bearbeitet)" else date
    }

    suspend fun comments(videoUrl: String): CommentsResult = io {
        val info = CommentsInfo.getInfo(service, videoUrl)
        val url = info.url
        CommentsResult(
            count = info.commentsCount,
            disabled = info.isCommentsDisabled,
            page = paged(info.relatedItems, info.nextPage, { it.toComment() }) { page ->
                CommentsInfo.getMoreItems(service, url, page)
            },
        )
    }

    /**
     * Kommentare "Neueste zuerst" (null, wenn YouTube kein Sortiermenü schickt). Die Anzahl kennt schon die
     * erste Abfrage, darum nur die Liste.
     */
    suspend fun newestComments(videoUrl: String): Paged<Comment>? = io {
        val id = videoIdOf(videoUrl) ?: return@io null
        val watch = innertube("next") { it.value("videoId", id).value("contentCheckOk", true).value("racyCheckOk", true) }
        val initial = CommentSort.initialToken(watch) ?: return@io null
        val first = innertube("next") { it.value("continuation", initial) }
        val newest = CommentSort.newestToken(first) ?: return@io null
        val url = "https://www.youtube.com/watch?v=$id"
        val fetch = { page: Page -> CommentsInfo.getMoreItems(service, url, page) }
        val p = fetch(Page(url, newest))
        paged(p.items, p.nextPage, { it.toComment() }, fetch)
    }

    suspend fun replies(videoUrl: String, page: Page): Paged<Comment> = io {
        val p = CommentsInfo.getMoreItems(service, videoUrl, page)
        paged(p.items, p.nextPage, { it.toComment() }) { next ->
            CommentsInfo.getMoreItems(service, videoUrl, next)
        }
    }

    // ---------------------------------------------------------------- Playlist

    suspend fun playlist(url: String): PlaylistPage = io {
        val extractor = service.getPlaylistExtractor(url)
        extractor.fetchPage()
        val info = try {
            PlaylistInfo.getInfo(extractor)
        } catch (e: ParsingException) {
            // Gelöscht, privat …: so melden
            if (e is ContentNotAvailableException) throw e
            // Sonst meist der Name: Im neuen Playlist-Layout von YouTube (das nur manche Playlists bekommen) findet
            // NewPipe ihn nicht und bricht ab – obwohl die Videos da sind
            Log.w("YouTubeRepo", "Playlist-Infos unvollständig ($url), lade ohne", e)
            return@io playlistWithoutInfo(extractor, url)
        }
        val ref = PlaylistRef(
            url = info.url,
            name = info.name.orEmpty(),
            thumbnail = info.thumbnails.bestUrl(),
            // Im neuen Layout steht "by Lofi Girl" da
            uploader = info.uploaderName?.removePrefix("by "),
            count = info.streamCount,
        )
        PlaylistPage(
            ref = ref,
            uploaderAvatar = info.uploaderAvatars.bestUrl(160),
            videos = paged(info.relatedItems, info.nextPage, { it.toVideoItem() }) { page ->
                PlaylistInfo.getMoreItems(service, url, page)
            },
        )
    }

    /** Playlist direkt aus dem Extractor, jedes Feld für sich (Name notfalls über eine eigene Abfrage). */
    private fun playlistWithoutInfo(extractor: PlaylistExtractor, url: String): PlaylistPage {
        val name = runCatching { extractor.name }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: playlistTitle(extractor.id)
            ?: "Playlist"
        val first = extractor.initialPage
        val ref = PlaylistRef(
            url = runCatching { extractor.url }.getOrNull() ?: url,
            name = name,
            thumbnail = runCatching { extractor.thumbnails.bestUrl() }.getOrNull(),
            uploader = runCatching { extractor.uploaderName }.getOrNull()?.removePrefix("by ")?.takeIf { it.isNotBlank() },
            count = runCatching { extractor.streamCount }.getOrDefault(-1L),
        )
        return PlaylistPage(
            ref = ref,
            uploaderAvatar = runCatching { extractor.uploaderAvatars.bestUrl(160) }.getOrNull(),
            videos = paged(first.items, first.nextPage, { it.toVideoItem() }) { page ->
                PlaylistInfo.getMoreItems(service, url, page)
            },
        )
    }

    /** Titel einer Playlist aus YouTubes Seitendaten – altes und neues Layout. */
    private fun playlistTitle(id: String): String? = runCatching {
        val json = innertube("browse") { it.value("browseId", "VL$id") }
        val header = json.getObject("header")
        listOf(
            YoutubeParsingHelper.getTextFromObject(header.getObject("playlistHeaderRenderer").getObject("title")),
            header.getObject("pageHeaderRenderer").getString("pageTitle"),
            json.getObject("metadata").getObject("playlistMetadataRenderer").getString("title"),
            json.getObject("microformat").getObject("microformatDataRenderer").getString("title"),
        ).firstOrNull { !it.isNullOrBlank() }
    }.getOrNull()

    // ---------------------------------------------------------------- Abos importieren

    /**
     * Liest Abos aus Google Takeout (ZIP oder subscriptions.csv) oder einem
     * NewPipe-/GX-Tube-Export (JSON).
     */
    suspend fun importSubscriptions(input: InputStream, fileName: String?): List<Subscription> = io {
        val bytes = input.readBytes()
        val head = String(bytes, 0, minOf(bytes.size, 64)).trimStart()
        val name = fileName.orEmpty().lowercase()
        when {
            head.startsWith("{") -> parseNewPipeJson(String(bytes))
            bytes.size > 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() ->
                fromExtractor(bytes, "zip")
            name.endsWith(".json") || head.startsWith("[") -> fromExtractor(bytes, "json")
            else -> fromExtractor(bytes, "csv")
        }
    }

    private fun fromExtractor(bytes: ByteArray, type: String): List<Subscription> =
        service.subscriptionExtractor.fromInputStream(ByteArrayInputStream(bytes), type)
            .map { Subscription(url = it.url(), name = it.name()) }

    private fun parseNewPipeJson(text: String): List<Subscription> {
        val root = Library.json.parseToJsonElement(text).jsonObject
        return root["subscriptions"]?.jsonArray.orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val url = o["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            if (!url.contains("youtube.com")) return@mapNotNull null
            Subscription(url = url, name = o["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
        }
    }

    /** Export im NewPipe-Format – lässt sich auch in NewPipe importieren. */
    fun exportSubscriptionsJson(subs: List<Subscription>): String {
        val items = subs.joinToString(",\n") { s ->
            "    {\"service_id\": 0, \"url\": ${quote(s.url)}, \"name\": ${quote(s.name)}}"
        }
        return "{\n  \"app_version\": \"0.28.0\",\n  \"app_version_int\": 1006,\n  \"subscriptions\": [\n$items\n  ]\n}\n"
    }

    private fun quote(s: String) = buildString {
        append('"')
        s.forEach { c ->
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    // ---------------------------------------------------------------- Fehlertexte

    /**
     * Meldung bei der Bot-Sperre, wenn auch der Ausweich-Client ([PlayerFallback]) nicht durchkam und kein Konto
     * angemeldet ist. Der Player zeigt dazu „Mit Google anmelden“ – mit Konto fragt GX Tube dann als TV-App.
     */
    const val BOT_BLOCK_TEXT =
        "YouTube blockiert gerade anonyme Zugriffe von deinem Netz. Mit Google anmelden hilft meist – " +
            "sonst später erneut versuchen oder WLAN/Mobilfunk wechseln."

    /** Dasselbe, wenn auch der Weg über das angemeldete Konto nicht geklappt hat. */
    const val BOT_BLOCK_SIGNED_IN_TEXT =
        "YouTube blockiert gerade Zugriffe von deinem Netz, und auch der Weg über dein Konto hat nicht geklappt. " +
            "Später erneut versuchen oder WLAN/Mobilfunk wechseln."

    private fun botBlockText() = if (Account.loggedIn) BOT_BLOCK_SIGNED_IN_TEXT else BOT_BLOCK_TEXT

    /** Liegt es am Video selbst (gelöscht, privat, gesperrt, noch nicht gestartet) – und nicht an Netz oder Bot-Sperre? */
    fun isUnavailable(t: Throwable): Boolean = t is ContentNotAvailableException && t !is SignInConfirmNotBotException &&
        !(t.message.orEmpty().contains("LOGIN_REQUIRED") && t.message.orEmpty().contains("bot", ignoreCase = true))

    fun errorText(t: Throwable): String = when (t) {
        is ReCaptchaException -> "YouTube möchte eine Bestätigung (zu viele Anfragen). Bitte später erneut versuchen."
        is SignInConfirmNotBotException -> botBlockText()
        is AgeRestrictedContentException -> "Altersbeschränktes Video – ohne Anmeldung nicht abspielbar."
        is GeographicRestrictionException -> "Dieses Video ist in deinem Land nicht verfügbar."
        is YoutubeMusicPremiumContentException -> "Nur mit YouTube Music Premium verfügbar."
        is PaidContentException -> "Dieses Video ist kostenpflichtig oder nur für Kanalmitglieder."
        is PrivateContentException -> "Dieses Video ist privat."
        is ContentNotAvailableException -> when {
            // Dieselbe Bot-Sperre, nur mit übersetztem Grund ("… dass du kein Bot bist") – NewPipe erkennt nur Englisch
            t.message.orEmpty().let { it.contains("LOGIN_REQUIRED") && it.contains("bot", ignoreCase = true) } ->
                botBlockText()
            t.message.orEmpty().contains("playlist", ignoreCase = true) ->
                "Playlist nicht verfügbar – sie ist privat, gelöscht oder nur mit Anmeldung sichtbar."
            // Kommt erst noch – oder ist vorbei und es gibt keine Aufzeichnung
            t.message.orEmpty().contains("LIVE_STREAM_OFFLINE") ->
                if (t.message.orEmpty().contains("recording", ignoreCase = true)) "Die Aufzeichnung dieses Livestreams ist nicht verfügbar."
                else "Noch nicht gestartet: Der Livestream oder die Premiere beginnt erst noch."
            else -> "Video nicht verfügbar." + (t.message?.let { "\n$it" } ?: "")
        }
        is StreamInfo.StreamExtractException, is StreamResolver.NoPlayableStreamsException ->
            "YouTube hat für dieses Video gerade keine abspielbaren Streams geschickt. Bitte erneut versuchen."
        // Eigene Meldungen vor der allgemeinen: beide sind auch eine IOException
        is TwitchException, is AccountException -> t.message.orEmpty()
        is IOException -> "Keine Verbindung zu YouTube. Bitte Internet prüfen."
        else -> t.cause?.takeIf { it !== t }?.let { errorText(it) }
            ?: ("Fehler: " + (t.message ?: t.javaClass.simpleName))
    }
}
