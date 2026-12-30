package de.abilas.gxtube.ui.watch

import de.abilas.gxtube.ui.components.brandedTitle
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.outlined.Audiotrack
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.BrightnessMedium
import androidx.compose.material.icons.outlined.ClosedCaptionOff
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.HighQuality
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Loop
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Slideshow
import androidx.compose.material.icons.outlined.SpeakerNotesOff
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import de.abilas.gxtube.cast.Cast
import de.abilas.gxtube.data.SponsorBlock
import de.abilas.gxtube.data.YouTubeRepo
import de.abilas.gxtube.player.NowPlaying
import de.abilas.gxtube.player.PlayerController
import de.abilas.gxtube.player.SleepTimer
import de.abilas.gxtube.player.StreamResolver
import de.abilas.gxtube.ui.LocalNav
import de.abilas.gxtube.ui.cast.CastButton
import de.abilas.gxtube.ui.theme.Yt
import de.abilas.gxtube.util.Fmt
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** Untertitel in der eingestellten Sprache (von Hand erstellte zuerst), sonst die ersten von Hand erstellten. */
private fun preferredCaption(tracks: List<StreamResolver.CaptionTrack>): StreamResolver.CaptionTrack? {
    val lang = de.abilas.gxtube.data.Library.settings.captionLang
    fun match(t: StreamResolver.CaptionTrack) = lang.isNotBlank() && (t.lang.equals(lang, true) || t.lang.startsWith("$lang-", true))
    return tracks.firstOrNull { match(it) && !it.auto } ?: tracks.firstOrNull { match(it) }
        ?: tracks.firstOrNull { !it.auto } ?: tracks.firstOrNull()
}

/**
 * Bedienelemente über dem Video – Aufbau und Gesten wie in der YouTube-App:
 * tippen = Bedienung ein/aus, doppelt tippen = ±10 s, gedrückt halten = 2×. Im Vollbild außerdem
 * links wischen = Helligkeit, rechts = Lautstärke, Mitte nach unten = Vollbild verlassen,
 * zwei Finger = Zoom, Schloss = Bildschirm sperren.
 */
