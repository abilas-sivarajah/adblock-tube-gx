package de.abilas.gxtube.data

import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject

/** Reihenfolge der Kommentare wie im Menü der YouTube-App. */
enum class CommentOrder(val label: String) {
    TOP("Top"),
    NEWEST("Neueste"),
}

/**
 * "Neueste zuerst" für Kommentare: NewPipe lädt nur die Top-Kommentare. YouTube schickt mit der ersten
 * Kommentarseite ein Sortiermenü; dessen zweiter Eintrag trägt das Fortsetzungs-Token für die neuesten.
 * Die Seiten dahinter sehen aus wie die normalen – NewPipe kann sie dann ganz normal lesen.
 */
object CommentSort {
    /** Token der ersten Kommentarseite aus der Antwort von /next zum Video. */
    fun initialToken(watchNext: JsonObject): String? {
        val section = findObject(watchNext) { it.getString("sectionIdentifier") == "comment-item-section" }
            ?: findObject(watchNext) { it.getString("panelIdentifier") == "engagement-panel-comments-section" }
            ?: return null
        return findToken(section)
    }

    /** Token für "Neueste zuerst" aus der Antwort auf die erste Kommentarseite. */
    fun newestToken(firstPage: JsonObject): String? {
        val menu = findObject(firstPage) { it.has("sortFilterSubMenuRenderer") }
            ?.getObject("sortFilterSubMenuRenderer") ?: return null
        val items = menu.getArray("subMenuItems")
        if (items.size < 2) return null
        // Erster Eintrag "Top-Kommentare", zweiter "Neueste zuerst"
        return findToken(items.getObject(1))
    }

    private fun findToken(node: Any?): String? =
        findObject(node) { it.has("continuationCommand") }?.getObject("continuationCommand")?.getString("token")
            ?: findObject(node) { it.has("reloadContinuationData") }?.getObject("reloadContinuationData")?.getString("continuation")

    /** Erstes Objekt im Baum (Tiefensuche), auf das [match] passt. */
    internal fun findObject(node: Any?, match: (JsonObject) -> Boolean): JsonObject? {
        when (node) {
            is JsonObject -> {
                if (match(node)) return node
                for (v in node.values) findObject(v, match)?.let { return it }
            }
            is JsonArray -> for (v in node) findObject(v, match)?.let { return it }
        }
        return null
    }
}
