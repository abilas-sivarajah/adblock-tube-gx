package de.abilas.gxtube.twitch

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import de.abilas.gxtube.data.Http
import de.abilas.gxtube.data.Library
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Werbepause im laufenden Twitch-Stream (für die Einblendung im Player). */
data class TwitchAdState(
    /** Werbung wird gerade ausgeblendet: schwarzes Bild (hold) oder stumm darunter (masked ohne hold) */
    val masked: Boolean = false,
    val hold: Boolean = false,
    /** Übergangsweise die 360p-Sitzung ohne Werbung */
    val bridge: Boolean = false,
    /** Werbepausen, die seit dem Start des Streams ausgeblendet wurden */
    val blocked: Int = 0,
    /** Ende der Werbepause laut Twitchs Markierung (Millisekunden seit 1970, 0: unbekannt) – für den Countdown */
    val endsAt: Long = 0,
    /** Werbung der eigenen Sitzung, die als gesehen gemeldet wurde (Ad-Spoofing; ohne die der Ersatz-Sitzungen) */
    val spoofed: Int = 0,
)

/** Twitch-Wiedergabe für ExoPlayer: HLS über den Werbeblocker. */
@UnstableApi
object TwitchPlayer {
    private lateinit var adBlock: TwitchAdBlock

    private val _ads = MutableStateFlow(TwitchAdState())
    val ads: StateFlow<TwitchAdState> = _ads.asStateFlow()

    fun init(context: Context) {
        val app = context.applicationContext
        adBlock = TwitchAdBlock(
            Http.client,
            holdTs = { app.assets.open("twitch_hold.ts").use { it.readBytes() } },
            spoofingEnabled = { Library.settings.twitchAdSpoofing },
            proxySettings = { Library.settings.let { TwitchAdBlock.Proxy(it.twitchProxyMode, it.twitchProxyUrl) } },
        ) { e ->
            _ads.update { s ->
                when (e) {
                    TwitchAdBlock.Event.AdStart -> s.copy(blocked = s.blocked + 1)
                    TwitchAdBlock.Event.AdEnd -> s.copy(masked = false, hold = false, bridge = false, endsAt = 0)
                    is TwitchAdBlock.Event.Masked -> s.copy(masked = true, hold = e.hold, endsAt = e.endsAt)
                    TwitchAdBlock.Event.Unmasked -> s.copy(masked = false, hold = false, endsAt = 0)
                    is TwitchAdBlock.Event.Bridge -> s.copy(bridge = e.on)
                    is TwitchAdBlock.Event.BackupUsed -> s
                    // nur die Werbung der eigenen Sitzung zählen – nicht die Start-Werbung der Ersatz-Sitzungen
                    is TwitchAdBlock.Event.AdSpoofed -> if (e.backup) s else s.copy(spoofed = s.spoofed + 1)
                    is TwitchAdBlock.Event.Summary -> s
                }
            }
        }
    }

    /** Neuer Stream: Zähler und Einblendung zurücksetzen. */
    fun reset() {
        _ads.value = TwitchAdState()
    }

    /**
     * Live wie auf twitch.tv: etwa 4 s hinter der Live-Kante statt ExoPlayers Vorgabe (3 Stücke Zielzeit – lag
     * 6–12 s hinter dem Chat). Liegt der Player weiter zurück, holt er leicht beschleunigt auf; hängt er, rückt
     * ExoPlayer das Ziel selbst ein Stück nach hinten (bis [maxOffsetMs]).
     */
    val LIVE: MediaItem.LiveConfiguration = MediaItem.LiveConfiguration.Builder()
        .setTargetOffsetMs(4_000)
        .setMinOffsetMs(2_000)
        .setMaxOffsetMs(15_000)
        .setMinPlaybackSpeed(0.97f)
        .setMaxPlaybackSpeed(1.04f)
        .build()

    fun source(url: String, item: MediaItem): MediaSource {
        val upstream = DefaultHttpDataSource.Factory()
            .setUserAgent(Http.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
        return HlsMediaSource.Factory(TwitchDataSource.Factory(upstream, adBlock))
            .createMediaSource(item.buildUpon().setUri(url).setMimeType(MimeTypes.APPLICATION_M3U8).setLiveConfiguration(LIVE).build())
    }

    /** Clip: MP4-Datei direkt. */
    fun clipSource(url: String, item: MediaItem): MediaSource {
        val upstream = DefaultHttpDataSource.Factory()
            .setUserAgent(Http.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
        return ProgressiveMediaSource.Factory(upstream)
            .createMediaSource(item.buildUpon().setUri(url).setMimeType(MimeTypes.VIDEO_MP4).build())
    }

    /** Qualitätsstufen (Höhe, Bildrate) aus der Master-Playlist des Streams. */
    fun variants(login: String?, vod: String?): List<Pair<Int, Int>> {
        val key = if (vod != null) "vod:$vod" else "live:$login"
        return adBlock.variants(key).filter { it.height > 0 }
            .map { it.height to it.fps.toInt() }
            .distinctBy { it.first }
            .sortedByDescending { it.first }
    }

    fun onStalled() = adBlock.onStalled()
}
