package de.abilas.gxtube

import de.abilas.gxtube.player.StreamResolver
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.services.youtube.ItagItem
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType

/**
 * Wann ein Video abspielbar ist – früher endeten Videos ohne einzelne Spuren (nur HLS-Manifest) und Videos mit
 * OTF-Spuren mit "Keine abspielbaren Streams gefunden".
 */
class StreamResolverTest {

    private fun info(type: StreamType = StreamType.VIDEO_STREAM) =
        StreamInfo(0, "https://www.youtube.com/watch?v=abc", "https://www.youtube.com/watch?v=abc", type, "abc", "Test", 0)

    private fun audio(isUrl: Boolean, delivery: DeliveryMethod) = AudioStream.Builder()
        .setId("140")
        .setContent("https://rr1---sn-test.googlevideo.com/videoplayback?itag=140", isUrl)
        .setMediaFormat(MediaFormat.M4A)
        .setDeliveryMethod(delivery)
        .setItagItem(ItagItem.getItag(140))
        .build()

    @Test
    fun nurHlsManifestIstAbspielbar() {
        val i = info().apply { hlsUrl = "https://manifest.googlevideo.com/api/manifest/hls_variant/id/abc" }
        assertTrue(StreamResolver.hasManifest(i))
        assertTrue(StreamResolver.playable(i))
    }

    @Test
    fun otfSpurenSindAbspielbar() {
        // OTF: DASH mit isUrl = false, Inhalt ist trotzdem die Adresse
        val i = info().apply { audioStreams = listOf(audio(isUrl = false, delivery = DeliveryMethod.DASH)) }
        assertFalse(StreamResolver.hasManifest(i))
        assertTrue(StreamResolver.playable(i))
    }

    @Test
    fun normaleSpurenSindAbspielbar() {
        val i = info().apply { audioStreams = listOf(audio(isUrl = true, delivery = DeliveryMethod.PROGRESSIVE_HTTP)) }
        assertTrue(StreamResolver.playable(i))
    }

    @Test
    fun ohneSpurenUndManifestNichtAbspielbar() {
        assertFalse(StreamResolver.playable(info()))
        // Livestream braucht ein Manifest
        val live = info(StreamType.LIVE_STREAM).apply { audioStreams = listOf(audio(isUrl = true, delivery = DeliveryMethod.DASH)) }
        assertFalse(StreamResolver.playable(live))
    }
}
