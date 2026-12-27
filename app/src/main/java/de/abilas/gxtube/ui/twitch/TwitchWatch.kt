package de.abilas.gxtube.ui.twitch

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SpeakerNotesOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.abilas.gxtube.cast.Cast
import de.abilas.gxtube.player.NowPlaying
import de.abilas.gxtube.player.PlayerController
import de.abilas.gxtube.twitch.TwitchApi
import de.abilas.gxtube.twitch.TwitchPlayer
import de.abilas.gxtube.data.Library
import de.abilas.gxtube.data.VideoItem
import de.abilas.gxtube.ui.LocalNav
import de.abilas.gxtube.ui.components.Avatar
import de.abilas.gxtube.ui.components.LoadingBox
import de.abilas.gxtube.ui.components.PillButton
import de.abilas.gxtube.ui.components.Chip
import de.abilas.gxtube.ui.components.VideoRow
import de.abilas.gxtube.ui.shareText
import de.abilas.gxtube.ui.theme.Yt
import de.abilas.gxtube.ui.theme.YtColors
import de.abilas.gxtube.util.Fmt
import kotlinx.coroutines.delay

/** Unter dem Twitch-Video: Titel, Kanal mit Folgen, bei Live-Streams der Chat, bei VODs weitere Videos. */
@Composable
fun TwitchWatchDetails(n: NowPlaying) {
    val nav = LocalNav.current
    val context = LocalContext.current
    val v = n.video
    val login = v.twitchLogin ?: n.twitch?.login
    val lib by Library.data.collectAsStateWithLifecycle()
    val castState by Cast.state.collectAsStateWithLifecycle()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    // Uhr für "seit 2:13 Std."
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(v.id) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }

    // Abstand für die Navigationsleiste – "verbraucht", damit die Tastatur im Chat nicht doppelt Platz nimmt
    Column(Modifier.fillMaxSize().padding(bottom = navBottom).consumeWindowInsets(PaddingValues(bottom = navBottom))) {
        // Titel und Kanal
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp)) {
            if (v.title.isNotBlank()) {
                Text(v.title, fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium, color = Yt.colors.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
            }
            val since = n.twitch?.startedAt ?: v.uploadedAt.takeIf { v.isLive }
            Text(
                Fmt.joinDot(
                    if (n.isLive) Fmt.watching(v.viewCount) else Fmt.views(v.viewCount),
                    v.game,
                    if (n.isLive && since != null) "live seit " + Fmt.duration((now - since) / 1000) else if (!n.isLive) Fmt.ago(v.uploadedAt) else null,
                ),
                fontSize = 12.sp,
                color = Yt.colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(enabled = v.gameName != null) { v.gameName?.let { nav.openTwitchCategory(it) } },
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = login != null) { login?.let { nav.openTwitchChannel(it) } }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Avatar(v.channelAvatar, v.channelName, 36.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(v.channelName, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Yt.colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                n.twitch?.followers?.takeIf { it >= 0 }?.let { Text("${Fmt.count(it)} Follower", fontSize = 12.sp, color = Yt.colors.textSecondary) }
            }
            if (login != null) {
                FavoriteButton(login, n.twitch?.userId, v.channelName, v.channelAvatar)
                Spacer(Modifier.width(6.dp))
                FollowButton(login, n.twitch?.userId, v.channelName, v.channelAvatar)
            }
            Spacer(Modifier.width(6.dp))
            IconButton(onClick = { shareText(context, v.shareUrl) }) { Icon(Icons.Outlined.Share, "Teilen", tint = Yt.colors.text) }
            // Läuft der Stream am PC: Chat dort ein-/ausblenden
            castState?.twitchChat?.let { pcChat ->
                IconButton(onClick = { Cast.setTwitchChat(!pcChat) }) {
                    Icon(
                        if (pcChat) Icons.AutoMirrored.Outlined.Chat else Icons.Outlined.SpeakerNotesOff,
                        if (pcChat) "Chat am PC ausblenden" else "Chat am PC einblenden",
                        tint = if (pcChat) YtColors.Cyan else Yt.colors.text,
                    )
                }
            }
        }
        // Clip: wer ihn erstellt hat, und ab zur Stelle im ganzen Stream
        val w = n.twitch
        if (v.isTwitchClip && w != null && (w.clipCurator != null || w.clipVod != null)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(w.clipCurator?.let { "Clip von $it" }.orEmpty(), fontSize = 13.sp, color = Yt.colors.textSecondary, modifier = Modifier.weight(1f))
                w.clipVod?.let { vodId ->
                    PillButton("Ganzen Stream ansehen", null, {
                        PlayerController.play(VideoItem(id = TwitchApi.vodId(vodId), title = "", channelName = v.channelName, channelUrl = v.channelUrl, channelAvatar = v.channelAvatar), startMs = w.clipOffset * 1000L)
                    })
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        HorizontalDivider(color = Yt.colors.divider)
        val vod = v.id.takeIf { it.startsWith("twitch-vod:") }?.removePrefix("twitch-vod:")
        // VOD: Chat-Wiedergabe oder weitere Videos (wie auf twitch.tv)
        var vodTab by remember(v.id) { mutableStateOf(if (lib.settings.twitchChat) 0 else 1) }
        if (vod != null && login != null) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip("Chat-Wiedergabe", vodTab == 0, { vodTab = 0 })
                Chip("Weitere Videos", vodTab == 1, { vodTab = 1 })
            }
        }
        when {
            n.isLive && login != null && lib.settings.twitchChat -> ChatPanel(login, Modifier.weight(1f))
            n.isLive -> Column(Modifier.weight(1f).fillMaxWidth()) {
                ChannelEventBanners(Modifier.padding(top = 4.dp))
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    PillButton("Chat einblenden", null, { Library.updateSettings { it.copy(twitchChat = true) } })
                }
            }
            vod != null && login != null && vodTab == 0 -> ChatReplayPanel(vod, login, n.twitch?.userId, Modifier.weight(1f))
            login != null -> MoreVods(login, v.id, Modifier.weight(1f))
        }
    }
}

