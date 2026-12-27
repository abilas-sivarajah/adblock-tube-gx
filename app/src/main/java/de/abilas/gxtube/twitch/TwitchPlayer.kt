package de.abilas.gxtube.twitch

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.LivePlaybackSpeedControl
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistTracker
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import de.abilas.gxtube.data.Http
import de.abilas.gxtube.data.Library
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.min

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
    /** Der Stream läuft zeitversetzt aus seiner laufenden Aufzeichnung (statt schwarz) */
    val archive: Boolean = false,
    /** Noch schwarz, aber gleich geht es aus der Aufzeichnung weiter */
    val archiveSoon: Boolean = false,
    /** Wo Werbung bzw. Schwarz auf der Uhr des Players liegt – auch noch, wenn die Playlist schon wieder sauber ist */
    val covers: List<Cover> = emptyList(),
) {
    data class Cover(val from: Long, val until: Long, val hold: Boolean)

    /** Neue oder länger gewordene Strecke; ältere bleiben, bis der Player sicher daran vorbei ist. */
    fun withCover(from: Long, until: Long, hold: Boolean): List<Cover> {
        if (from == 0L || until <= from) return covers
        val rest = covers.filter { it.from != from && it.until > from - 60_000 }
        return (rest + Cover(from, until, hold)).takeLast(6)
    }

    /**
     * Was beim Player gerade zu sehen ist: Werbung bzw. Schwarz (die Strecke) oder null. Die Playlist ist dem Bild ein paar
     * Sekunden voraus – nach ihr allein läge die Einblendung am Anfang über dem Live-Bild, und am Ende käme der Rest der
     * Werbung mit Ton. [clock]: Uhrzeit des Streams, die der Player zeigt (null: unbekannt, dann zählt die Playlist).
     */
    fun coverAt(clock: Long?): Cover? {
        val now = if (masked) Cover(0, 0, hold) else null
        if (clock == null || covers.isEmpty()) return now
        covers.lastOrNull { clock >= it.from - COVER_MARGIN && clock < it.until + COVER_MARGIN }?.let { return it }
        // hinter allem Bekannten und die Playlist hat noch Werbung: lieber verdecken
        return if (clock >= covers.last().until) now else null
    }

    /** Gehört das Bild mit der Uhrzeit [frame] noch zur Strecke [ad]? (Nach einem neuen Stream gibt es sie nicht mehr.) */
    fun shows(ad: Cover, frame: Long): Boolean =
        covers.any { it.from == ad.from && !it.hold && frame >= it.from - COVER_MARGIN && frame < it.until + COVER_MARGIN }

    /** Steht noch etwas bevor, das verdeckt werden muss? */
    fun pending(clock: Long?): Boolean = masked || (clock != null && covers.any { clock < it.until + COVER_MARGIN })

    /**
     * Wohin springen, wenn das schwarze Ersatzbild nicht mehr nötig ist: an sein Ende, sobald dahinter genug Stream geladen
     * ist – sonst null. Es füllt die Zeit, bis es weitergeht; der Player zeigte es früher trotzdem bis zum letzten Stück.
     * [bufferedUntil]: bis zu welcher Uhrzeit des Streams der Player geladen hat.
     */
    fun skipBlack(clock: Long?, bufferedUntil: Long): Long? {
        if (clock == null || masked) return null
        val black = covers.lastOrNull { it.hold && clock >= it.from && clock < it.until - COVER_MARGIN } ?: return null
        val reserve = if (archive) RESERVE_ARCHIVE_MS else RESERVE_MS
        return if (bufferedUntil - black.until >= reserve) black.until else null
    }

    companion object {
        private const val COVER_MARGIN = 300L
        private const val RESERVE_MS = 5_000L

        /** Die Aufzeichnung liefert nur alle 10 s nach */
        private const val RESERVE_ARCHIVE_MS = 14_000L

        /** Dorthin springt er: so viel Stream bleibt als Vorrat */
        const val JUMP_RESERVE_MS = 6_000L

        /** So weit hinter live (statt etwa 4 s) lohnt es sich, nach der Aufzeichnung vorzuspringen statt langsam aufzuholen */
        const val JUMP_MS = 14_000L
    }
}

/**
 * Was verdeckt werden muss – nach der Uhr **und** nach dem Bild, das wirklich zu sehen ist: Wechselt am Ende der Werbung das
 * Videoformat (oder kommt der Decoder nicht nach), bleibt ihr letztes Bild stehen, während die Uhr schon weiterläuft.
 */
class AdFrameGuard {
    private var last: TwitchAdState.Cover? = null
    private var lastAt = 0L