@Composable
fun PlayerControls(
    now: NowPlaying,
    fullscreen: Boolean,
    onMinimize: () -> Unit,
    onFullscreen: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    /** Kapitelliste öffnen (Hochformat: als Ebene unter dem Video); null = hier über dem Video */
    onChapters: (() -> Unit)? = null,
    /** Leisten ein-/ausgeblendet (z. B. damit der Chat über dem Video Platz macht) */
    onVisibleChange: ((Boolean) -> Unit)? = null,
) {
    val ps = rememberPlayerState()
    val remote by PlayerController.remote.collectAsStateWithLifecycle()
    val remoteState by Cast.state.collectAsStateWithLifecycle()
    var visible by remember { mutableStateOf(true) }
    LaunchedEffect(visible) { onVisibleChange?.invoke(visible) }
    var interaction by remember { mutableIntStateOf(0) }
    var scrub by remember { mutableStateOf<Long?>(null) }
    var seekFeedback by remember { mutableStateOf<Pair<Int, Int>?>(null) } // Richtung, Zähler
    var seekTick by remember { mutableIntStateOf(0) }
    var showSettings by remember { mutableStateOf(false) }
    var showChapterList by remember { mutableStateOf(false) }
    // Gesten
    var boost by remember { mutableStateOf(false) }
    var locked by remember { mutableStateOf(false) }
    var unlockHint by remember { mutableIntStateOf(0) }
    var level by remember { mutableStateOf<LevelHint?>(null) }
    var levelDragging by remember { mutableStateOf(false) }
    var zoomHint by remember { mutableStateOf<String?>(null) }
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current
    val levels = remember(context) { SystemLevels(context.findActivity()) }

    val ended = ps.state == Player.STATE_ENDED
    val chapters = remember(now.info, now.sponsor) { now.chapters }
    val frames = remember(now.info) { bestFrameset(now.info?.previewFrames) }
    // Beim Streamen: Fehler und Laden kommen vom PC, die Bedienung bleibt immer sichtbar (wie bei YouTube)
    val error = if (remote) remoteState?.error else now.error
    val loading = if (remote) remoteState?.status == "loading" else now.loading

    LaunchedEffect(visible, ps.isPlaying, interaction, scrub, remote) {
        if (remote) {
            visible = true
            return@LaunchedEffect
        }
        if (visible && ps.isPlaying && scrub == null) {
            delay(3000)
            visible = false
        }
    }
    // Untertitel weichen der Bedienleiste aus (wie bei YouTube)
    val shown = !locked && (visible || ended || error != null)
    LaunchedEffect(shown) { PlayerController.controlsShown.value = shown }
    DisposableEffect(Unit) {
        onDispose {
            PlayerController.controlsShown.value = false
            PlayerController.boostSpeed(null)
        }
    }
    // Helligkeit und Zoom gelten nur im Vollbild – danach wieder wie vorher
    DisposableEffect(fullscreen) {
        onDispose {
            if (fullscreen) {
                levels.resetBrightness()
                PlayerZoom.value = false
                // Gesperrt wird nur das Vollbild – der Knopf zum Entsperren soll danach nicht stehen bleiben
                locked = false
            }
        }
    }
    LaunchedEffect(seekTick) {
        if (seekFeedback != null) {
            delay(750)
            seekFeedback = null
        }
    }
    LaunchedEffect(level, levelDragging) {
        if (level != null && !levelDragging) {
            delay(700)
            level = null
        }
    }
    LaunchedEffect(zoomHint) {
        if (zoomHint != null) {
            delay(1200)
            zoomHint = null
        }
    }
    LaunchedEffect(unlockHint) {
        if (unlockHint > 0) {
            delay(3000)
            unlockHint = 0
        }
    }
    BackHandler(enabled = showChapterList) { showChapterList = false }
    // Gesperrt: Zurück entsperrt nicht versehentlich – es zeigt nur, wie es geht
    BackHandler(enabled = locked) { unlockHint++ }

    fun startBoost() {
        val p = PlayerController.player
        // Live geht nicht schneller als live; beim Streamen steuert der PC
        if (PlayerController.remote.value || PlayerController.now.value?.isLive == true || !p.isPlaying) return
        if (PlayerController.speed.value >= 2f) return
        PlayerController.boostSpeed(2f)
        boost = true
        visible = false
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    fun stopBoost() {
        if (!boost) return
        boost = false
        PlayerController.boostSpeed(null)
    }

    Box(
        modifier
            .fillMaxSize()
            .pointerInput(now.video.id, locked) {
                detectTapGestures(
                    onPress = {
                        tryAwaitRelease()
                        stopBoost()
                    },
                    onTap = {
                        if (locked) {
                            unlockHint++
                        } else {
                            visible = remote || !visible
                            interaction++
                        }
                    },
                    onDoubleTap = if (locked) null else { off ->
                        // Live nur mit Zeitfenster (YouTube); den Zustand erst jetzt lesen, er kommt nach dem Laden
                        if (PlayerController.now.value?.isLive == true && !ps.liveDvr) return@detectTapGestures
                        val forward = off.x > size.width / 2
                        PlayerController.seekBy(if (forward) 10_000 else -10_000)
                        val prev = seekFeedback
                        val dir = if (forward) 1 else -1
                        seekFeedback = dir to (if (prev?.first == dir) prev.second + 1 else 1)
                        seekTick++
                        visible = false
                    },
                    onLongPress = if (locked) null else { _ -> startBoost() },
                )
            }
            // Vollbild: links Helligkeit, rechts Lautstärke, in der Mitte nach unten = Vollbild verlassen
            .pointerInput(fullscreen, locked) {
                if (!fullscreen || locked) return@pointerInput
                var kind: LevelKind? = null
                var value = 0f
                var pull = 0f
                val exitAt = 72.dp.toPx()
                detectVerticalDragGestures(
                    onDragStart = { off ->
                        pull = 0f
                        kind = when {
                            boost -> null
                            off.x < size.width * 0.35f -> LevelKind.BRIGHTNESS
                            off.x > size.width * 0.65f -> LevelKind.VOLUME
                            else -> null
                        }
                        kind?.let {
                            value = levels.get(it)
                            level = LevelHint(it, value)
                            levelDragging = true
                            visible = false
                        }
                    },
                    onDragEnd = {
                        if (kind == null && !boost && pull > exitAt) onFullscreen(false)
                        kind = null
                        levelDragging = false
                    },
                    onDragCancel = {
                        kind = null
                        levelDragging = false
                    },
                ) { change, dy ->
                    change.consume()
                    val k = kind
                    if (k == null) {
                        pull += dy
                    } else {
                        value = (value - dy / (size.height * 0.8f)).coerceIn(0f, 1f)
                        levels.set(k, value)
                        level = LevelHint(k, value)
                    }
                }
            }
            // Vollbild: mit zwei Fingern aufziehen = Bild füllt den Bildschirm, zuziehen = ganzes Bild
            .pointerInput(fullscreen, locked) {
                if (!fullscreen || locked) return@pointerInput
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var zoom = 1f
                    var multi = false
                    do {
                        val event = awaitPointerEvent()
                        if (event.changes.count { it.pressed } >= 2) {
                            multi = true
                            zoom *= event.calculateZoom()
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                    if (multi && zoom > 1.12f && !PlayerZoom.value) {
                        PlayerZoom.value = true
                        zoomHint = "Auf Bildschirm gezoomt"
                    } else if (multi && zoom < 0.9f && PlayerZoom.value) {
                        PlayerZoom.value = false
                        zoomHint = "Ganzes Bild"
                    }
                }
            },
    ) {
        // Doppeltipp-Rückmeldung: Bogen am Rand mit laufenden Pfeilen
        seekFeedback?.let { (dir, count) ->
            SeekArc(
                forward = dir > 0,
                seconds = count * 10,
                modifier = Modifier.align(if (dir > 0) Alignment.CenterEnd else Alignment.CenterStart),
            )
        }

        AnimatedVisibility(visible = shown, enter = fadeIn(), exit = fadeOut()) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f)),
            ) {
                // Oben
                Row(
                    Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopStart)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = {
                        if (fullscreen) onFullscreen(false) else onMinimize()
                    }) {
                        Icon(Icons.Filled.KeyboardArrowDown, "Minimieren", tint = Color.White)
                    }
                    if (fullscreen) {
                        Text(
                            brandedTitle(now.video),
                            color = Color.White,
                            fontSize = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    CastButton(tint = Color.White)
                    // Twitch im Querformat: Chat neben dem Video ein-/ausblenden (wie in der Twitch-App)
                    if (fullscreen && !remote && now.video.isTwitch && (now.isLive || now.video.id.startsWith("twitch-vod:"))) {
                        val chatOn = de.abilas.gxtube.data.Library.data.collectAsStateWithLifecycle().value.settings.let { it.twitchChat && it.twitchLandscapeChat }
                        IconButton(onClick = {
                            de.abilas.gxtube.data.Library.updateSettings { it.copy(twitchChat = true, twitchLandscapeChat = !chatOn) }
                            interaction++
                        }) {
                            Icon(
                                if (chatOn) Icons.AutoMirrored.Outlined.Chat else Icons.Outlined.SpeakerNotesOff,
                                if (chatOn) "Chat ausblenden" else "Chat einblenden",
                                tint = Color.White,
                            )
                        }
                    }
                    if (!remote && now.captions.isNotEmpty()) {
                        IconButton(onClick = {
                            // Antippen schaltet um: aus – oder die passendsten Untertitel ein
                            PlayerController.setCaption(if (now.caption != null) null else preferredCaption(now.captions))
                            interaction++
                        }) {
                            Icon(
                                if (now.caption != null) Icons.Filled.ClosedCaption else Icons.Outlined.ClosedCaptionOff,
                                if (now.caption != null) "Untertitel aus" else "Untertitel",
                                tint = Color.White,
                            )
                        }
                    }
                    // Vollbild: Bildschirm sperren (z. B. für Kinder – Tippen und Wischen tun dann nichts)
                    if (fullscreen && !remote) {
                        IconButton(onClick = {
                            locked = true
                            visible = false
                            unlockHint++
                        }) {
                            Icon(Icons.Outlined.LockOpen, "Bildschirm sperren", tint = Color.White)
                        }
                    }
                    IconButton(onClick = {
                        showSettings = true
                        interaction++
                    }) {
                        Icon(Icons.Outlined.Settings, "Einstellungen", tint = Color.White)
                    }
                }

                // Mitte
                if (!loading && ps.state != Player.STATE_BUFFERING && error == null) {
                    Row(
                        Modifier.align(Alignment.Center),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(36.dp),
                    ) {
                        CircleButton(Icons.Filled.SkipPrevious, "Zurück", 44.dp) {
                            PlayerController.previous()
                            interaction++
                        }
                        CircleButton(
                            when {
                                ended -> Icons.Filled.Replay
                                ps.playWhenReady -> Icons.Filled.Pause
                                else -> Icons.Filled.PlayArrow
                            },
                            "Abspielen/Pause",
                            60.dp,
                        ) {
                            PlayerController.togglePlay()
                            interaction++
                        }
                        CircleButton(Icons.Filled.SkipNext, "Weiter", 44.dp) {
                            PlayerController.next()
                            interaction++
                        }
                    }
                }

                // Unten: Zeit + Vollbild
                Row(
                    Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomStart)
                        .padding(start = 12.dp, end = 4.dp, bottom = if (fullscreen) 28.dp else 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Zeit + Kapitel bekommen den ganzen freien Platz, der Vollbild-Knopf bleibt ganz rechts.
                    // (Früher hatten Kapitelname und ein Spacer beide weight(1f) – der Platz wurde halbiert
                    // und der Knopf stand bei Videos mit Kapiteln mitten im Bild.)
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        if (now.isLive) {
                            // "● LIVE": roter Punkt am Live-Rand; zurückgespult grau – Antippen holt auf
                            val behind = ps.behindLive.takeIf { it > BEHIND_LIVE_MS }
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable(enabled = behind != null, onClickLabel = "Zurück zu Live") {
                                        PlayerController.goLive()
                                        interaction++
                                    }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(if (behind == null) Color(0xFFFF0033) else Color(0xFF9E9E9E)),
                                )
                                Text(
                                    " LIVE",
                                    color = if (behind == null) Color.White else Color.White.copy(alpha = 0.75f),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            if (behind != null) {
                                Text(
                                    "  −" + Fmt.durationMs(behind),
                                    color = Color.White.copy(alpha = 0.85f),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        } else if (ps.duration > 0) {
                            Text(
                                Fmt.durationMs(scrub ?: ps.position),
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                " / " + Fmt.durationMs(ps.duration),
                                color = Color.White.copy(alpha = 0.7f),
                                fontSize = 12.sp,
                            )
                            val chapter = chapterAt(chapters, scrub ?: ps.position)
                            if (chapter != null) {
                                // Kapitelname antippen: alle Kapitel (wie in der YouTube-App)
                                Row(
                                    Modifier
                                        .weight(1f, fill = false)
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable(onClickLabel = "Kapitel") {
                                            if (onChapters != null) onChapters() else showChapterList = true
                                            interaction++
                                        }
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "  ·  ${chapter.title}",
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Color.White, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                    val pcFullscreen = remoteState?.fullscreen
                    if (remote && !fullscreen && pcFullscreen != null) {
                        // Beim Streamen schaltet der Knopf das Vollbild am PC um
                        IconButton(onClick = { Cast.setFullscreen(!pcFullscreen) }) {
                            Icon(
                                if (pcFullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                                if (pcFullscreen) "Vollbild am PC beenden" else "Vollbild am PC",
                                tint = Color.White,
                            )
                        }
                    } else if (!remote || fullscreen) {
                        IconButton(onClick = { onFullscreen(!fullscreen) }) {
                            Icon(
                                if (fullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                                "Vollbild",
                                tint = Color.White,
                            )
                        }
                    }
                }
            }
        }

        if (loading || (ps.state == Player.STATE_BUFFERING && ps.playWhenReady)) {
            CircularProgressIndicator(
                color = Color.White,
                strokeWidth = 3.dp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(48.dp),
            )
        }

        error?.let { message ->
            Column(
                Modifier
                    .align(Alignment.Center)
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(message, color = Color.White, fontSize = 14.sp)
                Spacer(Modifier.height(12.dp))
                Row {
                    Text(
                        "Erneut versuchen",
                        color = Color.Black,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color.White)
                            .clickable { PlayerController.retry() }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    // Bot-Sperre ohne Konto: Mit Anmeldung lädt das Video als TV-App über das Konto (PlayerFallback),
                    // nach der Anmeldung lädt der Player es von selbst neu
                    if (message == YouTubeRepo.BOT_BLOCK_TEXT && !remote) {
                        val nav = LocalNav.current
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Mit Google anmelden",
                            color = Color.White,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color.White.copy(alpha = 0.2f))
                                .clickable { nav.openLogin() }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }

        // Gedrückt halten: 2× schneller
        AnimatedVisibility(
            visible = boost,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = if (fullscreen) 24.dp else 12.dp),
        ) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("2×", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(6.dp))
                RunningArrows(forward = true, count = 2, size = 14.dp)
            }
        }

        // Helligkeit / Lautstärke beim Wischen
        level?.let { hint ->
            Row(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    when {
                        hint.kind == LevelKind.BRIGHTNESS -> Icons.Outlined.BrightnessMedium
                        hint.value <= 0f -> Icons.AutoMirrored.Outlined.VolumeOff
                        else -> Icons.AutoMirrored.Outlined.VolumeUp
                    },
                    if (hint.kind == LevelKind.BRIGHTNESS) "Helligkeit" else "Lautstärke",
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Box(
                    Modifier
                        .width(120.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color.White.copy(alpha = 0.3f)),
                ) {
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(hint.value)
                            .background(Color.White),
                    )
                }
            }
        }

        // Zoom-Hinweis
        zoomHint?.let { text ->
            Text(
                text,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }

        // Gesperrt: nur der Knopf zum Entsperren (nach dem Antippen kurz zu sehen)
        AnimatedVisibility(
            visible = locked && unlockHint > 0,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = 24.dp),
        ) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .clickable(onClickLabel = "Entsperren") {
                        locked = false
                        unlockHint = 0
                        visible = true
                        interaction++
                    }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Lock, null, tint = Color.White, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Zum Entsperren antippen", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
        }

        // Vorschau beim Spulen: Bild, Kapitel, Zeit
        val scrubbing = scrub
        val liveDvr = now.isLive && ps.liveDvr
        if (scrubbing != null && (!now.isLive || liveDvr) && ps.duration > 0) {
            val behind = ps.duration - scrubbing
            SeekPreview(
                frames = if (liveDvr) null else frames,
                chapters = if (liveDvr) emptyList() else chapters,
                positionMs = scrubbing,
                durationMs = ps.duration,
                label = if (!liveDvr) null else if (behind <= BEHIND_LIVE_MS) "Live" else "−" + Fmt.durationMs(behind),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 12.dp, end = 12.dp, bottom = if (fullscreen) 48.dp else 36.dp),
            )
        }

        // Fortschrittsbalken (nicht, solange gesperrt)
        if ((!now.isLive || liveDvr) && ps.duration > 0 && !locked) {
            SeekBar(
                position = ps.position,
                duration = ps.duration,
                buffered = ps.buffered,
                segments = if (liveDvr) emptyList() else now.segments,
                chapters = if (liveDvr) emptyList() else chapters,
                highlightMs = if (liveDvr) null else now.sponsor?.highlightMs,
                showThumb = visible,
                onScrub = {
                    scrub = it
                    interaction++
                },
                onSeek = {
                    PlayerController.seekTo(it)
                    interaction++
                },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .then(
                        if (fullscreen) Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)
                        else Modifier.offset(y = 12.dp),
                    ),
            )
        }

        // Vollbild: Kapitel als Spalte rechts über dem Video
        AnimatedVisibility(
            visible = showChapterList,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.35f))
                    .clickable(interactionSource = null, indication = null) { showChapterList = false },
            ) {
                Column(
                    Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .fillMaxWidth(if (fullscreen) 0.42f else 1f)
                        .background(Color(0xF2181818))
                        .clickable(interactionSource = null, indication = null) {},
                ) {
                    Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Kapitel", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        IconButton(onClick = { showChapterList = false }) {
                            Icon(Icons.Filled.Close, "Schließen", tint = Color.White)
                        }
                    }
                    ChaptersList(now, Modifier.weight(1f), dark = true)
                }
            }
        }
    }

    if (showSettings) {
        PlayerSettingsSheet(now, onDismiss = { showSettings = false })
    }
}

