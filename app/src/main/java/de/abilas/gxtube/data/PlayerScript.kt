package de.abilas.gxtube.data

import android.util.Log
import java.io.IOException

/** Ergebnisse des Lösers: Aufgabe → Lösung, getrennt nach n-Parameter und Signatur. */
data class Solved(val n: Map<String, String>, val sig: Map<String, String>)

/**
 * Löst die Aufgaben aus dem Player-Skript von YouTube: die verschlüsselte Signatur (`s`) und den n-Parameter der
 * Stream-Adressen. Ohne beides antwortet der Video-Server mit 403 oder drosselt auf Schneckentempo.
 */
interface ChallengeSolver {
    /**
     * Löst [n] und [sig] mit dem Player [playerId]. [player] liefert das Skript – nur gebraucht, wenn diese
     * Player-Version noch nicht vorbereitet ist. Aufgaben ohne Lösung fehlen im Ergebnis.
     */
    fun solve(playerId: String, player: () -> String, n: Collection<String>, sig: Collection<String>): Solved
}

/**
 * Das Player-Skript von youtube.com, wie es der TV-Client braucht ([PlayerFallback.TV]): Version und
 * `signatureTimestamp` für die Player-Anfrage, das Skript selbst für den [ChallengeSolver].
 *
 * TV-Clients verlangen die Variante mit 8-stelliger `signatureTimestamp` (`player_ias_tcl`, so auch yt-dlp) – mit
 * der 5-stelligen der normalen Variante passen die Signaturen nicht.
 */
object PlayerScript {
    private const val TAG = "PlayerScript"
    private const val IFRAME_API = "https://www.youtube.com/iframe_api"
    /** So lange gilt die Player-Version, bevor GX Tube nachsieht, ob es eine neue gibt. */
    private const val MAX_AGE_MS = 6 * 60 * 60 * 1000L

    class Info(val id: String, val sts: Int, val checkedAt: Long)

    @Volatile
    private var info: Info? = null

    /** Das zuletzt geholte Skript (Version, Text) – nur bis der Löser es vorbereitet hat. */
    @Volatile
    private var code: Pair<String, String>? = null

    fun url(id: String) = "https://www.youtube.com/s/player/$id/player_ias_tcl.vflset/en_US/base.js"

    /** Player-Version aus `youtube.com/iframe_api` (dort steht `…\/s\/player\/<id>\/…`). */
    internal fun idFrom(iframeApi: String): String? =
        Regex("""player\\?/([0-9a-fA-F]{8})\\?/""").find(iframeApi)?.groupValues?.get(1)

    internal fun stsFrom(code: String): Int? =
        Regex("""(?:signatureTimestamp|sts)\s*:\s*([0-9]{5,8})""").find(code)?.groupValues?.get(1)?.toIntOrNull()

    /** Aktuelle Player-Version mit `signatureTimestamp`. Holt beim ersten Mal (und bei neuer Version) das Skript. */
    fun current(): Info {
        fresh()?.let { return it }
        synchronized(this) {
            fresh()?.let { return it }
            val id = idFrom(get(IFRAME_API)) ?: throw IOException("Player-Version von YouTube nicht gefunden")
            val known = info
            val now = System.currentTimeMillis()
            if (known != null && known.id == id) return Info(id, known.sts, now).also { info = it }
            val js = get(url(id))
            val sts = stsFrom(js) ?: throw IOException("signatureTimestamp im Player $id nicht gefunden")
            code = id to js
            Log.i(TAG, "Player $id, signatureTimestamp $sts")
            return Info(id, sts, now).also { info = it }
        }
    }

    private fun fresh(): Info? = info?.takeIf { System.currentTimeMillis() - it.checkedAt < MAX_AGE_MS }

    /** Das Skript zu [id] – aus dem Speicher, sonst neu geholt. */
    fun code(id: String): String = code?.takeIf { it.first == id }?.second ?: get(url(id))

    /** Der Löser hat das Skript vorbereitet – die ~3 MB müssen nicht im Speicher bleiben. */
    fun release() {
        code = null
    }

    private fun get(url: String): String {
        val request = okhttp3.Request.Builder().url(url).header("User-Agent", Http.USER_AGENT).build()
        return Http.client.newCall(request).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code} für $url")
            r.body.string()
        }
    }
}
