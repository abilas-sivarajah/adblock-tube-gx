package de.abilas.gxtube

import de.abilas.gxtube.twitch.ChannelEvent
import de.abilas.gxtube.twitch.ChannelEvents
import de.abilas.gxtube.twitch.TwitchEvents
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ChannelEventsTest {

    private val now = Instant.parse("2026-12-07T12:00:00Z").toEpochMilli()

    private fun quoted(s: String) = Json.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(s))

    @Test
    fun readsHermesAndPubSubFrames() {
        val inner = """{"type":"raid_update_v2"}"""
        val hermes = """{"notification":{"subscription":{"id":"gx-raid.1"},"type":"pubsub","pubsub":${quoted(inner)}},"id":"x","type":"notification"}"""
        assertEquals("gx-raid.1" to inner, ChannelEvents.hermesNotification(hermes))
        assertNull(ChannelEvents.hermesNotification("""{"type":"keepalive"}"""))
        assertNull(ChannelEvents.hermesNotification("kaputt"))

        val pubsub = """{"type":"MESSAGE","data":{"topic":"raid.1","message":${quoted(inner)}}}"""
        assertEquals("raid.1" to inner, ChannelEvents.pubSubMessage(pubsub))
        assertNull(ChannelEvents.pubSubMessage("""{"type":"RESPONSE","error":""}"""))
    }

    @Test
    fun readsRaid() {
        val msg = """{"type":"raid_update_v2","raid":{"id":"r1","creator_id":"1","source_id":"1","target_id":"2","target_login":"Zielkanal",
            "target_display_name":"ZielKanal","target_profile_image":"https://img/%s.png","transition_jitter_seconds":3,"force_raid_now_seconds":90,"viewer_count":1234}}"""
        val e = ChannelEvents.parse("raid.1", msg, now) as ChannelEvent.Raid
        assertEquals(ChannelEvent.RaidKind.UPDATE, e.kind)
        assertEquals("1", e.channelId)
        assertEquals("zielkanal", e.raid.login)
        assertEquals("ZielKanal", e.raid.name)
        assertEquals("https://img/70x70.png", e.raid.avatar)
        assertEquals(1234L, e.raid.viewers)
        assertEquals(now + 90_000, e.raid.endsAt)

        val go = ChannelEvents.parse("raid.1", msg.replace("raid_update_v2", "raid_go_v2"), now) as ChannelEvent.Raid
        assertEquals(ChannelEvent.RaidKind.GO, go.kind)
        val cancel = ChannelEvents.parse("raid.1", """{"type":"raid_cancel_v2","raid":{"id":"r1"}}""", now) as ChannelEvent.Raid
        assertEquals(ChannelEvent.RaidKind.CANCEL, cancel.kind)
        // Ungültiges Ziel, unbekanntes Thema
        assertNull(ChannelEvents.parse("raid.1", msg.replace("Zielkanal", "../böse"), now))
        assertNull(ChannelEvents.parse("whispers.1", msg, now))
    }

    @Test
    fun readsPredictionFromPubSubAndGql() {
        val msg = """{"type":"event-updated","data":{"timestamp":"2026-12-07T11:13:07Z","event":{"id":"p1","channel_id":"1",
            "created_at":"2026-12-07T11:07:04.117787441Z","ended_at":null,"locked_at":null,
            "outcomes":[{"id":"a","color":"BLUE","title":"Ja","total_points":2843276,"total_users":128,"top_predictors":[]},
                        {"id":"b","color":"PINK","title":"Nein","total_points":5954617,"total_users":192}],
            "prediction_window_seconds":600,"status":"ACTIVE","title":"Schafft er es?","winning_outcome_id":null}}}"""
        val p = (ChannelEvents.parse("predictions-channel-v1.1", msg, now) as ChannelEvent.Prediction).prediction
        assertEquals("Schafft er es?", p.title)
        assertTrue(p.open)
        assertEquals(listOf(true, false), p.outcomes.map { it.blue })
        assertEquals(2843276L + 5954617L, p.totalPoints)
        assertEquals(Instant.parse("2026-12-07T11:17:04.117Z").toEpochMilli(), p.closesAt)
        assertNull(p.winner)

        val resolved = (ChannelEvents.parse("predictions-channel-v1.1", msg.replace("\"ACTIVE\"", "\"RESOLVED\"").replace("\"winning_outcome_id\":null", "\"winning_outcome_id\":\"b\""), now) as ChannelEvent.Prediction).prediction
        assertTrue(resolved.ended)
        assertEquals("b", resolved.winner)

        val gql = Json.parseToJsonElement(
            """{"id":"p1","title":"Schafft er es?","status":"LOCKED","createdAt":"2026-12-07T11:07:04Z","predictionWindowSeconds":600,"winningOutcome":null,
               "outcomes":[{"id":"a","title":"Ja","color":"BLUE","totalPoints":10,"totalUsers":1},{"id":"b","title":"Nein","color":"PINK","totalPoints":30,"totalUsers":2}]}""",
        ).jsonObject
        val g = ChannelEvents.predictionFromGql(gql)!!
        assertFalse(g.open)
        assertEquals(40L, g.totalPoints)
    }

    @Test
    fun readsPolls() {
        val msg = """{"type":"POLL_UPDATE","data":{"poll":{"poll_id":"u1","owned_by":"1","title":"Welches Spiel?","started_at":"2026-12-07T11:59:00Z",
            "duration_seconds":120,"status":"ACTIVE","choices":[{"choice_id":"c1","title":"A","votes":{"total":7,"bits":0},"total_voters":7},
            {"choice_id":"c2","title":"B","votes":{"total":3},"total_voters":3}],"votes":{"total":10},"total_voters":10,"remaining_duration_milliseconds":60000}}}"""
        val p = (ChannelEvents.parse("polls.1", msg, now) as ChannelEvent.Poll).poll
        assertTrue(p.open)
        assertEquals(10L, p.totalVotes)
        assertEquals(now + 60_000, p.endsAt)

        val done = (ChannelEvents.parse("polls.1", msg.replace("POLL_UPDATE", "POLL_COMPLETE").replace("\"ACTIVE\"", "\"COMPLETED\""), now) as ChannelEvent.Poll).poll
        assertFalse(done.open)
        assertNull(done.endsAt)
        val archived = (ChannelEvents.parse("polls.1", msg.replace("POLL_UPDATE", "POLL_ARCHIVE"), now) as ChannelEvent.Poll).poll
        assertTrue(archived.gone)
        assertNull(ChannelEvents.apply(TwitchEvents.State(poll = p), ChannelEvent.Poll(archived)).poll)
    }

    @Test
    fun readsPinnedMessages() {
        val pin = """{"type":"pin-message","data":{"id":"pin1","pinned_by":{"id":"9","display_name":"Mod"},
            "message":{"id":"m1","sender":{"id":"5","display_name":"Streamer","chat_color":"#FF0000","badges":[]},
            "content":{"text":"Hallo zusammen","fragments":[]},"type":"MOD","starts_at":1796644800,"ends_at":1796645100,"sent_at":1796644800}}}"""
        val m = (ChannelEvents.parse("pinned-chat-updates-v1.1", pin, now) as ChannelEvent.Pin).message
        assertEquals("pin1", m.id)
        assertEquals("Streamer", m.sender)
        assertEquals("#FF0000", m.color)
        assertEquals("Mod", m.pinnedBy)
        assertEquals(1796645100_000L, m.endsAt)

        var s = ChannelEvents.apply(TwitchEvents.State(), ChannelEvent.Pin(m))
        val upd = ChannelEvents.parse("pinned-chat-updates-v1.1", """{"type":"update-message","data":{"id":"pin1","message_id":"m1","ends_at":0}}""", now)
        s = ChannelEvents.apply(s, upd!!)
        assertNull(s.pinned!!.endsAt)
        // Fremde ID löst nichts
        s = ChannelEvents.apply(s, ChannelEvent.Unpin("anders"))
        assertEquals("pin1", s.pinned?.id)
        s = ChannelEvents.apply(s, ChannelEvents.parse("pinned-chat-updates-v1.1", """{"type":"unpin-message","data":{"id":"pin1","reason":"UNPIN"}}""", now)!!)
        assertNull(s.pinned)

        val gql = Json.parseToJsonElement(
            """{"id":"pin2","endsAt":null,"pinnedBy":{"displayName":"Fossabot"},
               "pinnedMessage":{"content":{"text":"Prime verknüpfen"},"sender":{"login":"fossabot","displayName":"Fossabot","chatColor":"#1976D2"}}}""",
        ).jsonObject
        val g = ChannelEvents.pinnedFromGql(gql)!!
        assertEquals("Prime verknüpfen", g.text)
        assertNull(g.endsAt)
    }

    @Test
    fun raidStateFollowsKinds() {
        val r = ChannelEvents.parse("raid.1", """{"type":"raid_go_v2","raid":{"id":"r1","target_login":"ziel","target_display_name":"Ziel","force_raid_now_seconds":0,"viewer_count":5}}""", now)!!
        val s = ChannelEvents.apply(TwitchEvents.State(), r)
        assertTrue(s.raidGo)
        assertEquals("ziel", s.raid?.login)
        assertNull(ChannelEvents.apply(s, ChannelEvents.parse("raid.1", """{"type":"raid_cancel_v2","raid":{"id":"r1"}}""", now)!!).raid)
    }
}
