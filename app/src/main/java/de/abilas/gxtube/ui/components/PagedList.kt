package de.abilas.gxtube.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import de.abilas.gxtube.data.Paged
import de.abilas.gxtube.data.YouTubeRepo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Pause vor dem nächsten Versuch, wenn das Nachladen [failures]-mal hintereinander nicht ging: 2, 4, 8 … 30 Sekunden. */
internal fun retryPause(failures: Int): Long =
    if (failures <= 0) 0 else (2000L shl (failures - 1).coerceAtMost(4)).coerceAtMost(30_000)

/** So viele Seiten ohne etwas Neues hintereinander – dann ist die Liste zu Ende. */
internal const val EMPTY_PAGES = 5

/** Liste mit Laden, Neu-Laden (Pull-to-Refresh) und Nachladen weiterer Seiten. */
class PagedList<T>(
    private val scope: CoroutineScope,
    private val pause: (Int) -> Long = ::retryPause,
    private val keyOf: (T) -> String,
) {
    var items by mutableStateOf<List<T>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var refreshing by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var hasMore by mutableStateOf(false)
        private set

    private var source: (suspend () -> Paged<T>)? = null
    private var next: (suspend () -> Paged<T>)? = null
    /** Die nächste noch nicht geladene Seite (null: alles da) – für „Alle abspielen“. */
    val nextPage: (suspend () -> Paged<T>)? get() = next
    private var job: Job? = null
    /** Wie oft das Nachladen zuletzt hintereinander gescheitert ist. */
    private var failures = 0

    fun start(src: suspend () -> Paged<T>) {
        source = src
        items = emptyList()
        reload(pull = false)
    }

    fun reload(pull: Boolean = true) {
        val src = source ?: return
        job?.cancel()
        // Weiterblättern gehört zur alten Abfrage – scheitert die neue, sonst kämen deren Ergebnisse
        next = null
        hasMore = false
        failures = 0
        refreshing = pull
        loading = true
        error = null
        job = scope.launch {
            try {
                val page = src()
                items = page.items.distinctBy(keyOf)
                next = page.loadMore
                hasMore = next != null
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                error = YouTubeRepo.errorText(t)
            }
            // Nicht in "finally": abgebrochen wird nur für ein neues Laden – und das läuft dann schon
            loading = false
            refreshing = false
        }
    }

    fun loadMore() {
        var more = next ?: return
        if (loading) return
        loading = true
        job = scope.launch {
            try {
                if (failures > 0) delay(pause(failures))
                // Bringt eine Seite nichts Neues, gleich die nächste holen – aber nicht endlos
                for (round in 1..EMPTY_PAGES) {
                    val page = more()
                    val known = items.map(keyOf).toHashSet()
                    val fresh = page.items.filter { known.add(keyOf(it)) }
                    items = items + fresh
                    failures = 0
                    next = page.loadMore.takeIf { fresh.isNotEmpty() || round < EMPTY_PAGES }
                    if (fresh.isNotEmpty()) break
                    more = next ?: break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // Kurz kein Netz: die Seite später noch einmal versuchen, statt die Liste hier enden zu lassen
                failures++
            }
            hasMore = next != null
            loading = false
        }
    }

    fun remove(predicate: (T) -> Boolean) {
        items = items.filterNot(predicate)
    }
}
