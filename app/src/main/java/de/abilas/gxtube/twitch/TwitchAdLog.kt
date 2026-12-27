package de.abilas.gxtube.twitch

import de.abilas.gxtube.BuildConfig
import de.abilas.gxtube.data.Settings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Protokoll des Werbeblockers (Einstellungen → Twitch → „Protokoll kopieren“): seine letzten Meldungen, gleiche
 * hintereinander zusammengefasst – ohne Playlists, Kopfzeilen (Konto) und Proxy-Zugangsdaten.
 */
object TwitchAdLog {
    private class Line(val at: Long, var last: Long, val text: String, var count: Int)

    private const val MAX = 400
    private val lines = ArrayDeque<Line>()

    val size: Int get() = synchronized(lines) { lines.size }

    fun add(event: TwitchAdBlock.Event) {
        // Zeitpunkte darin ändern sich bei jeder Abfrage – sonst wäre jede eine eigene Zeile
        val text = when (event) {
            is TwitchAdBlock.Event.Masked -> if (event.hold) "Schwarzes Bild" + (if (event.archive) " (Aufzeichnung holt auf)" else "") else "Werbung verdeckt"
            is TwitchAdBlock.Event.Archive -> if (event.on) "Aufzeichnung an" else "Aufzeichnung aus"
            is TwitchAdBlock.Event.Result -> "Quelle ${event.type}: ${event.result}" + if (event.detail.isEmpty()) "" else " (${event.detail})"
            is TwitchAdBlock.Event.Note -> event.text
            else -> event.toString()
        }
        add(text, System.currentTimeMillis())
    }

    internal fun add(text: String, at: Long) {
        val line = redact(text)
        synchronized(lines) {
            val prev = lines.lastOrNull()
            if (prev?.text == line) {
                prev.count++
                prev.last = at
                return
            }
            lines.addLast(Line(at, at, line, 1))
            if (lines.size > MAX) lines.removeFirst()
        }
    }

    internal fun clear() = synchronized(lines) { lines.clear() }

    /** Proxy-Adressen ohne Zugangsdaten (httpproxy://user:pass@host → httpproxy://…@host) */
    internal fun redact(text: String) = text.replace(Regex("(httpproxy://)[^\\s,;/]*@", RegexOption.IGNORE_CASE), "$1…@")

    fun text(s: Settings, channel: String?, loggedIn: Boolean): String {
        fun on(v: Boolean) = if (v) "an" else "aus"
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.GERMANY)
        val head = listOf(
            "GX Tube Android ${BuildConfig.VERSION_NAME} – Protokoll des Twitch-Werbeblockers, " +
                SimpleDateFormat("d.M.yyyy, HH:mm", Locale.GERMANY).format(Date()),
            "Proxy: ${s.twitchProxyMode} ${redact(s.twitchProxyUrl).ifBlank { "(Standard: luminous.dev)" }} · Ad-Spoofing: ${on(s.twitchAdSpoofing)} · " +
                "Aufzeichnung: ${on(s.twitchArchive)} · HEVC/AV1: ${on(s.twitchEnhanced)} · angemeldet: ${if (loggedIn) "ja" else "nein"}",
            channel?.let { "Twitch: $it" } ?: "Gerade kein Twitch-Stream offen",
            "",
        )
        val body = synchronized(lines) {
            lines.map { "${time.format(Date(it.at))} ${it.text}" + if (it.count > 1) " (${it.count}×, bis ${time.format(Date(it.last))})" else "" }
        }
        return (head + body).joinToString("\n")
    }
}
