package de.abilas.gxtube.player

import android.content.Context
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.DefaultDashChunkSource
import androidx.media3.exoplayer.dash.manifest.AdaptationSet
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.dash.manifest.Period
import androidx.media3.exoplayer.dash.manifest.Representation
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import de.abilas.gxtube.data.Http
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeOtfDashManifestCreator
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubePostLiveStreamDvrDashManifestCreator
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeProgressiveDashManifestCreator
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.SubtitlesStream
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale

/**
 * Macht aus den Streams von NewPipe Extractor eine abspielbare Quelle für ExoPlayer.
 * Höhere Qualitäten gibt es bei YouTube nur als getrennte Video- und Audiospur –
 * beide werden als DASH-Quelle erzeugt und zusammengeführt (wie in NewPipe).
 */
object StreamResolver {
    private const val TAG = "StreamResolver"

    data class VideoOption(val height: Int, val label: String)

    /** Untertitel eines Videos ([mimeType]: WebVTT, TTML oder SRT – so wie YouTube sie liefert). */
    data class CaptionTrack(val key: String, val lang: String, val label: String, val auto: Boolean, val url: String, val mimeType: String = MimeTypes.TEXT_VTT)

    /** Tonspur eines Videos mit mehreren (Original, Synchronfassungen, Audiodeskription). [id]: audioTrackId von YouTube. */
    data class AudioOption(val id: String, val label: String, val lang: String?, val original: Boolean)

    /** Unterstützte Formate der Untertitel, das beste zuerst. */
    private val captionFormats = linkedMapOf(
        MediaFormat.VTT to MimeTypes.TEXT_VTT,
        MediaFormat.TTML to MimeTypes.APPLICATION_TTML,
        MediaFormat.SRT to MimeTypes.APPLICATION_SUBRIP,
    )

    data class Resolved(
        val source: MediaSource,
        val height: Int,
        val width: Int,
        val options: List<VideoOption>,
        val isLive: Boolean,
        /** Mehrere Qualitäten in einem Manifest: ExoPlayer schaltet selbst hoch und runter */
        val adaptive: Boolean = false,
        /** Höhen, zwischen denen ohne Neuladen gewechselt werden kann (siehe [QualityTarget]) */
        val ladder: List<Int> = emptyList(),
        /** Tonspuren in der Quelle: audioTrackId ("" = die einzige) → Nummer ihres AdaptationSets */
        val audioSets: Map<String, Int> = emptyMap(),
        /**
         * Quelle ist das HLS-/DASH-Manifest von YouTube (Notlösung, siehe [manifestSource]): Qualitätsstufen und
         * Bildformat stehen erst fest, wenn ExoPlayer das Manifest gelesen hat.
         */
        val manifest: Boolean = false,
    )

    /** YouTube hat zu diesem Video nichts geliefert, was sich abspielen lässt. */
    class NoPlayableStreamsException(message: String) : IllegalStateException(message)

    /** Höchstens so viele Untertitel kommen in die Quelle (geladen wird ohnehin nur der gewählte). */
    private const val MAX_CAPTION_TRACKS = 60

    @Volatile private var cache: SimpleCache? = null

    private fun cache(context: Context): SimpleCache = cache ?: synchronized(this) {
        cache ?: SimpleCache(
            File(context.cacheDir, "exoplayer"),
            LeastRecentlyUsedCacheEvictor(256L * 1024 * 1024),
            StandaloneDatabaseProvider(context),
        ).also { cache = it }
    }

    private fun cached(context: Context, upstream: DataSource.Factory): DataSource.Factory =
        CacheDataSource.Factory()
            .setCache(cache(context))
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    private fun ytDash(context: Context) = cached(
        context,
        YoutubeHttpDataSource.Factory().setRangeParameterEnabled(true).setRnParameterEnabled(true),
    )

    private fun ytProgressive(context: Context) = cached(
        context,
        YoutubeHttpDataSource.Factory().setRangeParameterEnabled(false).setRnParameterEnabled(true),
    )

