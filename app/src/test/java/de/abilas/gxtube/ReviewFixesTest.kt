package de.abilas.gxtube

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import de.abilas.gxtube.data.AccountException
import de.abilas.gxtube.data.DeArrow
import de.abilas.gxtube.data.Paged
import de.abilas.gxtube.data.TwitchFollow
import de.abilas.gxtube.data.YouTubeRepo
import de.abilas.gxtube.data.isYouTubeUrl
import de.abilas.gxtube.data.videoIdOf
import de.abilas.gxtube.player.StreamResolver
import de.abilas.gxtube.twitch.ChatCommands
import de.abilas.gxtube.twitch.ChatMessage
import de.abilas.gxtube.twitch.ChatPart
import de.abilas.gxtube.twitch.Irc
import de.abilas.gxtube.twitch.ReplayBuffer
import de.abilas.gxtube.twitch.ReplayMessage
import de.abilas.gxtube.twitch.ReplayPage
import de.abilas.gxtube.twitch.TwitchChannel
import de.abilas.gxtube.twitch.TwitchException
import de.abilas.gxtube.twitch.TwitchFollows
import de.abilas.gxtube.twitch.durationText
import de.abilas.gxtube.twitch.twitchErrorText
import de.abilas.gxtube.ui.components.PagedList
import de.abilas.gxtube.ui.components.nearEnd
import de.abilas.gxtube.ui.components.retryPause
import de.abilas.gxtube.ui.twitch.linkified
import de.abilas.gxtube.util.catching
import de.abilas.gxtube.util.isOffline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.services.youtube.ItagItem
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import java.io.IOException
import java.net.UnknownHostException

/** Fehler aus der Durchsicht vom Dezember 2026 – damit sie nicht wiederkommen. */
class ReviewFixesTest {

    // ---------------------------------------------------------------- Chat

    @Test
    fun durations() {
        assertEquals("1 Sekunde", durationText(1))
        assertEquals("45 Sekunden", durationText(45))
        assertEquals("1 Minute", durationText(60))
        assertEquals("10 Minuten", durationText(600))
        assertEquals("1 Stunde", durationText(3600))
        assertEquals("1 Tag", durationText(86_400))
        assertEquals("14 Tage", durationText(14 * 86_400))
    }

    /** Twitch versteht "/followers 30" als 30 Minuten, "/timeout name 30" als 30 Sekunden. */
    @Test
    fun durationUnitWithoutLetter() {
        assertEquals(30, ChatCommands.parseDuration("30"))
        assertEquals(1800, ChatCommands.parseDuration("30", unit = 'm'))
        assertEquals(30, ChatCommands.parseDuration("30s", unit = 'm'))
        assertEquals(86_400, ChatCommands.parseDuration("1d", unit = 'm'))
    }

    @Test
    fun linksWithBrackets() {
        val wiki = "https://de.wikipedia.org/wiki/Python_(Programmiersprache)"
        assertEquals(listOf(ChatPart.Link(wiki)), Irc.parts(wiki, null, emptyMap()))
        assertEquals(wiki, Irc.trimLink("$wiki)."))
        assertEquals("twitch.tv/abc", Irc.trimLink("twitch.tv/abc),"))
        assertEquals("", Irc.trimLink("...)"))
    }

    /** Ein Kanal, den man abwählt, während sein Live-Status lädt, darf nicht zurückkommen. */
    @Test
    fun followsAreNotReAdded() {
        // Feste Zeit: sonst trägt jeder Eintrag die aktuelle ein, und der Vergleich scheitert ab und zu um 1 ms
        val follows = listOf(TwitchFollow("a", "1", "A", addedAt = 5), TwitchFollow("b", null, "b", addedAt = 6))
        val status = listOf(TwitchChannel("b", "2", "Bee", "bild"), TwitchChannel("weg", "3", "Weg", null))
        assertEquals(
            listOf(TwitchFollow("a", "1", "A", addedAt = 5), TwitchFollow("b", "2", "Bee", "bild", addedAt = 6)),
            TwitchFollows.merged(follows, status, add = false),
        )
        assertEquals(listOf("a", "b", "weg"), TwitchFollows.merged(follows, status, add = true).map { it.login })
    }

    // ---------------------------------------------------------------- Chat-Wiedergabe

    private fun message(at: Int) = ReplayMessage(at, ChatMessage(id = "$at", parts = emptyList()))

