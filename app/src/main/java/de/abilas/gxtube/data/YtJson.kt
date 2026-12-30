package de.abilas.gxtube.data

import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject

/**
 * Kleine Helfer für YouTubes interne JSON-Antworten (youtubei/v1) – für das, was NewPipe nicht ausliest:
 * Sortier-Menüs, Chips, Kopfzeilen. Gesucht wird tolerant im ganzen Baum, weil YouTube die Verschachtelung
 * gern ändert.
 */
object YtJson {
    /** Erstes Objekt im Baum (Tiefensuche), auf das [match] passt. */
    fun findObject(node: Any?, match: (JsonObject) -> Boolean): JsonObject? {
        when (node) {
            is JsonObject -> {
                if (match(node)) return node
                for (v in node.values) findObject(v, match)?.let { return it }
            }
            is JsonArray -> for (v in node) findObject(v, match)?.let { return it }
        }
        return null
    }

    /** Alle Objekte im Baum, auf die [match] passt (ohne in Treffer hineinzusuchen). */
    fun findAll(node: Any?, match: (JsonObject) -> Boolean): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        fun walk(n: Any?) {
            when (n) {
                is JsonObject -> if (match(n)) out += n else n.values.forEach(::walk)
                is JsonArray -> n.forEach(::walk)
            }
        }
        walk(node)
        return out
    }

    /** Fortsetzungs-Token irgendwo unterhalb von [node]. */
    fun continuationToken(node: Any?): String? =
        findObject(node) { it.has("continuationCommand") }?.getObject("continuationCommand")?.getString("token")
            ?: findObject(node) { it.has("reloadContinuationData") }?.getObject("reloadContinuationData")?.getString("continuation")

    /** Text aus {simpleText}, {runs:[{text}]}, {content} oder einem einfachen String. */
    fun text(node: Any?): String? = when (node) {
        is String -> node
        is JsonObject -> node.getString("simpleText")
            ?: node.getString("content")
            ?: node.getArray("runs").takeIf { it.isNotEmpty() }?.joinToString("") { (it as? JsonObject)?.getString("text").orEmpty() }
        else -> null
    }?.trim()?.takeIf { it.isNotEmpty() }
}

/**
 * Aufrufzahlen so, wie YouTube sie in der eingestellten Sprache schreibt ("1,3 Mio. Aufrufe", "631.469 Aufrufe").
 * Gebraucht, wo die Antwort nicht auf Englisch kommt – NewPipe selbst liest nur "1.3M views".
 */
object ViewCounts {
    /** [words]: daran erkennt man Aufrufe und Zuschauer – "8 warten" oder "30.12.26, 11:00" sind keine. */
    private class Style(val decimal: Char, val units: Map<String, Double>, val words: List<String>)

    /** Die Sprachen aus den Einstellungen. Achtung: "B" heißt auf Englisch Milliarde, auf Türkisch Tausend. */
    private val styles = mapOf(
        "de" to Style(',', mapOf("tsd" to 1e3, "mio" to 1e6, "mrd" to 1e9), listOf("aufruf", "zuschauer")),
        "en" to Style('.', mapOf("k" to 1e3, "m" to 1e6, "b" to 1e9, "bn" to 1e9), listOf("view", "watching")),
        "tr" to Style(',', mapOf("b" to 1e3, "bin" to 1e3, "mn" to 1e6, "mr" to 1e9), listOf("görüntüleme", "izliyor", "izleyici")),
        "ta" to Style(
            '.',
            // Lakh (100.000) und Crore (10 Mio.) schreibt YouTube auf Tamil neben den internationalen Einheiten
            mapOf("ஆ" to 1e3, "ஆயிரம்" to 1e3, "மி" to 1e6, "பி" to 1e9, "லட்சம்" to 1e5, "கோடி" to 1e7),
            listOf("பார்வை", "பார்க்கிற"),
        ),
    )

    /** Zahl (auch mit Trennzeichen) und das Wort dahinter – dazwischen steht oft ein geschütztes Leerzeichen. */
    private val NUMBER = Regex("""(\d+(?:[.,]\d+)*)[\s\u00A0\u202F]*([\p{L}\p{M}]*)""")

    /** null: keine Zahl im Text oder unbekannte Sprache. "Keine Aufrufe" ist 0. */
    fun parse(text: String?, language: String): Long? {
        val style = styles[language] ?: return null
        val m = NUMBER.find(text ?: return null) ?: return if (style.words.any { text.contains(it, ignoreCase = true) }) 0L else null
        val number = m.groupValues[1].filter { it.isDigit() || it == style.decimal }.replace(',', '.').toDoubleOrNull() ?: return null
        return Math.round(number * (style.units[m.groupValues[2].lowercase()] ?: 1.0))
    }

