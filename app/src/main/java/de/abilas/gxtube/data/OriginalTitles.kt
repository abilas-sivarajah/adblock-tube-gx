package de.abilas.gxtube.data

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Videotitel so, wie der Kanal sie geschrieben hat. YouTube schickt in Listen eine Übersetzung in die Sprache der
 * Anfrage, wenn es eine gibt – und NewPipe fragt immer auf Englisch: Aus „Ich wurde ANGEGRIFFEN“ wurde „I was
 * ATTACKED“. Auf Deutsch zu fragen hülfe nur bei deutschen Kanälen (englische Titel kämen dann auf Deutsch).
 * Das Original steht in YouTubes oEmbed-Auskunft (die für eingebettete Videos), ohne Konto und Cookies.
 */
object OriginalTitles {
    private const val TAG = "OriginalTitles"
    private const val MAX = 3000
    private const val PAUSE_MS = 10 * 60_000L
    private val VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")

    private val _titles = MutableStateFlow<Map<String, String?>>(emptyMap())
    /** Video-ID → Originaltitel (null: YouTube nennt keinen, z. B. bei manchen Livestreams) */
    val titles: StateFlow<Map<String, String?>> = _titles.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(6)
    private val asking = ConcurrentHashMap.newKeySet<String>()
    /** YouTube war es zu viel (HTTP 429): bis dahin nicht mehr fragen. */
    @Volatile private var pausedUntil = 0L

    /** Titel für eine Kachel holen – er erscheint dann in [titles]. */
    fun request(id: String) {
        if (!VIDEO_ID.matches(id) || id in _titles.value || !asking.add(id)) return
        scope.launch {
            try {
                gate.withPermit { load(id) }
            } finally {
                asking.remove(id)
            }
        }
    }

    /** Originaltitel jetzt (für das laufende Video) – null, wenn es keinen gibt oder die Abfrage scheitert. */
    suspend fun of(id: String): String? {
        if (!VIDEO_ID.matches(id)) return null
        if (id !in _titles.value) withContext(Dispatchers.IO) { load(id) }
        return _titles.value[id]
    }

    /** [video] mit seinem Originaltitel, falls schon geholt. */
    fun known(video: VideoItem): VideoItem = _titles.value[video.id]?.let { video.copy(title = it) } ?: video

    private fun load(id: String) {
        if (id in _titles.value || SystemClock.elapsedRealtime() < pausedUntil) return
        val title = try {
            fetch(id)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Kein Netz o. Ä.: der Titel aus der Liste bleibt, beim nächsten Mal wieder fragen
            Log.w(TAG, "Kein Originaltitel für $id: $t")
            return
        }
        _titles.update { old ->
            val next = old + (id to title)
            if (next.size > MAX) next.entries.drop(next.size - MAX).associate { it.key to it.value } else next
        }
    }

    private fun fetch(id: String): String? {
        val request = okhttp3.Request.Builder()
            .url("https://www.youtube.com/oembed?format=json&url=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3D$id")
            .header("User-Agent", Http.USER_AGENT)
            .build()
        return Http.client.newCall(request).execute().use { r ->
            when {
                r.isSuccessful -> parse(r.body.string())
                r.code == 429 -> {
                    pausedUntil = SystemClock.elapsedRealtime() + PAUSE_MS
                    throw IOException("HTTP 429")
                }
                // 400/401/403/404: gelöscht, privat oder Einbetten verboten – dafür gibt es keine Auskunft
                r.code < 500 -> null
                else -> throw IOException("HTTP ${r.code}")
            }
        }
    }

    internal fun parse(text: String): String? =
        ((Json.parseToJsonElement(text) as? JsonObject)?.get("title") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
}
