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
    private class Style(val decimal: Char, val units: Map<String, Double>)

    /** Die Sprachen aus den Einstellungen. Achtung: "B" heißt auf Englisch Milliarde, auf Türkisch Tausend. */
    private val styles = mapOf(
        "de" to Style(',', mapOf("tsd" to 1e3, "mio" to 1e6, "mrd" to 1e9)),
        "en" to Style('.', mapOf("k" to 1e3, "m" to 1e6, "b" to 1e9)),
        "tr" to Style(',', mapOf("b" to 1e3, "bin" to 1e3, "mn" to 1e6, "mr" to 1e9)),
        "ta" to Style('.', mapOf("ஆ" to 1e3, "மி" to 1e6, "பி" to 1e9)),
    )

    /** Zahl (auch mit Trennzeichen) und das Wort dahinter – dazwischen steht oft ein geschütztes Leerzeichen. */
    private val NUMBER = Regex("""(\d+(?:[.,]\d+)*)[\s\u00A0\u202F]*([\p{L}\p{M}]*)""")

    /** null: keine Zahl im Text ("Keine Aufrufe") oder unbekannte Sprache. */
    fun parse(text: String?, language: String): Long? {
        val style = styles[language] ?: return null
        val m = NUMBER.find(text ?: return null) ?: return null
        val number = m.groupValues[1].filter { it.isDigit() || it == style.decimal }.replace(',', '.').toDoubleOrNull() ?: return null
        return Math.round(number * (style.units[m.groupValues[2].lowercase()] ?: 1.0))
    }

    /** Text mit den Aufrufen aus einem Video-Eintrag – an denselben Stellen, an denen NewPipe ihn sucht. */
    fun text(video: JsonObject): String? {
        // Heutige Kacheln (lockupViewModel): letzte Zeile, erster Teil
        val rows = video.getObject("metadata").getObject("lockupMetadataViewModel").getObject("metadata")
            .getObject("contentMetadataViewModel").getArray("metadataRows")
            .mapNotNull { row -> (row as? JsonObject)?.takeIf { it.has("metadataParts") }?.getArray("metadataParts") }
        if (rows.isNotEmpty()) return YtJson.text(rows.last().getObject(0).get("text"))
        // Ältere Einträge; "videoInfo" steht in Playlists: Aufrufe, Punkt, Datum
        return YtJson.text(video.get("viewCountText"))
            ?: video.getObject("videoInfo").getArray("runs").getObject(0).getString("text")
            ?: YtJson.text(video.get("shortViewCountText"))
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
                .flatMap { row -> row.getArray("metadataParts").mapNotNull { p -> YtJson.text((p as? JsonObject)?.get("text")) } }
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
