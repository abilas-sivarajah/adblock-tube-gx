package de.abilas.gxtube

import de.abilas.gxtube.data.Http
import de.abilas.gxtube.data.Kiosk
import de.abilas.gxtube.data.ListEntry
import de.abilas.gxtube.data.NewPipeDownloader
import de.abilas.gxtube.data.OriginalTitles
import de.abilas.gxtube.data.PlayerFallback
import de.abilas.gxtube.data.SearchFilter
import de.abilas.gxtube.data.YouTubeRepo
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper

/**
 * Prüft gegen das echte YouTube, ob Startseite, Suche und Video-Streams funktionieren.
 * Läuft nur mit GXTUBE_ONLINE_TESTS=1 (im GitHub-Build als eigener Schritt).
 * Gibt aus, was geht – schlägt nicht wegen einzelner YouTube-Sperren fehl.
 */
class OnlineSmokeTest {

    @Before
    fun setUp() {
        assumeTrue(System.getenv("GXTUBE_ONLINE_TESTS") == "1")
        NewPipe.init(NewPipeDownloader.instance, Localization("de", "DE"), ContentCountry("DE"))
        // Wie in der App (GxTubeApp.applyRegion): ohne liefert YouTube in der EU keine Mixe
        YoutubeParsingHelper.setConsentAccepted(true)
    }

    private fun report(name: String, block: () -> String) {
        val result = runCatching(block)
        println("[$name] " + result.getOrElse { "FEHLER: ${it.javaClass.simpleName}: ${it.message}" })
    }

    @Test
    fun youtubeIsReachable() = runBlocking {
        Kiosk.entries.forEach { k ->
            report("Kiosk ${k.label}") {
                val page = runBlocking { YouTubeRepo.category(k) }
                check(page.items.isNotEmpty()) { "Bereich ${k.label} ist leer" }
                "${page.items.size} Videos: ${page.items.take(5).map { it.title }}"
            }
        }
        var firstVideoUrl: String? = null
        report("Suche") {
            val (_, page) = runBlocking { YouTubeRepo.search("nasa", SearchFilter.ALL) }
            val videos = page.items.filterIsInstance<ListEntry.Video>()
            firstVideoUrl = videos.firstOrNull()?.video?.url
            "${page.items.size} Treffer, davon ${videos.size} Videos, weitere Seite: ${page.loadMore != null}"
        }
        report("Vorschläge") { runBlocking { YouTubeRepo.suggestions("minecr") }.take(5).joinToString() }

        val url = firstVideoUrl ?: "https://www.youtube.com/watch?v=jNQXAC9IVRw"
        report("Video $url") {
            val info = runBlocking { YouTubeRepo.stream(url) }
            val vo = info.videoOnlyStreams
            val au = info.audioStreams
            val stream = vo.firstOrNull { it.height in 1..720 } ?: info.videoStreams.firstOrNull()
            val status = stream?.let { s ->
                val ua = if (YoutubeParsingHelper.isVisionOsStreamingUrl(s.content)) {
                    YoutubeParsingHelper.getVisionOsUserAgent(null)
                } else Http.USER_AGENT
                val req = okhttp3.Request.Builder()
                    .url(s.content + "&range=0-99999")
                    .header("User-Agent", ua)
                    .build()
                Http.client.newCall(req).execute().use { r -> "HTTP ${r.code}, ${r.body.bytes().size} Bytes" }
            }
            "\"${info.name}\": ${info.videoStreams.size} kombiniert, ${vo.size} nur Video " +
                "(${vo.map { it.resolution }.distinct().joinToString()}), ${au.size} Audio, " +
                "ähnliche: ${info.relatedItems.size}, Stream-Abruf: $status"
        }
        report("Kommentare") {
            val c = runBlocking { YouTubeRepo.comments(url) }
            "${c.page.items.size} geladen, insgesamt ${c.count}, deaktiviert: ${c.disabled}"
        }
        report("Kanal") {
            val ch = runBlocking { YouTubeRepo.channel("https://www.youtube.com/channel/UCLA_DiR1FfKNvjuUpBHmylQ") }
            val tab = ch.tabs.firstOrNull()
            val n = tab?.let { runBlocking { YouTubeRepo.channelTab(it) }.items.size }
            "${ch.ref.name}, ${ch.ref.subscriberCount} Abos, Tabs ${ch.tabs.map { it.label }}, erster Tab $n Einträge"
        }
        report("RSS-Feed") {
            val f = runBlocking { YouTubeRepo.feed("https://www.youtube.com/channel/UCLA_DiR1FfKNvjuUpBHmylQ") }
            "${f.size} Videos, neuestes: ${f.firstOrNull()?.title}"
        }
        // Ersatz ohne RSS und Shorts: Tab direkt aus der Kanal-ID (ohne Kanalseite vorab)
        report("Kanal-Videos (Ersatz für RSS)") {
            val v = runBlocking { YouTubeRepo.channelVideos("https://www.youtube.com/channel/UCLA_DiR1FfKNvjuUpBHmylQ") }
            "${v.size} Videos, neuestes: ${v.firstOrNull()?.title}"
        }
        // Live-Streams: YouTube verlinkt das Profilbild auf den Stream – Kanal muss trotzdem aufgehen
        report("Kanal eines Live-Streams") {
            val live = runBlocking { YouTubeRepo.kiosk(Kiosk.LIVE) }.items.firstOrNull { it.isLive }
                ?: return@report "kein Live-Stream gefunden"
            val ch = runBlocking { YouTubeRepo.channel(live.channelUrl ?: live.url) }
            "Video-Link als Kanal: ${live.channelUrl?.contains("watch")}, Kanal: ${ch.ref.name} (${ch.ref.url})"
        }
        report("Kanal aus Video-Link (Live-Profilbild)") {
            val ch = runBlocking { YouTubeRepo.channel("https://www.youtube.com/watch?v=mpSLrM1SwME&pp=uAQw0gcJCWQBLa19xc3H") }
            "${ch.ref.name} (${ch.ref.url}), Tabs ${ch.tabs.map { it.label }}"
        }
        report("Kanal-Shorts") {
            val v = runBlocking { YouTubeRepo.channelShorts("https://www.youtube.com/channel/UCLA_DiR1FfKNvjuUpBHmylQ") }
            "${v.size} Shorts"
        }
    }

