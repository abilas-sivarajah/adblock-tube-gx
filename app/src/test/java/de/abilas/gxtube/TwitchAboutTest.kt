package de.abilas.gxtube

import de.abilas.gxtube.twitch.TwitchApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class TwitchAboutTest {

    private val now = Instant.parse("2026-12-07T12:00:00Z").toEpochMilli()

    private val user = Json.parseToJsonElement(
        """
        {"id":"1","description":"  Hallo! ",
         "panels":[
           {"id":"p1","type":"DEFAULT","title":"Discord","description":"Komm rein","imageURL":"http://img/a.png","linkURL":"https://discord.gg/x"},
           {"id":"p2","type":"EXTENSION"},
           {"id":"p3","type":"DEFAULT","title":"","description":"","imageURL":null,"linkURL":"javascript:alert(1)"},
           {"id":"p4","type":"DEFAULT","title":"Regeln","description":"Sei nett","imageURL":null,"linkURL":"javascript:alert(1)"}
         ],
         "lastBroadcast":{"startedAt":"2026-12-06T18:00:00Z","title":"Gestern","game":{"id":"9","name":"minecraft","displayName":"Minecraft"}},
         "channel":{"schedule":{"segments":[
           {"id":"s3","startAt":"2026-12-09T18:00:00Z","endAt":"2026-12-09T22:00:00Z","title":"Später","isCancelled":false,"categories":[]},
           {"id":"s1","startAt":"2026-12-01T18:00:00Z","endAt":"2026-12-01T22:00:00Z","title":"Vorbei","isCancelled":false,"categories":null},
           {"id":"s2","startAt":"2026-12-08T18:00:00Z","endAt":null,"title":"Morgen","isCancelled":true,
            "categories":[{"id":"7","name":"just chatting","displayName":"Just Chatting"}]}
         ]}}}
        """.trimIndent(),
    ).jsonObject

    @Test
    fun readsPanelsSafely() {
        val a = TwitchApi.aboutFrom(user, now)
        assertEquals("Hallo!", a.description)
        // Nur Standard-Panels mit Inhalt; Bilder auf https, keine javascript:-Links
        assertEquals(listOf("p1", "p4"), a.panels.map { it.id })
        assertEquals("https://img/a.png", a.panels[0].image)
        assertEquals("https://discord.gg/x", a.panels[0].link)
        assertNull(a.panels[1].link)
    }

    @Test
    fun readsScheduleInOrderWithoutPast() {
        val a = TwitchApi.aboutFrom(user, now)
        assertEquals(listOf("s2", "s3"), a.schedule.map { it.id })
        assertTrue(a.schedule[0].cancelled)
        assertEquals("Just Chatting", a.schedule[0].category?.displayName)
        assertNull(a.schedule[1].category)
    }

    @Test
    fun readsLastBroadcast() {
        val a = TwitchApi.aboutFrom(user, now)
        assertEquals("Gestern", a.lastLive?.title)
        assertEquals("Minecraft", a.lastLive?.game?.displayName)
    }
}