@Composable
private fun MoreVods(login: String, current: String, modifier: Modifier) {
    val nav = LocalNav.current
    var videos by remember(login) { mutableStateOf<List<VideoItem>?>(null) }
    LaunchedEffect(login) { videos = runCatching { TwitchApi.channelPage(login).videos.items }.getOrDefault(emptyList()) }
    LazyColumn(modifier, contentPadding = PaddingValues(vertical = 8.dp)) {
        val list = videos
        if (list == null) item { LoadingBox() }
        else items(list.filter { it.id != current }, key = { it.id }) { v -> VideoRow(v, onClick = { nav.openVideo(v) }) }
    }
}

// ------------------------------------------------------------ Werbepause

/** Über dem Video, solange der Werbeblocker eine Werbepause überbrückt. */
@Composable
fun TwitchAdOverlay(compact: Boolean, modifier: Modifier = Modifier) {
    val ads by TwitchPlayer.ads.collectAsStateWithLifecycle()
    // Verdeckt wird, was der Player gerade zeigt – er hängt der Playlist ein paar Sekunden hinterher
    val cover by PlayerController.twitchCover.collectAsStateWithLifecycle()
    val covered = cover != null
    if (compact) {
        // Mini-Player: kein Text, aber auch keine Werbung
        if (covered) Box(modifier.fillMaxSize().background(Color.Black))
        return
    }
    if (!covered && !ads.bridge && !ads.archive) return
    // Countdown bis zum Ende der Werbepause laut Twitchs Markierung (jede Sekunde neu)
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(covered, ads.archive, ads.endsAt) {
        nowMs = System.currentTimeMillis()
        while (ads.endsAt > nowMs) {
            delay(1000)
            nowMs = System.currentTimeMillis()
        }
    }
    val left = if (ads.endsAt > 0) ((ads.endsAt - nowMs + 999) / 1000).toInt() else 0
    val pulse by rememberInfiniteTransition(label = "werbung").animateFloat(1f, 0.3f, infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "punkt")
    Box(
        modifier
            .fillMaxSize()
            .then(if (covered) Modifier.background(Color.Black) else Modifier),
        contentAlignment = if (covered) Alignment.Center else Alignment.TopEnd,
    ) {
        Row(
            Modifier
                .padding(10.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xCC18181B))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier
                    .size(9.dp)
                    .alpha(pulse)
                    .clip(CircleShape)
                    .background(Color(0xFFBF94FF)),
            )
            Text(
                when {
                    covered && ads.archiveSoon -> "Werbepause – gleich geht's zeitversetzt aus der Aufzeichnung weiter"
                    covered && left in 1..600 ->
                        (if (cover?.hold == true) "Twitch zeigt gerade überall Werbung" else "Werbung läuft stumm im Hintergrund") + " – noch ca. $left s"
                    covered && cover?.hold == true -> "Twitch zeigt gerade überall Werbung – gleich geht's live weiter"
                    covered -> "Werbung läuft stumm im Hintergrund"
                    ads.archive && left in 1..600 -> "Werbepause (noch ca. $left s) – läuft zeitversetzt weiter"
                    ads.archive -> "Werbepause – läuft zeitversetzt weiter"
                    else -> "Werbung übersprungen – kurz in 360p"
                },
                color = Color.White,
                fontSize = 13.sp,
            )
        }
    }
}

/** Für die Einstellungen: Hinweis, dass Werbung bei Twitch ausgeblendet wird. */
fun twitchAdNote(): String = "Twitch-Werbung überspringt GX Tube mit dem Werbeblocker aus Adblock GX: Während einer Werbepause läuft der " +
    "Stream über eine werbefreie zweite Twitch-Sitzung weiter (kurz in 360p). Zeigt Twitch überall Werbung, läuft er ein paar Sekunden zeitversetzt aus seiner laufenden Aufzeichnung weiter. " +
    "Ein schwarzes Bild kommt nur noch, wenn der Kanal keine hat."

/** Läuft gerade ein Twitch-Video im Player? */
fun isTwitchPlaying(): Boolean = PlayerController.now.value?.video?.isTwitch == true
