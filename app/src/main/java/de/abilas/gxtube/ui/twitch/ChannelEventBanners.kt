package de.abilas.gxtube.ui.twitch

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.abilas.gxtube.twitch.PinnedMessage
import de.abilas.gxtube.twitch.TwitchEvents
import de.abilas.gxtube.twitch.TwitchPoll
import de.abilas.gxtube.twitch.TwitchPrediction
import de.abilas.gxtube.twitch.TwitchRaid
import de.abilas.gxtube.ui.components.Avatar
import de.abilas.gxtube.ui.theme.Yt
import de.abilas.gxtube.util.Fmt
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** Farben der Vorhersage-Seiten wie auf twitch.tv. */
private val PredictBlue = Color(0xFF387AFF)
private val PredictPink = Color(0xFFF5009B)

/**
 * Über dem Chat wie auf twitch.tv: Raid mit Countdown, angepinnte Nachricht, Umfrage und Vorhersage des
 * Kanals, der gerade läuft. Jede Karte lässt sich zuklappen bzw. ausblenden.
 */
@Composable
fun ChannelEventBanners(modifier: Modifier = Modifier, maxHeight: Dp = 240.dp, visible: Boolean = true) {
    val s by TwitchEvents.state.collectAsStateWithLifecycle()
    val raid = s.raid?.takeIf { it.login != null && it.id !in s.hidden }
    val prediction = s.prediction?.takeIf { it.id !in s.hidden }
    val poll = s.poll?.takeIf { it.id !in s.hidden }
    val pinned = s.pinned?.takeIf { it.id !in s.hidden }
    val any = raid != null || prediction != null || poll != null || pinned != null

    // Uhr für Countdowns – läuft nur, solange etwas herunterzählt
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val ticking = raid != null || prediction?.open == true || poll?.open == true
    LaunchedEffect(ticking) {
        while (ticking) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }

    AnimatedVisibility(any && visible, modifier, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .animateContentSize(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            raid?.let { RaidCard(it, s.raidGo, s.raidDeclined == it.id, now) }
            prediction?.let { PredictionCard(it, now) }
            poll?.let { PollCard(it, now) }
            pinned?.let { PinnedCard(it) }
        }
    }
}

@Composable
private fun EventCard(accent: Color, content: @Composable () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(10.dp))
            .background(Yt.colors.chip),
    ) {
        Box(
            Modifier
                .width(4.dp)
                .fillMaxHeight()
                .background(accent),
        )
        Box(Modifier.weight(1f).padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)) { content() }
    }
}

@Composable
private fun CardHeader(icon: ImageVector, accent: Color, label: String, status: String?, expanded: Boolean?, onToggle: (() -> Unit)?, onClose: (() -> Unit)?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = accent, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, color = Yt.colors.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Text(
            if (status != null) "  ·  $status" else "",
            color = Yt.colors.textSecondary,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onToggle != null && expanded != null) {
            SmallIcon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, if (expanded) "Zuklappen" else "Aufklappen", onToggle)
        }
        if (onClose != null) SmallIcon(Icons.Filled.Close, "Ausblenden", onClose)
    }
}

@Composable
private fun SmallIcon(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(30.dp)
            .clip(RoundedCornerShape(15.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, tint = Yt.colors.textSecondary, modifier = Modifier.size(18.dp))
    }
}

private fun left(until: Long, now: Long): String = Fmt.duration(((until - now).coerceAtLeast(0) + 999) / 1000)

// ------------------------------------------------------------ Raid