private enum class LevelKind { BRIGHTNESS, VOLUME }

private data class LevelHint(val kind: LevelKind, val value: Float)

/** Helligkeit (nur dieses Fenster) und Lautstärke (Medien) für die Wischgesten im Vollbild. */
private class SystemLevels(private val activity: Activity?) {
    private val audio = activity?.getSystemService(AudioManager::class.java)
    /** Lautstärke als Bruch – feiner als die Stufen des Systems, damit kleine Wischer nicht verloren gehen */
    private var volumeFraction = -1f

    fun get(kind: LevelKind): Float = when (kind) {
        LevelKind.VOLUME -> audio?.let {
            val max = it.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val now = it.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
            // Eigener feinerer Wert, solange er zur Stufe des Systems passt
            if (volumeFraction >= 0f && (volumeFraction * max).roundToInt() == (now * max).roundToInt()) volumeFraction else now
        } ?: 0f
        LevelKind.BRIGHTNESS -> {
            val b = activity?.window?.attributes?.screenBrightness ?: -1f
            if (b >= 0f) b
            else runCatching { Settings.System.getInt(activity!!.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f }.getOrDefault(0.5f).coerceIn(0f, 1f)
        }
    }

    fun set(kind: LevelKind, value: Float) {
        when (kind) {
            LevelKind.VOLUME -> audio?.let {
                volumeFraction = value
                val max = it.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                runCatching { it.setStreamVolume(AudioManager.STREAM_MUSIC, (value * max).roundToInt().coerceIn(0, max), 0) }
            }
            LevelKind.BRIGHTNESS -> activity?.window?.let { w ->
                w.attributes = w.attributes.apply { screenBrightness = value.coerceIn(0.01f, 1f) }
            }
        }
    }

    fun resetBrightness() {
        activity?.window?.let { w ->
            w.attributes = w.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Doppeltipp: heller Bogen am Rand wie in der YouTube-App, darin laufende Pfeile und die Sekunden
 * (mehrmals tippen zählt hoch).
 */
@Composable
private fun SeekArc(forward: Boolean, seconds: Int, modifier: Modifier) {
    val shape = remember(forward) {
        GenericShape { size, _ ->
            val w = size.width
            val h = size.height
            if (forward) addOval(Rect(0f, -h * 0.4f, w * 2.4f, h * 1.4f))
            else addOval(Rect(-w * 1.4f, -h * 0.4f, w, h * 1.4f))
        }
    }
    Box(
        modifier
            .fillMaxHeight()
            .fillMaxWidth(0.38f)
            .clip(shape)
            .background(Color.White.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            RunningArrows(forward, count = 3, size = 18.dp)
            Spacer(Modifier.height(4.dp))
            Text("$seconds Sekunden", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/** ▶▶▶ – leuchten nacheinander auf (rückwärts: ◀◀◀ von rechts nach links). */
@Composable
private fun RunningArrows(forward: Boolean, count: Int, size: Dp) {
    val phase by rememberInfiniteTransition(label = "pfeile").animateFloat(
        0f,
        count.toFloat(),
        infiniteRepeatable(tween(220 * count, easing = LinearEasing)),
        label = "pfeil",
    )
    Row {
        repeat(count) { i ->
            val lit = if (forward) i else count - 1 - i
            Icon(
                Icons.Filled.PlayArrow,
                null,
                tint = Color.White.copy(alpha = if (phase.toInt() == lit) 1f else 0.35f),
                modifier = Modifier
                    .size(size)
                    .graphicsLayer { if (!forward) scaleX = -1f },
            )
        }
    }
}

@Composable
private fun CircleButton(icon: ImageVector, label: String, size: Dp, onClick: () -> Unit) {
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.3f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, tint = Color.White, modifier = Modifier.size(size * 0.6f))
    }
}

/** Zahnrad-Menü: Qualität, Geschwindigkeit, Wiederholen, SponsorBlock-Abschnitte. */
@Composable
fun PlayerSettingsSheet(now: NowPlaying, onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var page by remember { mutableStateOf("main") }
    val localSpeed by PlayerController.speed.collectAsStateWithLifecycle()
    val remote by PlayerController.remote.collectAsStateWithLifecycle()
    val remoteState by Cast.state.collectAsStateWithLifecycle()
    val speed = if (remote) remoteState?.speed ?: 1f else localSpeed
    val sleep by PlayerController.sleep.collectAsStateWithLifecycle()
    var loop by remember { mutableStateOf(PlayerController.player.repeatMode == Player.REPEAT_MODE_ONE) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = Yt.colors.card) {
        when (page) {
            "quality" -> LazyColumn(Modifier.padding(bottom = 24.dp)) {
                if (!now.video.isTwitch && now.options.size > 1) {
                    item {
                        SheetRow(
                            icon = if (now.autoQuality) Icons.Filled.Check else null,
                            text = "Automatisch",
                            detail = "passt sich der Leitung an",
                        ) {
                            PlayerController.setQuality(0)
                            onDismiss()
                        }
                    }
                }
                items(now.options) { opt ->
                    SheetRow(
                        // Bei Twitch steht "Automatisch" (Höhe 0) selbst mit in der Liste
                        icon = if ((now.video.isTwitch || !now.autoQuality) && opt.height == now.height) Icons.Filled.Check else null,
                        text = opt.label,
                    ) {
                        PlayerController.setQuality(opt.height)
                        onDismiss()
                    }
                }
                if (now.options.isEmpty()) item { SheetRow(null, if (now.isLive) "Automatisch (Live)" else "Automatisch") { onDismiss() } }
            }
            "captions" -> LazyColumn(Modifier.padding(bottom = 24.dp)) {
                item {
                    SheetRow(icon = if (now.caption == null) Icons.Filled.Check else null, text = "Aus") {
                        PlayerController.setCaption(null)
                        onDismiss()
                    }
                }
                items(now.captions) { t ->
                    SheetRow(icon = if (now.caption?.key == t.key) Icons.Filled.Check else null, text = t.label) {
                        PlayerController.setCaption(t)
                        onDismiss()
                    }
                }
            }
            "audio" -> LazyColumn(Modifier.padding(bottom = 24.dp)) {
                val selected = now.audioTrack ?: now.audioTracks.firstOrNull { it.original }?.id
                items(now.audioTracks) { t ->
                    SheetRow(icon = if (t.id == selected) Icons.Filled.Check else null, text = t.label) {
                        PlayerController.setAudioTrack(t.id)
                        onDismiss()
                    }
                }
            }
            "speed" -> LazyColumn(Modifier.padding(bottom = 24.dp)) {
                items(listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f)) { s ->
                    SheetRow(
                        icon = if (s == speed) Icons.Filled.Check else null,
                        text = if (s == 1f) "Normal" else "${s}×".replace('.', ','),
                    ) {
                        PlayerController.setSpeed(s)
                        onDismiss()
                    }
                }
            }
            "sleep" -> LazyColumn(Modifier.padding(bottom = 24.dp)) {
                item {
                    SheetRow(icon = if (!sleep.active) Icons.Filled.Check else null, text = "Aus") {
                        PlayerController.startSleepTimer(0)
                        onDismiss()
                    }
                }
                // Am PC bestimmt der PC, was nach dem Video kommt
                if (!remote && !now.isLive) {
                    item {
                        SheetRow(icon = if (sleep.atEnd) Icons.Filled.Check else null, text = "Am Ende des Videos") {
                            PlayerController.sleepAtEnd()
                            onDismiss()
                        }
                    }
                }
                items(SleepTimer.MINUTES) { m ->
                    SheetRow(icon = null, text = "$m Minuten") {
                        PlayerController.startSleepTimer(m)
                        onDismiss()
                    }
                }
            }
            // SponsorBlock: alle Abschnitte mit ihrer Farbe auf der Zeitleiste – antippen springt hin
            "sponsor" -> LazyColumn(Modifier.padding(bottom = 24.dp)) {
                items(now.segments) { s ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                PlayerController.seekTo(s.startMs)
                                onDismiss()
                            }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.width(36.dp)) {
                            Box(
                                Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(sponsorColor(s.category)),
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                SponsorBlock.label(s.category) + if (s.isMute) " (stumm)" else "",
                                color = Yt.colors.text,
                                fontSize = 15.sp,
                            )
                            Text(
                                Fmt.durationMs(s.startMs) + " – " + Fmt.durationMs(s.endMs),
                                color = Yt.colors.textSecondary,
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
            }
            else -> if (remote) Column(Modifier.padding(bottom = 24.dp)) {
                // Beim Streamen wählt der PC die Qualität selbst
                SheetRow(Icons.Outlined.Speed, "Wiedergabegeschwindigkeit", detail = if (speed == 1f) "Normal" else "${speed}×".replace('.', ',')) {
                    page = "speed"
                }
                SheetRow(Icons.Outlined.Bedtime, "Schlaf-Timer", detail = sleep.label(PlayerController.sleepClock())) { page = "sleep" }
                val autoplay = remoteState?.autoplay ?: true
                SheetRow(Icons.Outlined.Loop, "Autoplay am PC", detail = if (autoplay) "An" else "Aus") {
                    Cast.setAutoplay(!autoplay)
                }
                if (now.segments.isNotEmpty()) {
                    SheetRow(Icons.Outlined.Slideshow, "SponsorBlock", detail = "${now.segments.size} Abschnitte werden am PC übersprungen") { page = "sponsor" }
                }
            } else Column(Modifier.padding(bottom = 24.dp)) {
                val current = now.options.firstOrNull { it.height == now.height }?.label ?: "${now.height}p"
                SheetRow(
                    Icons.Outlined.HighQuality,
                    "Qualität",
                    detail = when {
                        // YouTube-Live: Stufen kommen erst, wenn der Stream läuft
                        now.options.isEmpty() && !now.video.isTwitch -> "Automatisch"
                        now.autoQuality && !now.video.isTwitch && now.options.size > 1 -> "Automatisch ($current)"
                        else -> current
                    },
                ) { if (now.options.isNotEmpty() || now.video.isTwitch) page = "quality" }
                if (now.captions.isNotEmpty()) {
                    SheetRow(Icons.Outlined.ClosedCaptionOff, "Untertitel", detail = now.caption?.label ?: "Aus") { page = "captions" }
                }
                if (now.audioTracks.size > 1) {
                    val current = now.audioTracks.firstOrNull { it.id == now.audioTrack }
                        ?: now.audioTracks.firstOrNull { it.original }
                        ?: now.audioTracks.first()
                    SheetRow(Icons.Outlined.Audiotrack, "Tonspur", detail = current.label) { page = "audio" }
                }
                // Twitch live hat kein Zeitfenster – schneller als live geht nicht, langsamer reißt ab
                if (!now.isLive || !now.video.isTwitch) {
                    SheetRow(Icons.Outlined.Speed, "Wiedergabegeschwindigkeit", detail = if (speed == 1f) "Normal" else "${speed}×".replace('.', ',')) {
                        page = "speed"
                    }
                }
                SheetRow(Icons.Outlined.Bedtime, "Schlaf-Timer", detail = sleep.label(PlayerController.sleepClock())) { page = "sleep" }
                // Ein Livestream hat kein Ende, das man wiederholen könnte
                if (!now.isLive || loop) {
                    SheetRow(Icons.Outlined.Loop, "Video wiederholen", detail = if (loop) "An" else "Aus") {
                        loop = !loop
                        // In der Endlosschleife kommt kein Ende – dann gilt „Am Ende des Videos“ nicht mehr
                        if (loop && sleep.atEnd) PlayerController.startSleepTimer(0)
                        PlayerController.setRepeat(loop)
                    }
                }
                if (now.segments.isNotEmpty()) {
                    SheetRow(Icons.Outlined.Slideshow, "SponsorBlock", detail = "${now.segments.size} Abschnitte werden übersprungen") { page = "sponsor" }
                }
                now.sponsor?.highlightMs?.let { h ->
                    SheetRow(Icons.Outlined.Flag, "Zum Highlight springen", detail = Fmt.durationMs(h)) {
                        PlayerController.seekToHighlight()
                        onDismiss()
                    }
                }
            }
        }
    }
}

@Composable
fun SheetRow(icon: ImageVector?, text: String, detail: String? = null, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(36.dp)) {
            if (icon != null) Icon(icon, null, tint = Yt.colors.text)
        }
        Text(text, color = Yt.colors.text, fontSize = 15.sp, modifier = Modifier.weight(1f))
        if (detail != null) Text(detail, color = Yt.colors.textSecondary, fontSize = 14.sp)
    }
}
