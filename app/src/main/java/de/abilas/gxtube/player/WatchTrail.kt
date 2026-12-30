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

    /** [id] läuft jetzt – und nicht über [back]: War es das vorige, ist der PC selbst dorthin zurückgegangen. */
    fun arrived(id: String) {
        while (entries.lastOrNull()?.video?.id == id) entries.removeLast()
    }

    /** Lief [id] vorhin? Autoplay soll nicht zwischen zwei Videos hin und her springen. */
    fun contains(id: String): Boolean = entries.any { it.video.id == id }

    fun clear() = entries.clear()
}

/**
 * Warteschlange [queue] (läuft gerade Eintrag [index]) um weitere Einträge verlängern. [shuffle]: Zufallsmix – alles
 * nach dem laufenden wird mit den neuen zusammen neu gemischt, sonst käme die zweite Seite immer erst am Ende.
 */
internal fun extendQueue(queue: List<VideoItem>, index: Int, more: List<VideoItem>, shuffle: Boolean): List<VideoItem> {
    val known = queue.mapTo(HashSet()) { it.id }
    val fresh = more.filter { known.add(it.id) }
    if (fresh.isEmpty()) return queue
    if (!shuffle) return queue + fresh
    return queue.take(index + 1) + (queue.drop(index + 1) + fresh).shuffled()
}

/**
 * Was Autoplay und „Weiter“ aus den ähnlichen Videos nehmen: möglichst eines, das nicht gerade erst lief ([seen]).
 * Nie ein laufender oder erst geplanter Livestream und nichts, was als „Kein Interesse“ ausgeblendet ist.
 */
internal fun pickRelated(
    related: List<VideoItem>,
    shortsEnabled: Boolean,
    hidden: Set<String>,
    seen: (String) -> Boolean,
): VideoItem? {
    val possible = related.filter { !it.isLive && !it.notStarted && it.id !in hidden }
    return possible.firstOrNull { !seen(it.id) && !it.looksLikeShort }
        ?: possible.firstOrNull { shortsEnabled || !it.looksLikeShort }
}