    /** [frame]: Uhrzeit des Streams, zu der das zuletzt gezeigte Bild gehört (null: unbekannt) · [now]: laufende Zeit in ms */
    fun cover(ads: TwitchAdState, clock: Long?, frame: Long?, now: Long): TwitchAdState.Cover? {
        ads.coverAt(clock)?.let {
            last = it.takeUnless { c -> c.hold }
            lastAt = now
            return it
        }
        val ad = last ?: return null
        // Ohne neue Bilder (App im Hintergrund, nur Ton) bliebe es sonst für immer schwarz
        if (frame != null && now - lastAt < MAX_WAIT_MS && ads.shows(ad, frame)) return ad
        last = null
        return null
    }

    companion object {
        const val MAX_WAIT_MS = 3_000L
    }
}

/**
 * Merkt sich, auf welchem Stream die Aufzeichnung lief – ist sie dort vorbei, lohnt ein Blick, ob der Player weit
 * zurückliegt. Ob das Video live ist, steht beim Einschalten noch nicht fest: Mitten in der Werbung geöffnet, beginnt der
 * Stream mit der Aufzeichnung, bevor seine Infos da sind.
 */
class ArchiveJump {
    private var from: String? = null

    /** Aufzeichnung an/aus auf dem Video [id]; true: gerade auf demselben Stream zu Ende gegangen. */
    fun changed(on: Boolean, id: String?): Boolean {
        if (on) from = id
        if (on || from == null || from != id) return false
        from = null
        return true
    }
}

/**
 * Wächter über einen Twitch-Livestream: Steht das Bild, obwohl es weitergehen könnte, hilft nur neu laden – das tat bisher
 * der Nutzer von Hand. Reine Rechnung, damit sie sich testen lässt.
 */
class StallWatch {
    sealed interface Result {
        /** Steht seit ein paar Sekunden: ins Protokoll, der Werbeblocker nimmt eine andere Quelle */
        data object Stalled : Result

        /** Hilft nichts: den Stream neu laden */
        data class Reload(val stillMs: Long) : Result

        /** Läuft wieder */
        data class Resumed(val stillMs: Long) : Result
    }

    private var position = -1L
    private var since = 0L
    private var buffered = -1L
    private var fedAt = 0L
    private var hung = false
    private var reloads = 0
    private var reloadedAt = 0L

    /** Neuer Stream: von vorn (wie oft neu geladen wurde, zählt weiter). */
    fun restart(now: Long) {
        position = -1
        buffered = -1
        since = now
        fedAt = now
        hung = false
    }

    /**
     * [waiting]: Der Player soll spielen, wartet aber auf Daten · [position] · [buffered]: Stelle, bis zu der geladen ist
     * (alles in ms). Null: nichts zu tun.
     */
    fun check(now: Long, waiting: Boolean, position: Long, buffered: Long): Result? {
        if (buffered != this.buffered) {
            this.buffered = buffered
            fedAt = now
        }
        val moved = position != this.position
        this.position = position
        if (!waiting) {
            val still = now - since
            val was = hung
            since = now
            hung = false
            if (now - reloadedAt > 60_000) reloads = 0
            return if (was && moved) Result.Resumed(still) else null
        }
        val still = now - since
        // langsame Leitung: Solange noch etwas ankommt, länger warten
        val stuck = still >= SLOW_MS || (still >= STUCK_MS && (buffered - position >= 2_000 || now - fedAt >= STUCK_MS - 2_000))
        if (stuck && (reloads == 0 || now - reloadedAt >= min(60_000, 20_000L * reloads))) {
            reloads++
            reloadedAt = now
            return Result.Reload(still)
        }
        if (!hung && still >= STALLED_MS) {
            hung = true
            return Result.Stalled
        }
        return null
    }

    companion object {
        const val STALLED_MS = 4_500L
        const val STUCK_MS = 10_000L
        const val SLOW_MS = 20_000L
    }
}

/**
 * ExoPlayers Aufhol-Regelung mit dem echten Rückstand: Sie misst ihn an der Uhrzeit der Playlist, und die geht nach der
 * Aufzeichnung vor ([aheadMs], siehe [TwitchAdBlock.clockAhead]).
 */
@UnstableApi
class LiveSpeedControl(private val base: LivePlaybackSpeedControl, private val aheadMs: () -> Long) : LivePlaybackSpeedControl by base {
    override fun setTargetLiveOffsetOverrideUs(liveOffsetUs: Long) =
        base.setTargetLiveOffsetOverrideUs(if (liveOffsetUs == C.TIME_UNSET) liveOffsetUs else liveOffsetUs + aheadMs() * 1000)