    /** Ausweg bei der Bot-Sperre: tut so, als sperre YouTube den visionOS-Client, und lädt das Video über IOS_PRODUCER. */
    @Test
    fun botBlockFallback() = runBlocking {
        val url = "https://www.youtube.com/watch?v=jNQXAC9IVRw"
        PlayerFallback.simulateBlock = true
        try {
            report("Video über Ausweich-Client (Bot-Sperre simuliert)") {
                val info = runBlocking { YouTubeRepo.stream(url) }
                val streams = info.videoOnlyStreams + info.audioStreams + info.videoStreams
                val fallback = streams.count { PlayerFallback.userAgentFor(it.content) != null }
                val s = info.videoOnlyStreams.firstOrNull() ?: info.audioStreams.firstOrNull()
                val status = s?.let { st ->
                    val req = okhttp3.Request.Builder()
                        .url(st.content + "&range=0-99999")
                        .header("User-Agent", PlayerFallback.userAgentFor(st.content) ?: Http.USER_AGENT)
                        .build()
                    Http.client.newCall(req).execute().use { r -> "HTTP ${r.code}, ${r.body.bytes().size} Bytes" }
                }
                "\"${info.name}\": ${streams.size} Streams, davon $fallback vom Ausweich-Client, HLS: ${!info.hlsUrl.isNullOrEmpty()}, Stream-Abruf: $status"
            }
        } finally {
            PlayerFallback.simulateBlock = false
        }
    }

    /** Kapitel, Untertitel (WebVTT abrufbar?) und Vorschaubilder eines Videos mit allem. */
    @Test
    fun chaptersCaptionsPreviews() = runBlocking {
        val url = "https://www.youtube.com/watch?v=ZAzWPE9CItg"
        val info = YouTubeRepo.stream(url)
        report("Kapitel") { "${info.streamSegments.size}: ${info.streamSegments.take(3).joinToString { "${it.startTimeSeconds}s ${it.title}" }}" }
        report("Untertitel") {
            val tracks = de.abilas.gxtube.player.StreamResolver.captionTracks(info)
            val first = tracks.firstOrNull()
            val body = first?.let { t ->
                Http.client.newCall(okhttp3.Request.Builder().url(t.url).header("User-Agent", Http.USER_AGENT).build()).execute().use { r -> "HTTP ${r.code}, ${r.body.string().take(30).replace('\n', ' ')}" }
            }
            "${tracks.size} Spuren (${tracks.joinToString { it.label }}), erste: $body; roh: ${info.subtitles.size} (${info.subtitles.take(6).joinToString { "${it.format}/${it.languageTag}/${it.isAutoGenerated}/${it.isUrl}" }})"
        }
        report("Vorschaubilder") {
            val f = de.abilas.gxtube.ui.watch.bestFrameset(info.previewFrames)
            val b = f?.getFrameBoundsAt(600_000)
            "${info.previewFrames.size} Raster, gewählt ${f?.frameWidth}x${f?.frameHeight}, bei 10:00 Blatt ${b?.get(0)} (${b?.drop(1)})"
        }
        report("SponsorBlock") {
            val sb = runBlocking { de.abilas.gxtube.data.SponsorBlock.info("vDmjw-c_R2k", setOf("sponsor", "selfpromo")) }
            "${sb.segments.size} Abschnitte, Highlight ${sb.highlightMs}, ganzes Video: ${sb.fullLabel}"
        }
    }