    /** Ist das eine Aufrufzahl? Mit Wort ("620.000 Aufrufe") oder – neue Kurzform – nur Zahl und Einheit ("1,3 Mio."). */
    private fun isCount(text: String, style: Style): Boolean {
        if (style.words.any { text.contains(it, ignoreCase = true) }) return true
        val m = NUMBER.matchEntire(text.trim().removeSuffix(".")) ?: return false
        return m.groupValues[2].let { it.isEmpty() || it.lowercase() in style.units }
    }

    /** Steht in [text] ausdrücklich eine Aufrufzahl ("55 Mio. Aufrufe")? */
    fun isViews(text: String, language: String): Boolean =
        styles[language]?.words?.any { text.contains(it, ignoreCase = true) } == true

    /** Zeilen unter dem Titel einer heutigen Kachel (lockupViewModel), ohne leere. */
    private fun rows(video: JsonObject): List<List<String>> =
        video.getObject("metadata").getObject("lockupMetadataViewModel").getObject("metadata")
            .getObject("contentMetadataViewModel").getArray("metadataRows")
            .map { row -> (row as? JsonObject)?.getArray("metadataParts").orEmpty().mapNotNull { YtJson.text((it as? JsonObject)?.get("text")) } }
            .filter { it.isNotEmpty() }

    /** Aufrufe (oder Zuschauer) eines Video-Eintrags – null, wenn YouTube keine nennt. */
    fun of(video: JsonObject, language: String): Long? {
        val style = styles[language] ?: return null
        val rows = rows(video)
        if (rows.isNotEmpty()) {
            // Meist letzte Zeile, erster Teil. Manche Kacheln haben nur eine Zeile: Kanal, Aufrufe, Datum
            val parts = rows.last().let { if (rows.size == 1 && it.size > 2) it.drop(1) else it }
            return parts.firstOrNull { isCount(it, style) }?.let { parse(it, language) }
        }
        // Ältere Einträge; "videoInfo" steht in Playlists: Aufrufe, Punkt, Datum
        val text = YtJson.text(video.get("viewCountText"))
            ?: video.getObject("videoInfo").getArray("runs").getObject(0).getString("text")
            ?: YtJson.text(video.get("shortViewCountText"))
        return text?.takeIf { isCount(it, style) }?.let { parse(it, language) }
    }

    /** Datum einer Kachel mit nur einer Zeile (Kanal, Aufrufe, Datum) – NewPipe hält dort die Aufrufe dafür. Sonst null. */
    fun singleRowDate(video: JsonObject): String? = rows(video).singleOrNull()?.takeIf { it.size > 2 }?.last()

    /** Geplanter Livestream oder Premiere: wann es losgeht ([at], wenn lesbar) und wie YouTube es schreibt. */
    data class Scheduled(val at: Long?, val text: String)

    /** "30.12.26, 20:00" (de), "30.12.2026 20:00" (tr), "30/12/26, 20:00" (ta), "12/30/26, 8:00 PM" (en) */
    private val DATE_TIME = Regex("""(\d{1,2})[./](\d{1,2})[./](\d{2,4}),?[\s\u00A0\u202F]+(\d{1,2}):(\d{2})(?:[\s\u00A0\u202F]*([AP])M)?""")
    private val WAITING = Regex("""\b(?:warten|wartet|waiting|bekliyor)\b|காத்திருக்""", RegexOption.IGNORE_CASE)

    /** Steht statt der Aufrufe eine geplante Zeit da ("8 warten · Geplant für: 30.12.26, 20:00")? Sonst null. */
    fun scheduled(video: JsonObject, language: String, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Scheduled? {
        val parts = rows(video).lastOrNull().orEmpty()
        parts.forEach { text ->
            val g = DATE_TIME.find(text)?.groupValues ?: return@forEach
            val (first, second) = g[1].toInt() to g[2].toInt()
            // Nur auf Englisch steht der Monat vorn
            val (day, month) = if (language == "en") second to first else first to second
            val year = g[3].toInt().let { if (it < 100) 2000 + it else it }
            val hour = g[4].toInt().let { h -> if (g[6].isEmpty()) h else h % 12 + if (g[6] == "P") 12 else 0 }
            val at = runCatching {
                java.time.LocalDateTime.of(year, month, day, hour, g[5].toInt()).atZone(zone).toInstant().toEpochMilli()
            }.getOrNull()
            return Scheduled(at, text)
        }
        return parts.firstOrNull { WAITING.containsMatchIn(it) }?.let { Scheduled(null, it) }
    }
}

/** Sortierung einer Kanal-Liste ("Neueste", "Beliebt", "Älteste") – wie das Menü auf youtube.com. */
data class ChannelSort(val label: String, val token: String, val selected: Boolean)

/** Was die Kopfzeile eines Kanals zusätzlich zeigt: @Name, Abonnenten (wie YouTube sie schreibt) und Zahl der Videos. */
data class ChannelMeta(val handle: String? = null, val subscribers: String? = null, val videos: String? = null)

object ChannelParse {
    private val VIDEOS = Regex("(?i)\\bvideos?\\b")

