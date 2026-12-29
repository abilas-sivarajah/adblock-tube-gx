package de.abilas.gxtube

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import de.abilas.gxtube.cast.Cast
import de.abilas.gxtube.data.VideoItem
import de.abilas.gxtube.data.videoIdOf
import de.abilas.gxtube.player.PlayerController
import de.abilas.gxtube.player.PlayerMode
import de.abilas.gxtube.ui.AppRoot
import de.abilas.gxtube.ui.IntentRouter
import de.abilas.gxtube.ui.ShortsLaunch
import de.abilas.gxtube.update.Updater
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val inPip = mutableStateOf(false)
    private var portraitUnlock: OrientationEventListener? = null

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val pipListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePip()
            updateKeepScreenOn()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { AppRoot(inPip = inPip.value) }

        if (savedInstanceState == null) handleIntent(intent)
        askForNotifications()

        PlayerController.player.addListener(pipListener)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(PlayerController.now, PlayerController.mode) { _, _ -> }.collect {
                    updatePip()
                    updateKeepScreenOn()
                }
            }
        }
        lifecycleScope.launch {
            PlayerController.fullscreenRequests.collect { on -> applyOrientation(on) }
        }
    }

    /** Beim Streamen steuern die Lautstärketasten die Lautstärke am PC (wie in der YouTube-App). */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val volumeKey = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (volumeKey && PlayerController.remote.value && Cast.connected) {
            if (event.action == KeyEvent.ACTION_DOWN) Cast.volumeBy(if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) 5 else -5)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        PlayerController.onAppForeground()
        Updater.checkOnOpen(this, lifecycleScope)
    }

    override fun onStop() {
        super.onStop()
        val pip = Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode
        PlayerController.onAppBackground(inPip = pip)
        PlayerController.saveProgress()
    }

    override fun onDestroy() {
        PlayerController.player.removeListener(pipListener)
        portraitUnlock?.disable()
        super.onDestroy()
    }

    // ------------------------------------------------------------ Links aus anderen Apps

    private fun handleIntent(intent: Intent?) {
        // Aus "Zuletzt verwendet" geöffnet: Android schickt den alten Link noch einmal – nicht wieder abspielen
        if (intent != null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        // z. B. adb shell am start -n de.abilas.gxtube/.MainActivity --es gxtube_route subscriptions
        intent?.getStringExtra("gxtube_route")?.let {
            IntentRouter.pending.value = "route:$it"
            return
        }
        val text = intent?.dataString ?: intent?.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val url = Regex("""https?://\S+""").find(text)?.value ?: text.trim()
        // Twitch-Clip geteilt (clips.twitch.tv/<slug> bzw. twitch.tv/<kanal>/clip/<slug>)
        Regex("""https?://(?:clips\.twitch\.tv/(?:embed\?clip=)?|(?:www\.|m\.)?twitch\.tv/[A-Za-z0-9_]{1,25}/clip/)([A-Za-z0-9_-]{1,120})""").find(url)?.let { m ->
            PlayerController.play(VideoItem(id = "twitch-clip:" + m.groupValues[1], title = ""))
            return
        }
        // Twitch-Link geteilt (twitch.tv/<kanal> bzw. twitch.tv/videos/<id>)
        Regex("""https?://(?:www\.|m\.)?twitch\.tv/(?:videos/(\d{1,15})|([A-Za-z0-9_]{1,25}))(?=[/?#]|$)""").find(url)?.let { m ->
            val vod = m.groupValues[1]
            val login = m.groupValues[2].lowercase()
            when {
                vod.isNotEmpty() -> PlayerController.play(VideoItem(id = "twitch-vod:$vod", title = ""))
                login !in TWITCH_PAGES -> IntentRouter.pending.value = "twitch-channel:$login"
                // twitch.tv/directory usw.: wenigstens die Twitch-Startseite
                else -> IntentRouter.pending.value = "route:twitch"
            }
            return
        }
        // twitch.tv ohne Pfad
        if (Regex("""^https?://(?:www\.|m\.)?twitch\.tv/?(?:[?#].*)?$""").matches(url)) {
            IntentRouter.pending.value = "route:twitch"
            return
        }
        val id = videoIdOf(url)
        val seconds = de.abilas.gxtube.data.startSecondsOf(url)
        val search = Regex("""[?&]search_query=([^&]+)""").find(url)?.groupValues?.get(1)
        when {
            search != null -> IntentRouter.pending.value = "search:" + Uri.decode(search.replace('+', ' '))
            url.contains("/playlist") && url.contains("list=") -> IntentRouter.pending.value = "playlist:$url"
            id != null && url.contains("/shorts/") && de.abilas.gxtube.data.Library.settings.shortsEnabled -> {
                ShortsLaunch.start.value = VideoItem(id = id, title = "", isShort = true)
                IntentRouter.pending.value = "shorts"
            }
            id != null -> PlayerController.play(VideoItem(id = id, title = ""), startMs = seconds?.times(1000))
            url.contains("/channel/") || url.contains("/@") || url.contains("/c/") || url.contains("/user/") ->
                IntentRouter.pending.value = "channel:$url"
        }
    }

    private companion object {
        /** twitch.tv-Seiten, die kein Kanal sind */
        val TWITCH_PAGES = setOf("directory", "activate", "settings", "subscriptions", "inventory", "drops", "search", "downloads", "p", "jobs", "turbo", "login", "signup", "videos")
    }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // ------------------------------------------------------------ Vollbild

    private fun applyOrientation(fullscreen: Boolean) {
        portraitUnlock?.disable()
        portraitUnlock = null
        if (fullscreen) {
            val aspect = PlayerController.now.value?.aspect ?: (16f / 9f)
            requestedOrientation = if (aspect >= 1f) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            // Wie bei YouTube: erst Hochformat erzwingen, freigeben sobald das Handy wieder hochkant ist
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            portraitUnlock = object : OrientationEventListener(this) {
                override fun onOrientationChanged(orientation: Int) {
                    if (orientation == ORIENTATION_UNKNOWN) return
                    if (orientation < 25 || orientation > 335) {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        disable()
                    }
                }
            }.also { if (it.canDetectOrientation()) it.enable() else requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // ------------------------------------------------------------ Bild-im-Bild

    private fun pipWanted(): Boolean {
        val n = PlayerController.now.value ?: return false
        return de.abilas.gxtube.data.Library.settings.pipOnLeave &&
            PlayerController.mode.value == PlayerMode.WATCH &&
            !n.loading && n.error == null &&
            PlayerController.player.isPlaying
    }

    private fun pipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < 26) return null
        val aspect = (PlayerController.now.value?.aspect ?: (16f / 9f)).coerceIn(0.42f, 2.38f)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational((aspect * 1000).toInt(), 1000))
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setAutoEnterEnabled(pipWanted())
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    /** Bildschirm anlassen, solange ein Video läuft (bei Pause darf das Handy wieder sperren). */
    private fun updateKeepScreenOn() {
        val playing = PlayerController.player.isPlaying && PlayerController.mode.value != PlayerMode.NONE
        if (playing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun updatePip() {
        if (Build.VERSION.SDK_INT < 26) return
        runCatching { pipParams()?.let { setPictureInPictureParams(it) } }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT in 26..30 && pipWanted()) {
            runCatching { pipParams()?.let { enterPictureInPictureMode(it) } }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip.value = isInPictureInPictureMode
        if (!isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            // Bild-im-Bild-Fenster wurde geschlossen: ab jetzt im Hintergrund (sonst startet ein noch ladendes Video)
            PlayerController.onAppBackground(inPip = false)
            PlayerController.player.pause()
        }
    }
}