    @Test
    fun channelSortAndHandle() = runBlocking {
        val url = "https://www.youtube.com/@LinusTechTips"
        report("Kanal") {
            val page = runBlocking { YouTubeRepo.channel(url) }
            val tab = page.tabs.first { it.key == "videos" }
            val info = org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo.getInfo(YouTubeRepo.service, tab.handler)
            val (meta, sorts) = runBlocking { YouTubeRepo.channelExtras(url, "videos") }
            val sorted = sorts.getOrNull(1)?.let { s -> runBlocking { YouTubeRepo.channelTabSorted(tab, page.ref, s.token) } }
            val first = sorted?.items?.firstOrNull() as? de.abilas.gxtube.data.ListEntry.Video
            val plain = info.relatedItems.take(3).joinToString { (it as? org.schabi.newpipe.extractor.stream.StreamInfoItem)?.let { s -> "${s.viewCount}/${s.textualUploadDate}" }.orEmpty() }
            "unsortiert Aufrufe [$plain]; Folgeseite-IDs ${info.nextPage?.ids}; Kopf $meta; Chips ${sorts.map { it.label + (if (it.selected) "*" else "") }}; " +
                "nach '${sorts.getOrNull(1)?.label}': ${sorted?.items?.size} Einträge, erstes ${first?.video?.title} (${first?.video?.viewCount} Aufrufe, Kanal ${first?.video?.channelName}), weitere: ${sorted?.loadMore != null}"
        }
        report("Kanal-Shorts sortiert") {
            val page = runBlocking { YouTubeRepo.channel(url) }
            val tab = page.tabs.first { it.key == "shorts" }
            val (_, sorts) = runBlocking { YouTubeRepo.channelExtras(page.ref.url, "shorts") }
            val sorted = sorts.getOrNull(1)?.let { s -> runBlocking { YouTubeRepo.channelTabSorted(tab, page.ref, s.token) } }
            val first = sorted?.items?.firstOrNull() as? de.abilas.gxtube.data.ListEntry.Video
            "Chips ${sorts.map { it.label + (if (it.selected) "*" else "") }}; nach '${sorts.getOrNull(1)?.label}': ${sorted?.items?.size} Einträge, " +
                "erstes ${first?.video?.title} (${first?.video?.viewCount} Aufrufe), weitere: ${sorted?.loadMore != null}"
        }
    }

    /** Playlists eines Kanals und ein Mix ("Mix – …") – Mixe brauchen in der EU das Cookie-Einverständnis. */
    @Test
    fun playlistsAndMixes() = runBlocking {
        val channel = "https://www.youtube.com/channel/UCLA_DiR1FfKNvjuUpBHmylQ"
        report("Kanal-Playlist") {
            val page = runBlocking { YouTubeRepo.channel(channel) }
            val tab = page.tabs.first { it.key == "playlists" }
            val pl = runBlocking { YouTubeRepo.channelTab(tab) }.items.filterIsInstance<ListEntry.Playlist>().firstOrNull()
                ?: return@report "keine Playlist im Tab"
            val p = runBlocking { YouTubeRepo.playlist(pl.playlist.url) }
            "\"${p.ref.name}\" (${pl.playlist.url}): ${p.videos.items.size} Videos, ${p.ref.count} laut YouTube, weitere: ${p.videos.loadMore != null}"
        }
        // Mix zu einem Musikvideo (zu Dokus wie denen der NASA legt YouTube oft keinen Mix an)
        report("Mix") {
            val p = runBlocking { YouTubeRepo.playlist("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=RDdQw4w9WgXcQ") }
            "\"${p.ref.name}\": ${p.videos.items.size} Videos, weitere: ${p.videos.loadMore != null}"
        }
    }