@Composable
private fun RaidCard(r: TwitchRaid, go: Boolean, declined: Boolean, now: Long) {
    EventCard(TwitchPurple) { Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(r.avatar, r.name, 34.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    buildAnnotatedString {
                        append("Raid zu ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(r.name) }
                    },
                    color = Yt.colors.text,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when {
                        declined -> "Du bleibst hier"
                        go || r.endsAt <= now -> "Es geht los …"
                        else -> Fmt.joinDot(if (r.viewers > 0) "${Fmt.count(r.viewers)} Zuschauer" else null, "in ${left(r.endsAt, now)}")
                    },
                    color = Yt.colors.textSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }
            if (declined) {
                BannerButton("Doch mit", filled = false) { TwitchEvents.joinRaid() }
                SmallIcon(Icons.Filled.Close, "Ausblenden") { TwitchEvents.hide(r.id) }
            } else {
                BannerButton("Nein danke", filled = false) { TwitchEvents.declineRaid() }
                Spacer(Modifier.width(6.dp))
                BannerButton("Jetzt mit", filled = true) { TwitchEvents.joinRaid() }
            }
            Spacer(Modifier.width(4.dp))
        }
        // Fortschritt bis zum Raid
        if (!declined && !go && r.endsAt > now) {
            val total = remember(r.id) { (r.endsAt - now).coerceAtLeast(1) }
            val f by animateFloatAsState(((r.endsAt - now).toFloat() / total).coerceIn(0f, 1f), label = "raid")
            Box(
                Modifier
                    .padding(top = 8.dp, end = 6.dp)
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Yt.colors.divider),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(f)
                        .fillMaxHeight()
                        .background(TwitchPurple),
                )
            }
        }
    } }
}

