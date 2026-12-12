package de.abilas.gxtube.player

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import de.abilas.gxtube.data.ChallengeSolver
import de.abilas.gxtube.data.Solved
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Löst Signatur und n-Parameter mit dem Löser von yt-dlp ([yt-dlp-ejs](https://github.com/yt-dlp/ejs), Unlicense;
 * liegt in `assets/ejs`). Den Löser führt die JavaScript-Engine des Systems aus: eine unsichtbare WebView ohne Netz
 * und ohne Dateizugriff. NewPipes eigene Entschlüsselung (Rhino und Suchmuster) passt nicht mehr zum aktuellen Player.
 *
 * Das Player-Skript (~3 MB) bereitet der Löser einmal je Player-Version vor; das Ergebnis bleibt in der WebView, bis
 * sie 10 Minuten unbenutzt war.
 */
class WebViewChallengeSolver(context: Context) : ChallengeSolver {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val bridge = Bridge()

    // ------------------------------------------------------------ nur im Hauptthread
    private var webView: WebView? = null
    private var ready = false
    private var setupStarted = false
    /** Warten darauf, dass der Löser geladen ist (Argument: Fehler oder null). */
    private val waiting = mutableListOf<(String?) -> Unit>()
    /** Gerade laufende Auswertung – bekommt den Fehler, falls die WebView dabei wegbricht. */
    private var running: ((String) -> Unit)? = null
    private val idle = Runnable { destroy("10 Minuten unbenutzt") }

    /** Player-Version, die vorbereitet in der WebView liegt. */
    @Volatile
    private var prepared: String? = null

    /** Gibt dem Löser das Player-Skript, ohne es als 3 MB großes Skript-Literal durchzureichen. */
    private class Bridge {
        @Volatile
        var code: String? = null

        @JavascriptInterface
        fun player(): String = code ?: ""
    }

    override fun solve(playerId: String, player: () -> String, n: Collection<String>, sig: Collection<String>): Solved {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Der Löser wartet auf den Hauptthread – nicht von dort aufrufen" }
        if (n.isEmpty() && sig.isEmpty()) return Solved(emptyMap(), emptyMap())
        synchronized(this) {
            try {
                if (prepared != playerId) bridge.code = player()
                var out = evaluate(script(playerId, n, sig))
                if (out.getString("type") == NEED_PLAYER) {
                    // Die WebView war inzwischen neu (Absturz, lange unbenutzt)
                    bridge.code = player()
                    out = evaluate(script(playerId, n, sig))
                }
                out.getString("prepared")?.let { prepared = it }
                return parse(out, n, sig)
            } finally {
                bridge.code = null
            }
        }
    }

    private fun evaluate(script: String): JsonObject {
        val latch = CountDownLatch(1)
        var value: String? = null
        var failure: String? = null
        main.post {
            main.removeCallbacks(idle)
            val fail = { error: String -> if (latch.count > 0) { failure = error; latch.countDown() } }
            withWebView(fail) { view ->
                running = fail
                view.evaluateJavascript(script) { result ->
                    running = null
                    value = result
                    latch.countDown()
                }
            }
        }
        try {
            if (!latch.await(TIMEOUT_S, TimeUnit.SECONDS)) {
                main.post { destroy("keine Antwort nach $TIMEOUT_S s") }
                throw IOException("Der Löser antwortet nicht")
            }
        } finally {
            main.post { main.removeCallbacks(idle); main.postDelayed(idle, IDLE_MS) }
        }
        failure?.let { throw IOException(it) }
        val text = value
        if (text.isNullOrEmpty() || text == "null") throw IOException("Der Löser lieferte nichts")
        return JsonParser.`object`().from(text)
    }

    private fun withWebView(fail: (String) -> Unit, action: (WebView) -> Unit) {
        val view = webView
        if (view != null && ready) return action(view)
        waiting += { error -> val v = webView; if (error == null && v != null) action(v) else fail(error ?: "WebView weg") }
        if (view == null) create()
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun create() {
        val view = try {
            WebView(app)
        } catch (t: Throwable) {
            // Keine WebView auf dem Gerät (oder sie wird gerade aktualisiert)
            Log.w(TAG, "WebView nicht verfügbar", t)
            finishWaiting("WebView nicht verfügbar: ${t.message}")
            return
        }
        view.settings.javaScriptEnabled = true
        view.settings.blockNetworkLoads = true
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        view.addJavascriptInterface(bridge, "GXBridge")
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView, url: String?) {
                if (webView !== v || setupStarted) return
                setupStarted = true
                v.evaluateJavascript(setupScript()) { result ->
                    if (webView !== v) return@evaluateJavascript
                    if (result == "\"ok\"") {
                        ready = true
                        finishWaiting(null)
                    } else {
                        destroy("Löser lädt nicht: $result")
                    }
                }
            }

            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail?): Boolean {
                if (webView === v) destroy("JavaScript-Prozess beendet") else v.destroy()
                return true
            }
        }
        webView = view
        view.loadDataWithBaseURL(null, "<!DOCTYPE html><html><body></body></html>", "text/html", "utf-8", null)
    }

    private fun finishWaiting(error: String?) {
        val list = waiting.toList()
        waiting.clear()
        list.forEach { it(error) }
    }

    private fun destroy(reason: String) {
        val view = webView ?: return
        Log.i(TAG, "Löser beendet: $reason")
        webView = null
        ready = false
        setupStarted = false
        prepared = null
        main.removeCallbacks(idle)
        running?.invoke(reason)
        running = null
        finishWaiting(reason)
        view.destroy()
    }

    private var setup: String? = null

    private fun setupScript(): String = setup ?: setupScript(asset("ejs/lib.min.js"), asset("ejs/core.min.js")).also { setup = it }

    private fun asset(name: String): String = app.assets.open(name).bufferedReader().use { it.readText() }

    companion object {
        private const val TAG = "ChallengeSolver"
        private const val TIMEOUT_S = 60L
        private const val IDLE_MS = 10 * 60 * 1000L
        internal const val NEED_PLAYER = "need_player"

        /** yt-dlp-ejs wie bei yt-dlp selbst: Bibliotheken, `require` dafür, Ersatz für fehlendes structuredClone, Löser. */
        internal fun setupScript(lib: String, core: String): String = buildString {
            append(lib)
            append("\n;function require(name){const r=(lib?.lib??lib)[name];if(!r){throw `Missing library: \${name}`;}return r;}\n")
            append("if(typeof structuredClone!==\"function\"){var structuredClone=function(x){return JSON.parse(JSON.stringify(x));};}\n;")
            append(core)
            append("\n;\"ok\"")
        }

        /**
         * Skript für eine Auswertung: mit dem vorbereiteten Player, falls er zu [playerId] passt, sonst mit dem Skript
         * von `GXBridge.player()` (und behält dessen vorbereitete Fassung).
         */
        internal fun script(playerId: String, n: Collection<String>, sig: Collection<String>): String {
            val requests = JsonArray()
            if (n.isNotEmpty()) requests.add(JsonObject().also { it["type"] = "n"; it["challenges"] = JsonArray(n.toList()) })
            if (sig.isNotEmpty()) requests.add(JsonObject().also { it["type"] = "sig"; it["challenges"] = JsonArray(sig.toList()) })
            return buildString {
                append("(function(){try{var id=").append(JsonWriter.string(playerId))
                append(",req=").append(JsonWriter.string(requests))
                append(",p=window.__gxPlayer,out;")
                append("if(p&&p.id===id){out=jsc.default({type:'preprocessed',preprocessed_player:p.code,requests:req});}")
                append("else{var code=GXBridge.player();if(!code)return{type:'$NEED_PLAYER'};")
                append("out=jsc.default({type:'player',player:code,output_preprocessed:true,requests:req});")
                append("if(out.preprocessed_player){window.__gxPlayer={id:id,code:out.preprocessed_player};out.prepared=id;}")
                append("delete out.preprocessed_player;}")
                append("return out;}catch(e){return{type:'error',error:String(e&&e.stack||e)};}})()")
            }
        }

        /**
         * Antwort des Lösers → [Solved]. Eine „Lösung“, die gleich der Aufgabe ist oder mit `enhanced_except_` beginnt,
         * ist keine (so erkennt auch yt-dlp Fehlschläge).
         */
        internal fun parse(out: JsonObject, n: Collection<String>, sig: Collection<String>): Solved {
            if (out.getString("type") != "result") {
                throw IOException("Löser: " + (out.getString("error") ?: out.getString("type")).orEmpty().take(500))
            }
            val responses = out.getArray("responses")
            var index = 0
            fun next(type: String, wanted: Collection<String>): Map<String, String> {
                if (wanted.isEmpty()) return emptyMap()
                val response = responses.getObject(index++)
                if (response.getString("type") != "result") {
                    Log.w(TAG, "$type nicht gelöst: ${response.getString("error").orEmpty().take(300)}")
                    return emptyMap()
                }
                val data = response.getObject("data")
                return wanted.mapNotNull { challenge ->
                    data.getString(challenge)
                        ?.takeIf { it.isNotEmpty() && it != challenge && !it.startsWith("enhanced_except_") }
                        ?.let { challenge to it }
                }.toMap()
            }
            return Solved(next("n", n), next("sig", sig))
        }
    }
}