    /** Suche nach Kanälen, die ihre Titel übersetzen lassen: Wie viele kommen übersetzt, und was ist das Original? */
    @Test
    fun originalTitles() = runBlocking {
        listOf("Marcant", "Julien Bam", "MrBeast").forEach { q ->
            report("Originaltitel $q") {
                val videos = runBlocking { YouTubeRepo.search(q, SearchFilter.VIDEOS) }.second.items
                    .mapNotNull { (it as? ListEntry.Video)?.video }
                val titles = runBlocking { videos.map { async { it to OriginalTitles.of(it.id) } }.awaitAll() }
                val translated = titles.filter { (v, t) -> t != null && t != v.title }
                "${videos.size} Videos, ohne Auskunft ${titles.count { it.second == null }}, übersetzt ${translated.size}: " +
                    translated.take(4).joinToString(" | ") { (v, t) -> "${v.title} → $t" }
            }
        }
    }

    @Test
    fun commentsNewestFirst() = runBlocking {
        val url = "https://www.youtube.com/watch?v=jNQXAC9IVRw"
        report("Kommentare Top") {
            val r = runBlocking { YouTubeRepo.comments(url) }
            "${r.count} gesamt, erste: ${r.page.items.take(3).joinToString { it.date }}"
        }
        report("Kommentare Neueste") {
            val page = runBlocking { YouTubeRepo.newestComments(url) }
            if (page == null) "kein Sortiermenü" else "${page.items.size} geladen, erste: ${page.items.take(5).joinToString { it.date }}, weitere: ${page.loadMore != null}"
        }
    }

    @Test
    fun twitchStreamExtras() = runBlocking {
        val home = runBlocking { de.abilas.gxtube.twitch.TwitchApi.home("de") }
        report("Twitch-Tags") { home.streams.take(4).joinToString(" | ") { "${it.channelName}: ${it.tags}" } }
        report("Twitch-Zeitpläne") {
            listOf("gronkh", "handofblood", "trymacs", "papaplatte", "stegi", "shroud", "pokimane", "tarik", "lirik", "summit1g")
                .joinToString { l -> l + "=" + runCatching { runBlocking { de.abilas.gxtube.twitch.TwitchApi.about(l) }.schedule.size }.getOrElse { "?" } }
        }
        val login = home.streams.firstOrNull()?.twitchLogin ?: "zdf"
        report("Twitch-Über $login") {
            val a = runBlocking { de.abilas.gxtube.twitch.TwitchApi.about(login) }
            "Panels ${a.panels.size} (${a.panels.take(3).joinToString { it.title }}), zuletzt live ${a.lastLive?.title?.take(30)}, Termine ${a.schedule.size}"
        }
        de.abilas.gxtube.twitch.TwitchVideoType.entries.forEach { t ->
            report("Twitch-Videos ${t.label}") {
                val p = runBlocking { de.abilas.gxtube.twitch.TwitchApi.channelVideos("montanablack88", t) }
                "${p.items.size}, weitere: ${p.next != null}, erstes: ${p.items.firstOrNull()?.title?.take(40)}"
            }
        }
    }

    @Test
    fun twitchChannelEvents() = runBlocking {
        val streams = runBlocking { de.abilas.gxtube.twitch.TwitchApi.home("de") }.streams.take(8)
        for (s in streams) {
            val login = s.twitchLogin ?: continue
            report("Twitch-Ereignisse $login") {
                val (pred, pin) = runBlocking { de.abilas.gxtube.twitch.TwitchEvents.current(null, login) }
                "Vorhersage: ${pred?.let { "${it.title} (${it.status}, ${it.outcomes.joinToString { o -> "${o.title} ${o.points}" }})" }}, angepinnt: ${pin?.let { "${it.sender}: ${it.text.take(40)}" }}"
            }
        }
        // Auch über die Kanal-ID (wenn der Login fehlt)
        report("Twitch-Ereignisse per ID") {
            val id = runBlocking { de.abilas.gxtube.twitch.TwitchApi.users(listOf("montanablack88")) }.first().userId
            val r = runBlocking { de.abilas.gxtube.twitch.TwitchEvents.current(id, null) }
            "ID $id → Vorhersage ${r.first?.title}, angepinnt ${r.second?.text?.take(30)}"
        }
    }
}