    @Test
    fun replayLoadsOnlyWhenNeeded() {
        val b = ReplayBuffer()
        assertTrue(b.needsLoad(100, 0))
        // Ruhige Stelle: nichts gefunden, es geht aber weiter hinten weiter
        b.load(ReplayPage(emptyList(), "c1"), from = 70, pos = 100, now = 0)
        assertFalse("ein leeres Ergebnis nicht bei jedem Schritt neu laden", b.needsLoad(101, 700))
        assertTrue("zurückgespult", b.needsLoad(10, 700))
        assertTrue("weit vorgespult", b.needsLoad(500, 700))
    }

    @Test
    fun replayKeepsMessagesAtTheEnd() {
        val b = ReplayBuffer()
        b.load(ReplayPage(listOf(message(100), message(110)), null), from = 70, pos = 100, now = 0)
        assertFalse("Chat zu Ende: nicht dauernd neu fragen", b.needsLoad(400, 30_000))
        assertTrue("aber ab und zu – der Stream kann noch laufen", b.needsLoad(400, 61_000))
        b.load(ReplayPage(emptyList(), null), from = 370, pos = 400, now = 61_000)
        assertEquals("nichts Neues: das Gezeigte bleibt", 2, b.messages.size)
        assertFalse(b.needsLoad(401, 62_000))
        b.load(ReplayPage(listOf(message(480)), null), from = 470, pos = 500, now = 125_000)
        assertEquals(listOf(480), b.messages.map { it.offset })
    }

    @Test
    fun replayForgetsOldMessages() {
        val b = ReplayBuffer()
        b.load(ReplayPage((0..4000).map(::message), "c"), from = 0, pos = 4000, now = 0)
        b.trim(4000)
        assertEquals(3400, b.messages.first().offset)
        assertEquals(3400, b.start)
        assertTrue(b.needsLoad(3000, 1))
    }

    // ---------------------------------------------------------------- Links und Texte

