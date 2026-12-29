package de.abilas.gxtube.player

import android.net.Uri
import androidx.media3.common.Format
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.ParsingLoadable
import java.io.InputStream

/**
 * Tonspuren im HLS-Manifest von YouTube (Notlösung für Videos und alle Livestreams).
 *
 * YouTube markiert dort keine Spur als Standard (überall DEFAULT=NO), auch nicht das Original. ExoPlayer nahm dann
 * die Sprache des Handys: Musste die App mitten im Video auf das Manifest ausweichen, sprang der Ton von Englisch auf
 * die deutsche Synchronfassung. Deshalb wird das Original schon beim Lesen zum Standard, und der Name jeder Spur
 * bekommt ihre audioTrackId von YouTube vorangestellt – daran findet PlayerController die gewählte wieder.
 */
object HlsAudio {
    /** Tonspur aus dem Manifest: [id] wie AudioStream.audioTrackId ("en-US.4"), [name] von YouTube ("American English - original"). */
    data class Track(val id: String, val name: String) {
        val original get() = isOriginal(id, name)
        val descriptive get() = name.contains("descripti", true)
    }

    private const val SEPARATOR = '|'
    private val trackId = Regex("""[:,]YT-EXT-AUDIO-CONTENT-ID="([^"|]+)"""")
    private val trackName = Regex("""([:,]NAME=")([^"]*)"""")
    private val trackDefault = Regex("""([:,]DEFAULT=)(YES|NO)\b""")

    private fun isOriginal(id: String, name: String) = id.endsWith(".4") || name.endsWith("original", true)

    /** Master-Playlist mit Original als Standard; alles andere (auch Playlists ohne diese Angaben) bleibt, wie es ist. */
    internal fun mark(playlist: String): String {
        val audio = playlist.lineSequence().filter { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") }
        fun idOf(line: String) = trackId.find(line)?.groupValues?.get(1)
        fun nameOf(line: String) = trackName.find(line)?.groupValues?.get(2).orEmpty()
        if (audio.none { idOf(it) != null }) return playlist
        val known = audio.any { line -> idOf(line)?.let { isOriginal(it, nameOf(line)) } == true }
        return playlist.lineSequence().joinToString("\n") { line ->
            val id = if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO")) idOf(line) else null
            if (id == null) return@joinToString line
            val default = if (isOriginal(id, nameOf(line))) "YES" else "NO"
            trackName.replace(line) { m -> "${m.groupValues[1]}$id$SEPARATOR${m.groupValues[2]}\"" }
                .let { l -> if (known) trackDefault.replace(l) { m -> m.groupValues[1] + default } else l }
        }
    }

    /** Welche Tonspur von YouTube ist [format]? null, wenn das Manifest es nicht sagt (nur eine Spur, DASH). */
    fun trackOf(format: Format): Track? {
        val label = format.label ?: return null
        val at = label.indexOf(SEPARATOR)
        return if (at > 0) Track(label.substring(0, at), label.substring(at + 1)) else null
    }

    class ParserFactory : HlsPlaylistParserFactory {
        private val default = DefaultHlsPlaylistParserFactory()

        override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> {
            val parser = default.createPlaylistParser()
            return ParsingLoadable.Parser { uri: Uri, input: InputStream ->
                parser.parse(uri, mark(input.readBytes().toString(Charsets.UTF_8)).byteInputStream())
            }
        }

        override fun createPlaylistParser(
            multivariantPlaylist: HlsMultivariantPlaylist,
            previousMediaPlaylist: HlsMediaPlaylist?,
        ): ParsingLoadable.Parser<HlsPlaylist> = default.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist)
    }
}