    override fun getAdjustedPlaybackSpeed(liveOffsetUs: Long, bufferedDurationUs: Long): Float =
        base.getAdjustedPlaybackSpeed(liveOffsetUs + aheadMs() * 1000, bufferedDurationUs)
}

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
            archiveEnabled = { Library.settings.twitchArchive },
        ) { e ->
            TwitchAdLog.add(e)
            _ads.update { s ->
                when (e) {
                    TwitchAdBlock.Event.AdStart -> s.copy(blocked = s.blocked + 1)
                    TwitchAdBlock.Event.AdEnd -> s.copy(masked = false, hold = false, bridge = false, endsAt = 0, archive = false, archiveSoon = false)
                    is TwitchAdBlock.Event.Masked -> s.copy(
                        masked = true, hold = e.hold, endsAt = e.endsAt, archiveSoon = e.archive, covers = s.withCover(e.from, e.until, e.hold),
                    )
                    TwitchAdBlock.Event.Unmasked -> s.copy(masked = false, hold = false, endsAt = 0, archiveSoon = false)
                    is TwitchAdBlock.Event.Archive -> s.copy(archive = e.on, endsAt = if (e.on) e.endsAt else s.endsAt)
                    is TwitchAdBlock.Event.Bridge -> s.copy(bridge = e.on)
                    is TwitchAdBlock.Event.BackupUsed -> s
                    // nur die Werbung der eigenen Sitzung zählen – nicht die Start-Werbung der Ersatz-Sitzungen
                    is TwitchAdBlock.Event.AdSpoofed -> if (e.backup) s else s.copy(spoofed = s.spoofed + 1)
                    is TwitchAdBlock.Event.Summary, is TwitchAdBlock.Event.Result, is TwitchAdBlock.Event.Note -> s
                }
            }
        }
    }

    /** Neuer Stream: Zähler und Einblendung zurücksetzen. */
    fun reset() {
        _ads.value = TwitchAdState()
        framePtsUs = C.TIME_UNSET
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

    /**
     * Die Live-Playlists nennen 2 s Zielzeit, damit ExoPlayer sie oft genug lädt ([TwitchAdBlock]). Als hängend gälten sie
     * dann schon nach 7 s ohne neues Stück – die Aufzeichnung hat 10-s-Stücke, und bei Twitch stockt es öfter kurz.
     */
    private const val STUCK_AFTER_TARGETS = 12.0

    private val TRACKER = HlsPlaylistTracker.Factory { dataSource, policy, parser, cmcd ->
        DefaultHlsPlaylistTracker(dataSource, policy, parser, cmcd, STUCK_AFTER_TARGETS)
    }

    private val window = Timeline.Window()

    /** Uhrzeit des Streams, die der Player gerade zeigt (EXT-X-PROGRAM-DATE-TIME), oder null. Nur im Haupt-Thread. */
    fun clock(player: Player): Long? {
        val t = player.currentTimeline
        if (t.isEmpty) return null
        t.getWindow(player.currentMediaItemIndex, window)
        val start = window.windowStartTimeMs
        return if (start == C.TIME_UNSET || start <= 0) null else start + player.currentPosition
    }

    /** Zeitstempel des zuletzt gezeigten Videobildes (ab Anfang der Quelle, in µs) – gemeldet vom Wiedergabe-Thread. */
    @Volatile
    var framePtsUs: Long = C.TIME_UNSET

    /** Uhrzeit des Streams, zu der das zuletzt gezeigte Videobild gehört, oder null. Nur im Haupt-Thread. */
    fun frameClock(player: Player): Long? {
        val pts = framePtsUs
        val t = player.currentTimeline
        if (pts == C.TIME_UNSET || t.isEmpty) return null
        t.getWindow(player.currentMediaItemIndex, window)
        val start = window.windowStartTimeMs
        return if (start == C.TIME_UNSET || start <= 0) null else start + (pts - window.positionInFirstPeriodUs) / 1000
    }

    /** Siehe [TwitchAdBlock.clockAhead]. */
    fun clockAhead(): Long = adBlock.clockAhead

    fun source(url: String, item: MediaItem): MediaSource {
        val upstream = DefaultHttpDataSource.Factory()
            .setUserAgent(Http.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
        return HlsMediaSource.Factory(TwitchDataSource.Factory(upstream, adBlock))
            .setPlaylistTrackerFactory(TRACKER)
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

    /** Vorrat im Puffer (ms) – so lange kann der Werbeblocker auf die Aufzeichnung warten, bevor etwas doppelt kommt. */
    fun ahead(ms: Long) = adBlock.ahead(ms)

    /** Hänger des Players ins Protokoll des Werbeblockers: Ohne das war ein Dauer-Ladekreis dort nicht zu sehen. */
    fun log(text: String) = TwitchAdLog.add(text, System.currentTimeMillis())
}
