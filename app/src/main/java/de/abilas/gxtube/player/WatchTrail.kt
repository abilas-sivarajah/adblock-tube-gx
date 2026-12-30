package de.abilas.gxtube.player

import de.abilas.gxtube.data.VideoItem

/**
 * Was nacheinander im Player lief – für den „Zurück“-Knopf, wenn es keine Warteschlange gibt (Vorschlag unter dem
 * Video angetippt, Autoplay). Hier steckt nur die Liste (prüfbar ohne Android) – [PlayerController] füllt sie und lädt.
 */
class WatchTrail(private val max: Int = 50) {
    /** [queue]: Playlist, aus der das Video lief – damit es nach dem Zurückgehen dort weitergeht. */
    data class Entry(val video: VideoItem, val queue: List<VideoItem> = emptyList())

    private val entries = ArrayDeque<Entry>()

    /** [video] wird gerade von einem anderen abgelöst. */
    fun push(video: VideoItem, queue: List<VideoItem> = emptyList()) {
        if (video.id.isBlank()) return
        entries.addLast(Entry(video, queue))
        while (entries.size > max) entries.removeFirst()
    }

    /**
     * Das Video vor [currentId] (es fällt aus der Liste) – oder null. Steht das laufende selbst obenauf, wird es
     * übergangen: Beim Streamen kann schon der PC dorthin zurückgegangen sein.
     */
    fun back(currentId: String?): Entry? {
        while (true) {
            val e = entries.removeLastOrNull() ?: return null
            if (e.video.id != currentId) return e
        }
    }

    fun clear() = entries.clear()
}