    /** "@name", "1,2 Mio. Abonnenten", "512 Videos" aus der Kopfzeile des Kanals. */
    fun meta(browse: JsonObject): ChannelMeta {
        // Heutige Kopfzeile: pageHeaderViewModel → metadata → contentMetadataViewModel (nicht die der Video-Kacheln)
        val header = YtJson.findObject(browse.getObject("header")) { it.has("pageHeaderViewModel") }?.getObject("pageHeaderViewModel")
        val parts = header?.getObject("metadata")?.let { m ->
            YtJson.findAll(m) { it.has("metadataParts") }
                .flatMap { row -> row.getArray("metadataParts").flatMap { p -> (p as? JsonObject)?.let(::headerTexts).orEmpty() } }
        }.orEmpty()
        if (parts.isNotEmpty()) {
            val handle = parts.firstOrNull { it.startsWith("@") }
            val videos = parts.firstOrNull { p -> p.any(Char::isDigit) && VIDEOS.containsMatchIn(p) }
            val subs = parts.firstOrNull { p -> p.any(Char::isDigit) && p != videos && p != handle }
            return ChannelMeta(handle, subs, videos)
        }
        // Ältere Kopfzeile
        val c4 = YtJson.findObject(browse.getObject("header")) { it.has("c4TabbedHeaderRenderer") }?.getObject("c4TabbedHeaderRenderer")
            ?: return ChannelMeta()
        return ChannelMeta(
            handle = YtJson.text(c4.get("channelHandleText")),
            subscribers = YtJson.text(c4.get("subscriberCountText")),
            videos = YtJson.text(c4.get("videosCountText")),
        )
    }

    private val ICON = Regex("YTICON_[A-Z0-9_]*(PERSON|VIDEO)")

    /**
     * Texte eines Eintrags der Kopfzeile. Seit Ende 2026 stehen Abonnenten und Videos in einem Stück, "2,31 Mio.38.618" –
     * davor und dazwischen nur Symbole. Hier an den Symbolen getrennt und mit den Wörtern dazu.
     */
    private fun headerTexts(part: JsonObject): List<String> {
        val text = YtJson.text(part.get("text")) ?: return emptyList()
        fun icon(o: Any?): String? = (o as? JsonObject)?.let { ICON.find(com.grack.nanojson.JsonWriter.string(it))?.groupValues?.get(1) }
        val cuts = part.getObject("text").getArray("attachmentRuns").mapNotNull { run ->
            icon(run)?.let { (run as JsonObject).getInt("startIndex") to it }
        }.filter { it.first in 0..text.length }.sortedBy { it.first }
        val lead = icon(part.getObject("leadingIcon"))
        if (lead == null && cuts.isEmpty()) return listOf(text)
        val marks = listOf(0 to lead) + cuts
        return marks.mapIndexedNotNull { i, (from, kind) ->
            val number = text.substring(from, marks.getOrNull(i + 1)?.first ?: text.length).trim()
            when {
                number.none(Char::isDigit) -> number.ifEmpty { null }
                kind == "VIDEO" && !VIDEOS.containsMatchIn(number) -> if (number == "1") "1 Video" else "$number Videos"
                kind == "PERSON" && WORD.find(number) == null -> if (number == "1") "1 Abonnent" else "$number Abonnenten"
                else -> number
            }
        }
    }

    /** Ein ganzes Wort (nicht nur die Einheit "Mio.", "Tsd.", "K"). */
    private val WORD = Regex("\\p{L}{5,}")