@Composable
private fun BannerButton(text: String, filled: Boolean, onClick: () -> Unit) {
    Text(
        text,
        color = if (filled) Color.White else Yt.colors.text,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (filled) TwitchPurple else Yt.colors.background)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

// ------------------------------------------------------------ Vorhersage

@Composable
private fun PredictionCard(p: TwitchPrediction, now: Long) {
    var expanded by rememberSaveable(p.id) { mutableStateOf(false) }
    val status = when {
        p.status == "RESOLVED" -> "Ergebnis"
        p.canceled -> "Abgebrochen – Punkte zurück"
        p.open && p.closesAt > now -> "Noch ${left(p.closesAt, now)}"
        p.status == "RESOLVE_PENDING" -> "Wird ausgewertet"
        else -> "Gesperrt"
    }
    val total = p.totalPoints.coerceAtLeast(1)
    EventCard(PredictBlue) {
        Column {
            CardHeader(Icons.Outlined.Insights, PredictBlue, "Vorhersage", status, expanded, { expanded = !expanded }, { TwitchEvents.hide(p.id) })
            Text(p.title, color = Yt.colors.text, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = if (expanded) 3 else 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = 6.dp))
            if (!expanded && p.outcomes.size == 2) {
                // Zugeklappt: beide Seiten als ein geteilter Balken
                SplitBar(p, total)
            } else if (!expanded) {
                Text(
                    p.outcomes.joinToString("  ·  ") { o -> (if (p.winner == o.id) "✓ " else "") + "${o.title} ${percent(o.points, total)} %" },
                    color = Yt.colors.textSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Spacer(Modifier.height(6.dp))
                p.outcomes.forEachIndexed { i, o ->
                    val color = if (o.blue) PredictBlue else PredictPink
                    val won = p.winner == o.id
                    val ratio = if (o.points > 0) "1:" + String.format(java.util.Locale.GERMANY, "%.2f", p.totalPoints.toDouble() / o.points) else null
                    ResultBar(
                        title = o.title,
                        share = o.points.toFloat() / total,
                        color = color,
                        detail = Fmt.joinDot("${Fmt.count(o.points)} Punkte", "${Fmt.count(o.users)} Personen", ratio),
                        winner = won,
                        dim = p.winner != null && !won,
                    )
                    if (i < p.outcomes.lastIndex) Spacer(Modifier.height(5.dp))
                }
            }
        }
    }
}

@Composable
private fun SplitBar(p: TwitchPrediction, total: Long) {
    val (a, b) = p.outcomes
    val f by animateFloatAsState((a.points.toFloat() / total).coerceIn(0f, 1f), label = "seiten")
    val colorA = if (a.blue) PredictBlue else PredictPink
    val colorB = if (b.blue) PredictBlue else PredictPink
    Column(Modifier.padding(top = 4.dp, end = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                (if (p.winner == a.id) "✓ " else "") + "${a.title} ${percent(a.points, total)} %",
                color = colorA, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            Text(
                "${percent(b.points, total)} % ${b.title}" + (if (p.winner == b.id) " ✓" else ""),
                color = colorB, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            Modifier
                .padding(top = 3.dp)
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(colorB.copy(alpha = if (p.winner == a.id) 0.35f else 1f)),
        ) {
            if (f > 0f) {
                Box(
                    Modifier
                        .fillMaxWidth(f)
                        .fillMaxHeight()
                        .background(colorA.copy(alpha = if (p.winner == b.id) 0.35f else 1f)),
                )
            }
        }
    }
}

private fun percent(part: Long, total: Long): Int = (part * 100f / total.coerceAtLeast(1)).roundToInt()

@Composable
private fun ResultBar(title: String, share: Float, color: Color, detail: String, winner: Boolean, dim: Boolean) {
    val f by animateFloatAsState(share.coerceIn(0f, 1f), label = "anteil")
    val alpha = if (dim) 0.45f else 1f
    Column(Modifier.padding(end = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (winner) {
                Icon(Icons.Filled.Check, "Gewonnen", tint = color, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(3.dp))
            }
            Text(title, color = Yt.colors.text.copy(alpha = alpha), fontSize = 13.sp, fontWeight = if (winner) FontWeight.Bold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text("${(share * 100).roundToInt()} %", color = color.copy(alpha = alpha), fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Box(
            Modifier
                .padding(vertical = 3.dp)
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Yt.colors.divider),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(3.dp))
                    .background(color.copy(alpha = alpha)),
            )
        }
        Text(detail, color = Yt.colors.textSecondary.copy(alpha = alpha), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ------------------------------------------------------------ Umfrage

@Composable
private fun PollCard(p: TwitchPoll, now: Long) {
    var expanded by rememberSaveable(p.id) { mutableStateOf(p.choices.size <= 3) }
    val end = p.endsAt
    val status = when {
        p.open && end != null && end > now -> "Noch ${left(end, now)}"
        p.open -> "Läuft"
        else -> "Beendet"
    }
    val total = p.totalVotes.coerceAtLeast(1)
    val top = p.choices.maxOfOrNull { it.votes } ?: 0
    EventCard(TwitchPurple) {
        Column {
            CardHeader(Icons.Outlined.BarChart, TwitchPurple, "Umfrage", status, expanded, { expanded = !expanded }, { TwitchEvents.hide(p.id) })
            Text(p.title, color = Yt.colors.text, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = if (expanded) 3 else 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = 6.dp))
            if (expanded) {
                Spacer(Modifier.height(6.dp))
                p.choices.forEachIndexed { i, c ->
                    val leading = top > 0 && c.votes == top
                    ResultBar(
                        title = c.title,
                        share = c.votes.toFloat() / total,
                        color = TwitchPurple,
                        detail = if (c.votes == 1L) "1 Stimme" else "${Fmt.count(c.votes)} Stimmen",
                        winner = !p.open && leading,
                        dim = !p.open && !leading,
                    )
                    if (i < p.choices.lastIndex) Spacer(Modifier.height(5.dp))
                }
                if (p.open) {
                    Text("Abstimmen kannst du auf twitch.tv", color = Yt.colors.textSecondary, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                }
            } else {
                val lead = p.choices.maxByOrNull { it.votes }
                if (lead != null) Text("Vorne: ${lead.title} (${percent(lead.votes, total)} %)", color = Yt.colors.textSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

// ------------------------------------------------------------ Angepinnt

@Composable
private fun PinnedCard(m: PinnedMessage) {
    var expanded by rememberSaveable(m.id) { mutableStateOf(false) }
    EventCard(Yt.colors.textSecondary) {
        Column(Modifier.clickable { expanded = !expanded }) {
            CardHeader(Icons.Filled.PushPin, Yt.colors.textSecondary, "Angepinnt", m.pinnedBy?.let { "von $it" }, null, null) { TwitchEvents.hide(m.id) }
            val dark = Yt.colors.isDark
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = nameColor(m.color, m.sender.lowercase(), dark), fontWeight = FontWeight.Bold)) { append(m.sender) }
                    append(": ")
                    append(m.text)
                },
                color = Yt.colors.text,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                maxLines = if (expanded) 12 else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(end = 6.dp),
            )
        }
    }
}