    private val liveDataSource: DataSource.Factory
        get() = DefaultHttpDataSource.Factory()
            .setUserAgent(Http.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)

    // ------------------------------------------------------------ Codecs

    private fun hasDecoder(mime: String, hardwareOnly: Boolean): Boolean = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            !info.isEncoder &&
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                (!hardwareOnly || (Build.VERSION.SDK_INT >= 29 && info.isHardwareAccelerated))
        }
    }.getOrDefault(false)

    private val vp9 by lazy { hasDecoder("video/x-vnd.on2.vp9", hardwareOnly = false) }
    /**
     * VP9 in Hardware? Über 1080p schafft ein Software-Decoder VP9 auf vielen Geräten nicht flüssig.
     * Vor Android 10 gibt es isHardwareAccelerated nicht – dann am Namen erkennen
     * (Software-Decoder heißen OMX.google.* bzw. c2.android.*).
     */
    private val vp9Hardware by lazy {
        runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                !info.isEncoder &&
                    info.supportedTypes.any { it.equals("video/x-vnd.on2.vp9", ignoreCase = true) } &&
                    if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
                    else !info.name.startsWith("OMX.google.", true) && !info.name.startsWith("c2.android.", true)
            }
        }.getOrDefault(false)
    }
    private val av1 by lazy { Build.VERSION.SDK_INT >= 29 && hasDecoder("video/av01", hardwareOnly = true) }

    /** 0 = H.264 (läuft überall), 1 = VP9, 2 = AV1 (nur mit Hardware-Decoder), null = nicht abspielbar */
    private fun codecRank(v: VideoStream): Int? {
        val c = v.codec.orEmpty().lowercase()
        return when {
            c.startsWith("avc") -> 0
            c.startsWith("vp9") || c.startsWith("vp09") ->
                if (vp9 && (vp9Hardware || heightOf(v) <= 1080)) 1 else null
            c.startsWith("av01") -> if (av1) 2 else null
            c.isEmpty() && v.format == MediaFormat.MPEG_4 -> 0
            c.isEmpty() && v.format == MediaFormat.WEBM ->
                if (vp9 && (vp9Hardware || heightOf(v) <= 1080)) 1 else null
            else -> null
        }
    }

    /**
     * Reihenfolge bei gleicher Auflösung und Bildrate: VP9 zuerst, wenn das Gerät es in Hardware dekodiert
     * (bessere Bildqualität bei gleicher Datenmenge, spart Akku) – sonst H.264. AV1 nur, wenn nichts anderes geht.
     */
    private fun codecPreference(v: VideoStream): Int = when (codecRank(v)) {
        0 -> if (vp9Hardware) 1 else 0
        1 -> if (vp9Hardware) 0 else 1
        2 -> 2
        else -> 9
    }

    private fun heightOf(v: VideoStream): Int =
        v.height.takeIf { it > 0 }
            ?: Regex("(\\d+)p").find(v.resolution.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            ?: 0

    private fun fpsOf(v: VideoStream): Int =
        v.fps.takeIf { it > 0 }
            ?: Regex("p(\\d+)").find(v.resolution.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            ?: 30

    /**
     * Spuren, aus denen sich eine Quelle bauen lässt. OTF-Spuren (manche Videos, v. a. frisch hochgeladene) und
     * Spuren beendeter Livestreams kommen als DASH mit isUrl = false – ihr Inhalt ist trotzdem die Adresse, aus der
     * NewPipes Manifest-Erzeuger das DASH-Manifest bauen (siehe [sourceFor]). Früher fielen sie hier heraus, und
     * solche Videos endeten mit "Keine abspielbaren Streams gefunden".
     */
    private fun usable(s: Stream) = when (s.deliveryMethod) {
        DeliveryMethod.PROGRESSIVE_HTTP, DeliveryMethod.HLS -> s.isUrl
        DeliveryMethod.DASH -> s.itagItem != null && !s.content.isNullOrEmpty()
        else -> false
    }

    // ------------------------------------------------------------ Auswahl

    fun options(info: StreamInfo): List<VideoOption> {
        val all = info.videoOnlyStreams.filter { usable(it) && codecRank(it) != null } +
            info.videoStreams.filter { usable(it) }
        return all.groupBy { heightOf(it) }
            .filterKeys { it > 0 }
            .map { (h, list) ->
                val hfr = list.any { fpsOf(it) > 30 }
                VideoOption(h, if (hfr) "${h}p60" else "${h}p")
            }
            .sortedByDescending { it.height }
    }

    /** Untertitel (je Sprache das beste Format; von Hand erstellte vor automatisch erzeugten). */
    fun captionTracks(info: StreamInfo): List<CaptionTrack> =
        info.subtitles
            .filter { it.isUrl && it.format in captionFormats && !it.content.isNullOrBlank() && !it.languageTag.isNullOrBlank() }
            .sortedBy { captionFormats.keys.indexOf(it.format) }
            .map { s: SubtitlesStream ->
                val name = s.displayLanguageName?.takeIf { it.isNotBlank() } ?: s.languageTag
                CaptionTrack(
                    key = "${s.languageTag}:${if (s.isAutoGenerated) "auto" else "manuell"}",
                    lang = s.languageTag,
                    label = if (s.isAutoGenerated) "$name (automatisch)" else name,
                    auto = s.isAutoGenerated,
                    url = s.content,
                    mimeType = captionFormats[s.format] ?: MimeTypes.TEXT_VTT,
                )
            }
            .distinctBy { it.key }
            .sortedBy { it.auto }

    /**
     * Tonspuren, wenn es mehrere gibt (sonst leer): das Original zuerst, dann Synchronfassungen und
     * Audiodeskription nach Namen. Namen auf Deutsch aus der Sprache ("Englisch (Original)"); gibt es eine Sprache
     * mehrfach (Chinesisch vereinfacht/traditionell), mit Zusatz – ohne Sprache der Name von YouTube.
     */
    fun audioTracks(info: StreamInfo): List<AudioOption> {
        val original = originalAudioId(info.audioStreams)
        return audioOptions(
            info.audioStreams.filter { usable(it) && !it.audioTrackId.isNullOrBlank() }.distinctBy { it.audioTrackId }.map {
                AudioTrackData(it.audioTrackId!!, it.audioLocale, it.audioTrackName, it.audioTrackId == original, it.audioTrackType == AudioTrackType.DESCRIPTIVE)
            },
        )
    }

    /** Dasselbe für Videos und Livestreams aus dem HLS-Manifest (siehe [HlsAudio]). */
    fun manifestAudioTracks(tracks: List<HlsAudio.Track>): List<AudioOption> = audioOptions(
        tracks.distinctBy { it.id }.map {
            val locale = Locale.forLanguageTag(it.id.substringBeforeLast('.')).takeIf { l -> l.language.isNotBlank() }
            AudioTrackData(it.id, locale, it.name, it.original, it.descriptive)
        },
    )

    /**
     * audioTrackId des Originals, wenn es mehrere Tonspuren gibt. YouTube kennzeichnet es meist; fehlt das, steht es im
     * Namen ("English original") oder in der Nummer hinter der Sprache (".4" = Original, ".3"/".10" = Synchronfassung).
     */
    internal fun originalAudioId(streams: List<AudioStream>): String? {
        val tracks = streams.filter { !it.audioTrackId.isNullOrBlank() }.distinctBy { it.audioTrackId }
        if (tracks.size < 2) return null
        return (
            tracks.firstOrNull { it.audioTrackType == AudioTrackType.ORIGINAL }
                ?: tracks.firstOrNull { it.audioTrackName.orEmpty().contains("original", true) }
                ?: tracks.firstOrNull { it.audioTrackId!!.endsWith(".4") }
                ?: tracks.singleOrNull { it.audioTrackType == null }
            )?.audioTrackId
    }

    private class AudioTrackData(val id: String, val locale: Locale?, val name: String?, val original: Boolean, val descriptive: Boolean)

    private fun audioOptions(tracks: List<AudioTrackData>): List<AudioOption> {
        if (tracks.size < 2) return emptyList()
        fun language(l: Locale?) = l?.getDisplayLanguage(Locale.GERMAN)?.takeIf { it.isNotBlank() && it != l.language }
            ?.replaceFirstChar { it.titlecase(Locale.GERMAN) }
        val counts = tracks.mapNotNull { language(it.locale) }.groupingBy { it }.eachCount()
        return tracks.map { s ->
            val locale = s.locale
            val lang = language(locale)
            val name = when {
                lang != null && (counts[lang] ?: 0) > 1 ->
                    locale!!.getDisplayName(Locale.GERMAN).replaceFirstChar { it.titlecase(Locale.GERMAN) }
                        .replace("(HANS)", "(vereinfacht)", ignoreCase = true)
                        .replace("(HANT)", "(traditionell)", ignoreCase = true)
                lang != null -> lang
                else -> s.name?.trim()?.takeIf { it.isNotEmpty() } ?: s.id
            }
            val label = when {
                s.original -> if (name.contains("original", true)) name else "$name (Original)"
                s.descriptive -> "$name (Audiodeskription)"
                else -> name
            }
            AudioOption(s.id, label, locale?.language?.takeIf { it.isNotBlank() }, s.original)
        }.sortedWith(compareByDescending<AudioOption> { it.original }.thenBy { it.label.lowercase(Locale.GERMAN) })
    }

    /** Ton der Spur [trackId] (null: das Original). */
    private fun pickAudio(info: StreamInfo, trackId: String? = null): AudioStream? {
        val usableAudio = info.audioStreams.filter { usable(it) }
        fun track(id: String?) = if (id != null) usableAudio.filter { it.audioTrackId == id } else emptyList()
        val chosen = track(trackId).ifEmpty { track(originalAudioId(usableAudio)) }
        return bestAudio(
            chosen.ifEmpty {
                usableAudio.filter { it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL }.ifEmpty { usableAudio }
            },
        )
    }

    /** Opus vor AAC, dann die höchste Bitrate. */
    private fun bestAudio(list: List<AudioStream>): AudioStream? = list.sortedWith(
        compareBy<AudioStream> { if (it.format == MediaFormat.WEBMA_OPUS || it.format == MediaFormat.WEBMA) 0 else 1 }
            .thenByDescending { maxOf(it.averageBitrate, it.bitrate) },
    ).firstOrNull()

    private fun pickVideoOnly(info: StreamInfo, maxHeight: Int): VideoStream? {
        val candidates = info.videoOnlyStreams.filter { usable(it) && codecRank(it) != null }
        if (candidates.isEmpty()) return null
        val fitting = candidates.filter { heightOf(it) <= maxHeight }.ifEmpty {
            val lowest = candidates.minOf { heightOf(it) }
            candidates.filter { heightOf(it) == lowest }
        }
        return fitting.sortedWith(
            compareByDescending<VideoStream> { heightOf(it) }
                .thenByDescending { fpsOf(it).coerceAtMost(60) }
                .thenBy { codecPreference(it) },
        ).firstOrNull()
    }

    private fun pickMuxed(info: StreamInfo, maxHeight: Int): VideoStream? {
        val muxed = info.videoStreams.filter { usable(it) }
        if (muxed.isEmpty()) return null
        return muxed.filter { heightOf(it) <= maxHeight }.maxByOrNull { heightOf(it) }
            ?: muxed.minByOrNull { heightOf(it) }
    }

    // ------------------------------------------------------------ Quellen bauen

    /**
     * Quelle für ExoPlayer. [adaptive]: alle Qualitäten eines Codecs in einem Manifest (ExoPlayer wählt nach
     * Leitung, höchstens [maxHeight], oder fest – siehe [QualityTarget]) und alle Tonspuren; sonst genau eine
     * Qualität bis [maxHeight] mit der Tonspur [audioTrack]. [captions]: alle Untertitel als zusätzliche Spuren
     * (geladen wird nur die gewählte). [forceManifest]: gleich das HLS-Manifest von YouTube nehmen (wenn YouTube die
     * einzelnen Spuren ablehnt, siehe PlayerController.handleError).
     */
    fun resolve(
        context: Context,
        info: StreamInfo,
        maxHeight: Int,
        item: MediaItem,
        adaptive: Boolean = false,
        captions: List<CaptionTrack> = emptyList(),
        audioTrack: String? = null,
        forceManifest: Boolean = false,
    ): Resolved {
        val r = if (forceManifest) {
            manifestSource(info, item) ?: resolveMain(context, info, maxHeight, item, adaptive, audioTrack)
        } else resolveMain(context, info, maxHeight, item, adaptive, audioTrack)
        if (captions.isEmpty() || r.isLive) return r
        val durationUs = if (info.duration > 0) info.duration * 1_000_000L else C.TIME_UNSET
        val subs = captions.take(MAX_CAPTION_TRACKS).map { subtitleSource(it, durationUs) }
        return r.copy(source = MergingMediaSource(r.source, *subs.toTypedArray()))
    }

    /**
     * Untertitel als eigene Quelle: Die Datei wird erst geladen, wenn die Spur gewählt wird – so stecken alle
     * Untertitel in der Quelle und der Wechsel kommt ohne Neuladen aus. Zerlegt werden sie im Untertitel-Renderer
     * (PlayerController schaltet dafür das "Legacy Decoding" ein). Fehlt die Datei, bleibt es still, statt die
     * Wiedergabe abzubrechen.
     */
    private fun subtitleSource(track: CaptionTrack, durationUs: Long): MediaSource {
        val config = MediaItem.SubtitleConfiguration.Builder(Uri.parse(track.url))
            .setMimeType(track.mimeType)
            .setLanguage(track.lang)
            .setLabel(track.label)
            .setId(track.key)
            .build()
        return SingleSampleMediaSource.Factory(liveDataSource)
            .setTreatLoadErrorsAsEndOfStream(true)
            .createMediaSource(config, durationUs)
    }

    private fun resolveMain(context: Context, info: StreamInfo, maxHeight: Int, item: MediaItem, adaptive: Boolean, audioTrack: String?): Resolved {
        val type = info.streamType
        if (type == StreamType.LIVE_STREAM || type == StreamType.AUDIO_LIVE_STREAM) {
            val hls = info.hlsUrl
            val dash = info.dashMpdUrl
            val source = when {
                !hls.isNullOrEmpty() -> HlsMediaSource.Factory(liveDataSource)
                    .setPlaylistParserFactory(HlsAudio.ParserFactory())
                    .setAllowChunklessPreparation(true)
                    .createMediaSource(liveItem(item, hls))
                !dash.isNullOrEmpty() -> DashMediaSource.Factory(liveDataSource)
                    .createMediaSource(liveItem(item, dash))
                else -> throw IllegalStateException("Kein Live-Stream gefunden")
            }
            return Resolved(source, 0, 0, emptyList(), isLive = true)
        }

        val options = options(info)
        val audio = pickAudio(info, audioTrack)
        val videoOnly = pickVideoOnly(info, maxHeight)
        val muxed = pickMuxed(info, maxHeight)

        // Getrennte Spuren nur nehmen, wenn sie besser sind als der kombinierte Stream (meist 360p)
        val useSplit = videoOnly != null && audio != null &&
            (muxed == null || heightOf(videoOnly) > heightOf(muxed))

        return try {
            when {
                useSplit -> {
                    val v = videoOnly!!
                    val a = audio!!
                    val abr = if (adaptive) runCatching { adaptiveSource(context, info, v, item) }
                        .onFailure { Log.w(TAG, "Automatische Qualität nicht möglich, nehme eine feste", it) }
                        .getOrNull() else null
                    if (abr != null) {
                        Resolved(
                            abr.source, heightOf(v), v.width, options, isLive = false, adaptive = true,
                            ladder = abr.heights, audioSets = abr.audioSets,
                        )
                    } else {
                        Resolved(
                            MergingMediaSource(true, sourceFor(context, v, info, item), sourceFor(context, a, info, item)),
                            heightOf(v), v.width, options, isLive = false,
                        )
                    }
                }
                muxed != null -> Resolved(
                    sourceFor(context, muxed, info, item), heightOf(muxed), muxed.width, options, isLive = false,
                )
                // Kein Bild, nur Ton – aber YouTube hat ein Manifest mit Bild: lieber das
                manifestUrl(info) != null -> manifestSource(info, item)!!
                audio != null -> Resolved(sourceFor(context, audio, info, item), 0, 0, options, isLive = false)
                else -> {
                    Log.w(TAG, "Keine abspielbaren Streams für ${info.id}: ${info.videoStreams.size} kombiniert, " +
                        "${info.videoOnlyStreams.size} nur Video, ${info.audioStreams.size} Ton; Fehler: ${info.errors}")
                    throw NoPlayableStreamsException("Keine abspielbaren Streams gefunden")
                }
            }
        } catch (e: Exception) {
            // Quelle aus den einzelnen Spuren ließ sich nicht bauen (z. B. DASH-Manifest einer OTF-Spur oder eines
            // beendeten Livestreams): dann das Manifest von YouTube
            if (e is NoPlayableStreamsException) throw e
            Log.w(TAG, "Quelle aus einzelnen Spuren fehlgeschlagen (${info.id})", e)
            manifestSource(info, item) ?: throw e
        }
    }

    /** Hat YouTube ein HLS- oder DASH-Manifest geschickt (Notlösung, siehe [manifestSource])? */
    fun hasManifest(info: StreamInfo): Boolean = manifestUrl(info) != null

    /**
     * Lässt sich aus [info] überhaupt etwas abspielen (einzelne Spuren oder Manifest)? Ohne die Quelle zu bauen –
     * sonst fragt PlayerController YouTube ein zweites Mal.
     */
    fun playable(info: StreamInfo): Boolean = hasManifest(info) ||
        (info.streamType != StreamType.LIVE_STREAM && info.streamType != StreamType.AUDIO_LIVE_STREAM &&
            (info.audioStreams.any { usable(it) } || info.videoStreams.any { usable(it) }))

    private fun manifestUrl(info: StreamInfo): String? =
        info.hlsUrl?.takeIf { it.isNotEmpty() } ?: info.dashMpdUrl?.takeIf { it.isNotEmpty() }

    /**
     * Notlösung für normale Videos: das HLS-Manifest (bzw. DASH-Manifest), das YouTube zusätzlich zu den einzelnen
     * Spuren schickt. Manchmal liefert YouTube nur das Manifest – keine einzelnen Spuren, oder nur welche, die NewPipe
     * nicht lesen kann. Früher kam dann "Keine abspielbaren Streams gefunden". Das Manifest enthält alle Qualitäten
     * (ExoPlayer wählt nach Leitung) und den Ton; dieselbe Art Manifest nutzen schon die Livestreams.
     */
    private fun manifestSource(info: StreamInfo, item: MediaItem): Resolved? {
        val hls = info.hlsUrl
        val dash = info.dashMpdUrl
        val source = when {
            !hls.isNullOrEmpty() -> HlsMediaSource.Factory(liveDataSource)
                .setPlaylistParserFactory(HlsAudio.ParserFactory())
                .setAllowChunklessPreparation(true)
                .createMediaSource(item.buildUpon().setUri(hls).setMimeType(MimeTypes.APPLICATION_M3U8).build())
            !dash.isNullOrEmpty() -> DashMediaSource.Factory(liveDataSource)
                .createMediaSource(item.buildUpon().setUri(dash).setMimeType(MimeTypes.APPLICATION_MPD).build())
            else -> return null
        }
        Log.i(TAG, "Spiele ${info.id} über das ${if (!hls.isNullOrEmpty()) "HLS" else "DASH"}-Manifest von YouTube")
        return Resolved(source, 0, 0, emptyList(), isLive = false, adaptive = true, manifest = true)
    }

    // ------------------------------------------------------------ Automatische Qualität

    private fun codecFamily(v: VideoStream): String? {
        val c = v.codec.orEmpty().lowercase()
        return when {
            c.startsWith("avc") -> "avc"
            c.startsWith("vp9") || c.startsWith("vp09") -> "vp9"
            c.startsWith("av01") -> "av01"
            c.isEmpty() && v.format == MediaFormat.MPEG_4 -> "avc"
            c.isEmpty() && v.format == MediaFormat.WEBM -> "vp9"
            else -> null
        }
    }

    private fun parsedManifest(stream: Stream, info: StreamInfo): DashManifest {
        val itag = requireNotNull(stream.itagItem)
        val mpd = YoutubeProgressiveDashManifestCreator.fromProgressiveStreamingUrl(stream.content, itag, info.duration)
        return DashManifestParser().parse(Uri.parse(stream.content), ByteArrayInputStream(mpd.toByteArray(Charsets.UTF_8)))
    }

    private class Adaptive(val source: MediaSource, val heights: List<Int>, val audioSets: Map<String, Int>)

    /**
     * Ein DASH-Manifest mit allen Videospuren desselben Codecs wie [best] und allen Tonspuren (je eine pro
     * Sprachfassung) – wie im YouTube-Player schaltet ExoPlayer dann nach Leitung hoch und runter, statt bei
     * schlechtem Netz zu stocken. Feste Qualität, Tonspur und Untertitel wechseln darin ohne Neuladen.
     * Nur für normale Videos mit getrennten Spuren (keine Live-/DVR-Streams); sonst null.
     */
    private fun adaptiveSource(context: Context, info: StreamInfo, best: VideoStream, item: MediaItem): Adaptive? {
        if (info.streamType != StreamType.VIDEO_STREAM) return null
        if (best.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP) return null
        val family = codecFamily(best) ?: return null
        val ladder = info.videoOnlyStreams
            .filter { usable(it) && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.itagItem != null }
            .filter { codecRank(it) != null && codecFamily(it) == family && heightOf(it) >= 144 }
            // Je Auflösung und Bildrate die Spur mit der höchsten Bitrate
            .groupBy { heightOf(it) to fpsOf(it).coerceAtMost(60) }
            .map { (_, list) -> list.maxBy { it.bitrate } }
        if (ladder.size < 2) return null
        val video = ladder.mapNotNull { v ->
            runCatching { parsedManifest(v, info).getPeriod(0).adaptationSets.firstOrNull()?.representations?.firstOrNull() }.getOrNull()
        }
        if (video.size < 2) return null

        // Tonspuren: je Sprachfassung die beste (welche läuft, legt PlayerController fest)
        val audioByTrack = info.audioStreams
            .filter { usable(it) && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.itagItem != null }
            .groupBy { it.audioTrackId.orEmpty() }
            .mapNotNull { (id, list) -> bestAudio(list)?.let { id to it } }
        val audioSets = mutableMapOf<String, Int>()
        var baseManifest: DashManifest? = null
        val audioAdaptationSets = audioByTrack.mapNotNull { (id, stream) ->
            val manifest = runCatching { parsedManifest(stream, info) }.getOrNull() ?: return@mapNotNull null
            val set = manifest.getPeriod(0).adaptationSets.firstOrNull() ?: return@mapNotNull null
            val setId = 1 + audioSets.size
            audioSets[id] = setId
            if (baseManifest == null || stream.audioTrackType == AudioTrackType.ORIGINAL) baseManifest = manifest
            AdaptationSet(setId.toLong(), C.TRACK_TYPE_AUDIO, set.representations, set.accessibilityDescriptors, set.essentialProperties, set.supplementalProperties)
        }
        if (audioAdaptationSets.isEmpty()) return null
        val period = Period(
            null,
            0,
            listOf(AdaptationSet(0, C.TRACK_TYPE_VIDEO, video.sortedByDescending { it.format.height }, emptyList(), emptyList(), emptyList())) +
                audioAdaptationSets,
        )
        val base = baseManifest!!
        val manifest = DashManifest(
            base.availabilityStartTimeMs, base.durationMs, base.minBufferTimeMs, false, base.minUpdatePeriodMs,
            base.timeShiftBufferDepthMs, base.suggestedPresentationDelayMs, base.publishTimeMs, base.programInformation,
            base.utcTiming, base.serviceDescription, base.location, listOf(period),
        )
        val ds = ytDash(context)
        val source = DashMediaSource.Factory(DefaultDashChunkSource.Factory(ds), ds).createMediaSource(manifest, item)
        return Adaptive(source, video.map { it.format.height }.filter { it > 0 }.distinct().sortedDescending(), audioSets)
    }

    private fun liveItem(item: MediaItem, url: String): MediaItem = item.buildUpon()
        .setUri(url)
        .setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(10_000).build())
        .build()

    /** Name im Zwischenspeicher – mit Tonspur: Alle Sprachen haben dieselbe Format-Nummer, sonst käme die falsche. */
    internal fun cacheKey(videoId: String, stream: Stream): String {
        val audio = stream as? AudioStream
        val track = audio?.audioTrackId?.let { "-$it" }.orEmpty()
        return "$videoId-${stream.formatId}-${(stream as? VideoStream)?.itag ?: audio?.itag}$track"
    }

    private fun sourceFor(context: Context, stream: Stream, info: StreamInfo, item: MediaItem): MediaSource {
        val itag = stream.itagItem
        val streamItem = item.buildUpon()
            .setUri(stream.content)
            .setCustomCacheKey(cacheKey(info.id, stream))
            .build()
        return when (stream.deliveryMethod) {
            DeliveryMethod.PROGRESSIVE_HTTP -> {
                val split = (stream is VideoStream && stream.isVideoOnly) || stream is AudioStream
                if (split && itag != null) {
                    try {
                        val mpd = if (info.streamType == StreamType.POST_LIVE_STREAM) {
                            YoutubePostLiveStreamDvrDashManifestCreator.fromPostLiveStreamDvrStreamingUrl(
                                stream.content, itag, itag.targetDurationSec, info.duration,
                            )
                        } else {
                            YoutubeProgressiveDashManifestCreator.fromProgressiveStreamingUrl(
                                stream.content, itag, info.duration,
                            )
                        }
                        dashSource(context, mpd, stream, streamItem)
                    } catch (e: Exception) {
                        Log.w(TAG, "DASH-Manifest fehlgeschlagen, nutze progressiven Stream", e)
                        progressive(context, streamItem)
                    }
                } else {
                    progressive(context, streamItem)
                }
            }
            DeliveryMethod.DASH -> {
                // Bei normalen Videos sind DASH-Spuren OTF-Spuren, bei beendeten Livestreams die Aufzeichnung
                val i = requireNotNull(itag)
                val mpd = if (info.streamType == StreamType.POST_LIVE_STREAM) {
                    YoutubePostLiveStreamDvrDashManifestCreator.fromPostLiveStreamDvrStreamingUrl(
                        stream.content, i, i.targetDurationSec, info.duration,
                    )
                } else {
                    YoutubeOtfDashManifestCreator.fromOtfStreamingUrl(stream.content, i, info.duration)
                }
                dashSource(context, mpd, stream, streamItem)
            }
            DeliveryMethod.HLS -> HlsMediaSource.Factory(
                YoutubeHttpDataSource.Factory().setRangeParameterEnabled(false).setRnParameterEnabled(false),
            ).createMediaSource(streamItem)
            else -> throw IllegalStateException("Nicht unterstütztes Stream-Format: ${stream.deliveryMethod}")
        }
    }

    private fun progressive(context: Context, item: MediaItem): MediaSource =
        ProgressiveMediaSource.Factory(ytProgressive(context)).createMediaSource(item)

    private fun dashSource(context: Context, mpd: String, stream: Stream, item: MediaItem): MediaSource {
        val manifest = DashManifestParser().parse(
            Uri.parse(stream.content),
            ByteArrayInputStream(mpd.toByteArray(Charsets.UTF_8)),
        )
        val ds = ytDash(context)
        return DashMediaSource.Factory(DefaultDashChunkSource.Factory(ds), ds)
            .createMediaSource(manifest, item)
    }
}
