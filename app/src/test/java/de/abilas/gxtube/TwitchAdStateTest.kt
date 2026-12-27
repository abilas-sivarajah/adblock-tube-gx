package de.abilas.gxtube

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.LivePlaybackSpeedControl
import de.abilas.gxtube.data.Settings
import de.abilas.gxtube.twitch.AdFrameGuard
import de.abilas.gxtube.twitch.ArchiveJump
import de.abilas.gxtube.twitch.LiveSpeedControl
import de.abilas.gxtube.twitch.TwitchAdBlock
import de.abilas.gxtube.twitch.TwitchAdLog
import de.abilas.gxtube.twitch.TwitchAdState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Einblendung und Stummschaltung während einer Werbepause, Protokoll des Werbeblockers. */
class TwitchAdStateTest {

    @Test
    fun blackEndsAsSoonAsEnoughOfTheStreamIsBuffered() {
        val black = TwitchAdState(masked = true, hold = true).let { it.copy(covers = it.withCover(100_000, 110_000, true)) }
        assertEquals("die Playlist ist noch schwarz", null, black.skipBlack(102_000, 130_000))
        val s = black.copy(masked = false, hold = false)
        assertEquals("zu wenig Vorrat", null, s.skipBlack(102_000, 113_000))
        assertEquals(110_000L, s.skipBlack(102_000, 115_000))
        assertEquals("Aufzeichnung: mehr Vorrat nötig", null, s.copy(archive = true).skipBlack(102_000, 115_000))
        assertEquals("schon vorbei", null, s.skipBlack(110_050, 120_000))
        val ad = TwitchAdState().let { it.copy(covers = it.withCover(100_000, 110_000, false)) }
        assertEquals("verdeckte Werbung wird nicht übersprungen", null, ad.skipBlack(102_000, 130_000))
    }

    /** Am Ende der Werbung wechselt das Videoformat: Die Uhr läuft weiter, das letzte Werbebild steht noch. */
    @Test
    fun coveredUntilTheLastAdFrameIsGone() {
        val s = TwitchAdState().let { it.copy(covers = it.withCover(100_000, 110_000, false)) }
        val g = AdFrameGuard()
        assertEquals("vor der Werbung", null, g.cover(s, 99_000, 98_980, 0))
        assertFalse(g.cover(s, 109_000, 108_980, 10_000)!!.hold)
        assertEquals("die Uhr ist vorbei, das Bild nicht", null, s.coverAt(110_400))
        assertFalse(g.cover(s, 110_400, 109_960, 11_400)!!.hold)
        assertFalse(g.cover(s, 111_000, 109_960, 12_000)!!.hold)
        assertEquals("neues Bild", null, g.cover(s, 111_100, 111_080, 12_100))
        assertEquals("und danach nie wieder", null, g.cover(s, 111_200, 109_960, 12_200))
    }

    @Test
    fun theLastAdFrameDoesNotKeepThePlayerBlackForever() {
        val s = TwitchAdState().let { it.copy(covers = it.withCover(100_000, 110_000, false)) }
        val g = AdFrameGuard()
        g.cover(s, 110_200, 109_960, 0)
        assertFalse(g.cover(s, 112_000, 109_960, 1_800)!!.hold)
        assertEquals("App im Hintergrund: es kommen keine Bilder mehr", null, g.cover(s, 113_300, 109_960, AdFrameGuard.MAX_WAIT_MS))
        // kein Bild bekannt oder neuer Stream: nichts mehr zu verdecken
        g.cover(s, 110_200, null, 20_000)
        assertEquals(null, g.cover(s, 110_400, null, 20_200))
        g.cover(s, 110_200, 109_960, 30_000)
        assertEquals(null, g.cover(TwitchAdState(), 110_400, 109_960, 30_200))
        // Das schwarze Ersatzbild ist keine Werbung
        val black = TwitchAdState().let { it.copy(covers = it.withCover(100_000, 110_000, true)) }
        g.cover(black, 109_900, 109_880, 40_000)
        assertEquals(null, g.cover(black, 110_400, 109_960, 40_500))
    }