    @Test
    fun videoIdsAndHosts() {
        assertEquals("dQw4w9WgXcQ", videoIdOf("https://youtu.be/dQw4w9WgXcQ"))
        assertNull("zu lang ist keine Video-ID", videoIdOf("https://www.youtube.com/embed/videoseries123"))
        assertTrue(isYouTubeUrl("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(isYouTubeUrl("https://youtu.be/dQw4w9WgXcQ"))
        assertTrue(isYouTubeUrl("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"))
        assertFalse(isYouTubeUrl("https://example.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(isYouTubeUrl("https://youtube.com.example.org/watch?v=dQw4w9WgXcQ"))
        assertFalse(isYouTubeUrl("https://notyoutube.com/watch?v=dQw4w9WgXcQ"))
    }

    @Test
    fun deArrowTitles() {
        assertEquals("Der iPhone Test", DeArrow.cleanTitle(">Der >iPhone  Test"))
        assertEquals("A > B", DeArrow.cleanTitle("A > B"))
    }

    @Test
    fun ownMessagesInsteadOfNoConnection() {
        assertEquals("Twitch-Anmeldung abgelaufen", YouTubeRepo.errorText(TwitchException("Twitch-Anmeldung abgelaufen")))
        assertEquals("Bitte neu anmelden", YouTubeRepo.errorText(AccountException("Bitte neu anmelden")))
        assertTrue(YouTubeRepo.errorText(UnknownHostException("youtube.com")).startsWith("Keine Verbindung zu YouTube"))
        assertEquals("Kanal gibt es nicht", twitchErrorText(TwitchException("Kanal gibt es nicht")))
        assertTrue(twitchErrorText(UnknownHostException("gql.twitch.tv")).startsWith("Keine Verbindung zu Twitch"))
    }

    /** "__" ist Markdown für fett, gehört aber auch zu Namen und Adressen. */
    @Test
    fun underscoresInLinksStay() {
        val t = linkified("__Fett__ und **auch** https://twitch.tv/foo__bar von foo__bar", Color.Red)
        assertEquals("Fett und auch https://twitch.tv/foo__bar von foo__bar", t.text)
        val urls = t.getLinkAnnotations(0, t.length).map { (it.item as LinkAnnotation.Url).url }
        assertEquals(listOf("https://twitch.tv/foo__bar"), urls)
    }

    // ---------------------------------------------------------------- Player

    private fun audio(track: String?) = AudioStream.Builder()
        .setId("140")
        .setContent("https://rr1---sn-test.googlevideo.com/videoplayback?itag=140", true)
        .setMediaFormat(MediaFormat.M4A)
        .setDeliveryMethod(DeliveryMethod.PROGRESSIVE_HTTP)
        .setItagItem(ItagItem.getItag(140))
        .setAudioTrackId(track)
        .build()

    /** Alle Tonspuren haben dieselbe Format-Nummer – im Zwischenspeicher dürfen sie sich nicht vermischen. */
    @Test
    fun cacheKeyPerAudioTrack() {
        assertNotEquals(StreamResolver.cacheKey("v", audio("de.3")), StreamResolver.cacheKey("v", audio("en.4")))
        assertEquals(StreamResolver.cacheKey("v", audio("de.3")), StreamResolver.cacheKey("v", audio("de.3")))
    }

    // ---------------------------------------------------------------- Listen

    @Test
    fun nearEndFiresAgainForLongerLists() {
        assertEquals(-1, nearEnd(5, 40, 6))
        assertEquals(40, nearEnd(36, 40, 6))
        assertEquals("kurze neue Seite, immer noch am Ende", 42, nearEnd(38, 42, 6))
        assertEquals(-1, nearEnd(null, 0, 6))
    }

    /** Nur ohne Netz wartet der Player von selbst auf das Netz – nicht bei einer Absage von YouTube oder Twitch. */
    @Test
    fun offlineErrors() {
        assertTrue(isOffline(java.net.UnknownHostException("gql.twitch.tv")))
        assertTrue(isOffline(RuntimeException("NewPipe", IOException(java.net.ConnectException("Network is unreachable")))))
        assertTrue(isOffline(java.net.SocketTimeoutException("timeout")))
        assertFalse(isOffline(de.abilas.gxtube.twitch.TwitchException("Kanal ist offline", "offline")))
        assertFalse(isOffline(IOException("HTTP 403")))
    }

    @Test
    fun retryPauseGrows() {
        assertEquals(listOf(0L, 2000L, 4000L, 8000L, 16_000L, 30_000L, 30_000L), (0..6).map(::retryPause))
    }

    @Test
    fun listTriesFailedPageAgain() = runBlocking {
        var calls = 0
        val list = PagedList<String>(this, pause = { 0 }) { it }
        list.start {
            Paged(listOf("a")) {
                if (++calls == 1) throw IOException("kein Netz")
                Paged(listOf("a", "b"), null)
            }
        }
        settle { !list.loading }
        list.loadMore()
        settle { !list.loading }
        assertTrue("nach einem Fehler ist die Liste nicht zu Ende", list.hasMore)
        assertEquals(listOf("a"), list.items)
        list.loadMore()
        settle { !list.loading }
        assertEquals(listOf("a", "b"), list.items)
        assertFalse(list.hasMore)
    }

    @Test
    fun listSkipsPagesWithoutNews() = runBlocking {
        val list = PagedList<String>(this, pause = { 0 }) { it }
        list.start { Paged(listOf("a")) { Paged(listOf("a")) { Paged(emptyList()) { Paged(listOf("b"), null) } } } }
        settle { !list.loading }
        list.loadMore()
        settle { !list.loading }
        assertEquals(listOf("a", "b"), list.items)
        // ... aber nicht endlos
        var calls = 0
        fun same(): Paged<String> = Paged(listOf("x")) { calls++; same() }
        list.start { same() }
        settle { !list.loading }
        list.loadMore()
        settle { !list.loading }
        assertEquals(5, calls)
        assertFalse(list.hasMore)
    }

    /** Neu laden, während eine alte Seite noch lädt: die alte darf weder Einträge noch den Lade-Zustand ändern. */
    @Test
    fun reloadReplacesRunningPage() = runBlocking {
        val old = CompletableDeferred<Unit>()
        val fresh = CompletableDeferred<Unit>()
        var started = 0
        val list = PagedList<String>(this, pause = { 0 }) { it }
        list.start {
            if (++started == 2) fresh.await()
            Paged(listOf("n$started")) {
                old.await()
                Paged(listOf("alt"), null)
            }
        }
        settle { !list.loading }
        list.loadMore()
        yield()
        list.reload()
        old.complete(Unit)
        repeat(10) { yield() }
        assertTrue("das neue Laden läuft noch", list.loading && list.refreshing)
        fresh.complete(Unit)
        settle { !list.loading }
        assertEquals(listOf("n2"), list.items)
        assertFalse(list.refreshing)
    }

    @Test
    fun cancellationIsNoError() = runBlocking {
        var message: String? = null
        val job: Job = launch {
            catching { CompletableDeferred<Unit>().await() }.onFailure { message = "Import fehlgeschlagen: ${it.message}" }
            message = "lief weiter"
        }
        yield()
        job.cancel()
        job.join()
        assertNull(message)
        assertTrue(catching { throw IOException("x") }.isFailure)
    }

    private suspend fun settle(done: () -> Boolean) {
        repeat(1000) {
            yield()
            if (done()) return
        }
        throw AssertionError("wird nicht fertig")
    }
}
