package de.abilas.gxtube.ui.watch

import de.abilas.gxtube.ui.components.brandedTitle
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import de.abilas.gxtube.ui.twitch.TwitchAdOverlay
import de.abilas.gxtube.ui.twitch.TwitchWatchDetails
import de.abilas.gxtube.ui.twitch.ChatPanel
import de.abilas.gxtube.ui.twitch.ChatOverlayLayer
import de.abilas.gxtube.ui.twitch.ChatLayoutToggle
import de.abilas.gxtube.ui.twitch.ChatReplayPanel
import de.abilas.gxtube.data.Library
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.abilas.gxtube.cast.Cast
import de.abilas.gxtube.player.PlayerController
import de.abilas.gxtube.player.PlayerMode
import de.abilas.gxtube.ui.BottomBarHeight
import de.abilas.gxtube.ui.cast.CastSurface
import de.abilas.gxtube.ui.theme.Yt
import de.abilas.gxtube.ui.theme.YtColors
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val MiniHeight = 60.dp

/**
 * Video-Seite, die sich zum Mini-Player über der unteren Leiste verkleinern lässt
 * (nach unten wischen oder Pfeil), im Querformat Vollbild.
 */
@Composable
fun WatchOverlay(inPip: Boolean, fullscreen: Boolean) {
    val now by PlayerController.now.collectAsStateWithLifecycle()
    val mode by PlayerController.mode.collectAsStateWithLifecycle()
    val expanded by PlayerController.expanded.collectAsStateWithLifecycle()
    val remote by PlayerController.remote.collectAsStateWithLifecycle()
    val n = now
    if (mode != PlayerMode.WATCH || n == null) return

    // Seite des Videos (Scrollstelle, Kommentare, offene Ebene) – bleibt im Mini-Player, Vollbild und Bild-im-Bild
    val page = rememberWatchPage(n)
    val zoomed by PlayerZoom.collectAsStateWithLifecycle()

    // Videobild: lokal der Player, beim Streamen ein Standbild "Wird auf … abgespielt"
    val surface: @Composable (Modifier, Boolean) -> Unit = { m, compact ->
        val zoom = fullscreen && zoomed && !compact
        if (remote) CastSurface(n, m, compact)
        else if (n.video.isTwitch) Box(m) {
            PlayerSurface(Modifier.fillMaxSize(), zoom = zoom, ambientSource = true)
            TwitchAdOverlay(compact)
        } else PlayerSurface(m, zoom = zoom, ambientSource = true)
    }

    if (inPip) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) { surface(Modifier.fillMaxSize(), false) }
        return
    }

    val progress = remember { Animatable(if (expanded) 1f else 0f) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    LaunchedEffect(expanded) {
        // Minimiert: Tastatur (z. B. vom Twitch-Chat) zu – die Seite selbst bleibt erhalten
        if (!expanded) focus.clearFocus(force = true)
        progress.animateTo(if (expanded) 1f else 0f, tween(250))
    }

    BackHandler(enabled = fullscreen) { PlayerController.requestFullscreen(false) }
    BackHandler(enabled = expanded && !fullscreen) { PlayerController.expanded.value = false }

    if (fullscreen) {
        val lib by Library.data.collectAsStateWithLifecycle()
        val chatLogin = n.video.twitchLogin ?: n.twitch?.login
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            // Twitch im Querformat: Chat rechts neben dem Video (abschaltbar über den Knopf oben)
            val replayVod = n.video.id.takeIf { it.startsWith("twitch-vod:") }?.removePrefix("twitch-vod:")
            val sideChat = chatLogin != null && n.video.isTwitch && (n.isLive || replayVod != null) && !remote && maxWidth > maxHeight &&
                lib.settings.twitchChat && lib.settings.twitchLandscapeChat
            val chatWidth = minOf(360.dp, maxWidth * 0.36f)
            val overlayChat = sideChat && lib.settings.twitchChatOverlay
            val overlayWidth = minOf(340.dp, maxWidth * 0.34f)
            // Chat über dem Video: frei für die Leisten, solange sie zu sehen sind – sonst volle Höhe
            var controlsShown by remember { mutableStateOf(true) }
            val overlayTop by animateDpAsState(if (controlsShown) 56.dp else 8.dp, label = "chatOben")
            val overlayBottom by animateDpAsState(if (controlsShown) 64.dp else 8.dp, label = "chatUnten")
            // Chat neben dem Video oder halbtransparent darüber (Knopf im Chat-Kopf schaltet um)
            val chat: @Composable (Modifier) -> Unit = { m ->
                val close = { Library.updateSettings { it.copy(twitchLandscapeChat = false) } }
                val layout = ChatLayoutToggle(overlayChat) { Library.updateSettings { it.copy(twitchChatOverlay = !overlayChat) } }
                if (replayVod != null) ChatReplayPanel(replayVod, chatLogin!!, n.twitch?.userId, m, onClose = close, layout = layout)
                else ChatPanel(chatLogin!!, m, onClose = close, layout = layout)
            }
            Row(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                ) {
                    surface(Modifier.fillMaxSize(), false)
                    PlayerControls(
                        now = n,
                        fullscreen = true,
                        onMinimize = { PlayerController.requestFullscreen(false) },
                        onFullscreen = { PlayerController.requestFullscreen(it) },
                        onVisibleChange = { controlsShown = it },
                    )
                    if (overlayChat) {
                        // Über dem Bild, aber frei für die Leisten oben und unten
                        ChatOverlayLayer(
                            Modifier
                                .align(Alignment.CenterEnd)
                                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.End))
                                .padding(top = overlayTop, bottom = overlayBottom, end = 8.dp)
                                .width(overlayWidth)
                                .fillMaxHeight(),
                        ) { chat(Modifier.fillMaxSize()) }
                    }
                }
                if (sideChat && !overlayChat) {
                    Box(
                        Modifier
                            .width(chatWidth)
                            .fillMaxHeight()
                            .background(Yt.colors.background)
                            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.End)),
                    ) { chat(Modifier.fillMaxSize()) }
                }
            }
        }
        return
    }

    val density = LocalDensity.current
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val fullH = maxHeight
        val fullW = maxWidth
        val aspect = n.aspect.coerceIn(1f, 2.4f)
        val expandedPlayerH = fullW / aspect
        val miniTop = fullH - navBottom - BottomBarHeight - MiniHeight
        val miniPlayerW = MiniHeight * 16f / 9f
        val p = progress.value
        val rangePx = with(density) { miniTop.toPx() }.coerceAtLeast(1f)

        val sheetTop = lerp(miniTop, 0.dp, p)
        val sheetHeight = lerp(MiniHeight, fullH, p)
        val playerTop = lerp(0.dp, statusTop, p)
        val playerW = lerp(miniPlayerW, fullW, p)
        val playerH = lerp(MiniHeight, expandedPlayerH, p)

        // Aufgeklappt nach oben wischen = Vollbild (wie in der YouTube-App)
        var pullUp by remember { mutableFloatStateOf(0f) }
        val fullscreenAt = with(density) { 64.dp.toPx() }
        val dragState = rememberDraggableState { delta ->
            if (progress.value >= 1f && delta < 0f) pullUp -= delta
            scope.launch { progress.snapTo((progress.value - delta / rangePx).coerceIn(0f, 1f)) }
        }
        val dragModifier = Modifier.draggable(
            state = dragState,
            orientation = Orientation.Vertical,
            onDragStarted = { pullUp = 0f },
            onDragStopped = { velocity ->
                if (progress.value >= 1f && pullUp > fullscreenAt) {
                    pullUp = 0f
                    PlayerController.requestFullscreen(true)
                    return@draggable
                }
                pullUp = 0f
                val target = when {
                    velocity > 1200f -> 0f
                    velocity < -1200f -> 1f
                    progress.value > 0.5f -> 1f
                    else -> 0f
                }
                PlayerController.expanded.value = target == 1f
                progress.animateTo(target, tween(200))
            },
        )

        Box(
            Modifier
                .offset { IntOffset(0, sheetTop.roundToPx()) }
                .fillMaxWidth()
                .height(sheetHeight)
                .background(if (p > 0.05f) Yt.colors.background else Yt.colors.card),
        ) {
            // Statusleiste über dem Video schwarz
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(playerTop)
                    .background(Color.Black),
            )

            // Ambient-Modus: Farben des Videos leuchten unter dem Player (nur dunkles Design, nicht beim Streamen)
            val lib by Library.data.collectAsStateWithLifecycle()
            if (Yt.colors.isDark && lib.settings.ambient && !remote && p > 0.05f) {
                AmbientGlow(
                    Modifier
                        .padding(top = playerTop + playerH)
                        .fillMaxWidth()
                        .height(playerH * 0.9f)
                        .alpha(p),
                )
            }

            // Details unter dem Video – auch im Mini-Player aufgebaut (dann ohne Höhe), damit beim Aufklappen
            // nichts neu lädt und die Scrollstelle bleibt
            Box(
                Modifier
                    .padding(top = playerTop + playerH)
                    .fillMaxSize()
                    .alpha(p),
            ) {
                if (n.video.isTwitch) TwitchWatchDetails(n) else WatchDetails(n, page)
            }

            // Mini-Player: Titel + Knöpfe
            if (p < 0.3f) {
                MiniBar(
                    title = brandedTitle(n.video),
                    channel = if (remote) "Wird auf ${Cast.device?.name ?: "dem PC"} abgespielt" else n.video.channelName,
                    modifier = Modifier
                        .padding(start = playerW)
                        .height(MiniHeight)
                        .fillMaxWidth()
                        .alpha((1f - p / 0.3f).coerceIn(0f, 1f))
                        .then(dragModifier)
                        .clickable { PlayerController.expanded.value = true },
                )
            }

            // Video
            Box(
                Modifier
                    .padding(top = playerTop)
                    .width(playerW)
                    .height(playerH)
                    .background(Color.Black)
                    .then(dragModifier),
            ) {
                surface(Modifier.fillMaxSize(), p < 0.5f)
                if (p > 0.9f) {
                    PlayerControls(
                        now = n,
                        fullscreen = false,
                        onMinimize = { PlayerController.expanded.value = false },
                        onFullscreen = { PlayerController.requestFullscreen(it) },
                        onChapters = if (n.video.isTwitch) null else ({ page.open(WatchPanel.CHAPTERS) }),
                    )
                } else {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .clickable { PlayerController.expanded.value = true },
                    )
                }
            }

            // Bei Live-Streams gibt es kein Ende – also auch keinen Fortschritt
            if (p < 0.3f && !n.isLive) {
                MiniProgress(Modifier.align(Alignment.BottomStart))
            }
        }
    }
}

@Composable
private fun MiniBar(title: String, channel: String, modifier: Modifier) {
    val ps = rememberPlayerState()
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Column(
            Modifier
                .weight(1f)
                .padding(start = 12.dp),
        ) {
            Text(
                title,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = Yt.colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(channel, fontSize = 12.sp, color = Yt.colors.textSecondary, maxLines = 1)
        }
        IconButton(onClick = { PlayerController.togglePlay() }) {
            Icon(
                if (ps.playWhenReady && ps.state != androidx.media3.common.Player.STATE_ENDED) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = "Abspielen/Pause",
                tint = Yt.colors.text,
            )
        }
        IconButton(onClick = { PlayerController.close() }) {
            Icon(Icons.Filled.Close, contentDescription = "Schließen", tint = Yt.colors.text)
        }
    }
}

@Composable
private fun MiniProgress(modifier: Modifier) {
    val ps = rememberPlayerState()
    Box(
        modifier
            .fillMaxWidth()
            .height(2.dp)
            .background(Yt.colors.divider),
    ) {
        if (ps.duration > 0) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth((ps.position.toFloat() / ps.duration).coerceIn(0f, 1f))
                    .background(YtColors.Red),
            )
        }
    }
}
