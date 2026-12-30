package de.abilas.gxtube

import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import de.abilas.gxtube.data.HomeFeed
import de.abilas.gxtube.data.VideoItem
import de.abilas.gxtube.data.filterShorts
import de.abilas.gxtube.data.YouTubeRepo
import de.abilas.gxtube.data.channelKey
import de.abilas.gxtube.data.channelPage
import de.abilas.gxtube.data.startSecondsOf
import de.abilas.gxtube.data.videoIdOf
import de.abilas.gxtube.update.Updater
import de.abilas.gxtube.util.Fmt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FormatTest {

    @Test
    fun duration() {
        assertEquals("0:05", Fmt.duration(5))
        assertEquals("12:34", Fmt.duration(754))
        assertEquals("1:02:03", Fmt.duration(3723))
        assertEquals("", Fmt.duration(-1))
    }

    @Test
    fun counts() {
        assertEquals("999", Fmt.count(999))
        assertEquals("9999", Fmt.count(9_999))
        assertEquals("12.345", Fmt.count(12_345))
        assertEquals("1,2 Mio.", Fmt.count(1_234_567))
        assertEquals("2 Mio.", Fmt.count(2_000_000))
        assertEquals("345 Mio.", Fmt.count(345_000_000))
        assertEquals("3,4 Mrd.", Fmt.count(3_400_000_000))
        assertEquals("1 Aufruf", Fmt.views(1))
        assertEquals("1,5 Mio. Aufrufe", Fmt.views(1_500_000))
    }

    @Test
    fun ago() {
        val now = System.currentTimeMillis()
        assertEquals("vor 1 Tag", Fmt.ago(now - 86_400_000L - 1000))
        assertEquals("vor 3 Tagen", Fmt.ago(now - 3 * 86_400_000L - 1000))
        assertEquals("vor 2 Stunden", Fmt.ago(now - 2 * 3_600_000L - 1000))
        assertEquals("vor 1 Jahr", Fmt.ago(now - 400 * 86_400_000L))
        assertEquals("gestern live", Fmt.ago(null, "gestern live"))
        // Fast ein Jahr: nicht „vor 12 Monaten“
        assertEquals("vor 11 Monaten", Fmt.ago(now - 362 * 86_400_000L))
        assertEquals("vor 1 Jahr", Fmt.ago(now - 365 * 86_400_000L - 1000))
        // Uhr geht etwas nach
        assertEquals("gerade eben", Fmt.ago(now + 20_000, "vor 0 Sekunden"))
    }

    @Test
    fun plannedStreams() {
        val at = java.time.LocalDateTime.of(2099, 12, 30, 20, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        // NewPipe liefert als Text "2099-12-30 19:00" (Weltzeit) – gezeigt wird die Zeit des Handys
        assertEquals("Geplant für 30.12.99, 20:00", Fmt.ago(at, "2099-12-30 19:00"))
        val planned = VideoItem(id = "aaaaaaaaaaa", title = "Stream", isUpcoming = true, uploadedAt = at)
        assertEquals(true, planned.notStarted)
        // Gemerkt, und die Zeit ist inzwischen vorbei
        assertEquals(false, planned.copy(uploadedAt = System.currentTimeMillis() - 1000).notStarted)
    }

    @Test
    fun startTimes() {
        assertEquals(90L, startSecondsOf("https://youtu.be/dQw4w9WgXcQ?t=90"))
        assertEquals(90L, startSecondsOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=90s"))
        assertEquals(90L, startSecondsOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=1m30s&si=x"))
        assertEquals(3723L, startSecondsOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ#t=1h2m3s"))
        assertEquals(60L, startSecondsOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=1m"))
        assertNull(startSecondsOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(startSecondsOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ&feature=share"))
    }

    @Test
    fun videoIds() {
        assertEquals("dQw4w9WgXcQ", videoIdOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s"))
        assertEquals("dQw4w9WgXcQ", videoIdOf("https://youtu.be/dQw4w9WgXcQ?si=abc"))
        assertEquals("dQw4w9WgXcQ", videoIdOf("https://youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", videoIdOf("https://m.youtube.com/live/dQw4w9WgXcQ"))
        assertNull(videoIdOf("https://www.youtube.com/@kanal"))
    }

    @Test
    fun channelKeys() {
        assertEquals(
            "UCuAXFkgsw1L7xaCfnd5JJOw",
            channelKey("https://www.youtube.com/channel/UCuAXFkgsw1L7xaCfnd5JJOw/videos"),
        )
        assertEquals(channelKey("https://www.youtube.com/@Kanal/"), channelKey("https://www.youtube.com/@kanal"))
    }

    @Test
    fun channelPages() {
        val id = "https://www.youtube.com/channel/UCuAXFkgsw1L7xaCfnd5JJOw"
        // In den Listen „Live“ und „Shorts“ eines Kanals hängt der Tab an der Adresse
        assertEquals(id, channelPage("$id/streams"))
        assertEquals(id, channelPage("$id/shorts"))
        assertEquals(id, channelPage(id))
        assertEquals("https://www.youtube.com/@kanal", channelPage("https://www.youtube.com/@kanal/videos"))
        assertEquals("https://www.youtube.com/@shorts", channelPage("https://www.youtube.com/@shorts"))
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", channelPage("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(channelPage(null))
    }

    @Test
    fun storedLiveStreams() {
        // „LIVE“ galt nur, als der Stream lief – im Verlauf stand es noch Wochen später daran
        val live = VideoItem(id = "aaaaaaaaaaa", title = "Stream", isLive = true, viewCount = 1200)
        assertEquals(live.copy(isLive = false, viewCount = -1, durationSec = -1), live.asStored())
        val normal = VideoItem(id = "bbbbbbbbbbb", title = "Video", viewCount = 5)
        assertEquals(normal, normal.asStored())
    }

    @Test
    fun commentDates() {
        val at = System.currentTimeMillis() - 800 * 86_400_000L
        assertEquals("vor 2 Jahren (bearbeitet)", YouTubeRepo.commentDate(at, "2 years ago (edited)"))
        assertEquals("vor 2 Jahren", YouTubeRepo.commentDate(at, "2 years ago"))
        assertEquals("2 years ago (edited)", YouTubeRepo.commentDate(null, "2 years ago (edited)"))
    }

    @Test
    fun interleave() {
        val mixed = HomeFeed.interleave(listOf(listOf(1, 2, 3, 4), listOf(10, 20)), weights = listOf(2, 1))
        assertEquals(listOf(1, 2, 10, 3, 4, 20), mixed)
    }

    @Test
    fun shortsFilter() {
        val normal = VideoItem(id = "aaaaaaaaaaa", title = "Langes Video", durationSec = 600)
        val short = VideoItem(id = "bbbbbbbbbbb", title = "Kurz", isShort = true)
        val tagged = VideoItem(id = "ccccccccccc", title = "Witzig #Shorts", durationSec = 45)
        val list = listOf(normal, short, tagged)
        assertEquals(list, list.filterShorts(enabled = true))
        assertEquals(listOf(normal), list.filterShorts(enabled = false))
    }

    @Test
    fun versionCompare() {
        assertEquals(true, Updater.isNewer("0.1.10", "0.1.9"))
        assertEquals(true, Updater.isNewer("v0.2.0", "0.1.99"))
        assertEquals(false, Updater.isNewer("0.1.5", "0.1.5"))
        assertEquals(false, Updater.isNewer("0.1.4", "0.1.5-debug"))
    }

    @Test
    fun unavailableVideos() {
        // Gelöscht oder privat: In einer Playlist geht es mit dem nächsten weiter …
        assertEquals(true, YouTubeRepo.isUnavailable(PrivateContentException("privat")))
        assertEquals(true, YouTubeRepo.isUnavailable(ContentNotAvailableException("LIVE_STREAM_OFFLINE")))
        // … bei Bot-Sperre oder ohne Netz nicht – da ginge keins
        assertEquals(false, YouTubeRepo.isUnavailable(ContentNotAvailableException("Got error LOGIN_REQUIRED: bestätige, dass du kein Bot bist")))
        assertEquals(false, YouTubeRepo.isUnavailable(java.io.IOException("offline")))
    }
}