    /** Sortierungen über der Video-Liste eines Kanal-Tabs (leer, wenn YouTube keine anbietet). */
    fun sorts(browse: JsonObject): List<ChannelSort> {
        val viewModels = YtJson.findAll(browse) { it.has("chipViewModel") }.map { it.getObject("chipViewModel") }
        // Videos-Tab: ein Aufklapp-Chip ("Neueste ▾") mit einer Liste; die übrigen Chips sind Filter (Mitglieder …)
        val dropDown = viewModels.firstOrNull { it.getString("displayType").orEmpty().contains("DROP_DOWN") }
        if (dropDown != null) {
            return YtJson.findAll(dropDown) { it.has("listItemViewModel") }.mapNotNull { o ->
                val item = o.getObject("listItemViewModel")
                val label = YtJson.text(item.get("title")) ?: return@mapNotNull null
                val token = YtJson.continuationToken(item) ?: return@mapNotNull null
                ChannelSort(label, token, item.getBoolean("isSelected"))
            }.distinctBy { it.label }
        }
        // Shorts-/Live-Tab: die Sortierungen als einzelne Chips
        if (viewModels.isNotEmpty()) {
            return viewModels.mapNotNull { chip ->
                val label = YtJson.text(chip.get("text")) ?: return@mapNotNull null
                val token = YtJson.continuationToken(chip) ?: return@mapNotNull null
                ChannelSort(label, token, chip.getBoolean("selected"))
            }.distinctBy { it.label }
        }
        // Früher: eine Reihe einzelner Chips
        return YtJson.findAll(browse) { it.has("chipCloudChipRenderer") }.mapNotNull { c ->
            val chip = c.getObject("chipCloudChipRenderer")
            val label = YtJson.text(chip.get("text")) ?: return@mapNotNull null
            val token = YtJson.continuationToken(chip) ?: return@mapNotNull null
            ChannelSort(label, token, chip.getBoolean("isSelected"))
        }.distinctBy { it.label }
    }

    /** Steckt in der Antwort ein Short, dessen Aufrufe NewPipe nicht findet? (Schnelle Prüfung ohne Auslesen.) */
    fun hidesShortsViews(text: String): Boolean = text.contains("\"shortsLockupViewModel\"") && text.contains("\"secondRow\"")

    /**
     * Shorts: YouTube schickt die Aufrufe seit Ende 2026 unter "secondRow" statt "secondaryText" – NewPipe liest nur das
     * zweite, die Kacheln standen ohne Aufrufe da. Hier an die alte Stelle kopiert.
     */
    fun withShortsViews(text: String): String {
        val json = runCatching { com.grack.nanojson.JsonParser.`object`().from(text) }.getOrNull() ?: return text
        var changed = false
        YtJson.findAll(json) { it.has("shortsLockupViewModel") }.forEach { o ->
            val overlay = o.getObject("shortsLockupViewModel").getObject("overlayMetadata")
            if (overlay.isEmpty() || YtJson.text(overlay.get("secondaryText")) != null) return@forEach
            val part = YtJson.findObject(overlay.get("secondRow")) { it.has("text") } ?: return@forEach
            val views = YtJson.text(part.get("text")) ?: return@forEach
            overlay["secondaryText"] = JsonObject().apply { put("content", views) }
            changed = true
        }
        return if (changed) com.grack.nanojson.JsonWriter.string(json) else text
    }

    /**
     * Antwort auf eine Sortierung so umschreiben, wie NewPipe Folgeseiten erwartet: YouTube schickt zwei
     * "reloadContinuationItemsCommand" (erst die Chip-Leiste, dann die Videos), NewPipe liest nur die erste
     * Aktion und nur "appendContinuationItemsAction". Die Chip-Leiste fliegt raus, die Videos bleiben.
     */
    fun sortedAsAppend(text: String): String {
        val json = runCatching { com.grack.nanojson.JsonParser.`object`().from(text) }.getOrNull() ?: return text
        val actions = json.getArray("onResponseReceivedActions").takeIf { it.isNotEmpty() } ?: return text
        val out = JsonArray()
        for (a in actions) {
            val action = a as? JsonObject ?: continue
            val reload = action.getObject("reloadContinuationItemsCommand")
            if (reload.isEmpty()) {
                out += action
                continue
            }
            val items = reload.getArray("continuationItems")
            val onlyChips = items.isNotEmpty() && items.all { i ->
                (i as? JsonObject)?.let { it.has("chipBarViewModel") || it.has("feedFilterChipBarRenderer") } == true
            }
            if (onlyChips) continue
            out += JsonObject(action).apply {
                remove("reloadContinuationItemsCommand")
                put("appendContinuationItemsAction", reload)
            }
        }
        json["onResponseReceivedActions"] = out
        return com.grack.nanojson.JsonWriter.string(json)
    }
}