    @Test
    fun coveredWhileThePlayerShowsTheAdNotWhileThePlaylistHasIt() {
        var s = TwitchAdState()
        s = s.copy(masked = true, covers = s.withCover(100_000, 104_000, false))
        assertEquals("der Player zeigt noch Live-Bild aus dem Puffer", null, s.coverAt(95_000))
        assertTrue(s.pending(95_000))
        assertFalse("Werbung: verdeckt und stumm", s.coverAt(100_000)!!.hold)
        // die Werbung wird länger, dann ist die Playlist wieder sauber – der Player hängt noch ein paar Sekunden zurück
        s = s.copy(covers = s.withCover(100_000, 130_000, false))
        s = s.copy(masked = false)
        assertTrue("der Rest der Werbung bleibt verdeckt", s.coverAt(127_000) != null)
        assertTrue(s.pending(127_000))
        assertEquals(null, s.coverAt(130_500))
        assertFalse("danach nichts mehr zu tun", s.pending(130_500))
    }

    @Test
    fun severalStretchesInOneBreak() {
        var s = TwitchAdState()
        s = s.copy(masked = true, hold = true, covers = s.withCover(100_000, 103_000, true))
        s = s.copy(masked = false) // die Aufzeichnung läuft
        s = s.copy(masked = true, hold = false, covers = s.withCover(120_000, 124_000, false))
        assertTrue(s.coverAt(101_000)!!.hold)
        assertEquals("dazwischen ist das Bild frei", null, s.coverAt(110_000))
        assertFalse(s.coverAt(121_000)!!.hold)
    }

    @Test
    fun withoutAClockThePlaylistDecides() {
        val s = TwitchAdState(masked = true, hold = false)
        assertTrue(s.coverAt(null) != null)
        assertTrue(s.coverAt(5_000) != null)
        assertEquals(null, s.copy(masked = false).coverAt(null))
        assertTrue("Werbung hinter allem Bekannten: lieber verdecken", s.copy(covers = s.withCover(1_000, 2_000, false)).coverAt(9_000) != null)
    }

    @Test
    fun logGroupsRepeatsAndHidesProxyCredentials() {
        TwitchAdLog.clear()
        repeat(3) { TwitchAdLog.add(TwitchAdBlock.Event.Masked(true, 1000L + it, 5, 6L + it)) }
        TwitchAdLog.add(TwitchAdBlock.Event.Note("Proxy httpproxy://ich:geheim@px.example:80: HTTP 502"))
        val text = TwitchAdLog.text(Settings(twitchProxyUrl = "httpproxy://ich:geheim@px.example:80"), "streamer", loggedIn = false)
        assertEquals(2, TwitchAdLog.size)
        assertTrue(text, text.contains("Schwarzes Bild (3×"))
        assertTrue(text, text.contains("httpproxy://…@px.example:80") && text.contains("Twitch: streamer"))
        assertFalse(text, text.contains("geheim"))
        TwitchAdLog.clear()
    }

    @Test
    fun jumpsToLiveOnceAfterTheArchive() {
        val jump = ArchiveJump()
        assertFalse(jump.changed(false, null))
        assertFalse(jump.changed(true, "twitch:a"))
        assertTrue(jump.changed(false, "twitch:a"))
        assertFalse("nur einmal", jump.changed(false, "twitch:a"))
        // inzwischen ein anderer Stream: Er lief nie auf der Aufzeichnung
        assertFalse(jump.changed(true, "twitch:a"))
        assertFalse(jump.changed(false, "twitch:b"))
    }

    @Test
    fun catchUpKnowsTheRealDistanceToLive() {
        val got = ArrayList<Long>()
        val base = object : LivePlaybackSpeedControl {
            override fun setLiveConfiguration(liveConfiguration: MediaItem.LiveConfiguration) = Unit
            override fun setTargetLiveOffsetOverrideUs(liveOffsetUs: Long) { got += liveOffsetUs }
            override fun notifyRebuffer() = Unit
            override fun getAdjustedPlaybackSpeed(liveOffsetUs: Long, bufferedDurationUs: Long): Float {
                got += liveOffsetUs
                return 1f
            }
            override fun getTargetLiveOffsetUs() = 4_000_000L
        }
        var ahead = 25_000L
        val control = LiveSpeedControl(base) { ahead }
        control.getAdjustedPlaybackSpeed(10_000_000, 0)
        control.setTargetLiveOffsetOverrideUs(6_000_000)
        control.setTargetLiveOffsetOverrideUs(C.TIME_UNSET) // "keine Vorgabe" bleibt, was es ist
        ahead = 0
        control.getAdjustedPlaybackSpeed(10_000_000, 0)
        assertEquals(listOf(35_000_000L, 31_000_000L, C.TIME_UNSET, 10_000_000L), got)
        assertEquals(4_000_000L, control.targetLiveOffsetUs)
    }
}
