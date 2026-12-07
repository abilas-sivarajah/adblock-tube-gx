package de.abilas.gxtube.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import de.abilas.gxtube.data.VideoItem
import de.abilas.gxtube.ui.LocalNav
import de.abilas.gxtube.ui.theme.MetaStyle
import de.abilas.gxtube.ui.theme.VideoTitleStyle
import de.abilas.gxtube.ui.theme.Yt
import de.abilas.gxtube.util.Fmt

/** Rot der LIVE-Marke in der Twitch-App. */
val TwitchLiveRed = Color(0xFFEB0400)

/**
 * Karte für einen laufenden Twitch-Stream wie in der Twitch-App: rote LIVE-Ecke oben links, Zuschauer unten
 * links im Bild, darunter Kanal, Kategorie (antippbar) und Tags (antippen = danach suchen).
 */
@Composable
fun StreamCard(
    video: VideoItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    extraMenu: List<MenuAction> = emptyList(),
) {
    val nav = LocalNav.current
    val inGrid = LocalCardInGrid.current
    Column(
        modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(if (inGrid) 12.dp else 0.dp))
                .background(Yt.colors.chip),
        ) {
            AsyncImage(
                model = video.thumbnailOrDefault,
                contentDescription = video.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Text(
                "LIVE",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.5.sp,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(TwitchLiveRed)
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            )
            if (video.viewCount >= 0) {
                Row(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.65f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(TwitchLiveRed),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(Fmt.watching(video.viewCount), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
        Row(Modifier.padding(start = if (inGrid) 0.dp else 12.dp, top = 10.dp, bottom = 16.dp)) {
            Avatar(
                url = video.channelAvatar,
                name = video.channelName,
                size = 36.dp,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable { nav.openChannel(video.channelUrl) },
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    video.channelName,
                    color = Yt.colors.text,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    video.title,
                    style = VideoTitleStyle.copy(fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Normal),
                    color = Yt.colors.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                video.game?.let { g ->
                    Text(
                        g,
                        style = MetaStyle,
                        color = Yt.colors.link,
                        maxLines = 1,
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .clickable { nav.openTwitchCategory(video.gameName ?: g) },
                    )
                }
                if (video.tags.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        maxLines = 1,
                    ) {
                        video.tags.forEach { tag -> TagChip(tag) { nav.openTwitchSearch(tag) } }
                    }
                }
            }
            VideoMenuButton(video, extraMenu)
        }
    }
}

/** Kleiner runder Tag wie in der Twitch-App. */
@Composable
fun TagChip(text: String, onClick: () -> Unit) {
    Text(
        text,
        color = Yt.colors.text,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Yt.colors.chip)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    )
}
