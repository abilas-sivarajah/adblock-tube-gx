package de.abilas.gxtube.player

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.Clock
import androidx.media3.exoplayer.source.chunk.MediaChunk
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection.AdaptationCheckpoint
import androidx.media3.exoplayer.upstream.BandwidthMeter
import com.google.common.collect.ImmutableList

/**
 * Gewünschte Videoqualität – gilt für alle Videospuren, die [QualitySelection] auswählt.
 *
 * Alle Stufen eines Videos stecken in einer Quelle (DASH-Manifest bzw. HLS-Varianten). Statt bei jedem Wechsel
 * die Quelle neu zu laden (Bild weg, Puffer weg), ändert sich nur dieses Ziel: Was schon gepuffert ist, läuft
 * weiter, die nächsten Stücke kommen in der neuen Qualität – wie beim Original.
 */
object QualityTarget {
    /** Feste Höhe (0 = automatisch nach Leitung). */
    @Volatile var fixedHeight = 0
        private set

    /** Automatisch: höchstens so hoch (0 = ohne Grenze). */
    @Volatile var maxHeight = 0
        private set

    /** Zählt jeden Wechsel – die Spurauswahl verwirft dann gepufferte Stücke in der alten Qualität. */
    @Volatile var version = 0
        private set

    @Synchronized
    fun set(fixed: Int, max: Int) {
        val f = fixed.coerceAtLeast(0)
        val m = max.coerceAtLeast(0)
        if (f == fixedHeight && m == maxHeight) return
        fixedHeight = f
        maxHeight = m
        version++
    }

    /** Ohne Vorgaben (Twitch wählt über die Parameter des Players). */
    fun reset() = set(0, 0)

    /** Zur Höhe [height] die tatsächlich gespielte Stufe aus [ladder]: genau diese, sonst die nächstniedrigere. */
    fun closest(ladder: List<Int>, height: Int): Int =
        ladder.filter { it <= height }.maxOrNull() ?: ladder.minOrNull() ?: height
}

/**
 * Wie [AdaptiveTrackSelection] (nach Leitung), aber mit [QualityTarget]:
 * - feste Qualität: immer die Spur mit dieser Höhe (die beste Bitrate davon), ohne die Quelle neu zu laden;
 * - automatisch: nie höher als die eingestellte Qualität (WLAN bzw. mobile Daten);
 * - nach einem Wechsel werden gepufferte Stücke in der alten Qualität verworfen (bis auf die nächsten Sekunden),
 *   damit die neue Qualität gleich zu sehen ist und nicht erst, wenn der Puffer leer ist.
 */
