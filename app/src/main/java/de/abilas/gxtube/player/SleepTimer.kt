package de.abilas.gxtube.player

/**
 * Schlaf-Timer: nach einer Zeit oder am Ende des laufenden Videos anhalten. Hier steckt nur der Zustand
 * (prüfbar ohne Android) – [PlayerController] wartet und hält an.
 */
data class SleepTimer(
    /** Zeitpunkt (ms, Uhr des Aufrufers), an dem angehalten wird; null = keine Zeit gestellt */
    val until: Long? = null,
    /** Nach dem laufenden Video ist Schluss (kein nächstes) */
    val atEnd: Boolean = false,
) {
    val active: Boolean get() = until != null || atEnd

    fun leftMs(now: Long): Long = until?.let { (it - now).coerceAtLeast(0) } ?: 0

    /** Wie lange bis zum Hinweis "noch 1 Minute"; null, wenn es dafür zu spät ist. */
    fun untilWarning(now: Long): Long? = until?.let { it - now - WARN_MS }?.takeIf { it > 0 }

    /** Text fürs Zahnrad-Menü. */
    fun label(now: Long): String = when {
        atEnd -> "Ende des Videos"
        until == null -> "Aus"
        else -> "noch ${((leftMs(now) + 59_999) / 60_000).coerceAtLeast(1)} Min."
    }

    companion object {
        const val WARN_MS = 60_000L
        val MINUTES = listOf(15, 30, 45, 60, 90, 120)

        fun minutes(minutes: Int, now: Long) = SleepTimer(until = now + minutes * 60_000L)
    }
}