class QualitySelection private constructor(
    group: TrackGroup,
    tracks: IntArray,
    type: Int,
    bandwidthMeter: BandwidthMeter,
    checkpoints: List<AdaptationCheckpoint>,
) : AdaptiveTrackSelection(
    group,
    tracks,
    type,
    bandwidthMeter,
    AdaptiveTrackSelection.DEFAULT_MIN_DURATION_FOR_QUALITY_INCREASE_MS.toLong(),
    AdaptiveTrackSelection.DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS.toLong(),
    AdaptiveTrackSelection.DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS.toLong(),
    AdaptiveTrackSelection.DEFAULT_MAX_WIDTH_TO_DISCARD,
    AdaptiveTrackSelection.DEFAULT_MAX_HEIGHT_TO_DISCARD,
    AdaptiveTrackSelection.DEFAULT_BANDWIDTH_FRACTION,
    AdaptiveTrackSelection.DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
    checkpoints,
    Clock.DEFAULT,
) {
    /** Für [DefaultTrackSelector][androidx.media3.exoplayer.trackselection.DefaultTrackSelector]. */
    class Factory : AdaptiveTrackSelection.Factory() {
        override fun createAdaptiveTrackSelection(
            group: TrackGroup,
            tracks: IntArray,
            type: Int,
            bandwidthMeter: BandwidthMeter,
            adaptationCheckpoints: ImmutableList<AdaptationCheckpoint>,
        ): AdaptiveTrackSelection = QualitySelection(group, tracks, type, bandwidthMeter, adaptationCheckpoints)
    }

    // Achtung: Die Methoden unten laufen teils schon im Konstruktor der Oberklasse – also nichts aus eigenen
    // Feldern lesen, die erst danach gesetzt werden (außer handledVersion, das erst später gebraucht wird).

    private var handledVersion = QualityTarget.version

    private val isVideo: Boolean
        get() = trackGroup.type == C.TRACK_TYPE_VIDEO

    /** Feste Qualität: Index der Spur in dieser Auswahl, -1 = automatisch. Gesperrte Spuren (Fehler) fallen weg. */
    private fun forcedIndex(): Int {
        val fixed = QualityTarget.fixedHeight
        if (fixed <= 0 || !isVideo) return -1
        val now = SystemClock.elapsedRealtime()
        var best = -1
        var bestHeight = -1
        var lowest = -1
        var lowestHeight = Int.MAX_VALUE
        // Spuren sind nach Bitrate absteigend sortiert: der erste Treffer einer Höhe hat die beste Bitrate
        for (i in 0 until length) {
            if (isTrackExcluded(i, now)) continue
            val h = getFormat(i).height
            if (h <= 0) continue
            if (h <= fixed && h > bestHeight) {
                best = i
                bestHeight = h
            }
            if (h < lowestHeight) {
                lowest = i
                lowestHeight = h
            }
        }
        return if (best >= 0) best else lowest
    }

    override fun getSelectedIndex(): Int {
        val forced = forcedIndex()
        return if (forced >= 0) forced else super.getSelectedIndex()
    }

    override fun getSelectionReason(): Int =
        if (forcedIndex() >= 0) C.SELECTION_REASON_MANUAL else super.getSelectionReason()

    override fun canSelectFormat(format: Format, trackBitrate: Int, effectiveBitrate: Long): Boolean {
        val cap = QualityTarget.maxHeight
        if (cap > 0 && format.height > cap) return false
        return super.canSelectFormat(format, trackBitrate, effectiveBitrate)
    }

    override fun evaluateQueueSize(playbackPositionUs: Long, queue: List<MediaChunk>): Int {
        val version = QualityTarget.version
        if (version != handledVersion) {
            handledVersion = version
            if (isVideo) return keepAfterSwitch(playbackPositionUs, queue)
        }
        // Feste Qualität: nichts verwerfen (die Oberklasse würde sonst für ihre Wunschqualität Stücke wegwerfen,
        // die gleich wieder in der festen Qualität geladen würden)
        if (forcedIndex() >= 0) return queue.size
        return super.evaluateQueueSize(playbackPositionUs, queue)
    }

    /** Wie viele gepufferte Stücke nach einem Wechsel bleiben: die nächsten Sekunden und alle in der neuen Qualität. */
    private fun keepAfterSwitch(playbackPositionUs: Long, queue: List<MediaChunk>): Int {
        val wanted = getFormat(getSelectedIndex())
        val keepUntilUs = playbackPositionUs + KEEP_AFTER_SWITCH_US
        for (i in queue.indices) {
            val chunk = queue[i]
            if (chunk.startTimeUs >= keepUntilUs && !sameTrack(chunk.trackFormat, wanted)) return i
        }
        return queue.size
    }

    private companion object {
        /** So viel läuft nach einem Wechsel noch in der alten Qualität weiter (Zeit, um die neue zu laden). */
        const val KEEP_AFTER_SWITCH_US = 3_000_000L

        // Formate aus der Quelle und aus der Spurauswahl sind verschiedene Objekte (z. B. andere Kennung durch
        // MergingMediaSource) – darum nach Inhalt vergleichen
        fun sameTrack(a: Format, b: Format) =
            a.height == b.height && a.width == b.width && a.bitrate == b.bitrate && a.codecs == b.codecs && a.frameRate == b.frameRate
    }
}
